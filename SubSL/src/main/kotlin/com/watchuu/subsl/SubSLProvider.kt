package com.watchuu.subsl

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * subSL (subsl.top) - movies and TV shows with Sinhala subtitles.
 *
 * The site is a front end for a public JSON API. Streams are plain MP4 files whose signed
 * addresses expire, so loadLinks always asks the API for the title again.
 */
class SubSLProvider : MainAPI() {
    override var mainUrl = "https://subsl.top"
    override var name = "SubSL"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val api = "https://mv.returnguard.us.to"
    private val pageSize = 20

    override val mainPage = mainPageOf(
        "movies/trending?" to "Trending Movies",
        "tvshows?sort=time&" to "TV Shows",
        "movies?sort=time&genre=all&" to "Movies",
        "movies?sort=time&genre=Action&" to "Action",
        "movies?sort=time&genre=Comedy&" to "Comedy",
        "movies?sort=time&genre=Drama&" to "Drama",
        "movies?sort=time&genre=Horror&" to "Horror",
        "movies?sort=time&genre=Romance&" to "Romance",
        "movies?sort=time&genre=Thriller&" to "Thriller",
    )

    private suspend fun get(path: String): String =
        app.get("$api/$path", referer = "$mainUrl/", timeout = 25L).text

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    /** Lists come back as {"movies": [...]}, {"tv_shows": [...]} or a bare array. */
    private fun parseList(body: String, tv: Boolean): List<SearchResponse> {
        val text = body.trim()
        val array = if (text.startsWith("[")) {
            JSONArray(text)
        } else {
            JSONObject(text).optJSONArray(if (tv) "tv_shows" else "movies")
        }
        return array.objects().mapNotNull { toCard(it, tv) }
    }

    private fun toCard(o: JSONObject, tv: Boolean): SearchResponse? {
        val id = o.str("id") ?: return null
        val title = o.str("title") ?: return null
        val poster = o.str("image_link")
        val year = o.optInt("year").takeIf { it > 0 }
        return if (tv) {
            newTvSeriesSearchResponse(title, "$mainUrl/tvshow/$id", TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, "$mainUrl/movie/$id", TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * pageSize
        val items = parseList(
            get("${request.data}skip=$skip&limit=$pageSize"),
            tv = request.data.startsWith("tvshows"),
        )
        return newHomePageResponse(request.name, items, hasNext = items.size >= pageSize)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isEmpty()) return emptyList()
        val tail = "/search/?title=$q&genre=all&skip=0&limit=30"
        // Either half may answer 404 when it has no match, which must not hide the other half.
        return listOf("movies" to false, "tvshows" to true).amap { (path, tv) ->
            runCatching { parseList(get(path + tail), tv) }.getOrDefault(emptyList())
        }.flatten()
    }

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val tv = url.contains("/tvshow/")
        val id = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val o = JSONObject(get(if (tv) "tvshows/$id" else "movies/$id"))
        val title = o.str("title") ?: return null
        val poster = o.str("image_link")
        val backdrop = o.str("backdrop_path")
        val plot = o.str("description")
        val year = o.optInt("year").takeIf { it > 0 }
        val tags = o.optJSONArray("genre")?.let { g ->
            (0 until g.length()).map { g.optString(it) }.filter { it.isNotBlank() }
        }
        val rating = o.optDouble("rating", 0.0).takeIf { it > 0.0 }
        // TV shows carry a TMDB number ("tv318884") in this field instead of an IMDb id.
        val imdb = o.str("imdb_code")?.takeIf { it.startsWith("tt") }

        if (!tv) {
            return newMovieLoadResponse(title, url, TvType.Movie, "movie|$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                addImdbId(imdb)
            }
        }

        val episodes = o.optJSONArray("seasons").objects().flatMap { season ->
            val s = season.optInt("season_number", 1)
            season.optJSONArray("episodes").objects()
                // Episodes that are announced but not uploaded have an empty address.
                .filter { it.str("video_link") != null }
                .map { ep ->
                    val e = ep.optInt("episode_number", 1)
                    newEpisode("tv|$id|$s|$e") {
                        this.name = ep.str("title")
                        this.season = s
                        this.episode = e
                        this.posterUrl = ep.str("image_link")
                        this.description = ep.str("description")
                    }
                }
        }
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { cb ->
            loadLinksRaw(data, subtitleCallback, cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split('|')
        val id = parts.getOrNull(1) ?: return false
        val streams = ArrayList<Pair<String, Int>>()
        val subtitle: String?

        if (parts[0] == "tv") {
            val s = parts.getOrNull(2)?.toIntOrNull() ?: return false
            val e = parts.getOrNull(3)?.toIntOrNull() ?: return false
            val ep = JSONObject(get("tvshows/$id")).optJSONArray("seasons").objects()
                .firstOrNull { it.optInt("season_number", 1) == s }
                ?.optJSONArray("episodes").objects()
                .firstOrNull { it.optInt("episode_number", 1) == e } ?: return false
            ep.str("video_link")?.let { streams.add(it to Qualities.Unknown.value) }
            subtitle = ep.str("subtitles")
        } else {
            val o = JSONObject(get("movies/$id"))
            o.optJSONArray("movie_links").objects().forEach { l ->
                val link = l.str("url") ?: return@forEach
                val quality = l.str("quality")?.filter { it.isDigit() }?.toIntOrNull()
                streams.add(link to (quality ?: Qualities.Unknown.value))
            }
            subtitle = o.str("subtitles")
        }

        subtitle?.let { subtitleCallback(newSubtitleFile("Sinhala", it)) }
        streams.forEach { (link, quality) ->
            callback(
                newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                    this.quality = quality
                }
            )
        }
        return streams.isNotEmpty()
    }
}
