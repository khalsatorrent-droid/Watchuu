package com.watchuu.pressplayz

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * PressPlayZ (pressplayz.top) - movies and TV shows.
 *
 * The site is a TMDB front end that plays every title through a few embed servers. Those
 * servers only answer their own page, so it is opened in a hidden WebView and the playlist
 * request is caught.
 */
class PressPlayZProvider : MainAPI() {
    override var mainUrl = "https://pressplayz.top"
    override var name = "PressPlayZ"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApi = "https://api.tmdb.org/3"
    private val tmdbKey = "1564e27732e1777fd183acac9df091e2"

    override val mainPage = mainPageOf(
        "trending/movie/week" to "Trending Movies",
        "trending/tv/week" to "Trending TV Shows",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "movie/top_rated" to "Top Rated Movies",
        "tv/top_rated" to "Top Rated TV Shows",
        "discover/movie?with_genres=28" to "Action",
        "discover/movie?with_genres=35" to "Comedy",
        "discover/movie?with_genres=27" to "Horror",
    )

    private suspend fun tmdb(path: String): JSONObject {
        val sep = if (path.contains('?')) "&" else "?"
        return JSONObject(app.get("$tmdbApi/$path${sep}api_key=$tmdbKey&language=en-US", timeout = 25L).text)
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

    private fun image(path: String?, size: String = "w500"): String? =
        path?.let { "https://image.tmdb.org/t/p/$size$it" }

    // ---------------------------------------------------------------- catalogue

    private fun toCard(o: JSONObject, fallback: String): SearchResponse? {
        val id = o.optInt("id").takeIf { it > 0 } ?: return null
        val poster = image(o.str("poster_path"))
        return when (o.str("media_type") ?: fallback) {
            "tv" -> newTvSeriesSearchResponse(o.str("name") ?: return null, "$mainUrl/tv/$id", TvType.TvSeries) {
                this.posterUrl = poster
                this.year = o.str("first_air_date")?.take(4)?.toIntOrNull()
            }
            "movie" -> newMovieSearchResponse(o.str("title") ?: return null, "$mainUrl/movie/$id", TvType.Movie) {
                this.posterUrl = poster
                this.year = o.str("release_date")?.take(4)?.toIntOrNull()
            }
            else -> null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains('?')) "&" else "?"
        val body = tmdb("${request.data}${sep}page=$page")
        val kind = if (Regex("(^|/)tv(/|$)").containsMatchIn(request.data)) "tv" else "movie"
        val items = body.optJSONArray("results").objects().mapNotNull { toCard(it, kind) }
        return newHomePageResponse(request.name, items, hasNext = page < body.optInt("total_pages"))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return emptyList()
        return tmdb("search/multi?query=$q").optJSONArray("results").objects().mapNotNull { toCard(it, "") }
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val tv = url.contains("/tv/")
        val id = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val o = tmdb("${if (tv) "tv" else "movie"}/$id?append_to_response=external_ids")
        val title = o.str("title") ?: o.str("name") ?: return null
        val poster = image(o.str("poster_path"))
        val backdrop = image(o.str("backdrop_path"), "w1280")
        val plot = o.str("overview")
        val year = (o.str("release_date") ?: o.str("first_air_date"))?.take(4)?.toIntOrNull()
        val tags = o.optJSONArray("genres").objects().mapNotNull { it.str("name") }
        val rating = o.optDouble("vote_average", 0.0).takeIf { it > 0.0 }
        val imdb = o.optJSONObject("external_ids")?.str("imdb_id")

        if (!tv) {
            return newMovieLoadResponse(title, url, TvType.Movie, "movie|$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = o.optInt("runtime").takeIf { it > 0 }
                this.score = Score.from10(rating)
                addImdbId(imdb)
            }
        }

        val numbers = o.optJSONArray("seasons").objects()
            .map { it.optInt("season_number") }.filter { it > 0 }
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val episodes = numbers.amap { n ->
            runCatching { tmdb("tv/$id/season/$n").optJSONArray("episodes").objects() }
                .getOrDefault(emptyList())
                .filter { ep -> ep.str("air_date")?.let { it <= today } ?: false }
                .map { ep ->
                    val e = ep.optInt("episode_number")
                    // fix = false keeps "tv|id|season|episode" intact; otherwise Cloudstream
                    // prefixes mainUrl and the episode is mistaken for the movie page.
                    newEpisode("tv|$id|$n|$e", {
                        this.name = ep.str("name")
                        this.season = n
                        this.episode = e
                        this.posterUrl = image(ep.str("still_path"))
                        this.description = ep.str("overview")
                        addDate(ep.str("air_date"))
                    }, fix = false)
                }
        }.flatten()

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = Score.from10(rating)
            addImdbId(imdb)
        }
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        // 1080p starts in about 20s; the 4K variant takes over a minute to show a picture on most connections.
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, maxQuality = 1080) { cb ->
            loadLinksRaw(data, cb)
        }

    private suspend fun loadLinksRaw(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        val parts = data.split('|')
        val kind = parts.getOrNull(0)?.substringAfterLast('/')?.trim()
        val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return false
        val path = if (kind == "tv") {
            "tv/$id/${parts.getOrNull(2) ?: return false}/${parts.getOrNull(3) ?: return false}"
        } else {
            "movie/$id"
        }
        // The site's default is VidNext, but it often finds nothing and costs the full wait, so it goes last.
        val servers = listOf(
            "VidFast" to "https://vidfast.pro/$path",
            "VidNext" to "https://vidnext.pro/$path",
        )
        for ((server, page) in servers) {
            val stream = try {
                capture(page)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: continue
            callback(
                newExtractorLink(name, "$name $server", stream.url.toString(), ExtractorLinkType.M3U8) {
                    this.referer = stream.header("Referer") ?: refererOf(page)
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }
        return false
    }

    private fun refererOf(page: String): String = URI(page).let { "${it.scheme}://${it.host}/" }

    /**
     * Opens the player and returns the first playlist that really answers. The first source is
     * sometimes a dead host; the player then moves on to its next ones, so keep listening.
     */
    private suspend fun capture(page: String): Request? {
        val working = AtomicReference<Request?>(null)
        val tried = ConcurrentHashMap.newKeySet<String>()
        WebViewResolver(
            interceptUrl = NEVER,
            additionalUrls = listOf(STREAM),
            useOkhttp = false,
            timeout = 45_000L,
        ).resolveUsingWebView(page, "$mainUrl/") { request ->
            val url = request.url.toString()
            // Called on a WebView worker thread, so waiting here does not block the app.
            if (working.get() == null && tried.add(url) && answers(url, request.header("Referer") ?: refererOf(page))) {
                working.compareAndSet(null, request)
            }
            working.get() != null
        }
        return working.get()
    }

    private fun answers(url: String, referer: String): Boolean = runBlocking {
        try {
            app.get(url, referer = referer, timeout = 8L).text.trimStart().startsWith("#EXTM3U")
        } catch (_: Throwable) {
            false
        }
    }
    companion object {
        private val NEVER = Regex("(?!)")
        private val STREAM = Regex("\\.m3u8", RegexOption.IGNORE_CASE)
    }
}
