package com.watchuu.bikiniflix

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
 * The "Bikini 4 Multi" media server serves normal HLS playlists, but every media segment (and the
 * fMP4 init segment) is a PNG file whose bytes after the PNG header are the real payload XORed
 * with 0xA5. The site's web player installs a custom HLS.js loader for that; ExoPlayer has no such
 * hook, so this tiny localhost server sits in between:
 *
 *   - playlists are fetched and every URI is rewritten to point back at this server
 *   - segments are fetched, de-PNG'd (payload offset 2963, or after IEND for small files), XORed
 *     with 0xA5 and served with the right content type (video/mp2t or video/mp4)
 *   - AES keys, subtitles and init segments pass through unchanged
 *
 * Same idea as the KiligDrama proxy, different unscrambling.
 */
object BikiniFlixProxy {
    private const val SITE = "https://bikiniflix.xyz"
    private const val XOR_KEY = 0xA5
    private const val FIXED_PNG_OFFSET = 2963

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "bikiniflix-proxy").apply { isDaemon = true }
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

    /** Local playlist URL for an upstream playlist that may contain PNG-wrapped segments. */
    fun playlist(upstream: String): String = "http://127.0.0.1:${port()}/p.m3u8?u=${enc(upstream)}"

    private fun segment(upstream: String): String = "http://127.0.0.1:${port()}/s?u=${enc(upstream)}"

    // ------------------------------------------------------------------ http plumbing

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", userAgent)
        val host = url.substringAfter("://").substringBefore("/")
        if (host.contains("bikiniflix")) {
            c.setRequestProperty("Origin", SITE)
            c.setRequestProperty("Referer", "$SITE/")
        }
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
        val text = String(readAll(c.inputStream), Charsets.UTF_8)
        val base = c.url.toString()
        val uriRegex = Regex("URI=\"([^\"]+)\"")
        val rewritten = text.lines().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriRegex.replace(line) { m ->
                    val ref = m.groupValues[1]
                    if (ref.startsWith("data:")) {
                        m.value
                    } else {
                        val abs = resolve(base, ref)
                        val local = if (abs.substringBefore("?").endsWith(".m3u8")) playlist(abs) else segment(abs)
                        "URI=\"$local\""
                    }
                }

                else -> {
                    val abs = resolve(base, line)
                    if (abs.substringBefore("?").endsWith(".m3u8")) playlist(abs) else segment(abs)
                }
            }
        }
        respond(out, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8))
    }

    // ------------------------------------------------------------------ segments

    /** Removes the PNG wrapper and XORs the payload; returns the input unchanged for non-PNG. */
    private fun decodePngXor(data: ByteArray): ByteArray {
        if (data.size < 8) return data
        if ((data[0].toInt() and 0xff) != 0x89 ||
            data[1] != 'P'.code.toByte() || data[2] != 'N'.code.toByte() || data[3] != 'G'.code.toByte()
        ) return data

        var start = 0
        if (data.size >= FIXED_PNG_OFFSET) {
            start = FIXED_PNG_OFFSET
        } else {
            var g = 8
            while (g + 12 <= data.size) {
                val w = ((data[g].toInt() and 0xff) shl 24) or
                    ((data[g + 1].toInt() and 0xff) shl 16) or
                    ((data[g + 2].toInt() and 0xff) shl 8) or
                    (data[g + 3].toInt() and 0xff)
                if (w > data.size - g - 12) break
                val end = data[g + 4] == 'I'.code.toByte() && data[g + 5] == 'E'.code.toByte() &&
                    data[g + 6] == 'N'.code.toByte() && data[g + 7] == 'D'.code.toByte()
                g += w + 12
                if (end) {
                    start = g
                    break
                }
            }
        }
        if (start <= 0 || data.size <= start) return data
        val decoded = ByteArray(data.size - start)
        for (i in decoded.indices) {
            decoded[i] = (data[start + i].toInt() xor XOR_KEY).toByte()
        }
        return decoded
    }

    private fun isTransportStream(b: ByteArray) = b.isNotEmpty() && b[0] == 0x47.toByte()

    private fun isMp4(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val box = String(b, 4, 4, Charsets.US_ASCII)
        return box in setOf("ftyp", "styp", "moof", "moov", "sidx", "mdat", "free")
    }

    private fun serveSegment(out: OutputStream, upstream: String) {
        val c = open(upstream)
        val code = c.responseCode
        if (code !in 200..299) return respond(out, code, "text/plain", ByteArray(0))
        val raw = readAll(c.inputStream)
        val data = decodePngXor(raw)
        val type = when {
            data !== raw && isTransportStream(data) -> "video/mp2t"
            data !== raw -> "video/mp4"
            else -> c.contentType ?: "application/octet-stream"
        }
        respond(out, 200, type, data)
    }
}
