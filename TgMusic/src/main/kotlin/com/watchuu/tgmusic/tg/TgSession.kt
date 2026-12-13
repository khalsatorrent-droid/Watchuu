package com.watchuu.tgmusic.tg

import com.watchuu.tgmusic.core.Bot
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.mtproto.MtSession
import com.watchuu.tgmusic.mtproto.TelegramClient
import java.util.concurrent.ConcurrentHashMap

/** The one Telegram login this extension keeps, plus the bot conversation that turns a link into a file. */
object TgSession {
    private var client: TelegramClient? = null
    private var builtFor: String = ""

    private val store = object : TelegramClient.Store {
        override fun get(key: String): String? = Creds.get(key)
        override fun put(key: String, value: String?) = Creds.set(key, value)
    }

    fun apiId(): Int = Creds.get("tg.api_id")?.trim()?.toIntOrNull() ?: 0
    fun apiHash(): String = Creds.get("tg.api_hash")?.trim() ?: ""
    fun hasApiKeys(): Boolean = apiId() > 0 && apiHash().length >= 16

    fun isLoggedIn(): Boolean = Creds.has("tg.user")
    fun userLabel(): String = Creds.get("tg.user_label") ?: ""

    @Synchronized
    fun client(): TelegramClient {
        val sig = "${apiId()}:${apiHash()}"
        var c = client
        if (c == null || builtFor != sig) {
            c?.close()
            c = TelegramClient(apiId(), apiHash(), store, MtSession.Log { Diag.log("tg", it) })
            client = c
            builtFor = sig
        }
        return c
    }

    /**
     * Checks which Telegram addresses and ports this network lets through, so a sign-in that cannot
     * connect can be told apart from one that is refused. Blocking; run it off the main thread.
     */
    fun probe(): String {
        val targets = listOf("DC2" to "149.154.167.51", "DC4" to "149.154.167.91", "DC5" to "91.108.56.130", "web" to "149.154.167.99")
        val ports = intArrayOf(443, 80, 88, 5222)
        val lines = java.util.concurrent.ConcurrentHashMap<String, String>()
        val threads = ArrayList<Thread>()
        for ((name, host) in targets) for (port in ports) {
            val t = Thread {
                val t0 = System.currentTimeMillis()
                val verdict = try {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 4000) }
                    "open"
                } catch (e: Throwable) {
                    "blocked (${e.javaClass.simpleName})"
                }
                lines["$name $host:$port"] = "$verdict ${System.currentTimeMillis() - t0}ms"
            }
            threads.add(t); t.start()
        }
        threads.forEach { it.join(6000) }
        val out = lines.toSortedMap().entries.joinToString("\n") { "${it.key}  ${it.value}" }
        Diag.log("tg", "connection test:\n$out")
        val open = lines.values.count { it.startsWith("open") }
        val head = if (open == 0) "Telegram looks blocked on this network (no address answered). Try another network, Wi-Fi or a VPN."
        else "$open of ${lines.size} Telegram addresses answered."
        return "$head\n\n$out"
    }

    private val cache = ConcurrentHashMap<String, Pair<Long, TelegramClient.FileInfo>>()
    private const val CACHE_MS = 20 * 60 * 1000L

    private fun isAudio(f: TelegramClient.FileInfo): Boolean {
        val mime = (f.mime ?: "").lowercase()
        if (mime.startsWith("audio/")) return true
        val name = (f.fileName ?: "").lowercase()
        val ext = name.substringAfterLast('.', "")
        return ext in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "alac", "wma")
    }

    /**
     * Sends [text] to [bot] and waits for the audio file it answers with. Blocking; call it off the main thread.
     * Throws with a readable message when the bot stays silent or Telegram refuses.
     */
    fun fetchFile(
        bot: Bot,
        text: String,
        artist: String = "",
        title: String = "",
        durationMs: Long = 0L,
        stop: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): TelegramClient.FileInfo {
        val key = bot.username.lowercase() + "|" + text + "|" + artist.lowercase()
        cache[key]?.let { (at, f) -> if (System.currentTimeMillis() - at < CACHE_MS) return f }

        val c = client()
        val peer = c.resolvePeer(bot.username)
        var before = c.latestMessageId(peer)
        if (before == 0) {
            // a bot that has never been spoken to usually wants /start first
            c.sendText(peer, "/start")
            Thread.sleep(2500)
            before = c.latestMessageId(peer)
        }
        Diag.log("tg", "-> ${bot.handle}: $text")
        c.sendText(peer, text)

        var deadline = System.currentTimeMillis() + bot.waitSeconds * 1000L
        val pressed = HashSet<Int>()
        var lastText = ""
        var matchedArtist = ""
        while (System.currentTimeMillis() < deadline) {
            if (stop?.get() == true) throw TelegramClient.TgError("${bot.handle} stopped: another bot already delivered")
            Thread.sleep(1000)
            val messages = c.incomingSince(peer, before, bot.username)
            for (m in messages) {
                val file = m.file
                val mt = m.text ?: ""
                if (mt.contains("Matched on", ignoreCase = true) && mt.contains("—")) {
                    matchedArtist = mt.substringAfter("—").lineSequence().first().trim()
                }
                if (file != null && isAudio(file)) {
                    val got = file.performer?.takeIf { it.isNotBlank() } ?: matchedArtist
                    val score = artistMatch(artist, got)
                    if (score < MIN_ARTIST_MATCH) {
                        Diag.log("tg", "<- ${bot.handle}: rejected, artist \"$got\" does not match \"$artist\" (${(score * 100).toInt()}%)")
                        throw TelegramClient.TgError("${bot.handle} sent a different artist: $got")
                    }
                    wrongSong(title, durationMs, file)?.let { why ->
                        Diag.log("tg", "<- ${bot.handle}: rejected, $why")
                        throw TelegramClient.TgError("${bot.handle} sent a different song: $why")
                    }
                    Diag.log("tg", "<- ${bot.handle}: ${file.fileName ?: "file"} ${file.mime} ${file.size / 1024} KiB")
                    cache[key] = System.currentTimeMillis() to file
                    return file
                }
                if (!m.text.isNullOrBlank()) lastText = m.text!!
                if (bot.button.isNotBlank() && m.id !in pressed && m.buttons.isNotEmpty()) {
                    val i = if (bot.button.trim() == "*") 0 else m.buttons.indexOfFirst { it.contains(bot.button, ignoreCase = true) }
                    if (i >= 0) {
                        pressed.add(m.id)
                        Diag.log("tg", "pressing \"${m.buttons[i]}\"")
                        c.pressButton(peer, m.id, m.buttonData[i])
                        deadline = System.currentTimeMillis() + bot.waitSeconds * 1000L
                    }
                }
            }
        }
        val hint = if (lastText.isNotBlank()) " Its last message: ${lastText.take(160)}" else ""
        throw TelegramClient.TgError("${bot.handle} did not send a file within ${bot.waitSeconds}s.$hint")
    }

    private const val MIN_ARTIST_MATCH = 0.25

    /**
     * A file this bot already sent earlier that is this song (same title, artist and length rules as a fresh
     * delivery, but with the title and an artist actually present in the file's tags or name). Lossless first,
     * then the biggest. Null when the chat holds nothing that matches.
     */
    fun findInHistory(bot: Bot, title: String, artist: String, durationMs: Long): TelegramClient.FileInfo? {
        val c = client()
        val peer = c.resolvePeer(bot.username)
        var best: TelegramClient.FileInfo? = null
        var offset = 0
        var seen = 0
        // newest first, up to HISTORY_FILES music files; a lossless match ends the scan at once
        while (seen < HISTORY_FILES) {
            val page = c.audioPage(peer, offset, bot.username)
            if (page.isEmpty()) break
            offset = page.minOf { it.id }
            for (m in page) {
                val f = m.file ?: continue
                seen++
                if (!isAudio(f)) continue
                val named = tokens("${f.title ?: ""} ${f.fileName?.substringBeforeLast('.') ?: ""}")
                if (named.isEmpty() && title.isNotBlank()) continue // nothing to recognise it by
                val who = f.performer?.takeIf { it.isNotBlank() } ?: "${m.text ?: ""} ${f.fileName ?: ""}"
                if (artist.isNotBlank() && artistMatch(artist, who) < MIN_ARTIST_MATCH) continue
                if (wrongSong(title, durationMs, f) != null) continue
                val cur = best
                if (isLossless(f, durationMs)) {
                    Diag.log("tg", "<- ${bot.handle}: already has \"${f.title ?: f.fileName}\" in the chat (lossless, scanned $seen)")
                    return f
                }
                if (cur == null || f.size > cur.size) best = f
            }
            if (page.size < 100) break
        }
        best?.let { Diag.log("tg", "<- ${bot.handle}: already has \"${it.title ?: it.fileName}\" in the chat (${it.size / 1024} KiB, scanned $seen)") }
        return best
    }

    private const val HISTORY_FILES = 3000

    private fun isAudio(f: TelegramClient.FileInfo): Boolean {
        val mime = (f.mime ?: "").lowercase()
        if (mime.startsWith("audio/")) return true
        val name = (f.fileName ?: "").lowercase()
        val ext = name.substringAfterLast('.', "")
        return ext in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "alac", "wma")
    }

    /**
     * Sends [text] to [bot] and waits for the audio file it answers with. Blocking; call it off the main thread.
     * Throws with a readable message when the bot stays silent or Telegram refuses.
     */
    fun fetchFile(
        bot: Bot,
        text: String,
        artist: String = "",
        title: String = "",
        durationMs: Long = 0L,
        stop: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): TelegramClient.FileInfo {
        val key = bot.username.lowercase() + "|" + text + "|" + artist.lowercase()
        cache[key]?.let { (at, f) -> if (System.currentTimeMillis() - at < CACHE_MS) return f }

        val c = client()
        val peer = c.resolvePeer(bot.username)
        var before = c.latestMessageId(peer)
        if (before == 0) {
            // a bot that has never been spoken to usually wants /start first
            c.sendText(peer, "/start")
            Thread.sleep(2500)
            before = c.latestMessageId(peer)
        }
        Diag.log("tg", "-> ${bot.handle}: $text")
        c.sendText(peer, text)

        var deadline = System.currentTimeMillis() + bot.waitSeconds * 1000L
        val pressed = HashSet<Int>()
        var lastText = ""
        var matchedArtist = ""
        while (System.currentTimeMillis() < deadline) {
            if (stop?.get() == true) throw TelegramClient.TgError("${bot.handle} stopped: another bot already delivered")
            Thread.sleep(1000)
            val messages = c.incomingSince(peer, before, bot.username)
            for (m in messages) {
                val file = m.file
                val mt = m.text ?: ""
                if (mt.contains("Matched on", ignoreCase = true) && mt.contains("—")) {
                    matchedArtist = mt.substringAfter("—").lineSequence().first().trim()
                }
                if (file != null && isAudio(file)) {
                    val got = file.performer?.takeIf { it.isNotBlank() } ?: matchedArtist
                    val score = artistMatch(artist, got)
                    if (score < MIN_ARTIST_MATCH) {
                        Diag.log("tg", "<- ${bot.handle}: rejected, artist \"$got\" does not match \"$artist\" (${(score * 100).toInt()}%)")
                        throw TelegramClient.TgError("${bot.handle} sent a different artist: $got")
                    }
                    wrongSong(title, durationMs, file)?.let { why ->
                        Diag.log("tg", "<- ${bot.handle}: rejected, $why")
                        throw TelegramClient.TgError("${bot.handle} sent a different song: $why")
                    }
                    Diag.log("tg", "<- ${bot.handle}: ${file.fileName ?: "file"} ${file.mime} ${file.size / 1024} KiB")
                    cache[key] = System.currentTimeMillis() to file
                    return file
                }
                if (!m.text.isNullOrBlank()) lastText = m.text!!
                if (bot.button.isNotBlank() && m.id !in pressed && m.buttons.isNotEmpty()) {
                    val i = if (bot.button.trim() == "*") 0 else m.buttons.indexOfFirst { it.contains(bot.button, ignoreCase = true) }
                    if (i >= 0) {
                        pressed.add(m.id)
                        Diag.log("tg", "pressing \"${m.buttons[i]}\"")
                        c.pressButton(peer, m.id, m.buttonData[i])
                        deadline = System.currentTimeMillis() + bot.waitSeconds * 1000L
                    }
                }
            }
        }
        val hint = if (lastText.isNotBlank()) " Its last message: ${lastText.take(160)}" else ""
        throw TelegramClient.TgError("${bot.handle} did not send a file within ${bot.waitSeconds}s.$hint")
    }

    private const val MIN_ARTIST_MATCH = 0.25

    /**
     * A file this bot already sent earlier that is this song (same title, artist and length rules as a fresh
     * delivery, but with the title and an artist actually present in the file's tags or name). Lossless first,
     * then the biggest. Null when the chat holds nothing that matches.
     */
    fun findInHistory(bot: Bot, title: String, artist: String, durationMs: Long): TelegramClient.FileInfo? {
        val c = client()
        val peer = c.resolvePeer(bot.username)
        val matches = ArrayList<TelegramClient.FileInfo>()
        for (m in c.audioHistory(peer, 100, bot.username)) {
            val f = m.file ?: continue
            if (!isAudio(f)) continue
            val named = tokens("${f.title ?: ""} ${f.fileName?.substringBeforeLast('.') ?: ""}")
            if (named.isEmpty() && title.isNotBlank()) continue // nothing to recognise it by
            val who = f.performer?.takeIf { it.isNotBlank() }
                ?: "${m.text ?: ""} ${f.fileName ?: ""}"
            if (artist.isNotBlank() && artistMatch(artist, who) < MIN_ARTIST_MATCH) continue
            if (wrongSong(title, durationMs, f) != null) continue
            matches.add(f)
        }
        val best = matches.sortedWith(
            compareByDescending<TelegramClient.FileInfo> { isLossless(it, durationMs) }.thenByDescending { it.size }
        ).firstOrNull()
        if (best != null) Diag.log("tg", "<- ${bot.handle}: already has \"${best.title ?: best.fileName}\" in the chat (${best.size / 1024} KiB)")
        return best
    }

    /** Why [f] is not the requested song, or null when title and length fit (or cannot be compared). */
    private fun wrongSong(title: String, durationMs: Long, f: TelegramClient.FileInfo): String? {
        val wanted = tokens(title.replace(Regex("[(\\[].*?[)\\]]"), " "))
        val got = tokens("${f.title ?: ""} ${f.fileName?.substringBeforeLast('.') ?: ""}")
        if (wanted.isNotEmpty() && got.isNotEmpty() && (wanted + got).none { t -> t.any { it.code > 0x24F } }) {
            val share = wanted.intersect(got).size.toDouble() / wanted.size
            if (share < 0.25) return "title \"${f.title ?: f.fileName}\" does not match \"$title\""
        }
        if (durationMs > 0 && f.duration > 0) {
            val diff = Math.abs(f.duration - durationMs / 1000.0)
            if (diff > maxOf(8.0, durationMs / 1000.0 * 0.06)) return "length ${f.duration}s vs ${durationMs / 1000}s"
        }
        return null
    }

    /** FLAC / WAV / AIFF / ALAC. An .m4a is told apart by its bitrate: ALAC runs far above any AAC. */
    fun isLossless(f: TelegramClient.FileInfo, durationMs: Long = 0L): Boolean {
        val mime = (f.mime ?: "").lowercase()
        val ext = (f.fileName ?: "").lowercase().substringAfterLast('.', "")
        if (ext in setOf("flac", "wav", "aiff", "aif", "alac", "ape", "wv") || mime.contains("flac") || mime.contains("wav")) return true
        if (ext in setOf("mp3", "ogg", "opus", "aac", "wma") || mime == "audio/mpeg" || mime.contains("ogg")) return false
        val secs = if (f.duration > 0) f.duration.toDouble() else durationMs / 1000.0
        return if (secs > 0) f.size * 8.0 / secs / 1000.0 > 600.0 else f.size > 12L * 1024 * 1024
    }

    private val STOP = setOf("feat", "ft", "featuring", "and", "the", "with", "x", "vs")

    private fun tokens(s: String): Set<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in STOP }.toSet()

    /**
     * How much of the requested artists the delivered artist covers, 0..1: shared words over the shorter
     * of the two lists. 1 when nothing can be compared (no artist known, or names in another script).
     */
    fun artistMatch(wanted: String, got: String): Double {
        val a = tokens(wanted)
        val b = tokens(got)
        if (a.isEmpty() || b.isEmpty()) return 1.0
        if ((a + b).any { t -> t.any { it.code > 0x24F } }) return 1.0
        return a.intersect(b).size.toDouble() / minOf(a.size, b.size)
    }
}
