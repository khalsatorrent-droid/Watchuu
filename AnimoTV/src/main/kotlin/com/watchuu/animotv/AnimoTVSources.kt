package com.watchuu.animotv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AnimoTVSources {
    private const val TAG = "AnimoTV"
    private const val MAIN = "https://animotv.to"
    private const val SOURCE = "AnimoTV"
    private val UA = AnimoTVProvider.UA
    private val OPTION_RE = Regex(
        """<option\s+value="([^"]+)"\s+data-index="(\d+)">\s*(.*?)\s*</option>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val SRC_RE = Regex("""src\s*=\s*["']([^"']+)""", RegexOption.IGNORE_CASE)
    private val MEGA_KEY = ByteArray(32).also { k -> "i?LMTAx0Q6,:}50U".toByteArray().copyInto(k) }
    private val MEGA_IV = "W0;27ToaUpl_P%'c".toByteArray()
    private val MEGA_TOKEN = "o1d2jfx0a"
    private val VN_SECRET = "K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2"

    data class Server(
        val name: String,
        val embedUrl: String,
        val kind: String,
    )

    suspend fun extract(
        episodeUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        headers: Map<String, String>
    ): Boolean {
        val html = app.get(episodeUrl, headers = headers, timeout = 20L).text
        val selectHtml = Regex("""<select[^>]*class="[^"]*mirror[^"]*"[^>]*>(.*?)</select>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).find(html)?.groupValues?.get(1) ?: return false

        val servers = OPTION_RE.findAll(selectHtml).mapNotNull { m ->
            val b64 = m.groupValues[1]
            if (b64.isBlank()) return@mapNotNull null
            val label = m.groupValues[3].trim()
            val frag = runCatching { String(Base64.decode(b64, Base64.DEFAULT)) }.getOrNull() ?: return@mapNotNull null
            val src = SRC_RE.find(frag)?.groupValues?.get(1)?.let { android.text.Html.fromHtml(it, 0).toString() }
                ?: return@mapNotNull null
            val parts = label.split(Regex("""\s*-\s*"""), limit = 2)
            val kind = parts.getOrNull(0)?.trim()?.lowercase() ?: "sub"
            val name = parts.getOrNull(1)?.trim() ?: label
            Server(name, src, kind)
        }.toList()

        if (servers.isEmpty()) return false

        val sent = AtomicInteger(0)
        val gate = Semaphore(4)

        coroutineScope {
            servers.map { server ->
                async {
                    gate.withPermit {
                        try {
                            val count = resolveServer(server, subtitleCallback, callback)
                            sent.addAndGet(count)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Log.w(TAG, "${server.name}: ${e.message}") }
                    }
                }
            }.awaitAll()
        }

        Log.d(TAG, "extract $episodeUrl -> ${sent.get()} link(s) from ${servers.size} servers")
        return sent.get() > 0
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "sub" -> "Hardsub"
        "softsub" -> "SoftSub"
        "dub" -> "Dub"
        else -> kind
    }

    private suspend fun resolveServer(
        server: Server,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val label = "${server.name} ${kindLabel(server.kind)}"
        val url = server.embedUrl
        return when {
            url.contains("animotv.ru") -> resolveAnimoP(url, label, server.kind, subtitleCallback, callback)
            url.contains("animotv.to/jw-player") || url.contains("animotv.to/plyr-player") || url.contains("animotv.to/vidstack-player") ->
                resolveAnimoEmbed(url, label, callback)
            url.contains("abyss") || url.contains("abyssplayer") -> resolveHydrax(url, label, callback)
            url.contains("vidara.to") -> resolveVida(url, label, subtitleCallback, callback)
            url.contains("vidmoly") -> resolveMoly(url, label, subtitleCallback, callback)
            url.contains("morencius") -> resolveVidh(url, label, subtitleCallback, callback)
            url.contains("megaplay") -> resolveMegaplay(url, label, subtitleCallback, callback)
            url.contains("vidnest.fun") -> resolveVidnest(url, label, subtitleCallback, callback)
            else -> 0
        }
    }

    // --- ANIMO-P: player.animotv.ru ---
    private suspend fun resolveAnimoP(
        url: String, label: String, kind: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val id = url.substringAfterLast("/e/").substringBefore("?").substringBefore("#")
        val json = runCatching {
            JSONObject(app.get("https://player.animotv.ru/v/$id.json", headers = mapOf("User-Agent" to UA), timeout = 15L).text)
        }.getOrNull() ?: return 0

        val master = json.optString("master").ifBlank { return 0 }
        if (!master.startsWith("http")) return 0

        val isHardsub = kind == "sub"
        val hasAudio = json.has("main_audio") || json.has("audio_tracks")

        if (isHardsub || !hasAudio) {
            callback(
                newExtractorLink(SOURCE, "$SOURCE $label", master, ExtractorLinkType.M3U8) {
                    referer = "https://player.animotv.ru/"
                }
            )
            json.optJSONArray("subs")?.let { subs ->
                for (i in 0 until subs.length()) {
                    val s = subs.optJSONObject(i) ?: continue
                    val subUrl = s.optString("url").ifBlank { continue }
                    subtitleCallback(newSubtitleFile(s.optString("label").ifBlank { "Unknown" }, subUrl))
                }
            }
            return 1
        }
        return 0
    }

    // --- ANIMO-T/H/D/M/Mv2/O: animotv.to embed pages ---
    private suspend fun resolveAnimoEmbed(url: String, label: String, callback: (ExtractorLink) -> Unit): Int {
        val html = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$MAIN/"), timeout = 15L).text
        val src = Regex("""src\s*:\s*("(?:[^"\\]|\\.)*")""").find(html)?.groupValues?.get(1) ?: return 0
        val streamUrl = runCatching { JSONObject("{\"v\":$src}").getString("v") }.getOrNull() ?: return 0
        if (!streamUrl.startsWith("http")) return 0

        val needsReferer = streamUrl.contains("animotvslash")
        callback(
            newExtractorLink(SOURCE, "$SOURCE $label", streamUrl, ExtractorLinkType.M3U8) {
                if (needsReferer) referer = "$MAIN/"
            }
        )
        return 1
    }

    // --- Hydrax (Abyss) ---
    private suspend fun resolveHydrax(url: String, label: String, callback: (ExtractorLink) -> Unit): Int {
        val html = app.get(url, referer = "$MAIN/", timeout = 20L).text
        val packed = Regex("""datas\s*=\s*["']([^"']+)""").find(html)?.groupValues?.get(1) ?: return 0
        val info = JSONObject(String(Base64.decode(packed, Base64.DEFAULT), Charsets.ISO_8859_1))
        val media = info.get("md5_id").toString()
        val key = "${info.get("user_id")}:${info.getString("slug")}:$media"
        val list = abyssCrypt(key.toByteArray(), info.getString("media").toByteArray(Charsets.ISO_8859_1))
        val mp4 = JSONObject(String(list, Charsets.UTF_8)).optJSONObject("mp4") ?: return 0
        val hosts = mp4.optJSONArray("domains")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        val files = mp4.optJSONArray("sources") ?: return 0
        if (hosts.isEmpty()) return 0

        var count = 0
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val size = file.optLong("size")
            if (size <= 0L || !file.optBoolean("status", true)) continue
            val sub = file.optString("sub")
            val host = hosts.firstOrNull { sub.isNotEmpty() && it.contains(sub) } ?: hosts[(size % hosts.size).toInt()]
            val codec = file.optString("codec").uppercase().takeIf { it.isNotEmpty() && it != "H264" }
            callback(
                newExtractorLink(
                    SOURCE,
                    "$SOURCE $label" + (codec?.let { " ($it)" } ?: ""),
                    "https://$host/mp4/$media/${file.optInt("res_id")}/$size",
                    ExtractorLinkType.VIDEO,
                ) {
                    referer = "https://player.abyssplayer.com/"
                    quality = file.optString("label").filter { it.isDigit() }.toIntOrNull() ?: 0
                }
            )
            count++
        }
        return count
    }

    private fun abyssCrypt(key: ByteArray, data: ByteArray): ByteArray {
        val hex = MessageDigest.getInstance("MD5").digest(key).joinToString("") { "%02x".format(it) }.toByteArray()
        return Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(hex, "AES"), IvParameterSpec(hex.copyOf(16)))
            doFinal(data)
        }
    }

    // --- VIDA (vidara.to) ---
    private suspend fun resolveVida(
        url: String, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val id = url.substringAfterLast("/e/").substringBefore("?").substringBefore("#")
        val body = JSONObject().apply {
            put("filecode", id)
            put("device", "android")
            put("codecs", org.json.JSONArray())
        }.toString().toRequestBody("application/json".toMediaType())
        val resp = app.post(
            "https://vidara.to/api/stream",
            requestBody = body,
            headers = mapOf("User-Agent" to UA, "Origin" to "https://vidara.to", "Referer" to "https://vidara.to/"),
            timeout = 15L
        ).text
        val json = runCatching { JSONObject(resp) }.getOrNull() ?: return 0
        val streamUrl = json.optString("streaming_url").ifBlank { return 0 }
        if (!streamUrl.startsWith("http")) return 0

        callback(
            newExtractorLink(SOURCE, "$SOURCE $label", streamUrl, ExtractorLinkType.M3U8) {
                referer = "https://vidara.to/"
            }
        )

        json.optJSONArray("subtitles")?.let { subs ->
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val subUrl = s.optString("file_path").ifBlank { continue }
                subtitleCallback(newSubtitleFile(s.optString("language").ifBlank { "English" }, subUrl))
            }
        }
        return 1
    }

    // --- Moly (vidmoly) ---
    private suspend fun resolveMoly(
        url: String, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val html = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$MAIN/"), timeout = 15L).text
        val file = Regex("""sources:\s*\[\{\s*file:\s*'([^']+)'""").find(html)?.groupValues?.get(1) ?: return 0
        if (!file.startsWith("http")) return 0

        callback(
            newExtractorLink(SOURCE, "$SOURCE $label", file, ExtractorLinkType.M3U8) {
                referer = url.substringBefore("/embed")
            }
        )

        Regex("""file:\s*"(https?://srt[^"]+\.vtt[^"]*)"""").findAll(html).forEach { m ->
            val subUrl = m.groupValues[1]
            subtitleCallback(newSubtitleFile("Unknown", subUrl))
        }
        return 1
    }

    // --- VIDH (morencius) ---
    private suspend fun resolveVidh(
        url: String, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val html = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$MAIN/"), timeout = 15L).text
        val packed = Regex("""eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*)',(\d+),(\d+),'([^']+)'""",
            RegexOption.DOT_MATCHES_ALL).find(html) ?: return 0

        val words = packed.groupValues[4].split('|')
        val base = packed.groupValues[2].toIntOrNull() ?: 36
        val unpacked = unpack(packed.groupValues[1], base, words)

        var count = 0
        for (key in listOf("hls2", "hls3")) {
            val m3u = Regex(""""$key"\s*:\s*"(https?://[^"]+)"""").find(unpacked)?.groupValues?.get(1) ?: continue
            callback(
                newExtractorLink(SOURCE, "$SOURCE $label", m3u, ExtractorLinkType.M3U8) {
                    referer = url.substringBefore("/embed").let { "$it/" }
                }
            )
            count++
        }

        Regex(""""file"\s*:\s*"(https?://[^"]+\.vtt[^"]*)"[^}]*"kind"\s*:\s*"captions"""").findAll(unpacked).forEach { m ->
            subtitleCallback(newSubtitleFile("Unknown", m.groupValues[1]))
        }
        return count
    }

    private fun unpack(p: String, base: Int, words: List<String>): String {
        return Regex("""\b\w+\b""").replace(p) { m ->
            val w = m.value
            val idx = baseN(w, base)
            if (idx < words.size && words[idx].isNotEmpty()) words[idx] else w
        }
    }

    private fun baseN(s: String, base: Int): Int {
        var result = 0
        for (c in s) {
            result = result * base + when {
                c in '0'..'9' -> c - '0'
                c in 'a'..'z' -> c - 'a' + 10
                c in 'A'..'Z' -> c - 'A' + 36
                else -> 0
            }
        }
        return result
    }

    // --- HD4 MegaPlay ---
    private suspend fun resolveMegaplay(
        url: String, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val megaHost = url.substringBefore("/stream").let { if (it.startsWith("http")) it else "https://megaplay.buzz" }
        val page = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$megaHost/"), timeout = 15L).text
        val id = Regex("""data-id=["'](\d+)""").find(page)?.groupValues?.get(1) ?: return 0
        val j = runCatching {
            JSONObject(app.get(
                "$megaHost/stream/getSources?id=$id",
                headers = mapOf("User-Agent" to UA, "Referer" to "$megaHost/", "X-Requested-With" to "XMLHttpRequest"),
                timeout = 15L
            ).text)
        }.getOrNull() ?: return 0

        var file = when (val s = j.opt("sources")) {
            is org.json.JSONArray -> if (s.length() > 0) s.optJSONObject(0)?.optString("file") ?: "" else ""
            is JSONObject -> s.optString("file")
            else -> ""
        }
        if (!file.startsWith("http") && j.optString("enc").isNotBlank()) {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(MEGA_KEY, "AES"), IvParameterSpec(MEGA_IV))
            val b64 = j.optString("enc").replace('-', '+').replace('_', '/').let { it.padEnd((it.length + 3) / 4 * 4, '=') }
            file = JSONObject(String(cipher.doFinal(Base64.decode(b64, Base64.DEFAULT)), Charsets.UTF_8)).optString("file")
        }
        if (!file.startsWith("http")) return 0

        callback(
            newExtractorLink(SOURCE, "$SOURCE $label", signMega(file), ExtractorLinkType.M3U8) {
                referer = "$megaHost/"
            }
        )

        j.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (t.optString("kind").equals("thumbnails", true)) continue
                val subUrl = t.optString("file").ifBlank { continue }
                if (!subUrl.startsWith("http")) continue
                subtitleCallback(newSubtitleFile(t.optString("label").ifBlank { "Unknown" }, subUrl))
            }
        }
        return 1
    }

    private fun signMega(url: String): String {
        if (url.contains("token=")) return url
        val m = Regex("""(?i)/([a-f0-9]{32})/([a-f0-9]{32})/""").find(url) ?: return url
        val payload = ("${System.currentTimeMillis() / 1000 + 90}|" +
            "${m.groupValues[1].lowercase()}/${m.groupValues[2].lowercase()}").toByteArray()
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(MEGA_TOKEN.toByteArray(), "HmacSHA256")) }
        val flags = Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE
        val token = Base64.encodeToString(payload, flags) + "." + Base64.encodeToString(mac.doFinal(payload), flags)
        return url + (if (url.contains("?")) "&" else "?") + "token=$token"
    }

    // --- HD2/HD3 VidNest ---
    private suspend fun resolveVidnest(
        url: String, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Int {
        val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val nonceB64 = Base64.encodeToString(nonce, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

        val promoxUrl = url.replace("vidnest.fun/", "promox.vidnest.fun/") +
            (if (url.contains("?")) "&" else "?") + "_n=$nonceB64"

        val resp = runCatching {
            JSONObject(app.get(
                promoxUrl,
                headers = mapOf("User-Agent" to UA, "Referer" to "https://vidnest.fun/", "Origin" to "https://vidnest.fun"),
                timeout = 20L
            ).text)
        }.getOrNull() ?: return 0

        val d = resp.optString("d").ifBlank { return 0 }
        val n = resp.optString("n").ifBlank { return 0 }

        val keyStr = "$n|$VN_SECRET"
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(keyStr.toByteArray())

        val raw = Base64.decode(d.replace('-', '+').replace('_', '/').let { it.padEnd((it.length + 3) / 4 * 4, '=') }, Base64.DEFAULT)
        if (raw.size < 28) return 0

        val iv = raw.copyOfRange(0, 12)
        val ciphertext = raw.copyOfRange(12, raw.size)

        val plain = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull() ?: return 0

        val j = runCatching { JSONObject(plain) }.getOrNull() ?: return 0
        var count = 0

        val file = j.optString("file").ifBlank { j.optString("url") }
        if (file.startsWith("http")) {
            val referer = when {
                file.contains("settlar") -> "https://embed.settlar.io/"
                file.contains("animegg") -> "https://animegg.org/"
                file.contains("megaplay") -> "https://megaplay.buzz/"
                else -> "https://vidnest.fun/"
            }
            val finalUrl = if (file.contains("megaplay") || file.contains("/master.m3u8")) signMega(file) else file
            callback(
                newExtractorLink(SOURCE, "$SOURCE $label", finalUrl,
                    if (file.contains(".mp4") && !file.contains(".m3u8")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                }
            )
            count++
        }

        j.optJSONArray("subtitles")?.let { subs ->
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val subUrl = (s.optString("file").ifBlank { s.optString("url") })
                if (subUrl.startsWith("http")) {
                    subtitleCallback(newSubtitleFile(s.optString("label").ifBlank { "Unknown" }, subUrl))
                }
            }
        }
        j.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (t.optString("kind").equals("thumbnails", true)) continue
                val subUrl = t.optString("file").ifBlank { continue }
                if (subUrl.startsWith("http")) {
                    subtitleCallback(newSubtitleFile(t.optString("label").ifBlank { "Unknown" }, subUrl))
                }
            }
        }

        return count
    }
}
