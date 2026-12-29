package com.watchuu.unitystream

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addSimklId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.watchuu.common.WatchuuMeta
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Unity Stream - TMDB catalogue, search and episode pages, played through every other installed
 * extension.
 *
 * Card urls carry the tmdb id plus a readable title, the same way Atlantic does:
 *   /movie/<tmdbId>/<title>
 *   /tv/<tmdbId>/<season>/<title>        (a show card; every season is listed when it is opened)
 * The data handed to loadLinks is a JSON [PlayData] (kind, tmdb / imdb id, titles, year, season,
 * episode, TMDB season sizes), so playback needs no further catalogue lookup and can match the
 * title in every extension. Episode data is that same JSON, and WatchuuMeta.enrich registers each
 * episode's subtitles under it.
 */
class UnityStreamProvider : MainAPI() {
    override var mainUrl = "https://unity.stream"
    override var name = "Unity Stream"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val vpnStatus = VPNStatus.None
    override val providerType = ProviderType.DirectProvider

    // every installed extension is searched, which takes longer than the app's default limit
    override val loadLinksTimeoutMs: Long? = UnityAggregator.APP_TIMEOUT_MS

    private companion object {
        val ALT_REGIONS = listOf("IN", "GB", "US", "AU", "CA", "IE", "NZ")
    }

    // ------------------------------------------------------------------ helpers

    private fun arr(o: JSONObject?, key: String): List<JSONObject> {
        val a: JSONArray = o?.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    private fun str(o: JSONObject?, key: String): String? = o?.optString(key)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun scoreOf(d: JSONObject): Score? =
        d.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { Score.from10(it.toString()) }

    /** Titles other sites may list the item under: TMDB's own, the original, then alternative titles (India / UK first). */
    private fun altTitlesOf(d: JSONObject, isShow: Boolean): List<String> {
        val out = ArrayList<String>()
        fun add(t: String?) {
            val v = t?.trim()?.takeIf { it.length >= 2 } ?: return
            // search boxes of the extensions work with Latin script
            if (v.count { it.code < 0x250 } * 10 < v.length * 8) return
            if (out.any { it.equals(v, true) }) return
            out += v
        }
        add(str(d, if (isShow) "name" else "title"))
        add(str(d, if (isShow) "original_name" else "original_title"))
        val key = if (isShow) "results" else "titles"
        val list = arr(d.optJSONObject("alternative_titles"), key)
            .sortedBy { e -> ALT_REGIONS.indexOf(e.optString("iso_3166_1")).let { if (it < 0) ALT_REGIONS.size else it } }
        for (e in list) add(str(e, "title"))
        return out.take(12)
    }

    /** TMDB's title for each non-English language, for asking an extension in that language first. */
    private fun localizedTitles(d: JSONObject, isShow: Boolean): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val tr = d.optJSONObject("translations")?.optJSONArray("translations") ?: return out
        for (i in 0 until tr.length()) {
            val t = tr.optJSONObject(i) ?: continue
            val lang = t.optString("iso_639_1").lowercase()
            if (lang.length != 2 || lang == "en") continue
            val data = t.optJSONObject("data") ?: continue
            val title = (if (isShow) data.optString("name") else data.optString("title")).trim()
                .ifBlank { data.optString("name").trim() }
            if (title.length < 2) continue
            if (title.count { it.code < 0x250 } * 10 < title.length * 8) continue
            if (out.size >= 12) break
            out.putIfAbsent(lang, title)
        }
        return out
    }

    private fun seasonCountsOf(d: JSONObject): Map<Int, Int> {
        val out = LinkedHashMap<Int, Int>()
        for (s in arr(d, "seasons")) {
            val n = s.optInt("season_number", -1)
            val c = s.optInt("episode_count", 0)
            if (n > 0 && c > 0) out[n] = c
        }
        return out
    }

    private fun trailerOf(d: JSONObject): String? {
        val vids = arr(d.optJSONObject("videos"), "results")
        val pick = vids.firstOrNull {
            it.optString("site").equals("YouTube", true) && it.optString("type").equals("Trailer", true) && it.optString("key").isNotBlank()
        } ?: vids.firstOrNull { it.optString("site").equals("YouTube", true) && it.optString("key").isNotBlank() }
        return pick?.optString("key")?.trim()?.takeIf { it.isNotEmpty() }?.let { "https://www.youtube.com/watch?v=$it" }
    }

    private fun actorsOf(d: JSONObject): List<ActorData>? {
        val cast = d.optJSONObject("credits")?.optJSONArray("cast") ?: return null
        val list = ArrayList<ActorData>()
        for (i in 0 until cast.length()) {
            if (list.size >= 15) break
            val c = cast.optJSONObject(i) ?: continue
            val n = str(c, "name") ?: continue
            list += ActorData(Actor(n, UnityTmdb.profile(str(c, "profile_path"))), roleString = str(c, "character"))
        }
        return list.ifEmpty { null }
    }

    private fun certificationOf(d: JSONObject, isShow: Boolean): String? {
        if (isShow) {
            val ratings = arr(d.optJSONObject("content_ratings"), "results")
            return ratings.firstOrNull { it.optString("iso_3166_1").equals("US", true) }?.optString("rating")?.trim()?.takeIf { it.isNotEmpty() }
                ?: ratings.firstOrNull { it.optString("rating").isNotBlank() }?.optString("rating")?.trim()?.takeIf { it.isNotEmpty() }
        }
        val results = arr(d.optJSONObject("release_dates"), "results")
        fun certOf(r: JSONObject): String? {
            val a = r.optJSONArray("release_dates") ?: return null
            for (i in 0 until a.length()) {
                val c = a.optJSONObject(i)?.optString("certification")?.trim()
                if (!c.isNullOrEmpty()) return c
            }
            return null
        }
        val us = results.firstOrNull { it.optString("iso_3166_1").equals("US", true) }
        return us?.let { certOf(it) } ?: results.firstNotNullOfOrNull { certOf(it) }
    }

    private fun recommendationsOf(d: JSONObject, isShow: Boolean): List<SearchResponse>? {
        val recs = arr(d.optJSONObject("recommendations"), "results")
        return recs.mapNotNull { o ->
            if (o.optString("media_type").isBlank()) {
                // recommendations of a series are series and of a movie are movies
                val copy = JSONObject(o.toString())
                copy.put("media_type", if (isShow) "tv" else "movie")
                card(copy)
            } else card(o)
        }.distinctBy { it.url }.take(20).ifEmpty { null }
    }

    private fun card(o: JSONObject): SearchResponse? {
        val mediaType = o.optString("media_type")
        // search/multi also returns people
        if (mediaType == "person") return null
        val id = o.optInt("id", 0).takeIf { it > 0 } ?: return null
        val isShow = when {
            mediaType == "tv" -> true
            mediaType == "movie" -> false
            o.has("first_air_date") -> true
            else -> false
        }
        val title = (str(o, "title") ?: str(o, "name")) ?: return null
        val poster = UnityTmdb.poster(str(o, "poster_path"))
        val date = str(o, if (isShow) "first_air_date" else "release_date")
        val year = date?.take(4)?.toIntOrNull()
        val score = scoreOf(o)
        val url = if (isShow) "$mainUrl/tv/$id/1/${enc(title)}" else "$mainUrl/movie/$id/${enc(title)}"
        return if (isShow) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        }
    }

    /**
     * The ids CloudStream tracks the title by (Simkl). One certain id only: the app takes any list entry
     * that shares one of them, and a TMDB number can belong to both a movie and an unrelated series.
     * A missing id must not be passed on either, the app would store it as the text "null".
     */
    private fun LoadResponse.addSyncIds(imdb: String?, tmdb: String, simkl: Int?) {
        when {
            imdb != null -> addImdbId(imdb)
            simkl != null -> addSimklId(simkl)
            type == TvType.Movie || !UnitySimkl.connected -> addTMDbId(tmdb)
        }
    }

    // ------------------------------------------------------------------ home

    override val mainPage = mainPageOf(
        "trending" to "Trending this week",
        "movies" to "Popular movies",
        "tv" to "Popular series",
        "top_movies" to "Top rated movies",
        "top_tv" to "Top rated series",
        "now_playing" to "In cinemas",
        "upcoming" to "Coming soon",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val json = when (request.data) {
            "trending" -> UnityTmdb.trending(page)
            "movies" -> UnityTmdb.popularMovies(page)
            "tv" -> UnityTmdb.popularTv(page)
            "top_movies" -> UnityTmdb.topRatedMovies(page)
            "top_tv" -> UnityTmdb.topRatedTv(page)
            "now_playing" -> UnityTmdb.nowPlaying(page)
            else -> UnityTmdb.upcoming(page)
        }
        val items = arr(json, "results").mapNotNull { card(it) }
        val totalPages = json?.optInt("total_pages", 0) ?: 0
        return newHomePageResponse(HomePageList(request.name, items), totalPages > page)
    }

    // ------------------------------------------------------------------ search

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim()
        if (q.isBlank()) return emptyList<SearchResponse>() to false
        val json = UnityTmdb.searchMulti(q, page) ?: return emptyList<SearchResponse>() to false
        val items = arr(json, "results").mapNotNull { card(it) }
        return items to (json.optInt("total_pages", 0) > page)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val (items, hasNext) = searchPage(query, page)
        return newSearchResponseList(items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> = searchPage(query, 1).first

    // ------------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse? = loadRaw(url)?.let { WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        Regex("/movie/(\\d+)/(.*)").find(url)?.let { m ->
            val id = m.groupValues[1]
            val d = UnityTmdb.movieDetails(id) ?: return null
            val fallbackTitle = runCatching { dec(m.groupValues[2]) }.getOrDefault("")
            val title = str(d, "title") ?: str(d, "original_title") ?: fallbackTitle.ifBlank { "Movie $id" }
            val original = str(d, "original_title")
            val imdb = str(d.optJSONObject("external_ids"), "imdb_id")?.takeIf { it.startsWith("tt") }
            val year = str(d, "release_date")?.take(4)?.toIntOrNull()
            val play = PlayData(
                kind = "movie",
                tmdbId = id,
                imdbId = imdb,
                title = title,
                originalTitle = original,
                altTitles = altTitlesOf(d, false),
                localized = localizedTitles(d, false),
                year = year,
                season = null,
                episode = null,
                episodeTitle = null,
                seasonCounts = emptyMap(),
                pageUrl = url,
            )
            return newMovieLoadResponse(title, url, TvType.Movie, play.toJson()) {
                this.posterUrl = UnityTmdb.poster(str(d, "poster_path"))
                this.backgroundPosterUrl = UnityTmdb.backdrop(str(d, "backdrop_path"))
                this.plot = str(d, "overview")
                this.year = year
                this.tags = arr(d, "genres").mapNotNull { str(it, "name") }.ifEmpty { null }
                this.score = scoreOf(d)
                this.duration = d.optInt("runtime", 0).takeIf { it > 0 }
                this.contentRating = certificationOf(d, false)
                this.actors = actorsOf(d)
                this.recommendations = recommendationsOf(d, false)
                addSyncIds(imdb, id, null)
                addTrailer(trailerOf(d))
            }
        }

        Regex("/tv/(\\d+)/(\\d+)/(.*)").find(url)?.let { m ->
            val id = m.groupValues[1]
            val d = UnityTmdb.tvDetails(id) ?: return null
            val fallbackTitle = runCatching { dec(m.groupValues[3]) }.getOrDefault("")
            val title = str(d, "name") ?: str(d, "original_name") ?: fallbackTitle.ifBlank { "Series $id" }
            val original = str(d, "original_name")
            val imdb = str(d.optJSONObject("external_ids"), "imdb_id")?.takeIf { it.startsWith("tt") }
            val year = str(d, "first_air_date")?.take(4)?.toIntOrNull()
            val alts = altTitlesOf(d, true)
            val loc = localizedTitles(d, true)
            val counts = seasonCountsOf(d)

            // the whole run of the show, not only the season the card url names. Season 0 is "Specials"
            // and is left out so it does not sort in front of season 1.
            val seasonNumbers = counts.keys.sorted().ifEmpty { listOf(1) }
            val gate = Semaphore(4)
            val seasons = coroutineScope {
                seasonNumbers.map { s -> async { gate.withPermit { s to UnityTmdb.season(id, s) } } }.awaitAll()
            }

            val eps = ArrayList<Episode>()
            for ((seasonNo, seasonJson) in seasons) {
                val fromTmdb = arr(seasonJson, "episodes").mapNotNull { e ->
                    val n = e.optInt("episode_number", 0)
                    if (n <= 0) return@mapNotNull null
                    val epName = str(e, "name")
                    val air = str(e, "air_date")
                    val runtime = e.optInt("runtime", 0).takeIf { it > 0 }
                    val play = PlayData(
                        kind = "series", tmdbId = id, imdbId = imdb, title = title, originalTitle = original,
                        altTitles = alts, localized = loc, year = year, season = seasonNo, episode = n,
                        episodeTitle = epName, seasonCounts = counts,
                    )
                    newEpisode(play.toJson()) {
                        this.name = epName ?: "Episode $n"
                        this.season = seasonNo
                        this.episode = n
                        this.posterUrl = UnityTmdb.poster(str(e, "still_path"))
                        this.description = str(e, "overview")
                        this.runTime = runtime
                        addDate(air)
                    }
                }
                if (fromTmdb.isNotEmpty()) {
                    eps.addAll(fromTmdb)
                    continue
                }
                // season details could not be fetched: still list the episodes by their TMDB count so the page stays usable
                val count = counts[seasonNo] ?: 0
                for (n in 1..count) {
                    val play = PlayData(
                        kind = "series", tmdbId = id, imdbId = imdb, title = title, originalTitle = original,
                        altTitles = alts, localized = loc, year = year, season = seasonNo, episode = n,
                        episodeTitle = null, seasonCounts = counts,
                    )
                    eps += newEpisode(play.toJson()) {
                        this.name = "Episode $n"
                        this.season = seasonNo
                        this.episode = n
                    }
                }
            }
            if (eps.isEmpty()) return null

            val simkl = if (imdb == null) UnitySimkl.seriesId(id) else null
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = UnityTmdb.poster(str(d, "poster_path"))
                this.backgroundPosterUrl = UnityTmdb.backdrop(str(d, "backdrop_path"))
                this.plot = str(d, "overview")
                this.year = year
                this.tags = arr(d, "genres").mapNotNull { str(it, "name") }.ifEmpty { null }
                this.score = scoreOf(d)
                this.showStatus = when (d.optString("status")) {
                    "Ended", "Canceled", "Cancelled" -> ShowStatus.Completed
                    "Returning Series", "In Production", "Planned", "Pilot" -> ShowStatus.Ongoing
                    else -> null
                }
                this.contentRating = certificationOf(d, true)
                this.actors = actorsOf(d)
                this.recommendations = recommendationsOf(d, true)
                addSyncIds(imdb, id, simkl)
                addTrailer(trailerOf(d))
            }
        }
        return null
    }

    // ------------------------------------------------------------------ playback

    /** Older card urls carry ids only: fill the title, ids and season sizes from TMDB before searching. */
    private suspend fun hydrate(draft: PlayData): PlayData? {
        if (draft.tmdbId.isBlank()) return null
        val isShow = draft.kind == "series"
        val d = (if (isShow) UnityTmdb.tvDetails(draft.tmdbId) else UnityTmdb.movieDetails(draft.tmdbId)) ?: return null
        val title = (if (isShow) str(d, "name") ?: str(d, "original_name") else str(d, "title") ?: str(d, "original_title")) ?: return null
        val imdb = str(d.optJSONObject("external_ids"), "imdb_id")?.takeIf { it.startsWith("tt") }
        val year = str(d, if (isShow) "first_air_date" else "release_date")?.take(4)?.toIntOrNull()
        return draft.copy(
            imdbId = draft.imdbId ?: imdb,
            title = title,
            originalTitle = str(d, if (isShow) "original_name" else "original_title"),
            altTitles = altTitlesOf(d, isShow),
            localized = localizedTitles(d, isShow),
            year = year,
            seasonCounts = if (isShow) seasonCountsOf(d) else emptyMap(),
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parsed = PlayData.parse(data)
        val play = when {
            parsed != null && parsed.title.isNotBlank() -> parsed
            else -> {
                val draft = parsed ?: PlayData.fromCardUrl(data) ?: return false
                hydrate(draft) ?: return false
            }
        }
        if (!play.isSeries) play.pageUrl?.let { page ->
            // the same id the app derives from the page url for the saved position
            runCatching { UnitySimkl.followMovie(play, page.replace(mainUrl, "").replace("/", "").hashCode()) }
        }
        runCatching { UnityPopups.onUnityLinks() }
        return UnityAggregator.collectLinks(this, data, play, isCasting, subtitleCallback, callback)
    }
}
