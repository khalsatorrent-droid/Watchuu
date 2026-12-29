package com.watchuu.pahenime

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Pahenime serves HLS with every file disguised as an image:
 *   - playlists are PNG files: 8-byte PNG signature followed by the m3u8 text
 *   - segments are JPEG files: 20-byte JPEG/APP0 header followed by the media bytes
 * The site's hls.js loader simply slices those headers off. No other player does, so this localhost server rewrites the playlist
 * and strips the headers on the fly, serving plain HLS to the player.
 *
 * The site has several servers with the very same files, and any of them can be slow or down. A link names what is played (episode,
 * quality, audio), not a server: which one it comes from is decided here, piece by piece. A server that fails or is too slow is
 * left for another one, and the player notices nothing.
 */
object PahenimeProxy {
    private const val SITE = "https://pahenime.com"

    /** Always the same, so that a link still works after the app was restarted (any free one when it is taken). */
    private const val PORT = 47_653

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "pahenime-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    var userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Has the site prepare the stream on one server: its address there, or null (set by the provider). */
    @Volatile
    var starter: ((Watch, String) -> String?)? = null

    /** The servers the site names for an episode (set by the provider). */
    @Volatile
    var servers: ((String) -> List<String>)? = null

    @Volatile
    var log: (String) -> Unit = {}

    /** What is watched. */
    data class Watch(val episode: String, val quality: String, val audio: Int) {
        val key: String get() = listOf(episode, quality, audio.toString()).joinToString("|") { URLEncoder.encode(it, "UTF-8") }

        companion object {
            fun of(key: String): Watch? {
                val p = key.split("|").map { URLDecoder.decode(it, "UTF-8") }
                return if (p.size == 3) Watch(p[0], p[1], p[2].toIntOrNull() ?: 0) else null
            }
        }
    }

    // ------------------------------------------------------------------ servers

    /** What is known about one of the site's servers. */
    private class Box {
        /** Failed: not asked first before this moment. */
        @Volatile var downUntil = 0L
        @Volatile var failedAt = 0L
        /** Sent a video slower than it plays: the same. */
        @Volatile var slowUntil = 0L
        /** Seconds of video it sent for every second it was busy, when that was measured. */
        @Volatile var pace = 0.0

        private var active = 0
        private var since = 0L
        private var busyMs = 0L
        private var media = 0.0

        @Synchronized fun begin() {
            if (active++ == 0) since = System.currentTimeMillis()
        }

        /** [seconds] of video have arrived (0 = none); true when it turns out to be too slow to watch from. */
        @Synchronized fun end(seconds: Double): Boolean {
            val now = System.currentTimeMillis()
            busyMs += now - since
            since = now
            active--
            media += seconds
            if (busyMs < MEASURE_MS) return false
            pace = media * 1000 / busyMs
            busyMs = 0
            media = 0.0
            return pace < ENOUGH
        }

        fun well(now: Long = System.currentTimeMillis()) = now >= downUntil && now >= slowUntil

        fun failed() {
            failedAt = System.currentTimeMillis()
            downUntil = failedAt + DOWN_MS
        }

        /** It sent something that was asked for at [since] (an answer from before it failed says nothing). */
        fun sent(since: Long) {
            if (since >= failedAt) downUntil = 0L
        }
    }

    private const val MEASURE_MS = 12_000L
    private const val ENOUGH = 1.25
    private const val SLOW_MS = 5 * 60_000L
    private const val DOWN_MS = 60_000L
    /** A piece that takes longer than this is asked for on another server. */
    private const val PIECE_MS = 25_000L

    private val boxes = ConcurrentHashMap<String, Box>()
    private fun box(server: String) = boxes.getOrPut(server) { Box() }
    private fun nameOf(server: String) = server.substringAfter("://").substringBefore('/').ifEmpty { "the site's choice" }

    /**
     * The servers of [w], the one to ask first in front: the one it plays from, then those that are well - "black-box-1" after the
     * others, which is how the site's own player chooses -, then slow ones (the least slow first), then those that failed.
     */
    private fun order(w: Watch): List<String> {
        val show = show(w)
        // (kept while it is watched: the site itself is not needed for the next piece)
        val all = show.servers.ifEmpty {
            runCatching { servers?.invoke(w.episode) }.getOrNull().orEmpty().also { show.servers = it }
        }.ifEmpty { listOf("") }
        val now = System.currentTimeMillis()
        val current = show.current
        return all.distinct().sortedWith(
            compareBy<String>(
                { s -> box(s).let { if (now < it.downUntil) 2 else if (now < it.slowUntil) 1 else 0 } },
                { s -> if (now < box(s).slowUntil) -box(s).pace else 0.0 },
                { s -> if (s == current) 0 else 1 },
                { s -> if (s.contains("black-box-1")) 1 else 0 },
            )
        )
    }

    @Volatile private var checkedAt = 0L

    /** Asks every server whether it is well, as the site's player does when a page opens (not more than once in three minutes). */
    fun checkServers(all: List<String>) {
        val now = System.currentTimeMillis()
        if (now - checkedAt < 3 * 60_000L) return
        checkedAt = now
        for (s in all.filter { it.isNotBlank() }) pool.execute {
            val well = try {
                val c = open("${s.trimEnd('/')}/health")
                c.connectTimeout = 3_000
                c.readTimeout = 3_000
                (c.responseCode in 200..299).also { c.disconnect() }
            } catch (_: Throwable) {
                false
            }
            if (!well) {
                box(s).failed()
                log("${nameOf(s)} is offline")
            }
        }
    }

    // ------------------------------------------------------------------ streams

    /** The stream on one server. */
    private class Stream(val url: String) {
        val at = System.currentTimeMillis()
        /** place of a playlist ("" = the stream itself) -> its links by place, loaded when they are needed */
        val places = ConcurrentHashMap<String, Map<String, String>>()
    }

    private class Show {
        @Volatile var servers: List<String> = emptyList()
        @Volatile var current: String? = null
        @Volatile var usedAt = System.currentTimeMillis()
        val streams = ConcurrentHashMap<String, Stream>()
        val locks = ConcurrentHashMap<String, Any>()
        /** place -> seconds of video in it */
        val seconds = ConcurrentHashMap<String, Double>()
        val pieces = java.util.concurrent.atomic.AtomicInteger()
        val leaving = java.util.concurrent.atomic.AtomicBoolean()
        /** Pieces on their way or ready, and those asked for so far (both under [aheadLock]). */
        val loading = HashMap<String, Load>()
        val asked = HashSet<String>()
    }

    private class Load(val task: java.util.concurrent.FutureTask<Got>) {
        var waiting = 0
    }

    private const val AHEAD = 6
    private val aheadLock = Any()
    private val NUMBERED = Regex("(.*s)(\\d+)$")

    private val shows = ConcurrentHashMap<String, Show>()

    private fun show(w: Watch): Show {
        if (shows.size > 100) {
            val old = System.currentTimeMillis() - 60 * 60_000L
            shows.entries.removeAll { it.value.usedAt < old }
        }
        return shows.getOrPut(w.key) { Show() }.also { it.usedAt = System.currentTimeMillis() }
    }

    /** The stream of [w] on [on]: the site is asked to prepare it there when that has not been done, or not since [dead]. */
    private fun stream(w: Watch, on: String, dead: Stream? = null): Stream? {
        val show = show(w)
        show.streams[on]?.takeIf { it !== dead }?.let { return it }
        synchronized(show.locks.getOrPut(on) { Any() }) {
            show.streams[on]?.takeIf { it !== dead }?.let { return it }
            val url = try {
                starter?.invoke(w, on)
            } catch (e: Throwable) {
                log("${w.quality} on ${nameOf(on)}: ${e.message}")
                null
            }
            if (url.isNullOrBlank()) return null
            return Stream(url).also { show.streams[on] = it }
        }
    }

    /** Has the best server prepare the stream before it is played, as the site's player does when a page opens. */
    fun prepare(w: Watch) {
        pool.execute { runCatching { order(w).firstOrNull()?.let { stream(w, it) } } }
    }

    /** Whether any server has this stream (for a quality that the site did not name). */
    fun exists(w: Watch): Boolean = order(w).take(2).any { stream(w, it) != null }

    // ------------------------------------------------------------------ local server

    @Synchronized
    private fun port(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val here = InetAddress.getByName("127.0.0.1")
        val s = try {
            ServerSocket(PORT, 50, here)
        } catch (_: IOException) {
            ServerSocket(0, 50, here)
        }
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute { handle(c) }
            }
        }
        return s.localPort
    }

    /** Ready to answer links that were handed out before the app was restarted. */
    fun open() {
        pool.execute { runCatching { port() } }
    }

    private fun enc(u: String) = URLEncoder.encode(u, "UTF-8")

    fun playlist(w: Watch): String = "http://127.0.0.1:${port()}/p.m3u8?k=${enc(w.key)}"

    private fun local(w: Watch, place: String, isPlaylist: Boolean): String =
        "http://127.0.0.1:${port()}/" + (if (isPlaylist) "p.m3u8" else "s") + "?k=${enc(w.key)}&at=${enc(place)}"

    // ------------------------------------------------------------------ http plumbing

    private class Got(val body: ByteArray, val type: String?, val url: String)

    /** The site answered with an error. */
    private class Refused(val code: Int) : IOException("HTTP $code")

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000
        c.readTimeout = 10_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Referer", "$SITE/")
        c.setRequestProperty("Origin", SITE)
        return c
    }

    private fun readAll(i: InputStream, until: Long = Long.MAX_VALUE): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (System.currentTimeMillis() > until) throw IOException("too slow")
        }
        return out.toByteArray()
    }

    private fun get(url: String, until: Long = Long.MAX_VALUE): Got {
        val c = open(url)
        // a piece that another server can send as well: not much time for one that says nothing
        if (until != Long.MAX_VALUE) {
            c.connectTimeout = 4_000
            c.readTimeout = 5_000
        }
        val code = c.responseCode
        if (code !in 200..299) {
            runCatching { c.errorStream?.let { readAll(it) } }
            throw Refused(code)
        }
        val body = try {
            readAll(c.inputStream, until)
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        val size = c.getHeaderField("Content-Length")?.toLongOrNull()
        if (size != null && c.contentEncoding == null && body.size < size) throw IOException("cut off")
        if (body.isEmpty()) throw IOException("empty answer")
        return Got(body, c.contentType, c.url.toString())
    }

    private fun respond(o: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = if (code in 200..299) "OK" else "Error"
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        o.write(head.toByteArray(Charsets.US_ASCII))
        o.write(body)
        o.flush()
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 30_000
                val input = BufferedInputStream(s.getInputStream())
                val lines = ArrayList<String>()
                val sb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b < 0) break
                    if (b == '\n'.code) {
                        val l = sb.toString().trimEnd('\r')
                        sb.setLength(0)
                        if (l.isEmpty()) break
                        lines.add(l)
                    } else sb.append(b.toChar())
                }
                val req = lines.firstOrNull() ?: return
                val target = req.split(" ").getOrNull(1) ?: return
                val q = target.substringAfter('?', "").split('&').associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                }
                val out = s.getOutputStream()
                val w = q["k"]?.let { Watch.of(it) }
                    ?: return respond(out, 404, "text/plain", ByteArray(0))
                val place = q["at"].orEmpty()
                val isPlaylist = target.startsWith("/p.m3u8")
                val got = try {
                    if (isPlaylist) fetch(w, place, true) else piece(w, place)
                } catch (e: IOException) {
                    log("${w.quality} ${place.ifEmpty { "playlist" }}: no server sends it (${e.message})")
                    return respond(out, 502, "text/plain", ByteArray(0))
                }
                if (isPlaylist) servePlaylist(out, w, place, got) else serveSegment(out, got)
            } catch (e: Throwable) {
                log("request failed: ${e.message}")
                try {
                    respond(s.getOutputStream(), 502, "text/plain", ByteArray(0))
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ decoding

    /** Strips the PNG (8 byte) or JPEG/APP0 (20 byte) wrapper, like the site's loader. */
    private fun decode(data: ByteArray): ByteArray {
        if (data.size > 20) {
            val jpeg = (data[0].toInt() and 0xff) == 255 && (data[1].toInt() and 0xff) == 216 &&
                (data[2].toInt() and 0xff) == 255 && (data[3].toInt() and 0xff) == 224
            if (jpeg) return data.copyOfRange(20, data.size)
        }
        if (data.size > 8 && (data[0].toInt() and 0xff) == 137 && data[1] == 'P'.code.toByte() &&
            data[2] == 'N'.code.toByte() && data[3] == 'G'.code.toByte()
        ) return data.copyOfRange(8, data.size)
        return data
    }

    // ------------------------------------------------------------------ places

    private val URI_ATTR = Regex("URI=\"([^\"]+)\"")

    private fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(ref.trim()).toString()
    } catch (_: Throwable) {
        ref
    }

    private fun isPlaylist(url: String): Boolean {
        val path = url.substringBefore("?")
        return path.endsWith(".m3u8") || path.endsWith(".png")
    }

    /**
     * [text] with every link replaced by what [link] makes of (place, address, seconds). A place is what a file is on every server:
     * "s12" the piece with the number 12, "a0" the first key / init file / audio playlist, "s0/s12" one inside another playlist.
     */
    private fun walk(text: String, base: String, place: String, link: (String, String, Double) -> String): String {
        val first = text.lineSequence().firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val inside = if (place.isEmpty()) "" else "$place/"
        var piece = first
        var attr = 0
        var seconds = 0.0
        return text.lines().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> line
                line.startsWith("#") -> {
                    if (line.startsWith("#EXTINF:")) seconds = line.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    URI_ATTR.replace(line) { m ->
                        "URI=\"" + link("${inside}a${attr++}", resolve(base, m.groupValues[1]), 0.0) + "\""
                    }
                }
                else -> link("${inside}s${piece++}", resolve(base, line), seconds).also { seconds = 0.0 }
            }
        }
    }

    private fun textOf(g: Got): String =
        String(decode(g.body), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r').takeIf { it.startsWith("#EXTM3U") }
            ?: throw IOException("not a playlist")

    private fun remember(w: Watch, s: Stream, place: String, text: String, base: String): Map<String, String> {
        val show = show(w)
        val m = HashMap<String, String>()
        walk(text, base, place) { p, u, secs -> m[p] = u; if (secs > 0) show.seconds[p] = secs; u }
        s.places[place] = m
        return m
    }

    /** Where [place] is in the stream [s] (its playlists are loaded on the way). */
    private fun addressOf(w: Watch, s: Stream, place: String): String {
        if (place.isEmpty()) return s.url
        val parent = place.substringBeforeLast('/', "")
        s.places[parent]?.get(place)?.let { return it }
        val url = addressOf(w, s, parent)
        // a stream that is still being made has not got the later pieces yet: they are waited for a little
        for (attempt in 1..5) {
            val g = get(url)
            val t = textOf(g)
            remember(w, s, parent, t, g.url)[place]?.let { return it }
            if (t.contains("#EXT-X-ENDLIST")) break
            Thread.sleep(1_500)
        }
        throw IOException("not in its playlist")
    }

    /** The file at [place] from the server [on]; [patient]: however long it takes. */
    private fun from(w: Watch, on: String, place: String, playlist: Boolean, patient: Boolean = true): Got {
        var s = stream(w, on) ?: throw IOException("the site gave no stream")
        for (round in 1..2) {
            try {
                val url = addressOf(w, s, place)
                if (playlist) return get(url).also { remember(w, s, place, textOf(it), it.url) }
                val seconds = show(w).seconds[place] ?: return get(url)
                val b = box(on)
                b.begin()
                var sent = 0.0
                try {
                    return get(url, if (patient) Long.MAX_VALUE else System.currentTimeMillis() + PIECE_MS).also { sent = seconds }
                } finally {
                    if (b.end(sent)) leave(w, on, place)
                }
            } catch (e: Refused) {
                // it had the stream and has it no longer (or not yet): the site is asked to prepare it there again, once
                if (round == 2 || e.code != 403 && e.code != 404 && e.code != 410) throw e
                if (System.currentTimeMillis() - s.at < 5_000L) Thread.sleep(1_500)
                s = stream(w, on, dead = s) ?: throw e
            }
        }
        throw IOException("no answer")
    }

    private fun worked(w: Watch, on: String) {
        val show = show(w)
        val before = show.current
        if (before == on || before != null && box(before).well()) return
        show.current = on
        log("${w.quality}: playing from ${nameOf(on)}" + if (before != null) " (before: ${nameOf(before)})" else "")
    }

    private fun failed(w: Watch, on: String, place: String, e: Throwable) {
        log("${w.quality} ${place.ifEmpty { "playlist" }}: ${nameOf(on)}: ${e.message ?: e.javaClass.simpleName}")
        box(on).failed()
    }

    /** Has the server after [on] get ready: the site needs a while to prepare a stream, and its playlist has to be loaded. */
    private fun standby(w: Watch, on: String, place: String): Boolean {
        val next = order(w).firstOrNull { it != on && box(it).well() } ?: return false
        return try {
            stream(w, next)?.let { addressOf(w, it, place) } != null
        } catch (e: IOException) {
            failed(w, next, "standby", e)
            false
        }
    }

    /** [on] sends the video slower than it plays: left for another server, once that one is ready. */
    private fun leave(w: Watch, on: String, place: String) {
        val show = show(w)
        if (!show.leaving.compareAndSet(false, true)) return
        pool.execute {
            try {
                val b = box(on)
                val others = order(w).size
                for (attempt in 1 until others) if (standby(w, on, place)) break
                b.slowUntil = System.currentTimeMillis() + SLOW_MS
                log("${nameOf(on)} is too slow for ${w.quality} (${(b.pace * 10).toInt() / 10.0}x)")
            } finally {
                show.leaving.set(false)
            }
        }
    }

    /**
     * The piece at [place]. When the one before it was asked for too, somebody is reading along, and the next ones are fetched at
     * the same time: the servers are slow for each connection. The app also reads in jumps, for its preview pictures; a jump
     * starts nothing extra, and a piece somebody waits for is never dropped.
     */
    private fun piece(w: Watch, place: String): Got {
        val show = show(w)
        val m = NUMBERED.matchEntire(place)
        if (m == null || show.seconds[place] == null) return fetch(w, place, false)
        val head = m.groupValues[1]
        val n = m.groupValues[2].toInt()
        val fresh = ArrayList<java.util.concurrent.FutureTask<Got>>()
        val along: Boolean
        val mine: Load
        synchronized(aheadLock) {
            along = "$head${n - 1}" in show.asked
            show.asked.add(place)
            if (along) {
                val keep = (n - 1..n + AHEAD).map { "$head$it" }.toSet()
                show.loading.entries.removeAll { it.value.waiting == 0 && it.key !in keep }
                for (other in shows.values) if (other !== show) other.loading.entries.removeAll { it.value.waiting == 0 }
            }
            for (i in n..(if (along) n + AHEAD else n)) {
                val at = "$head$i"
                if (show.seconds[at] == null || at in show.loading) continue
                val task = java.util.concurrent.FutureTask { fetch(w, at, false, ahead = i != n) }
                show.loading[at] = Load(task)
                fresh.add(task)
            }
            mine = show.loading.getValue(place)
            mine.waiting++
        }
        fresh.forEach { pool.execute(it) }
        var ok = false
        try {
            return mine.task.get().also { ok = true }
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause as? IOException ?: IOException(e.cause?.message ?: "failed")
        } finally {
            synchronized(aheadLock) {
                mine.waiting--
                if (mine.waiting == 0 && (!ok || !along) && show.loading[place] === mine) show.loading.remove(place)
            }
        }
    }

    /** The file at [place], from whichever server sends it. One fetched [ahead] shares the connection, so it may take its time. */
    private fun fetch(w: Watch, place: String, playlist: Boolean, ahead: Boolean = false): Got {
        val show = show(w)
        if (playlist && show.current == null) return firstOf(w, place)
        val until = System.currentTimeMillis() + 45_000L
        var last: IOException = IOException("no server")
        for (round in 1..3) {
            for (on in order(w)) {
                val now = System.currentTimeMillis()
                if (now > until) throw last
                try {
                    val g = from(w, on, place, playlist, patient = ahead || round > 1)
                    box(on).sent(now)
                    worked(w, on)
                    // it is being watched: another server is made ready, so that a change costs no time
                    if (!playlist && show.pieces.incrementAndGet() == 4) pool.execute { runCatching { standby(w, on, place) } }
                    return g
                } catch (e: IOException) {
                    last = e
                    failed(w, on, place, e)
                }
            }
            Thread.sleep(700L * round)
        }
        throw last
    }

    /**
     * The first playlist: nothing is known about the servers yet, so the next one is asked as well when the one before has not
     * answered within two and a half seconds, and the first that has it is played from.
     */
    private fun firstOf(w: Watch, place: String): Got {
        val order = order(w)
        val answers = LinkedBlockingQueue<Triple<String, Got?, Throwable?>>()
        var asked = 0
        var open = 0
        var last: Throwable? = null
        val began = System.currentTimeMillis()
        val until = System.currentTimeMillis() + 40_000L
        while (true) {
            if (asked < order.size) {
                val on = order[asked++]
                open++
                pool.execute {
                    val a = try {
                        Triple(on, from(w, on, place, true), null)
                    } catch (e: Throwable) {
                        Triple(on, null, e)
                    }
                    answers.put(a)
                }
            } else if (open == 0) break
            val left = until - System.currentTimeMillis()
            if (left <= 0) break
            val a = answers.poll(if (asked < order.size) minOf(2_500L, left) else left, TimeUnit.MILLISECONDS) ?: continue
            open--
            val got = a.second
            if (got != null) {
                box(a.first).sent(began)
                worked(w, a.first)
                return got
            }
            last = a.third
            failed(w, a.first, place, a.third ?: IOException("no answer"))
        }
        throw IOException(last?.message ?: "no server answered")
    }

    // ------------------------------------------------------------------ answers

    private fun servePlaylist(out: OutputStream, w: Watch, place: String, g: Got) {
        val rewritten = walk(textOf(g), g.url, place) { p, u, _ -> local(w, p, isPlaylist(u)) }
        respond(out, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8))
    }

    private fun serveSegment(out: OutputStream, g: Got) {
        val raw = g.body
        val data = decode(raw)
        val type = when {
            data !== raw && data.isNotEmpty() && data[0] == 0x47.toByte() -> "video/mp2t"
            data !== raw -> "video/mp4"
            else -> g.type ?: "application/octet-stream"
        }
        respond(out, 200, type, data)
    }
}
