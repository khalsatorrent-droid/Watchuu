package com.watchuu.reezn

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.math.BigInteger
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * The stream servers of the Reezn app, written against how they answer today.
 *
 *  - VidRock : vidrock.net/api/{movie|tv}/{AES-GCM b64url(id[_s_e])}
 *              -> { "Server": { "url": <AES-GCM b64url>, "type": "hls", "language": ... } }
 *  - VidLink : vidlink.pro/api/b/{movie|tv}/{salsa20+poly1305 token}[/s/e]?multiLang=0
 *              -> { "stream": { "qualities": { "1080": { "url": ..., "type": ... } } } }
 *  - embeds  : VidFast, 2Embed, Xpass, Moviepire, Vidlux, 111Movies, Vidsrc, Stellar and VidNest
 *              are handed to Cloudstream's own extractors (best effort, no browser here).
 *
 * Every server is independent and fails silently; they all run in parallel.
 */
object ReeznSources {
    private const val UA = ReeznProvider.UA

    private fun dbg(message: String) = ReeznSettings.log(message)

    private fun headers(referer: String, extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf("User-Agent" to UA, "Referer" to referer) + extra

    private fun JSONArray?.objects(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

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
                async { safe { vixSrc(tmdbId, isMovie, season, episode) { emit(it) } } },
                async { safe { twoEmbed(tmdbId, isMovie, season, episode, subtitleCallback) { emit(it) } } },
                async { safe { embeds(tmdbId, isMovie, season, episode, subtitleCallback) { emit(it) } } },
            ).awaitAll()
        }
        ReeznSettings.lastLinkReport = if (found) {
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
        val origin = "https://vidrock.net"
        val embed = if (isMovie) "$origin/movie/$tmdbId" else "$origin/tv/$tmdbId/${season ?: 1}/${episode ?: 1}"
        val api = if (isMovie) "$origin/api/movie/$tmdbId"
        else "$origin/api/tv/$tmdbId/${season ?: 1}/${episode ?: 1}"
        dbg("VidRock GET $api")
        val body = app.get(api, headers = headers(embed, mapOf("Origin" to origin)), timeout = 25L).text
        val json = JSONObject(body)
        for (server in json.keys()) {
            val o = json.optJSONObject(server) ?: continue
            val type = o.optString("type")
            val enc = o.optString("url")
            if (enc.isBlank()) continue
            val url = gcmDecrypt(enc) ?: continue
            if (!url.startsWith("http")) continue
            val lang = o.optString("language")
            val label = "VidRock $server" + if (lang.isNotBlank()) " ($lang)" else ""
            val hls = type == "hls" || url.contains(".m3u8")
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

    // --------------------------------------------------------------------- VixSrc

    private suspend fun vixSrc(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        callback: (ExtractorLink) -> Unit,
    ) {
        val origin = "https://vixsrc.to"
        val api = if (isMovie) "$origin/api/movie/$tmdbId?lang=en"
        else "$origin/api/tv/$tmdbId/${season ?: 1}/${episode ?: 1}?lang=en"
        dbg("VixSrc GET $api")
        val res = app.get(api, headers = headers(origin, mapOf("X-Requested-With" to "XMLHttpRequest")), timeout = 25L)
        val src = JSONObject(res.text).optString("src").trimStart('/').ifBlank { return }
        val embed = "$origin/$src"
        val page = app.get(embed, headers = headers(origin), cookies = res.cookies, timeout = 25L)
        val html = page.text
        val playlist = html.substringAfter("window.masterPlaylist", "")
        fun grab(key: String) = Regex("""['"]?$key['"]?\s*:\s*['"]([^'"]*)['"]""").find(playlist)?.groupValues?.get(1)
        val token = grab("token") ?: return
        val expires = grab("expires") ?: return
        val videoId = Regex("""window\.video\s*=\s*\{.*?id:\s*['"]?([^,'"\s}]+)""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
        val master = grab("url") ?: videoId?.let { "$origin/playlist/$it" } ?: return
        val q = mutableListOf(
            "token=${URLEncoder.encode(token, "UTF-8")}",
            "expires=${URLEncoder.encode(expires, "UTF-8")}",
            "lang=en",
        )
        if (html.contains("window.canPlayFHD = true")) q += "h=1"
        val stream = master + (if (master.contains("?")) "&" else "?") + q.joinToString("&")
        val cookie = (res.cookies + page.cookies).entries.joinToString("; ") { "${it.key}=${it.value}" }
        dbg("VixSrc -> ${stream.take(100)}")
        callback.invoke(
            newExtractorLink("VixSrc", "VixSrc", stream, ExtractorLinkType.M3U8) {
                this.referer = "$origin/"
                this.quality = Qualities.P1080.value
                this.headers = headers("$origin/", buildMap {
                    put("Origin", origin)
                    if (cookie.isNotBlank()) put("Cookie", cookie)
                })
            }
        )
    }

    // --------------------------------------------------------------------- 2Embed

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun twoEmbed(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val s = season ?: 1
        val e = episode ?: 1
        val player = "https://vidsrc.buzz"
        val coords = if (isMovie) "movie/$tmdbId" else "tv/$tmdbId/$s/$e"
        val embed = "$player/embed/$coords"
        val outer = if (isMovie) "https://www.2embed.cc/embed/$tmdbId"
        else "https://www.2embed.cc/embedtv/$tmdbId&s=$s&e=$e"
        dbg("2Embed GET $embed")
        val html = app.get(embed, headers = headers(outer), timeout = 25L).text
        val m = Regex("""\bvar\s+Q\s*=\s*(\{[^\r\n]*\})\s*;""").find(html) ?: return
        val cfg = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return
        val cfgId = cfg.optString("id")
        val idOk = cfgId == tmdbId || cfgId.startsWith("tt")
        if (cfg.optString("type") != (if (isMovie) "movie" else "tv") || !idOk) return
        if (!isMovie && (cfg.optInt("s") != s || cfg.optInt("e") != e)) return
        val token = cfg.optString("t").takeIf { it.isNotBlank() } ?: return

        suspend fun api(q: String): JSONObject? {
            val text = app.get("$player/pl/api.php?$q", headers = headers(embed), timeout = 25L).text
            return runCatching { JSONObject(text) }.getOrNull()
        }

        var servers = cfg.optJSONObject("ssr")?.optJSONArray("servers").objects()
        if (servers.isEmpty()) {
            servers = api(
                "a=sources&type=${enc(cfg.optString("type"))}&id=${enc(cfgId)}&s=${enc(cfg.optString("s").ifBlank { "0" })}" +
                    "&e=${enc(cfg.optString("e").ifBlank { "0" })}&t=${enc(token)}"
            )?.optJSONArray("servers").objects().orEmpty()
        }
        if (servers.isEmpty()) return
        val refs = servers.map { it.optString("ref") }.filter { it.isNotBlank() && it.length <= 4096 }.distinct().take(6)
        if (refs.isEmpty()) return

        suspend fun norm(c: JSONObject?): ExtractorLink? {
            if (c == null) return null
            val raw = c.optString("url").takeIf { it.isNotBlank() } ?: return null
            val type = c.optString("type").ifBlank { "hls" }
            if (type !in setOf("hls", "mp4", "dash")) return null
            val abs = try {
                java.net.URL(java.net.URL("$player/pl/"), raw).toString()
            } catch (_: Exception) {
                return null
            }
            if (!abs.startsWith("http")) return null
            val srv = servers.firstOrNull { it.optString("ref") == c.optString("ref") }
            val label = "2Embed " + (srv?.optString("name") ?: "")
            return newExtractorLink(
                "2Embed", label.trim(), abs,
                if (type == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            ) {
                this.referer = "$player/"
                this.quality = Qualities.Unknown.value
                this.headers = headers(embed)
            }
        }

        try {
            val race = api("a=race&refs=${enc(refs.joinToString(","))}")
            val cands = race?.optJSONArray("cands").objects().take(6).filter { it.optString("ref") in refs }
                .sortedBy { refs.indexOf(it.optString("ref")) }
            val out = cands.mapNotNull { norm(it) }
            if (out.isNotEmpty()) {
                out.forEach { callback.invoke(it) }
                return
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
        }
        norm(api("a=play&ref=${enc(refs[0])}&t=${enc(token)}"))?.let { callback.invoke(it) }
    }

    // ---------------------------------------------------------------------- embeds

    private suspend fun embeds(
        tmdbId: String,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val s = season ?: 1
        val e = episode ?: 1
        val urls = LinkedHashMap<String, String>()
        urls["Vidsrc"] = if (isMovie) "https://vidsrc.sh/embed/movie/$tmdbId"
        else "https://vidsrc.sh/embed/tv/$tmdbId/$s-$e"
        urls["Moviepire"] = if (isMovie) "https://video.moviepire.co/embed/movie/$tmdbId"
        else "https://video.moviepire.co/embed/tv/$tmdbId/$s/$e"
        urls["VidNest"] = if (isMovie) "https://vidnest.fun/movie/$tmdbId"
        else "https://vidnest.fun/tv/$tmdbId/$s/$e"
        urls["Vidlux"] = if (isMovie) "https://vidlux.xyz/embed/movie/$tmdbId"
        else "https://vidlux.xyz/embed/tv/$tmdbId/$s/$e"
        urls["Vidstuck"] = if (isMovie) "https://vidstuck.xyz/embed/movie/$tmdbId"
        else "https://vidstuck.xyz/embed/tv/$tmdbId/$s/$e"
        urls["Vidzee"] = if (isMovie) "https://player.vidzee.wtf/movie/$tmdbId"
        else "https://player.vidzee.wtf/tv/$tmdbId/$s/$e"

        for ((label, embed) in urls) {
            try {
                loadExtractor(embed, "https://reezntvapp.com/", subtitleCallback, callback)
                dbg("embed $label tried: $embed")
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                dbg("embed $label failed: ${ex.message}")
            }
        }
    }
}
