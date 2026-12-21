package com.watchuu.flixoid

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.math.BigInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/**
 * The stream servers of the Flixoid app, written against how they answer today.
 *
 *  - VidRock : vidrock.to/api/{movie|tv}/{id}[/s/e] -> { "Server": { "url": <AES-GCM b64url>, "type": "hls" } }
 *  - VidLink : vidlink.pro/api/b/{movie|tv}/{salsa20+poly1305 token}[/s/e]?multiLang=0
 *              -> { "stream": { "qualities": { "1080": { "url": ..., "type": ... } } } }
 *  - embeds  : VidFast, 2Embed, Xpass, Moviepire, Vidlux, 111Movies, Vidsrc/vsembed, Stellar
 *              are handed to Cloudstream's own extractors (best effort, no browser here).
 *
 * Every server is independent and fails silently; they all run in parallel.
 */
object FlixoidSources {
    private const val UA = FlixoidProvider.UA

    private fun dbg(message: String) = FlixoidSettings.log(message)

    private fun headers(referer: String, extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf("User-Agent" to UA, "Referer" to referer) + extra

    private fun qualityOf(res: Int?): Int = when {
        res == null || res <= 0 -> Qualities.Unknown.value
        res >= 2160 -> Qualities.P2160.value
        res >= 1080 -> Qualities.P1080.value
        res >= 720 -> Qualities.P720.value
        res >= 480 -> Qualities.P480.value
        else -> Qualities.P360.value
    }

    private suspend fun safe(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            dbg("server failed: ${e.message}")
        }
    }

    suspend fun resolveAll(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        imdb: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false
        val lock = Any()
        fun emit(link: ExtractorLink) {
            synchronized(lock) {
                found = true
                callback.invoke(link)
            }
        }
        coroutineScope {
            listOf(
                async { safe { vidrock(tmdbId, isMovie, season, episode) { emit(it) } } },
                async { safe { vidlink(tmdbId, isMovie, season, episode, subtitleCallback) { emit(it) } } },
                async { safe { primeSrc(tmdbId, isMovie, season, episode, subtitleCallback) { emit(it) } } },
                async { safe { embeds(tmdbId, isMovie, season, episode, imdb, subtitleCallback) { emit(it) } } },
            ).awaitAll()
        }
        FlixoidSettings.lastLinkReport = if (found) {
            "Found at least one stream for TMDB $tmdbId (${if (isMovie) "movie" else "tv $season/$episode"})."
        } else {
            "No server returned a stream for TMDB $tmdbId. Check the debug log for each server's error."
        }
        return found
    }

    // -------------------------------------------------------------------- VidRock

    private const val VIDROCK_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun b64UrlDecode(value: String): ByteArray {
        val normalized = value.trim().replace('-', '+').replace('_', '/')
        val padded = normalized.padEnd(4 * ((normalized.length + 3) / 4), '=')
        return Base64.decode(padded, Base64.DEFAULT)
    }

    private fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

    private fun gcmDecrypt(encrypted: String): String? = try {
        val bytes = b64UrlDecode(encrypted)
        if (bytes.size <= 28) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(hexBytes(VIDROCK_KEY), "AES"),
                GCMParameterSpec(128, bytes.copyOfRange(0, 12))
            )
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    private suspend fun vidrock(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        callback: (ExtractorLink) -> Unit,
    ) {
        val origin = "https://vidrock.to"
        val embed = if (isMovie) "$origin/movie/$tmdbId" else "$origin/tv/$tmdbId/${season ?: 1}/${episode ?: 1}"
        val api = if (isMovie) "$origin/api/movie/$tmdbId"
        else "$origin/api/tv/$tmdbId/${season ?: 1}/${episode ?: 1}"
        dbg("VidRock GET $api")
        val body = app.get(api, headers = headers(embed), timeout = 25L).text
        val json = JSONObject(body)
        for (server in json.keys()) {
            val o = json.optJSONObject(server) ?: continue
            val enc = o.optString("url")
            if (enc.isBlank()) continue
            val url = if (enc.startsWith("http")) enc else gcmDecrypt(enc) ?: continue
            if (!url.startsWith("http")) continue
            val lang = o.optString("language")
            val label = "VidRock $server" + if (lang.isNotBlank()) " ($lang)" else ""
            val hls = o.optString("type") == "hls" || url.contains(".m3u8")
            dbg("VidRock $server -> ${url.take(100)}")
            callback.invoke(
                newExtractorLink("VidRock", label, url, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.referer = "$origin/"
                    this.quality = Qualities.P1080.value
                    this.headers = headers("$origin/", mapOf("Origin" to origin))
                }
            )
        }
    }

    // -------------------------------------------------------------------- VidLink

    private val VIDLINK_KEY = intArrayOf(
        199, 81, 54, 197, 102, 139, 191, 230, 90, 126, 202, 212, 49, 167, 69, 219,
        104, 181, 243, 129, 85, 91, 56, 216, 246, 198, 153, 68, 156, 241, 31, 205,
    ).map { it.toByte() }.toByteArray()

    private fun rotl(value: Int, count: Int): Int = Integer.rotateLeft(value, count and 31)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 255) or ((b[off + 1].toInt() and 255) shl 8) or
            ((b[off + 2].toInt() and 255) shl 16) or ((b[off + 3].toInt() and 255) shl 24)

    private fun putLeInt(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
        b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
    }

    private fun qr(w: IntArray, a: Int, b: Int, c: Int, d: Int) {
        w[b] = w[b] xor rotl(w[a] + w[d], 7)
        w[c] = w[c] xor rotl(w[b] + w[a], 9)
        w[d] = w[d] xor rotl(w[c] + w[b], 13)
        w[a] = w[a] xor rotl(w[d] + w[c], 18)
    }

    private fun salsaRounds(w: IntArray) {
        repeat(10) {
            qr(w, 0, 4, 8, 12); qr(w, 5, 9, 13, 1); qr(w, 10, 14, 2, 6); qr(w, 15, 3, 7, 11)
            qr(w, 0, 1, 2, 3); qr(w, 5, 6, 7, 4); qr(w, 10, 11, 8, 9); qr(w, 15, 12, 13, 14)
        }
    }

    private fun salsaState(key: ByteArray): IntArray {
        val w = IntArray(16)
        w[0] = 0x61707865; w[5] = 0x3320646e; w[10] = 0x79622d32; w[15] = 0x6b206574
        for (i in 0 until 8) w[if (i < 4) i + 1 else i + 7] = leInt(key, i * 4)
        return w
    }

    private fun vidlinkKeyStream(length: Int): ByteArray {
        val derived = salsaState(VIDLINK_KEY)
        salsaRounds(derived)
        val derivedKey = ByteArray(32)
        intArrayOf(0, 5, 10, 15, 6, 7, 8, 9).forEachIndexed { i, p -> putLeInt(derivedKey, i * 4, derived[p]) }
        val initial = salsaState(derivedKey)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            initial[8] = offset / 64
            val w = initial.copyOf()
            salsaRounds(w)
            val block = ByteArray(64)
            for (i in 0 until 16) putLeInt(block, i * 4, w[i] + initial[i])
            System.arraycopy(block, 0, out, offset, minOf(64, length - offset))
            offset += 64
        }
        return out
    }

    private fun leBig(b: ByteArray, from: Int, to: Int): BigInteger {
        var r = BigInteger.ZERO
        for (i in to - 1 downTo from) r = r.shiftLeft(8).or(BigInteger.valueOf((b[i].toInt() and 255).toLong()))
        return r
    }

    private fun poly1305(message: ByteArray, key: ByteArray): ByteArray {
        val r = leBig(key, 0, 16).and(BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16))
        val p = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
        var acc = BigInteger.ZERO
        var off = 0
        while (off < message.size) {
            val end = minOf(off + 16, message.size)
            val n = leBig(message, off, end).add(BigInteger.ONE.shiftLeft((end - off) * 8))
            acc = acc.add(n).multiply(r).mod(p)
            off += 16
        }
        var tag = acc.add(leBig(key, 16, 32)).and(BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE))
        val out = ByteArray(16)
        val mask = BigInteger.valueOf(255)
        for (i in 0 until 16) {
            out[i] = tag.and(mask).toInt().toByte()
            tag = tag.shiftRight(8)
        }
        return out
    }

    private fun vidlinkToken(identifier: String, timestampSeconds: Long = System.currentTimeMillis() / 1000 + 120): String {
        val idBytes = identifier.toByteArray(Charsets.UTF_8)
        val message = ByteArray(idBytes.size + 8)
        System.arraycopy(idBytes, 0, message, 0, idBytes.size)
        var ts = timestampSeconds
        for (i in message.size - 1 downTo idBytes.size) {
            message[i] = (ts and 255).toByte()
            ts = ts shr 8
        }
        val ks = vidlinkKeyStream(message.size + 32)
        val encrypted = ByteArray(message.size) { i -> (message[i].toInt() xor ks[i + 32].toInt()).toByte() }
        val tag = poly1305(encrypted, ks.copyOfRange(0, 32))
        val payload = ByteArray(24 + 16 + encrypted.size)
        System.arraycopy(tag, 0, payload, 24, 16)
        System.arraycopy(encrypted, 0, payload, 40, encrypted.size)
        return b64UrlEncode(payload)
    }

    private suspend fun vidlink(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val origin = "https://vidlink.pro"
        val token = vidlinkToken(tmdbId)
        val path = if (isMovie) "" else "/${season ?: 1}/${episode ?: 1}"
        val url = "$origin/api/b/${if (isMovie) "movie" else "tv"}/$token$path?multiLang=0"
        dbg("VidLink GET $url")
        val body = app.get(
            url,
            headers = headers("$origin/", mapOf("Origin" to origin, "X-Playback-Environment" to "standard")),
            timeout = 25L,
        ).text
        val json = JSONObject(body)
        val stream = json.optJSONObject("stream") ?: return
        val qualities = stream.optJSONObject("qualities") ?: return
        for (key in qualities.keys()) {
            val q = qualities.optJSONObject(key) ?: continue
            val media = q.optString("url")
            if (!media.startsWith("http")) continue
            if (media.substringBefore("?").endsWith(".htm") || media.substringBefore("?").endsWith(".html")) continue
            val hls = q.optString("type") == "hls" || media.contains(".m3u8")
            val extra = LinkedHashMap<String, String>()
            q.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) h.optString(k).takeIf { it.isNotBlank() }?.let { extra[k] = it }
            }
            dbg("VidLink $key -> ${media.take(100)}")
            callback.invoke(
                newExtractorLink("VidLink", "VidLink $key", media, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.referer = "$origin/"
                    this.quality = qualityOf(key.toIntOrNull())
                    this.headers = headers("$origin/", extra)
                }
            )
        }
        val captions = stream.optJSONArray("captions") ?: stream.optJSONArray("subtitles")
        if (captions != null) {
            for (i in 0 until captions.length()) {
                val c = captions.optJSONObject(i) ?: continue
                val sub = c.optString("url").ifBlank { c.optString("file") }
                if (!sub.startsWith("http")) continue
                subtitleCallback.invoke(newSubtitleFile(c.optString("label").ifBlank { c.optString("language") }, sub))
            }
        }
    }

    // ------------------------------------------------------------------- PrimeSrc

    private suspend fun primeSrc(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val api = "https://primesrc.me/api/v1"
        val list = if (isMovie) "$api/s?tmdb=$tmdbId&type=movie"
        else "$api/s?tmdb=$tmdbId&season=${season ?: 1}&episode=${episode ?: 1}&type=tv"
        dbg("PrimeSrc GET $list")
        val body = app.get(list, headers = headers("https://primesrc.me/"), timeout = 25L).text
        val servers = runCatching { JSONObject(body).optJSONArray("servers") }.getOrNull() ?: return
        val linkHeaders = headers(
            "https://primesrc.me/",
            mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://primesrc.me",
                "X-Requested-With" to "XMLHttpRequest",
            )
        )
        for (i in 0 until servers.length()) {
            val key = servers.optJSONObject(i)?.optString("key")?.takeIf { it.isNotBlank() } ?: continue
            try {
                var link = runCatching {
                    JSONObject(app.get("$api/l?key=$key", headers = linkHeaders, timeout = 25L).text).optString("link")
                }.getOrDefault("")
                if (!link.startsWith("http")) continue
                if ((link.contains("mixdrop") || link.contains("mxdrop")) && link.contains("/f/")) {
                    link = link.replace("/f/", "/e/")
                }
                dbg("PrimeSrc $key -> ${link.take(100)}")
                loadExtractor(link, "https://primesrc.me/", subtitleCallback, callback)
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------------- embeds

    private suspend fun embeds(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        imdb: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val s = season ?: 1
        val e = episode ?: 1
        val urls = LinkedHashMap<String, String>()
        urls["VidFast"] = if (isMovie) "https://vidfast.vc/movie/$tmdbId?autoPlay=true"
        else "https://vidfast.vc/tv/$tmdbId/$s/$e?autoPlay=true"
        urls["2Embed"] = if (isMovie) "https://www.2embed.cc/embed/$tmdbId"
        else "https://www.2embed.cc/embedtv/$tmdbId&s=$s&e=$e"
        urls["Xpass"] = if (isMovie) "https://play.xpass.top/e/movie/$tmdbId"
        else "https://play.xpass.top/e/tv/$tmdbId/$s/$e"
        urls["111Movies"] = if (isMovie) "https://111movies.net/movie/$tmdbId"
        else "https://111movies.net/tv/$tmdbId/$s/$e"
        urls["Superman"] = "https://embed.smashystream.com/playere.php?tmdb=$tmdbId"
        urls["VsEmbed"] = if (isMovie) "https://vsembed.ru/embed/movie?tmdb=$tmdbId"
        else "https://vsembed.ru/embed/tv?tmdb=$tmdbId&season=$s&episode=$e"
        if (imdb.startsWith("tt")) {
            urls["VidSrcN"] = if (isMovie) "https://data.vidsrcme.ru/api.php?type=movie&imdb=$imdb&stream_urls"
            else "https://data.vidsrcme.ru/api.php?type=tv&imdb=$imdb&season=$s&episode=$e&stream_urls"
        }

        for ((label, embed) in urls) {
            try {
                loadExtractor(embed, "https://flixoid.com/", subtitleCallback, callback)
                dbg("embed $label tried: $embed")
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                dbg("embed $label failed: ${ex.message}")
            }
        }
    }
}
