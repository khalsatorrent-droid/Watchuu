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
 * A tiny HTTP server on 127.0.0.1 that lets the media player read a Telegram file with normal
 * range requests. Each request pulls the needed 512 KiB windows from Telegram on demand, so playback
 * starts after the first window and seeking works without downloading the whole file.
 */
object FileServer {
    private const val WINDOW = 512 * 1024

    private var server: ServerSocket? = null
    private val files = ConcurrentHashMap<String, TelegramClient.FileInfo>()
    private val windows = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 8
    }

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
        files[key] = file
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

    private fun window(file: TelegramClient.FileInfo, index: Long): ByteArray {
        val key = "${file.id}:$index"
        synchronized(windows) { windows[key]?.let { return it } }
        val data = TgSession.client().downloadChunk(file, index * WINDOW, WINDOW)
        synchronized(windows) { windows[key] = data }
        return data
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
            val data = window(file, index)
            val offsetInWindow = (pos - index * WINDOW).toInt()
            if (offsetInWindow >= data.size) break
            val n = minOf((data.size - offsetInWindow).toLong(), to - pos + 1).toInt()
            out.write(data, offsetInWindow, n)
            pos += n
        }
        out.flush()
    }

    private fun reply(out: OutputStream, code: Int, text: String) {
        out.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }
}
