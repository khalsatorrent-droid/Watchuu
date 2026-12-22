package com.watchuu.reezn

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reezn (reezntvapp.com) - movies, TV shows and anime.
 *
 * The app is a TMDB front end: its catalogue, search and details come straight from TMDB
 * (the key below is the one the app's native library uses), and playback is delegated to a
 * list of embed servers. The servers that answer without a browser are resolved directly
 * in ReeznSources; the rest are handed to Cloudstream's extractors.
 *
 * mainUrl is only the app's public site, used as referer and for search result urls.
 */
class ReeznProvider : MainAPI() {
    override var mainUrl = "https://reezntvapp.com"
    override var name = "Reezn"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdbApi = "https://api.tmdb.org/3"
    private val tmdbKey = "1564e27732e1777fd183acac9df091e2"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val cf by lazy { CloudflareKiller() }

    override val mainPage = mainPageOf(
        "movie/now_playing" to "In Cinemas",
        "movie/popular" to "Popular Movies",
        "movie/top_rated" to "Top Rated Movies",
        "movie/upcoming" to "Upcoming",
        "tv/airing_today" to "Airing Today",
        "tv/popular" to "Popular TV Shows",
        "tv/top_rated" to "Top Rated TV",
        "trending/all/week" to "Trending This Week",
    )

    private fun dbg(message: String) = ReeznSettings.log(message)

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "application/json",
    )

    private suspend fun tmdbGet(path: String, page: Int? = null): String {
        val sep = if (path.contains('?')) "&" else "?"
        var url = "$tmdbApi/$path${sep}api_key=$tmdbKey&language=en-US"
        if (page != null) url += "&page=$page"
        dbg("TMDB GET $path page=${page ?: 1}")
        return try {
            val res = app.get(
                url,
                headers = headers(),
                interceptor = if (ReeznSettings.useCloudflare) cf else null,
                timeout = 25L,
            ).text
            dbg("TMDB GET $path -> ${res.length} chars")
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            dbg("TMDB GET $path failed: ${e.message}")
            ""
        }
    }

    private fun poster(path: String?): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchList(tmdbGet(request.data, page), request.data)
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isBlank()) return emptyList()
        return fetchList(tmdbGet("search/multi?query=$q", 1), "")
    }

    private fun fetchList(body: String, path: String): List<SearchResponse> {
        val results = try {
            JSONObject(body).optJSONArray("results")
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val out = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val media = o.optString("media_type").ifBlank {
                if (path.startsWith("tv")) "tv" else "movie"
            }
            if (media == "person") continue
            val id = o.optInt("id", 0)
            if (id == 0) continue
            if (media == "tv") {
                val title = o.optString("name").ifBlank { o.optString("original_name") }
                if (title.isBlank()) continue
                out.add(
                    newTvSeriesSearchResponse(title, "$mainUrl/tv/$id", TvType.TvSeries) {
                        this.posterUrl = poster(o.optString("poster_path"))
                    }
                )
            } else {
                val title = o.optString("title").ifBlank { o.optString("original_title") }
                if (title.isBlank()) continue
                out.add(
                    newMovieSearchResponse(title, "$mainUrl/movie/$id", TvType.Movie) {
                        this.posterUrl = poster(o.optString("poster_path"))
                    }
                )
            }
        }
        return out
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val isTv = url.contains("/tv/")
        val type = if (isTv) "tv" else "movie"
        val id = url.substringAfterLast('/').substringBefore('?').filter { it.isDigit() }
        if (id.isBlank()) return null

        val body = tmdbGet("$type/$id?append_to_response=credits,external_ids")
        if (body.isBlank()) return null
        val o = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }

        val title = o.optString("title").ifBlank { o.optString("name") }
            .ifBlank { o.optString("original_title") }.ifBlank { "Unknown" }
        val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4)
        val imdb = o.optJSONObject("external_ids")?.optString("imdb_id").orEmpty()
            .ifBlank { o.optString("imdb_id") }
        val originalLanguage = o.optString("original_language").ifBlank { "en" }
        val plot = o.optString("overview").ifBlank { null }

        val tags = ArrayList<String>()
        o.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) {
                g.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
            }
        }

        fun payload(season: Int?, episode: Int?): String = JSONObject().apply {
            put("type", type)
            put("id", id)
            put("title", title)
            put("year", year)
            put("imdb", imdb)
            put("ol", originalLanguage)
            if (season != null) {
                put("s", season)
                put("e", episode ?: 1)
            }
        }.toString()

        if (!isTv) {
            return newMovieLoadResponse(title, url, TvType.Movie, payload(null, null)) {
                this.posterUrl = poster(o.optString("poster_path"))
                addImdbId(imdb?.takeIf { it.startsWith("tt") })
                this.backgroundPosterUrl = poster(o.optString("backdrop_path"))
                this.plot = plot
                this.year = year.toIntOrNull()
                this.tags = tags
            }
        }

        val episodes = ArrayList<Episode>()
        o.optJSONArray("seasons")?.let { seasons ->
            var fetched = 0
            for (i in 0 until seasons.length()) {
                val season = seasons.optJSONObject(i) ?: continue
                val number = season.optInt("season_number", 0)
                if (number <= 0 || season.optInt("episode_count", 0) <= 0) continue
                if (fetched >= 15) break
                val seasonBody = tmdbGet("tv/$id/season/$number")
                if (seasonBody.isBlank()) continue
                fetched++
                val list = try {
                    JSONObject(seasonBody).optJSONArray("episodes")
                } catch (_: Exception) {
                    null
                } ?: continue
                for (e in 0 until list.length()) {
                    val ep = list.optJSONObject(e) ?: continue
                    val epNumber = ep.optInt("episode_number", 0)
                    if (epNumber <= 0) continue
                    episodes.add(
                        newEpisode(payload(number, epNumber)) {
                            this.name = ep.optString("name").ifBlank { "Episode $epNumber" }
                            this.season = number
                            this.episode = epNumber
                            this.posterUrl = poster(ep.optString("still_path"))
                            this.description = ep.optString("overview").ifBlank { null }
                        }
                    )
                }
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster(o.optString("poster_path"))
            addImdbId(imdb?.takeIf { it.startsWith("tt") })
            this.backgroundPosterUrl = poster(o.optString("backdrop_path"))
            this.plot = plot
            this.year = year.toIntOrNull()
            this.tags = tags
        }
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val o = try {
            JSONObject(data)
        } catch (_: Exception) {
            return false
        }
        val id = o.optString("id")
        if (id.isBlank()) return false
        val type = o.optString("type", "movie")
        val isMovie = type == "movie"
        val season = if (isMovie) null else o.optInt("s", 1)
        val episode = if (isMovie) null else o.optInt("e", 1)

        return ReeznSources.resolveAll(
            tmdbId = id,
            isMovie = isMovie,
            season = season,
            episode = episode,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
