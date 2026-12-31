package com.watchuu.vysetv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.watchuu.common.WatchuuLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/** What is being played. [season] and [episode] are null for a film. */
class Title(
    val tmdb: String,
    val season: Int?,
    val episode: Int?,
    val date: String,
    val anime: Boolean,
    val name: String,
) {
    val isMovie get() = episode == null

    /** movie/155 or tv/1396/1/1, the form nearly every server uses */
    val path get() = if (isMovie) "movie/$tmdb" else "tv/$tmdb/$season/$episode"
}

/** The servers the VyseTV app plays from. All are asked together; each reports as soon as it answers. */
class VyseTVSources(
    private val source: String,
    private val imdbId: suspend (Title) -> String?,
    private val subtitle: (SubtitleFile) -> Unit,
    private val callback: (ExtractorLink) -> Unit,
) {
    companion object {
        private const val TAG = "VyseTV"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private const val CINEZO = "https://player.cinezo.live"
        private const val CINEVU = "https://api.cinevu.icu"
        private const val CYNEVA = "https://api.cyneva.space"
        private const val BRAFLIX = "https://braflix.dev"
        private const val VIDPRIME = "https://vidprime.top"
        private const val VIDVAULT = "https://vidvault.to"
        private const val HDHUB = "https://hdhub.thevolecitor.qzz.io"
        private const val MOVENERDS = "https://api.movenerds.space"
        private const val MOVENERDS_SITE = "https://movenerds.space"
        private const val NOVUS = "https://novuscloud.buzz"
        private const val MEGAPLAY = "https://megaplay.buzz"
        private const val ANIMEGG = "https://www.animegg.org"

        // keys the players ship in their public javascript
        private const val VIDPRIME_KEY = "f3b72e73c80c9a996574379798703796a1936efa3516a7105cb0e43048b46b5a"
        private val MEGA_KEY = ByteArray(32).also { k -> "i?LMTAx0Q6,:}50U".toByteArray().copyInto(k) }
        private val MEGA_IV = "W0;27ToaUpl_P%'c".toByteArray()
        private const val MEGA_TOKEN = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
        private const val DAY = 86_400_000L
        private const val PATIENCE_MS = 8_000L
    }

    private val found = AtomicInteger(0)

    /** Full-quality links; for anime only those of the anime servers, where sub and dub are certain. */
    private val good = AtomicInteger(0)
    private var needAnime = false

    suspend fun run(t: Title): Boolean {
        needAnime = t.anime
        coroutineScope {
            val jobs = arrayListOf(
                async { server("Jennifer") { jennifer(t) } },
                async { server("Cinevu Prada") { cinevu(t, "prada", "Prada") } },
                async { server("Cinevu Gucci") { cinevu(t, "gucci", "Gucci") } },
                async { server("VidVault") { vidvault(t) } },
                async { server("Cyneva") { cyneva(t) } },
                async { server("Braflix", 40_000L) { braflix(t) } },
                async { server("VidPrime") { vidprime(t) } },
                async { server("Sadie") { sadie(t) } },
                async { server("HdHub") { hdhub(t) } },
                async { server("MovieNerds", 35_000L) { movenerds(t) } },
            )
            if (t.anime) jobs += async { server("Anime", 45_000L) { anime(t) } }
            // The player waits for the whole list, so one stuck server must not decide when it starts
            val start = System.currentTimeMillis()
            while (jobs.any { it.isActive }) {
                delay(200)
                val waited = System.currentTimeMillis() - start
                if (waited > PATIENCE_MS && good.get() >= 2) {
                    jobs.forEach { it.cancel() }
                    Log.d(TAG, "${found.get()} links after $waited ms, not waiting for the rest")
                    break
                }
            }
        }
        return found.get() > 0
    }

    // ----------------------------------------------------------------- helpers

    /** One failing or slow server must never hold up or break the others. */
    private suspend fun server(name: String, limit: Long = 25_000L, block: suspend () -> Unit) {
        val start = System.currentTimeMillis()
        val result = try {
            if (withTimeoutOrNull(limit) { block(); true } == null) "too slow" else "ok"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            "failed: ${e.message?.take(120)}"
        }
        Log.d(TAG, "$name $result in ${System.currentTimeMillis() - start} ms")
    }

    private fun site(origin: String) = mapOf("Referer" to "$origin/", "Origin" to origin, "User-Agent" to UA)

    private suspend fun text(url: String, headers: Map<String, String>, timeout: Long = 25L): String {
        val r = app.get(url, headers = headers, timeout = timeout)
        if (r.code !in 200..299) throw IllegalStateException("HTTP ${r.code}")
        return r.text
    }

    private suspend fun json(url: String, headers: Map<String, String>, timeout: Long = 25L) =
        JSONObject(text(url, headers, timeout))

    private fun JSONArray?.items(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key).trim()

    private fun resolve(base: String, url: String): String =
        if (url.startsWith("http")) url else URI(base).resolve(url).toString()

    private fun title(kind: String) = kind.replaceFirstChar { it.uppercase() }

    private suspend fun link(
        label: String,
        url: String,
        type: ExtractorLinkType,
        headers: Map<String, String>,
        quality: Int = Qualities.Unknown.value,
        fromAnime: Boolean = false,
    ) {
        if (!url.startsWith("http")) return
        found.incrementAndGet()
        if (if (needAnime) fromAnime else quality >= 1080 && !label.contains("Hindi")) good.incrementAndGet()
        callback(
            newExtractorLink(source, "$source $label", url, type) {
                this.referer = headers["Referer"].orEmpty()
                this.quality = quality
                this.headers = headers
            }
        )
    }

    private suspend fun sub(language: String, url: String, headers: Map<String, String>) {
        if (!url.startsWith("http")) return
        val code = language.trim()
        val name = if (code.length !in 2..3) null
        else Locale.forLanguageTag(code.lowercase()).getDisplayLanguage(Locale.ENGLISH)
            .takeIf { it.isNotBlank() && !it.equals(code, true) }
        subtitle(newSubtitleFile(name ?: code.ifBlank { "English" }, url) { this.headers = headers })
    }

    private fun quality(text: String): Int =
        if (Regex("(?i)2160|\\b4k\\b").containsMatchIn(text)) 2160
        else Regex("(1440|1080|720|480|360|240)").find(text)?.value?.toInt() ?: Qualities.Unknown.value

    // ---------------------------------------------------------- films and shows

    /** Cinezo's "Jennifer": up to 4K. */
    private suspend fun jennifer(t: Title) {
        val h = site(CINEZO)
        val j = json("https://punkflix.net/${t.path}.json", h)
        val s = j.optJSONObject("stream") ?: return
        val size = j.optJSONObject("quality")?.str("resolution").orEmpty().split("x").mapNotNull { it.toIntOrNull() }
        val q = if (size.size == 2) WatchuuLinks.qualityClass(size[0], size[1]) else Qualities.Unknown.value
        val url = s.str("hls").ifBlank { s.str("original") }
        link("Jennifer", url, if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO, h, q)
        for (x in j.optJSONArray("subtitles").items()) sub(x.str("language"), x.str("url"), h)
    }

    private suspend fun cinevu(t: Title, id: String, label: String) {
        val h = site("https://cinevu.icu")
        val j = json("$CINEVU/api/${t.path}?source=$id", h)
        val url = j.str("url")
        if (j.str("format") == "dash") {
            val best = Regex("<Representation\\b[^>]*>").findAll(text(url, h, 10L)).mapNotNull { r ->
                val w = Regex("\\bwidth=\"(\\d+)").find(r.value)?.groupValues?.get(1)?.toIntOrNull()
                val high = Regex("\\bheight=\"(\\d+)").find(r.value)?.groupValues?.get(1)?.toIntOrNull()
                if (w != null && high != null) WatchuuLinks.qualityClass(w, high) else null
            }.maxOrNull()
            link(label, url, ExtractorLinkType.DASH, h, best ?: Qualities.Unknown.value)
        } else {
            link(label, url, ExtractorLinkType.M3U8, h)
        }
        for (x in j.optJSONArray("subtitles").items()) sub(x.str("language_code"), x.str("url"), h)
    }

    /** Whole files, 1080p and 720p. */
    private suspend fun vidvault(t: Title) {
        val h = site(VIDVAULT)
        for (f in json("$VIDVAULT/api/${t.path}", h).optJSONArray("files").items()) {
            val lang = f.str("language").takeIf { it.isNotBlank() && !it.equals("English", true) }
            val label = listOfNotNull("VidVault", lang, f.str("size").ifBlank { null }).joinToString(" ")
            link(label, f.str("url"), ExtractorLinkType.VIDEO, h, quality(f.str("quality")))
        }
    }

    private suspend fun cyneva(t: Title) {
        val h = site("https://cyneva.space")
        val at = if (t.isMovie) "movie/${t.tmdb}?" else "tv/${t.tmdb}?season=${t.season}&episode=${t.episode}&"
        val j = json("$CYNEVA/api/v1/streams/${at}lang=en&mode=balanced", h)
        // only the ones the site checked itself, best first
        j.optJSONArray("sources").items()
            .filter { s -> s.str("contentCheck").let { it.isEmpty() || it == "ok" } }
            .sortedByDescending { it.optInt("resolution") }
            .take(4)
            .forEach { s ->
                val type = when (s.str("kind")) {
                    "hls" -> ExtractorLinkType.M3U8
                    "dash" -> ExtractorLinkType.DASH
                    else -> ExtractorLinkType.VIDEO
                }
                val label = s.str("serverName").replace(Regex("\\s*\\([^)]*\\)"), "").ifBlank { s.str("providerLabel") }
                link(label, resolve(CYNEVA, s.str("url")), type, h, s.optInt("resolution", Qualities.Unknown.value))
            }
        for (x in j.optJSONArray("subtitles").items()) sub(x.str("lang"), resolve(CYNEVA, x.str("url")), h)
    }

    private suspend fun braflix(t: Title) {
        val h = site(BRAFLIX)
        val r = json("$BRAFLIX/api/play/${t.path}?async=1&wait=1", h, 38L).optJSONObject("result") ?: return
        val file = r.optJSONObject("file") ?: return
        val type = if (file.str("playback") == "hls") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        val url = file.str("playlist").ifBlank { file.str("stream") }
        if (url.isBlank()) return
        link("Braflix", resolve(BRAFLIX, url), type, h, quality(r.optJSONObject("source")?.str("quality").orEmpty()))
    }

    private suspend fun vidprime(t: Title) {
        val h = site(VIDPRIME)
        val j = json("$VIDPRIME/api/vidora/v1/${t.path}?source=vjej", h + ("x-player-key" to VIDPRIME_KEY))
        for (s in j.optJSONArray("sources").items()) {
            val q = Regex("/(2160|1440|1080|720|480|360)/").find(s.str("url"))?.groupValues?.get(1)?.toIntOrNull()
            link("VidPrime", s.str("url"), ExtractorLinkType.M3U8, h, q ?: Qualities.Unknown.value)
        }
    }

    /** Cinezo's Hindi server. */
    private suspend fun sadie(t: Title) {
        val h = site(CINEZO)
        val at = if (t.isMovie) "movie?id=${t.tmdb}" else "tv?id=${t.tmdb}&season=${t.season}&episode=${t.episode}"
        val s = json("https://proxy1.flikhub.net/$at&mode=json&sources=sadie", h).optJSONObject("source") ?: return
        val best = s.optJSONArray("qualities").items()
            .filter { it.str("url").isNotBlank() }
            .maxByOrNull { quality(it.str("quality")) * 2 + (if (it.str("codec") == "h264") 1 else 0) }
        val pick = best ?: s
        val type = if (pick.str("type") == "hls") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        link("Sadie Hindi", pick.str("url"), type, h, quality(pick.str("quality")))
    }

    /** Only the ready-made addresses; the rest of its list is download pages. */
    private suspend fun hdhub(t: Title) {
        val imdb = imdbId(t) ?: return
        val at = if (t.isMovie) "movie/$imdb" else "series/$imdb:${t.season}:${t.episode}"
        val h = site(HDHUB)
        json("$HDHUB/stream/$at.json", h).optJSONArray("streams").items()
            .filter { it.str("url").startsWith("http") && !it.str("url").contains("/resolve/hdplay/") }
            .sortedByDescending { quality(it.str("name")) }
            .take(4)
            .forEach { s ->
                val url = s.str("url").replace("http://hdhub.", "https://hdhub.")
                val type = if (url.substringBefore("?").endsWith(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                val hindi = if (s.str("description").contains("Hindi", true)) " Hindi" else ""
                link("HdHub$hindi", url, type, h, quality(s.str("name")))
            }
    }

    /** movenerds.space: one call lists every server it found (CineJoy, VidRock, VidNest, VidZee...). */
    private suspend fun movenerds(t: Title) {
        val h = mapOf("Accept" to "application/json", "Referer" to "$MOVENERDS_SITE/", "Origin" to MOVENERDS_SITE, "User-Agent" to UA)
        val at = if (t.isMovie) "tmdbId=${t.tmdb}&type=movie" else "tmdbId=${t.tmdb}&type=tv&season=${t.season}&episode=${t.episode}"
        val j = json("$MOVENERDS/api/stream?$at", h, 30L)
        for (x in j.optJSONArray("subtitles").items().take(40)) {
            val label = x.str("label").ifBlank { x.str("language") }
            val lang = x.str("language")
            if (!label.startsWith("English", true) && !lang.startsWith("en", true)) continue
            sub(label, x.str("url"), h)
        }
        for (s in j.optJSONArray("primarySources").items().take(8)) {
            val url = s.str("url")
            if (!url.startsWith("http")) continue
            val up = HashMap<String, String>()
            s.optJSONObject("headers")?.let { hh -> for (k in hh.keys()) hh.str(k).takeIf { it.isNotBlank() }?.let { up[k] = it } }
            val send = if (url.contains("/api/proxy/") || up.isEmpty()) h else h + up
            val type = when (s.str("type")) {
                "hls" -> ExtractorLinkType.M3U8
                "dash" -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val q = if (s.optBoolean("is4K")) 2160 else quality(s.str("quality"))
            val name = s.str("providerName").ifBlank { s.str("name") }.replace(Regex("\\s*\\([^)]*\\)"), "").trim().take(28).ifBlank { "MovieNerds" }
            link("MovieNerds $name", url, type, send, q)
        }
    }

    // ------------------------------------------------------------------- anime

    private class Match(val anilist: Int, val episode: Int, val romaji: String)

    private suspend fun anime(t: Title) {
        val m = match(t) ?: throw IllegalStateException("no AniList match")
        Log.d(TAG, "anime ${t.path} -> AniList ${m.anilist} episode ${m.episode}")
        coroutineScope {
            val jobs = arrayListOf(async { server("AnimeGG") { animegg(m) } })
            for (kind in listOf("sub", "dub")) {
                jobs += async { server("Novus $kind") { novus(m, kind, "", "Novus") } }
                jobs += async { server("Novus 2 $kind") { novus(m, kind, "hd-2/", "Novus 2") } }
                jobs += async { server("MegaPlay $kind") { megaplay(m, kind) } }
            }
            jobs.awaitAll()
        }
    }

    private fun day(text: String): Long? = try {
        if (text.length < 10) null
        else SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(text.take(10))?.time
    } catch (_: Exception) {
        null
    }

    private fun startOf(m: JSONObject): Long? {
        val d = m.optJSONObject("startDate") ?: return null
        val year = d.optInt("year")
        if (year <= 0) return null
        return day(
            String.format(Locale.US, "%04d-%02d-%02d", year, d.optInt("month").coerceAtLeast(1), d.optInt("day").coerceAtLeast(1))
        )
    }

    private fun aired(e: JSONObject): Long? = day(e.str("airDate").ifBlank { e.str("airdate") })

    /**
     * AniList has one entry per season (or part of one) while TMDB numbers its own way, so the right entry
     * is the one with an episode that aired on the same day. Without a date it is matched by number.
     */
    private suspend fun match(t: Title): Match? {
        val query = "query(\$q:String){Page(perPage:25){media(search:\$q,type:ANIME)" +
            "{id format startDate{year month day} title{romaji}}}}"
        val body = JSONObject().put("query", query).put("variables", JSONObject().put("q", t.name)).toString()
        val answer = app.post(
            "https://graphql.anilist.co",
            headers = mapOf("Accept" to "application/json", "User-Agent" to UA),
            requestBody = body.toRequestBody("application/json".toMediaType()),
            timeout = 12L,
        ).text
        val list = JSONObject(answer).optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media").items()
        val date = day(t.date)
        fun romaji(m: JSONObject) = m.optJSONObject("title")?.str("romaji").orEmpty()

        if (t.isMovie) {
            val films = list.filter { it.str("format") == "MOVIE" }
            val film = if (date == null) films.firstOrNull()
            else films.mapNotNull { f -> startOf(f)?.let { f to abs(it - date) } }
                .filter { it.second < 400 * DAY }.minByOrNull { it.second }?.first
            return film?.let { Match(it.optInt("id"), 1, romaji(it)) }
        }

        val shows = list.filter { it.str("format") != "MOVIE" && it.str("format") != "MUSIC" }
            .filter { s -> date == null || (startOf(s) ?: Long.MAX_VALUE) <= date + 2 * DAY }
            .sortedWith(
                compareByDescending<JSONObject> { it.str("format") == "TV" }
                    .thenByDescending { if (date == null) 0L else startOf(it) ?: 0L }
            )
        for (s in shows.take(5)) {
            val eps = try {
                json("https://api.ani.zip/mappings?anilist_id=${s.optInt("id")}", mapOf("User-Agent" to UA), 12L)
                    .optJSONObject("episodes")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            val numbered = eps.keys().asSequence()
                .mapNotNull { k -> k.toIntOrNull()?.let { n -> eps.optJSONObject(k)?.let { n to it } } }.toList()
            fun same(e: JSONObject) = e.optInt("episodeNumber") == t.episode && e.optInt("seasonNumber") == t.season
            val hit = if (date == null) numbered.firstOrNull { same(it.second) } else {
                // several episodes can share a day, then the number decides
                val near = numbered.mapNotNull { p -> aired(p.second)?.let { p to abs(it - date) } }.filter { it.second <= DAY }
                near.firstOrNull { same(it.first.second) }?.first
                    ?: near.minByOrNull { it.second }?.let { closest ->
                        near.filter { it.second == closest.second }.map { it.first }.let { day ->
                            day.firstOrNull { it.first == t.episode || it.second.optInt("absoluteEpisodeNumber") == t.episode }
                                ?: day.first()
                        }
                    }
            }
            if (hit != null) return Match(s.optInt("id"), hit.first, romaji(s))
        }
        return null
    }

    private suspend fun novus(m: Match, kind: String, path: String, label: String) {
        val page = "$NOVUS/embed/${path}ani/${m.anilist}/${m.episode}/$kind?k=1"
        val h = site(NOVUS)
        val ask = Regex("[^\"'`\\s]*getSources\\?t=[^\"'`\\s]+").find(text(page, h))?.value ?: return
        val j = json(resolve(page, ask), h + ("X-Requested-With" to "XMLHttpRequest"))
        val file = j.optJSONArray("sources").items().firstOrNull()?.str("file").orEmpty()
        if (file.isBlank()) return
        link("$label ${title(kind)}", resolve(page, file), ExtractorLinkType.M3U8, h, fromAnime = true)
        tracks(j, page, h)
    }

    private suspend fun tracks(j: JSONObject, base: String, h: Map<String, String>) {
        for (x in j.optJSONArray("tracks").items()) {
            val kind = x.str("kind")
            if (kind.isNotEmpty() && kind != "captions" && kind != "subtitles") continue
            if (x.str("file").isNotBlank()) sub(x.str("label"), resolve(base, x.str("file")), h)
        }
    }

    private suspend fun megaplay(m: Match, kind: String) {
        val h = site(MEGAPLAY)
        val page = text("$MEGAPLAY/stream/ani/${m.anilist}/${m.episode}/$kind", h)
        val id = Regex("data-id=[\"'](\\d+)").find(page)?.groupValues?.get(1) ?: return
        val j = json("$MEGAPLAY/stream/getSources?id=$id", h + ("X-Requested-With" to "XMLHttpRequest"))
        var file = when (val s = j.opt("sources")) {
            is JSONArray -> s.items().firstOrNull()?.str("file").orEmpty()
            is JSONObject -> s.str("file")
            null -> ""
            else -> ""
        }
        if (!file.startsWith("http") && j.str("enc").isNotBlank()) {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(MEGA_KEY, "AES"), IvParameterSpec(MEGA_IV))
            val b64 = j.str("enc").replace('-', '+').replace('_', '/').let { it.padEnd((it.length + 3) / 4 * 4, '=') }
            file = JSONObject(String(cipher.doFinal(Base64.decode(b64, Base64.DEFAULT)), Charsets.UTF_8)).str("file")
        }
        if (!file.startsWith("http")) return
        if (file.contains("/master.m3u8") && !Regex("[?&]t=").containsMatchIn(file)) {
            file += (if (file.contains("?")) "&" else "?") + "t=$kind"
        }
        link("MegaPlay ${title(kind)}", sign(file), ExtractorLinkType.M3U8, h, fromAnime = true)
        tracks(j, MEGAPLAY, h)
    }

    /** The player adds an "expiry|path" token to its playlist address. */
    private fun sign(url: String): String {
        if (url.contains("token=")) return url
        val m = Regex("(?i)/([a-f0-9]{32})/([a-f0-9]{32})/").find(url) ?: return url
        val payload = ("${System.currentTimeMillis() / 1000 + 90}|" +
            "${m.groupValues[1].lowercase()}/${m.groupValues[2].lowercase()}").toByteArray()
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(MEGA_TOKEN.toByteArray(), "HmacSHA256")) }
        val flags = Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE
        val token = Base64.encodeToString(payload, flags) + "." + Base64.encodeToString(mac.doFinal(payload), flags)
        return url + (if (url.contains("?")) "&" else "?") + "token=$token"
    }

    private suspend fun animegg(m: Match) {
        fun plain(s: String) = s.lowercase().replace(Regex("&#?\\w+;"), "").replace(Regex("[^a-z0-9]"), "")
        val h = mapOf("Referer" to "$ANIMEGG/", "User-Agent" to UA)
        val results = text("$ANIMEGG/search/?q=${URLEncoder.encode(m.romaji, "UTF-8")}", h)
        val series = Regex("href=\"/series/([^\"]+)\".*?<h2>(.*?)</h2>", RegexOption.DOT_MATCHES_ALL).findAll(results)
            .firstOrNull { plain(it.groupValues[2]) == plain(m.romaji) }?.groupValues?.get(1) ?: return
        val page = text("$ANIMEGG/$series-episode-${m.episode}", h)
        for (tab in Regex("<a[^>]+data-id=['\"](\\d+)[^>]+data-version=\"(\\w+)").findAll(page)) {
            val kind = if (tab.groupValues[2].startsWith("dub")) "Dub" else "Sub"
            val embed = text("$ANIMEGG/embed/${tab.groupValues[1]}", h)
            for (f in Regex("file:\\s*\"([^\"]+)\",\\s*label:\\s*\"([^\"]+)").findAll(embed)) {
                link("AnimeGG $kind", resolve(ANIMEGG, f.groupValues[1]), ExtractorLinkType.VIDEO, h, quality(f.groupValues[2]), true)
            }
        }
    }
}
