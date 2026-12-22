package com.watchuu.cyneva

import android.util.Log
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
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
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Cyneva (cyneva.space) - movies, TV and anime catalogue with its own multi-provider HLS streams.
 *
 * API (https://api.cyneva.space):
 *  - /api/v1/catalog/home | movies | tv | anime | genres | trending | discover | collection/{id}
 *  - /api/v1/search?q=&page=&type=multi
 *  - /api/v1/titles/{movie|tv}/{id} and /api/v1/titles/tv/{id}/season/{n}
 *  - /api/v1/streams/{type}/{id}?season=&episode=&lang=&mode=  (sources + subtitles)
 *  - /api/v1/proxy/hls/... and /api/v1/proxy/subtitle?... (signed playback proxies)
 */
class CynevaProvider : MainAPI() {
    companion object {
        private const val TAG = "Cyneva"
        const val SITE = "https://cyneva.space"
        const val API = "https://api.cyneva.space"
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val MAX_SEASONS = 30
        private const val MAX_EPISODES = 1500
    }

    override var mainUrl = SITE
    override var name = "Cyneva"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "home|top10Movies" to "Top 10 Movies",
        "home|top10Tv" to "Top 10 TV Shows",
        "home|trending" to "Trending",
        "home|inTheaters" to "In Theaters",
        "home|airingThisWeek" to "Airing This Week",
        "home|comingSoon" to "Coming Soon",
        "home|popularMovies" to "Popular Movies",
        "home|topRatedMovies" to "Top Rated Movies",
        "home|popularTv" to "Popular TV Shows",
        "home|topRatedTv" to "Top Rated TV Shows",
        "discover|movie|popularity.desc" to "Discover Movies",
        "discover|tv|popularity.desc" to "Discover TV Shows",
    )

    private fun dbg(msg: String) {
        if (CynevaSettings.debugLog) {
            Log.d(TAG, msg)
            CynevaSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- http

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    private suspend fun apiGet(path: String): JSONObject {
        val res = app.get("$API$path", headers = headers(), timeout = 40L)
        if (res.code !in 200..299) throw ErrorLoadingException("Cyneva API ${res.code}: $path")
        return JSONObject(res.text)
    }

    // ---------------------------------------------------------------- parsing

    private fun item(o: JSONObject): SearchResponse? {
        val id = o.optInt("id", 0).takeIf { it > 0 } ?: return null
        val type = o.optString("mediaType").ifBlank { "movie" }
        val title = o.optString("title").trim().ifBlank { return null }
        val url = "$SITE/$type/$id"
        val poster = o.optString("posterUrl").ifBlank { null }
        val year = o.optInt("year", 0).takeIf { it > 0 }
        return if (type == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun items(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = ArrayList<SearchResponse>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { item(it)?.let(out::add) }
        return out
    }

    private fun tagsOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val genres = o.optJSONArray("genres") ?: return out
        for (i in 0 until genres.length()) {
            genres.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
        }
        return out
    }

    // ---------------------------------------------------------------- home cache

    @Volatile
    private var homeData: JSONObject? = null

    private suspend fun home(): JSONObject {
        homeData?.let { return it }
        val j = apiGet("/api/v1/catalog/home")
        homeData = j
        return j
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        var list = emptyList<SearchResponse>()
        var hasNext = false
        try {
            when (parts[0]) {
                "home" -> {
                    val rails = home().optJSONObject("rails")
                    list = items(rails?.optJSONArray(parts.getOrElse(1) { "" }))
                }

                "discover" -> {
                    val type = parts.getOrElse(1) { "movie" }
                    val sort = parts.getOrElse(2) { "popularity.desc" }
                    val json = apiGet("/api/v1/catalog/discover?type=$type&page=$page&sortBy=$sort")
                    list = items(json.optJSONArray("results"))
                    hasNext = page < json.optInt("totalPages", 0)
                }
            }
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${list.size} (hasNext=$hasNext)")
        return newHomePageResponse(request.name, list, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        try {
            var page = 1
            var pages = 1
            while (page <= 2 && page <= pages) {
                val json = apiGet("/api/v1/search?q=${URLEncoder.encode(q, "UTF-8")}&page=$page&type=multi")
                items(json.optJSONArray("results")).forEach { out[it.url] = it }
                pages = json.optInt("totalPages", 1)
                page++
            }
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
        }
        dbg("search '$q' -> ${out.size}")
        return out.values.toList()
    }

    // ---------------------------------------------------------------- details

    private fun idFromUrl(url: String): Pair<String, Int>? {
        val rest = url.substringAfter("$SITE/", url).substringBefore("?").trim('/')
        val type = rest.substringBefore("/").ifBlank { return null }
        val id = rest.substringAfter("/", "").substringBefore("+").toIntOrNull() ?: return null
        return type to id
    }

    private fun isAnime(t: JSONObject): Boolean {
        if (t.optString("originalLanguage") != "ja") return false
        val genres = t.optJSONArray("genres") ?: return false
        for (i in 0 until genres.length()) {
            val n = genres.optJSONObject(i)?.optString("name").orEmpty()
            if (n.equals("Animation", true)) return true
        }
        return false
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val (type, id) = idFromUrl(url) ?: return null
        dbg("load $type/$id")
        val t = apiGet("/api/v1/titles/$type/$id")
        val title = t.optString("title").trim().ifBlank { return null }
        val anime = isAnime(t)
        val poster = t.optString("posterUrl").ifBlank { null }
        val backdrop = t.optString("backdropUrl").ifBlank { null }
        val plot = t.optString("overview").ifBlank { null }
        val tags = tagsOf(t)
        val year = t.optInt("year", 0).takeIf { it > 0 }
        val rating = t.optDouble("rating", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val actors = ArrayList<ActorData>()
        val cast = t.optJSONArray("cast")
        if (cast != null) {
            for (i in 0 until cast.length()) {
                val c = cast.optJSONObject(i) ?: continue
                val an = c.optString("name").trim().ifBlank { continue }
                actors.add(ActorData(Actor(an, c.optString("profileUrl").ifBlank { null })))
            }
        }
        val recommendations = items(t.optJSONArray("recommendations"))

        if (type != "tv") {
            return newMovieLoadResponse(title, url, if (anime) TvType.AnimeMovie else TvType.Movie, "movie|$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.tags = tags
                this.year = year
                this.score = rating
                this.actors = actors
                this.recommendations = recommendations.ifEmpty { null }
                this.duration = t.optInt("runtime", 0).takeIf { it > 0 }
            }
        }

        val episodes = ArrayList<Episode>()
        val seasons = ArrayList<Int>()
        val seasonArr = t.optJSONArray("seasons")
        if (seasonArr != null) {
            for (i in 0 until seasonArr.length()) {
                val n = seasonArr.optJSONObject(i)?.optInt("seasonNumber", 0) ?: 0
                if (n > 0 && !seasons.contains(n)) seasons.add(n)
            }
        }
        if (seasons.isEmpty()) seasons.add(1)
        dbg("tv $id seasons=${seasons.size}")

        for (chunk in seasons.take(MAX_SEASONS).chunked(4)) {
            val fetched = coroutineScope {
                chunk.map { sn ->
                    async {
                        sn to try {
                            apiGet("/api/v1/titles/tv/$id/season/$sn")
                        } catch (e: Throwable) {
                            dbg("season $sn failed: ${e.message}")
                            null
                        }
                    }
                }.awaitAll()
            }
            for ((sn, seasonJson) in fetched) {
                if (seasonJson == null) continue
                val eps = seasonJson.optJSONArray("episodes") ?: continue
                for (i in 0 until eps.length()) {
                    if (episodes.size >= MAX_EPISODES) break
                    val e = eps.optJSONObject(i) ?: continue
                    val no = e.optInt("episodeNumber", i + 1)
                    val ep = newEpisode("tv|$id|$sn|$no", fix = false)
                    ep.name = e.optString("name").trim().ifBlank { "Episode $no" }
                    ep.season = sn
                    ep.episode = no
                    ep.posterUrl = e.optString("stillUrl").ifBlank { poster }
                    ep.description = e.optString("overview").ifBlank { null }
                    ep.runTime = (e.optInt("runtime", 0) * 60).takeIf { it > 0 }
                    ep.addDate(e.optString("airDate").ifBlank { null })
                    episodes.add(ep)
                }
            }
        }
        dbg("tv $id episodes=${episodes.size}")

        return newTvSeriesLoadResponse(title, url, if (anime) TvType.Anime else TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.tags = tags
            this.year = year
            this.score = rating
            this.actors = actors
            this.recommendations = recommendations.ifEmpty { null }
        }
    }

    // ---------------------------------------------------------------- playback

    private fun qualityOf(res: Int): Int = when {
        res >= 2160 -> Qualities.P2160.value
        res >= 1440 -> Qualities.P1440.value
        res >= 1080 -> Qualities.P1080.value
        res >= 720 -> Qualities.P720.value
        res >= 480 -> Qualities.P480.value
        res >= 360 -> Qualities.P360.value
        res >= 240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }

    private suspend fun emitLink(
        url: String,
        quality: Int,
        label: String,
        type: ExtractorLinkType,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback.invoke(
            newExtractorLink(name, label, url, type) {
                this.quality = quality
                this.referer = "$SITE/"
                this.headers = mapOf(
                    "Referer" to "$SITE/",
                    "User-Agent" to BROWSER_UA,
                )
            }
        )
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
        val parts = data.split("|")
        val type = parts.getOrNull(0) ?: return false
        val id = parts.getOrNull(1)?.toIntOrNull() ?: return false
        val season = parts.getOrNull(2)
        val episode = parts.getOrNull(3)
        dbg("loadLinks $type/$id s=$season e=$episode")

        val params = if (type == "tv" && season != null && episode != null)
            "?season=$season&episode=$episode&lang=en&mode=balanced"
        else "?lang=en&mode=balanced"
        val json = apiGet("/api/v1/streams/$type/$id$params")
        return emitStreams(json, subtitleCallback, callback)
    }

    private suspend fun emitStreams(
        json: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var emitted = 0
        val seen = HashSet<String>()

        val subs = json.optJSONArray("subtitles") ?: JSONArray()
        for (i in 0 until subs.length()) {
            val s = subs.optJSONObject(i) ?: continue
            val raw = s.optString("url")
            if (raw.isBlank()) continue
            val full = if (raw.startsWith("http")) raw else "$API$raw"
            val label = s.optString("label").ifBlank { s.optString("lang") }.ifBlank { "Unknown" }
            subtitleCallback.invoke(newSubtitleFile(label, full))
        }

        val sources = json.optJSONArray("sources") ?: JSONArray()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val raw = s.optString("url")
            if (raw.isBlank()) continue
            val full = if (raw.startsWith("http")) raw else "$API$raw"
            if (!seen.add(full)) continue
            val kind = s.optString("kind").lowercase()
            val type = if (kind == "hls" || raw.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            val label = listOf(
                s.optString("providerLabel"),
                s.optString("serverName"),
            ).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { name }
            emitLink(full, qualityOf(s.optInt("resolution", 0)), label, type, callback)
            emitted++
        }
        dbg("emitted $emitted source(s)")
        return emitted > 0
    }
}
