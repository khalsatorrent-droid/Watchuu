package com.watchuu.ramenflix

import android.util.Base64
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ramenflix (ramenflix.com) - anime streaming, with the site's adult anime included.
 *
 * API (https://animeapi.ramenflix.com):
 *   GET /api/home                      -> every home row (trending, latest, genres, ...)
 *   GET /api/anime?title=Q             -> search (the whole result list in one answer)
 *   GET /api/anime?genre=G             -> a genre (again the whole list)
 *   GET /api/anime?id=ID               -> one title's details
 *   GET /api/video/ID                  -> every episode of a title
 *   GET /api/video/ID/EP               -> one episode with its embed urls
 *
 * Playback: the site embeds MegaPlay (/stream/s-2/<id>/sub|dub), which answers
 * /stream/getSources with an AES-CBC encrypted HLS url (plus subtitles). The url is decrypted,
 * signed with the CDN token the player would add, and handed to ExoPlayer.
 */
class RamenflixProvider : MainAPI() {
    companion object {
        const val SITE = RamenflixBrowser.SITE
        const val API = "https://animeapi.ramenflix.com"
        private const val MEGAPLAY = "https://megaplay.buzz"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // the MegaPlay player's own keys (they ship in its public javascript)
        private val SOURCE_KEY = ByteArray(32).also { k -> "i?LMTAx0Q6,:}50U".toByteArray().copyInto(k) }
        private val SOURCE_IV = "W0;27ToaUpl_P%'c".toByteArray()
        private const val CDN_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"

        private const val PER_PAGE = 30
        private const val CACHE_MS = 10 * 60_000L
    }

    override var mainUrl = SITE
    override var name = "Ramenflix"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.NSFW)

    override val mainPage = mainPageOf(
        "home:spotlights" to "Spotlight",
        "home:trending" to "Trending Now",
        "home:mostPopular" to "Most Popular",
        "home:topAiring" to "Top Airing",
        "home:latestEpisode" to "Latest Episodes",
        "home:recentlyAdded" to "Recently Added",
        "home:topUpcoming" to "Top Upcoming",
        "genre:Action" to "Action",
        "genre:Romance" to "Romance",
        "genre:Comedy" to "Comedy",
        "genre:Fantasy" to "Fantasy",
        "genre:Ecchi" to "Ecchi",
        "genre:Hentai" to "Hentai (18+)",
    )

    // ------------------------------------------------------------------ http

    private suspend fun apiGet(url: String): String = RamenflixBrowser.get(url, referer = "$SITE/")

    @Volatile
    private var homeCache: Pair<Long, JSONObject>? = null
    private val genreCache = ConcurrentHashMap<String, Pair<Long, List<SearchResponse>>>()

    private suspend fun homeJson(): JSONObject {
        homeCache?.let { (time, cached) -> if (System.currentTimeMillis() - time < CACHE_MS) return cached }
        val fresh = JSONObject(apiGet("$API/api/home"))
        homeCache = System.currentTimeMillis() to fresh
        return fresh
    }

    private suspend fun genreItems(genre: String): List<SearchResponse> {
        val now = System.currentTimeMillis()
        genreCache[genre]?.let { (time, cached) -> if (now - time < CACHE_MS) return cached }
        val fresh = items(JSONObject(apiGet("$API/api/anime?genre=${enc(genre)}")).optJSONArray("data"))
        genreCache[genre] = now to fresh
        return fresh
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    // ------------------------------------------------------------------ parsing

    private fun JSONObject.str(key: String): String =
        optString(key).let { if (it.equals("null", true)) "" else it.trim() }

    private fun JSONArray?.strings(): List<String> {
        val arr = this ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }

    private fun isAdult(o: JSONObject): Boolean {
        val genres = o.optJSONObject("terms_by_type")?.optJSONArray("genre")?.strings().orEmpty()
        if (genres.any { it.equals("Hentai", true) }) return true
        return o.str("rating").equals("Rx", true)
    }

    private fun isMovieType(o: JSONObject): Boolean {
        val type = o.str("type")
        if (type.equals("Movie", true) || type.equals("Movie Special", true)) return true
        // detail answers have no top-level type - it sits in terms_by_type
        val kinds = o.optJSONObject("terms_by_type")?.optJSONArray("type")?.strings().orEmpty()
        return kinds.any { it.equals("Movie", true) }
    }

    private fun itemToSearch(o: JSONObject): SearchResponse? {
        val id = o.str("id")
        if (id.isBlank()) return null
        val title = o.str("title").ifBlank { o.str("name") }
        if (title.isBlank()) return null
        val poster = o.str("poster").ifBlank { o.str("image") }.ifBlank { null }
        val year = o.optInt("year", 0).takeIf { it > 0 }
        val adult = isAdult(o)
        val url = "$SITE/watch/$id"
        return if (isMovieType(o)) {
            newMovieSearchResponse(title, url, if (adult) TvType.NSFW else TvType.AnimeMovie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, url, if (adult) TvType.NSFW else TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun items(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = itemToSearch(o) ?: continue
            out[entry.url] = entry
        }
        return out.values.toList()
    }

    // ------------------------------------------------------------------ catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val kind = request.data.substringBefore(":")
        val value = request.data.substringAfter(":", "")

        if (kind == "genre" && value.equals("Hentai", true) && !RamenflixSettings.showAdultRows) {
            return newHomePageResponse(request.name, emptyList(), false)
        }

        val all = try {
            when (kind) {
                "home" -> items(homeJson().optJSONObject("results")?.optJSONArray(value))
                "genre" -> genreItems(value)
                else -> emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }

        if (kind == "home") return newHomePageResponse(request.name, all, false)

        val from = (page - 1) * PER_PAGE
        val slice = all.drop(from).take(PER_PAGE)
        return newHomePageResponse(request.name, slice, all.size > page * PER_PAGE)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            items(JSONObject(apiGet("$API/api/anime?title=${enc(q)}")).optJSONArray("data"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------ details

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast("/").substringBefore("?").trim()
        if (id.isBlank()) return null

        val detail = JSONObject(apiGet("$API/api/anime?id=$id")).optJSONArray("data")?.optJSONObject(0)
            ?: return null
        val title = detail.str("title").ifBlank { detail.str("name") }
        if (title.isBlank()) return null

        val adult = isAdult(detail)
        val poster = detail.str("poster").ifBlank { detail.str("image") }.ifBlank { null }
        val banner = detail.str("background_image").ifBlank { detail.str("banner") }.ifBlank { null }
        val plot = detail.str("description").ifBlank { null }
        val genres = detail.optJSONObject("terms_by_type")?.optJSONArray("genre")?.strings().orEmpty()
        val year = detail.optInt("year", 0).takeIf { it > 0 }
        val score = detail.str("score").toDoubleOrNull()?.takeIf { it > 0 }?.let { Score.from10(it) }

        val episodes = ArrayList<Episode>()
        val video = try {
            JSONObject(apiGet("$API/api/video/$id"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val eps = video?.optJSONArray("episodes")
        if (eps != null) {
            for (i in 0 until eps.length()) {
                val e = eps.optJSONObject(i) ?: continue
                val epId = e.str("id").ifBlank { continue }
                val no = e.optInt("number", i + 1).takeIf { it > 0 } ?: (i + 1)
                val ep = newEpisode("$id/$epId", fix = false)
                ep.name = e.str("title").ifBlank { "Episode $no" }
                ep.episode = no
                ep.season = 1
                episodes.add(ep)
            }
        }
        episodes.sortBy { it.episode ?: 0 }

        if (isMovieType(detail) && episodes.size <= 1) {
            val data = episodes.firstOrNull()?.data ?: "$id/"
            return newMovieLoadResponse(title, url, if (adult) TvType.NSFW else TvType.AnimeMovie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = banner
                this.plot = plot
                this.tags = genres.ifEmpty { null }
                this.year = year
                this.score = score
            }
        }

        return newTvSeriesLoadResponse(title, url, if (adult) TvType.NSFW else TvType.Anime, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner
            this.plot = plot
            this.tags = genres.ifEmpty { null }
            this.year = year
            this.score = score
        }
    }

    // ------------------------------------------------------------------ playback

    private fun b64UrlNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

    private fun b64UrlDecode(value: String): ByteArray {
        val normalized = value.trim().replace('-', '+').replace('_', '/')
        val padded = normalized.padEnd(4 * ((normalized.length + 3) / 4), '=')
        return Base64.decode(padded, Base64.DEFAULT)
    }

    private fun aesCbcDecrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(SOURCE_KEY, "AES"), IvParameterSpec(SOURCE_IV))
        return cipher.doFinal(data)
    }

    private fun hmacSha256(message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CDN_TOKEN_SECRET.toByteArray(), "HmacSHA256"))
        return mac.doFinal(message)
    }

    /** The player adds an expiry|path token to the HLS url - do the same. */
    private fun signCdnUrl(url: String): String {
        if (url.contains("token=")) return url
        val match = Regex("(?i)/([a-f0-9]{32})/([a-f0-9]{32})/").find(url) ?: return url
        val payload = "${System.currentTimeMillis() / 1000 + 90}|" +
            "${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
        val bytes = payload.toByteArray()
        val token = b64UrlNoPad(bytes) + "." + b64UrlNoPad(hmacSha256(bytes))
        val base = url.replace(Regex("([?&])token=[^&]*&?"), "$1").trimEnd('?', '&')
        return base + (if (base.contains("?")) "&" else "?") + "token=$token"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val report = StringBuilder()
        val parts = data.split("/")
        val animeId = parts.getOrNull(0)?.trim().orEmpty()
        val epId = parts.getOrNull(1)?.trim().orEmpty()
        if (animeId.isBlank()) {
            report.append("bad episode data: '$data'")
            RamenflixSettings.lastLinkReport = report.toString()
            return false
        }

        val episode = try {
            if (epId.isNotBlank()) {
                JSONObject(apiGet("$API/api/video/$animeId/$epId"))
            } else {
                JSONObject(apiGet("$API/api/video/$animeId")).optJSONArray("episodes")?.optJSONObject(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            report.append("episode request failed: ${e.message}; ")
            null
        }
        if (episode == null) {
            report.append("no episode payload for $animeId/$epId")
            RamenflixSettings.lastLinkReport = report.toString()
            return false
        }

        val embed = episode.optJSONObject("embed_url")
        var emitted = 0
        for ((kind, label) in listOf("sub" to "Sub", "dub" to "Dub")) {
            val embedUrl = embed?.str(kind).orEmpty()
            if (embedUrl.isBlank()) continue
            emitted += resolveEmbed(embedUrl, kind, label, subtitleCallback, callback, report)
        }

        if (emitted == 0) report.append("no playable source found; ")
        RamenflixSettings.lastLinkReport = report.toString()
        return emitted > 0
    }

    private suspend fun resolveEmbed(
        embedUrl: String,
        kind: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        report: StringBuilder,
    ): Int {
        return try {
            val page = app.get(
                embedUrl,
                headers = mapOf("User-Agent" to UA, "Referer" to "$SITE/"),
                timeout = 30L,
            ).text
            val dataId = Regex("""data-id=["'](\d+)["']""").find(page)?.groupValues?.get(1)
            if (dataId == null) {
                report.append("$label: no player id on the embed page; ")
                return 0
            }

            val sources = app.get(
                "$MEGAPLAY/stream/getSources?id=$dataId&platform=OTHER&st=other",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to embedUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                ),
                timeout = 30L,
            ).text
            val json = JSONObject(sources)

            // subtitles come even when the video url is encrypted
            val tracks = json.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(i) ?: continue
                    val trackKind = track.str("kind").lowercase()
                    if (trackKind.isNotEmpty() && trackKind != "captions" && trackKind != "subtitles") continue
                    val file = track.str("file").ifBlank { track.str("url") }
                    if (!file.startsWith("http")) continue
                    subtitleCallback.invoke(newSubtitleFile(track.str("label").ifBlank { "Subtitle" }, file))
                }
            }

            var file: String? = null
            when (val src = json.opt("sources")) {
                is JSONArray -> for (i in 0 until src.length()) {
                    val u = src.optJSONObject(i)?.str("file").orEmpty()
                    if (u.startsWith("http")) { file = u; break }
                }
                is JSONObject -> file = src.str("file").takeIf { it.startsWith("http") }
            }
            if (file == null) file = json.str("file").takeIf { it.startsWith("http") }
            if (file == null && json.str("enc").isNotBlank()) {
                val text = try {
                    String(aesCbcDecrypt(b64UrlDecode(json.str("enc"))), Charsets.UTF_8)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (text != null) {
                    file = try {
                        JSONObject(text).str("file").takeIf { it.startsWith("http") }
                    } catch (_: Throwable) {
                        Regex(""""file"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                    }
                }
            }
            if (file == null) {
                report.append("$label: no video url in the player answer; ")
                return 0
            }

            var url = file!!
            if (url.contains("/master.m3u8") && !Regex("[?&]t=").containsMatchIn(url)) {
                url += (if (url.contains("?")) "&" else "?") + "t=" + kind
            }
            url = signCdnUrl(url)

            callback.invoke(
                newExtractorLink(name, "$name $label", url, ExtractorLinkType.M3U8) {
                    this.referer = "$MEGAPLAY/"
                    this.headers = mapOf(
                        "Referer" to "$MEGAPLAY/",
                        "Origin" to MEGAPLAY,
                        "User-Agent" to UA,
                    )
                }
            )
            report.append("$label: ok ($dataId); ")
            1
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            report.append("$label failed: ${e.message}; ")
            0
        }
    }
}
