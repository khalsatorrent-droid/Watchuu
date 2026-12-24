package com.watchuu.tgmusic.tg

import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.mtproto.TelegramClient
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * A tiny HTTP server on 127.0.0.1 that lets the media player read a Telegram file with normal range requests. The file
 * comes from Telegram in 512 KiB windows. The window a reader starts in is fetched in small pieces, so the first sound does
 * not wait for all of it, and the next windows are fetched while this one is being played.
 */
object FileServer {
    private const val WINDOW = 512 * 1024
    private const val PIECE = 128 * 1024
    /** Windows fetched ahead of a reader, and kept for the next one (the player asks for the same start several times). */
    private const val AHEAD = 2
    private const val KEPT = 16

    private const val FIRST_BYTES_MS = 45_000L

    private var server: ServerSocket? = null
    private val files = ConcurrentHashMap<String, TelegramClient.FileInfo>()

    /** One window, filled piece by piece from the front. */
    private class Window(val size: Int) {
        val data = ByteArray(size)
        private val have = BooleanArray((size + PIECE - 1) / PIECE)
        private var failure: Exception? = null
        /** The requests to Telegram that fill it. */
        val tasks = java.util.concurrent.CopyOnWriteArrayList<java.util.concurrent.Future<*>>()
        /** Given up: its requests end, so they do not stand in the way of other songs. */
        fun giveUp() { fail(java.io.IOException("given up")); tasks.forEach { it.cancel(true) } }
        private var end = size

        @Synchronized fun put(at: Int, bytes: ByteArray, last: Boolean) {
            bytes.copyInto(data, at, 0, minOf(bytes.size, size - at))
            if (last) end = minOf(end, at + bytes.size)
            for (i in at / PIECE until minOf(have.size, (at + maxOf(bytes.size, 1) + PIECE - 1) / PIECE)) have[i] = true
            (this as java.lang.Object).notifyAll()
        }
        @Synchronized fun fail(e: Exception) { failure = e; (this as java.lang.Object).notifyAll() }
        @Synchronized fun failed(): Boolean = failure != null

        /** Waits for the bytes at [at]; how many can be read from there without waiting again (0: the file ends here). */
        @Synchronized fun await(at: Int, ms: Long = 90_000L): Int {
            val until = System.currentTimeMillis() + ms
            while (true) {
                if (at >= end) return 0
                if (have[at / PIECE]) {
                    var i = at / PIECE
                    while (i + 1 < have.size && have[i + 1]) i++
                    return minOf(end, (i + 1) * PIECE) - at
                }
                failure?.let { throw it }
                val left = until - System.currentTimeMillis()
                if (left <= 0) throw LateException()
                (this as java.lang.Object).wait(left)
            }
        }
    }

    private class LateException : java.io.IOException("Telegram did not send this part of the file")

    /** Files Telegram did not deliver, and until when they are left out: the same song comes from another message or bot then. */
    private val broken = ConcurrentHashMap<Long, Long>()
    private const val BROKEN_MS = 10 * 60_000L

    fun isBroken(file: TelegramClient.FileInfo): Boolean = (broken[file.id] ?: 0L) > System.currentTimeMillis()

    /**
     * Whether Telegram really sends [file]: waits for its first bytes, [ms] at most. The player needs those first anyway, so a
     * good file is heard just as soon; a link to a bad one used to be handed out and played nothing, however often it was tapped.
     */
    fun starts(file: TelegramClient.FileInfo, ms: Long): Boolean = try {
        window(file, 0, 0).await(0, ms) > 0 || file.size == 0L
    } catch (e: Exception) {
        if (broken.size > 1_000) broken.clear()
        broken[file.id] = System.currentTimeMillis() + BROKEN_MS
        synchronized(windows) { windows.filterKeys { it.startsWith("${file.id}:") }.values.toList() }.forEach { it.giveUp() }
        Diag.log("file", "\"${file.title ?: file.fileName}\" (dc${file.dc}, message ${file.messageId} of ${file.botUsername}) does not come: ${e.message}")
        false
    }

    private val windows = object : LinkedHashMap<String, Window>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Window>?): Boolean = size > KEPT
    }
    private val fetchers = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "tgmusic-fetch").apply { isDaemon = true } }
    /** Requests to Telegram at the same time, over all readers; and for one file, so one that hangs does not hold up the others. */
    private val lanes = java.util.concurrent.Semaphore(10)
    private val lanesOf = ConcurrentHashMap<Long, java.util.concurrent.Semaphore>()

    @Synchronized
    private fun ensureStarted(): Int {
        val s = server
        if (s != null && !s.isClosed) return s.localPort
        val created = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = created
        Thread({
            while (!created.isClosed) {
                val socket = try { created.accept() } catch (e: Exception) { break }
                Thread({ handle(socket) }, "tgmusic-file").apply { isDaemon = true }.start()
            }
        }, "tgmusic-accept").apply { isDaemon = true }.start()
        return created.localPort
    }

    /** Registers [file] and returns the URL the player should open. */
    fun urlFor(file: TelegramClient.FileInfo): String {
        val port = ensureStarted()
        val key = "${file.id}"
        if (files.size > 5000) files.clear()
        files[key] = file
        // the player asks in a moment: the start is on its way by then
        val start = window(file, 0, 0)
        if (file.size > WINDOW) fetchers.execute { runCatching { start.await(0); window(file, 1) } }
        val ext = (file.fileName ?: "").substringAfterLast('.', "").lowercase().ifBlank { extFor(file.mime) }
        return "http://127.0.0.1:$port/f/$key.$ext"
    }

    private fun extFor(mime: String?): String = when ((mime ?: "").lowercase()) {
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
        "audio/ogg", "audio/opus" -> "ogg"
        "audio/wav", "audio/x-wav" -> "wav"
        else -> "bin"
    }

    /** The window, asked from Telegram when it is not here yet. [readAt]: a reader waits for the bytes there, so it comes in pieces, that one first. */
    private fun window(file: TelegramClient.FileInfo, index: Long, readAt: Int = -1): Window {
        val key = "${file.id}:$index"
        val from = index * WINDOW
        val w: Window
        synchronized(windows) {
            windows[key]?.let { if (!it.failed()) return it }
            w = Window(minOf(WINDOW.toLong(), file.size - from).toInt())
            windows[key] = w
        }
        val step = if (readAt >= 0) PIECE else WINDOW
        val pieces = (0 until w.size step step).toList()
        val first = if (readAt >= 0) readAt / PIECE else 0
        for (at in pieces.drop(first) + pieces.take(first)) w.tasks += fetchers.submit {
            val own = lanesOf.getOrPut(file.id) { if (lanesOf.size > 500) lanesOf.clear(); java.util.concurrent.Semaphore(6) }
            try {
                own.acquire()
                try {
                    lanes.acquire()
                    try {
                        val bytes = TgSession.client().downloadChunk(file, from + at, step)
                        w.put(at, bytes, bytes.size < step)
                    } finally { lanes.release() }
                } finally { own.release() }
            } catch (e: Exception) {
                w.fail(e)
            }
        }
        return w
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30000
                val input = BufferedInputStream(s.getInputStream())
                val head = StringBuilder()
                var last4 = 0
                while (true) {
                    val b = input.read()
                    if (b < 0) return
                    head.append(b.toChar())
                    last4 = (last4 shl 8) or b
                    if (last4 == 0x0D0A0D0A) break
                    if (head.length > 16384) return
                }
                val lines = head.toString().split("\r\n")
                val request = lines.first().split(" ")
                if (request.size < 2) return
                val method = request[0]
                val key = request[1].substringAfter("/f/").substringBefore('.').substringBefore('?')
                val file = files[key]
                val out = s.getOutputStream()
                if (file == null) { reply(out, 404, "Not Found"); return }
                val size = file.size
                var start = 0L
                var end = size - 1
                var partial = false
                lines.firstOrNull { it.startsWith("Range:", true) }?.let { r ->
                    val spec = r.substringAfter("bytes=", "").trim()
                    val a = spec.substringBefore('-').trim()
                    val b = spec.substringAfter('-', "").trim()
                    if (a.isNotEmpty()) {
                        start = a.toLongOrNull() ?: 0L
                        if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end)
                    } else if (b.isNotEmpty()) {
                        start = maxOf(0L, size - (b.toLongOrNull() ?: 0L))
                    }
                    partial = true
                }
                if (start >= size || start > end) { reply(out, 416, "Range Not Satisfiable"); return }
                // Nothing is promised before the first bytes are here: an answer that broke off without one made the player try the
                // same link over and over
                if (method != "HEAD") try {
                    window(file, start / WINDOW, (start % WINDOW).toInt()).await((start % WINDOW).toInt(), FIRST_BYTES_MS)
                } catch (e: Exception) {
                    Diag.log("file", "\"${file.title ?: file.fileName}\": ${e.message}")
                    reply(out, 502, "Telegram does not send this file"); return
                }
                val header = StringBuilder()
                header.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                header.append("Content-Type: ${file.mime ?: "audio/mpeg"}\r\n")
                header.append("Accept-Ranges: bytes\r\n")
                header.append("Content-Length: ${end - start + 1}\r\n")
                if (partial) header.append("Content-Range: bytes $start-$end/$size\r\n")
                header.append("Connection: close\r\n\r\n")
                out.write(header.toString().toByteArray())
                if (method == "HEAD") { out.flush(); return }
                stream(out, file, start, end)
            } catch (e: Exception) {
                // the player closes connections whenever it seeks; that is normal
                Diag.log("file", "closed: ${e.message}")
            }
        }
    }

    private fun stream(out: OutputStream, file: TelegramClient.FileInfo, from: Long, to: Long) {
        var pos = from
        while (pos <= to) {
            val index = pos / WINDOW
            val w = window(file, index, (pos - index * WINDOW).toInt())
            var ahead = false
            while (pos <= to && pos / WINDOW == index) {
                val at = (pos - index * WINDOW).toInt()
                val ready = w.await(at)
                if (ready <= 0) { out.flush(); return }
                if (!ahead) {
                    ahead = true
                    for (next in index + 1..minOf(index + AHEAD, to / WINDOW)) window(file, next)
                }
                val n = minOf(ready.toLong(), to - pos + 1).toInt()
                out.write(w.data, at, n)
                pos += n
            }
        }
        out.flush()
    }

    private fun reply(out: OutputStream, code: Int, text: String) {
        out.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }
}
