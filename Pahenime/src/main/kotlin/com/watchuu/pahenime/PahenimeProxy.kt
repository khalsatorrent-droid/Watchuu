package com.watchuu.pahenime

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.Executors

/**
 * Pahenime serves HLS with every file disguised as an image:
 *   - playlists are PNG files: 8-byte PNG signature followed by the m3u8 text
 *   - segments are JPEG files: 20-byte JPEG/APP0 header followed by the media bytes
 * The site's hls.js loader simply slices those headers off. ExoPlayer has no such
 * hook, so this localhost server rewrites the playlist and strips the headers on
 * the fly, serving plain HLS to the player.
 */
object PahenimeProxy {
    private const val SITE = "https://pahenime.com"

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "pahenime-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    var userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Synchronized
    private fun port(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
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

    private fun enc(u: String) = URLEncoder.encode(u, "UTF-8")

    fun playlist(upstream: String): String = "http://127.0.0.1:${port()}/p.m3u8?u=${enc(upstream)}"

    private fun segment(upstream: String): String = "http://127.0.0.1:${port()}/s?u=${enc(upstream)}"

    // ------------------------------------------------------------------ http plumbing

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Referer", "$SITE/")
        c.setRequestProperty("Origin", SITE)
        return c
    }

    private fun readAll(i: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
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
                val upstream = target.substringAfter("u=", "").substringBefore("&")
                    .let { URLDecoder.decode(it, "UTF-8") }
                if (upstream.isBlank()) return respond(s.getOutputStream(), 400, "text/plain", ByteArray(0))
                val out = s.getOutputStream()
                if (target.startsWith("/p.m3u8")) servePlaylist(out, upstream) else serveSegment(out, upstream)
            } catch (_: Throwable) {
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

    // ------------------------------------------------------------------ playlists

    private fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(ref.trim()).toString()
    } catch (_: Throwable) {
        ref
    }

    private fun servePlaylist(out: OutputStream, upstream: String) {
        val c = open(upstream)
        val code = c.responseCode
        if (code !in 200..299) return respond(out, code, "text/plain", ByteArray(0))
        val text = String(decode(readAll(c.inputStream)), Charsets.UTF_8)
        val base = c.url.toString()
        val uriRegex = Regex("URI=\"([^\"]+)\"")
        val rewritten = text.lines().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriRegex.replace(line) { m ->
                    val abs = resolve(base, m.groupValues[1])
                    val local = if (isPlaylist(abs)) playlist(abs) else segment(abs)
                    "URI=\"$local\""
                }

                else -> {
                    val abs = resolve(base, line)
                    if (isPlaylist(abs)) playlist(abs) else segment(abs)
                }
            }
        }
        respond(out, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8))
    }

    private fun isPlaylist(url: String): Boolean {
        val path = url.substringBefore("?")
        return path.endsWith(".m3u8") || path.endsWith(".png")
    }

    // ------------------------------------------------------------------ segments

    private fun serveSegment(out: OutputStream, upstream: String) {
        val c = open(upstream)
        val code = c.responseCode
        if (code !in 200..299) return respond(out, code, "text/plain", ByteArray(0))
        val raw = readAll(c.inputStream)
        val data = decode(raw)
        val type = when {
            data !== raw && data.isNotEmpty() && data[0] == 0x47.toByte() -> "video/mp2t"
            data !== raw -> "video/mp4"
            else -> c.contentType ?: "application/octet-stream"
        }
        respond(out, 200, type, data)
    }
}
