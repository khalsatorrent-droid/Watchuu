package com.watchuu.m4uhd

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The "SV-ABy" server (abyssplayer.com). Its page carries an encrypted list of MP4 files, one per
 * quality. A file has no single address: it is served in numbered pieces, so links point at
 * https://{host}/mp4/{media}/{quality}/{size} and [interceptor] joins the pieces during playback.
 */
object Abyss {
    private const val REFERER = "https://player.abyssplayer.com/"
    private const val PIECE = 10L * 1024 * 1024
    private val FILE = Regex("^/mp4/\\d+/\\d+/(\\d+)$")
    private val MP4 = "video/mp4".toMediaType()

    fun isAbyss(embed: String): Boolean = embed.substringAfter("://").substringBefore('/').contains("abyss")

    private fun crypt(key: ByteArray, data: ByteArray): ByteArray {
        val hex = MessageDigest.getInstance("MD5").digest(key).joinToString("") { "%02x".format(it) }.toByteArray()
        return Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(hex, "AES"), IvParameterSpec(hex.copyOf(16)))
            doFinal(data)
        }
    }

    suspend fun links(embed: String, referer: String, source: String, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(embed, referer = referer, timeout = 20L).text
        val packed = Regex("datas\\s*=\\s*[\"']([^\"']+)").find(html)?.groupValues?.get(1) ?: return false
        val info = JSONObject(String(Base64.decode(packed, Base64.DEFAULT), Charsets.ISO_8859_1))
        val media = info.get("md5_id").toString()
        val key = "${info.get("user_id")}:${info.getString("slug")}:$media"
        val list = crypt(key.toByteArray(), info.getString("media").toByteArray(Charsets.ISO_8859_1))
        val mp4 = JSONObject(String(list, Charsets.UTF_8)).optJSONObject("mp4") ?: return false
        val hosts = mp4.optJSONArray("domains")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        val files = mp4.optJSONArray("sources") ?: return false
        if (hosts.isEmpty()) return false

        var found = false
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val size = file.optLong("size")
            if (size <= 0L || !file.optBoolean("status", true)) continue
            val sub = file.optString("sub")
            val host = hosts.firstOrNull { sub.isNotEmpty() && it.contains(sub) } ?: hosts[(size % hosts.size).toInt()]
            val codec = file.optString("codec").uppercase().takeIf { it.isNotEmpty() && it != "H264" }
            found = true
            callback(
                newExtractorLink(
                    source,
                    "$source Abyss" + (codec?.let { " ($it)" } ?: ""),
                    "https://$host/mp4/$media/${file.optInt("res_id")}/$size",
                    ExtractorLinkType.VIDEO,
                ) {
                    this.referer = REFERER
                    this.quality = file.optString("label").filter { it.isDigit() }.toIntOrNull() ?: 0
                }
            )
        }
        return found
    }

    /** Null for every other server's links, which then play the normal way. */
    fun interceptor(link: ExtractorLink): Interceptor? {
        val path = link.url.substringAfter("://").substringAfter('/', "")
        return if (FILE.matches("/$path")) Interceptor { serve(it) } else null
    }

    private fun serve(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val size = FILE.find(request.url.encodedPath)?.groupValues?.get(1)?.toLongOrNull()
            ?: return chain.proceed(request)
        val range = request.header("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = range?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val to = (range?.groupValues?.get(2)?.toLongOrNull() ?: (size - 1)).coerceAtMost(size - 1)

        fun answer(code: Int, body: ResponseBody) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).message("").code(code).body(body)

        if (from > to) {
            return answer(416, "".toResponseBody(null)).header("Content-Range", "bytes */$size").build()
        }
        val pieces = Pieces("${request.url.scheme}://${request.url.host}", request.url.encodedPath, size, from, to)
        pieces.open() // a dead file has to fail here, where the player can still move to the next link
        return answer(if (range == null) 200 else 206, pieces.buffer().asResponseBody(MP4, to - from + 1))
            .header("Accept-Ranges", "bytes")
            .header("Content-Type", "video/mp4")
            .header("Content-Length", (to - from + 1).toString())
            .apply { if (range != null) header("Content-Range", "bytes $from-$to/$size") }
            .build()
    }

    private class Pieces(
        private val origin: String,
        private val path: String,
        private val size: Long,
        private var position: Long,
        private val last: Long,
    ) : Source {
        private var body: BufferedSource? = null
        private var failures = 0
        @Volatile private var closed = false

        private fun address(index: Long): String {
            // The site derives this key from the digits' values, not from their characters.
            val key = size.toString().map { (it - '0').toByte() }.toByteArray()
            fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP or Base64.NO_PADDING)
            val token = encode(encode(crypt(key, "$path/$PIECE/$index".toByteArray())).toByteArray())
            return "$origin/sora/$size/$token"
        }

        fun open() {
            while (true) {
                if (closed) throw IOException("closed")
                try {
                    val index = position / PIECE
                    val start = position % PIECE
                    val end = minOf(PIECE - 1, last - index * PIECE)
                    val response = app.baseClient.newCall(
                        Request.Builder().url(address(index)).header("Referer", REFERER)
                            .header("Range", "bytes=$start-$end").build()
                    ).execute()
                    if (response.code != 206 && !(response.code == 200 && start == 0L)) {
                        response.close()
                        throw IOException("Abyss answered ${response.code}")
                    }
                    body = response.body.source()
                    return
                } catch (e: IOException) {
                    if (++failures > 3) throw e
                }
            }
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            while (position <= last) {
                val source = body ?: run { open(); body!! }
                val left = minOf(PIECE - position % PIECE, last - position + 1)
                val count = try {
                    source.read(sink, minOf(byteCount, left))
                } catch (e: IOException) {
                    if (closed || ++failures > 3) throw e
                    -1L
                }
                if (count > 0L) {
                    position += count
                    failures = 0
                    if (position % PIECE == 0L) drop()
                    return count
                }
                // The connection ended early: carry on from the same place.
                drop()
                if (count == -1L && ++failures > 3) throw IOException("Abyss stopped sending")
            }
            return -1L
        }

        private fun drop() {
            try {
                body?.close()
            } catch (_: Throwable) {
            }
            body = null
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            closed = true
            drop()
        }
    }
}