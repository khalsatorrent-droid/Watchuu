package com.watchuu.bikiniflix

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
import java.util.concurrent.ConcurrentHashMap

/**
 * BikiniFlix (bikiniflix.xyz) - a TMDB-backed catalogue of movies, TV shows and anime.
 *
 * The SPA talks to its own JSON API on the same origin:
 *  - /api/browse/{movie|tv}?sort={popular|top_rated|new}&page=&genre=&anime=true
 *  - /api/trending?window={day|week}
 *  - /api/search?q=&page=
 *  - /api/suggest?q=
 *  - /api/title/{movie|tv}/{id}                 (details, cast, seasons, related)
 *  - /api/title/tv/{id}/season/{season}         (episode list)
 *
 * Playback comes from media.bikiniflix.xyz:
 *  - /source1/{movie|tv}/{id}[/{season}/{episode}]?format=png&title=&year=&imdb=
 *      standard HLS, captions included. Movies work; TV currently answers 502.
 *  - /source4/{movie|tv}/{id}[/{season}/{episode}]
 *      HLS with PNG-wrapped, XOR-obfuscated segments. Those are decoded by BikiniFlixProxy
 *      (localhost) so ExoPlayer can play them - this is what makes TV episodes work.
 */
class BikiniFlixProvider : MainAPI() {
    companion object {
        private const val TAG = "BikiniFlix"
        const val SITE = "https://bikiniflix.xyz"
        const val MEDIA = "https://media.bikiniflix.xyz"
        const val IMAGE = "https://image.tmdb.org/t/p"
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val MAX_SEASONS = 25
        private const val MAX_EPISODES = 1200
    }

    override var mainUrl = SITE
    override var name = "BikiniFlix"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "browse|movie|popular" to "Movies · Popular",
        "browse|tv|popular" to "TV Shows · Popular",
        "browse|movie|new" to "Movies · New",
        "browse|tv|new" to "TV Shows · New",
        "browse|movie|top_rated" to "Movies · Top Rated",
        "browse|tv|top_rated" to "TV Shows · Top Rated",
        "browse|tv|popular|anime" to "Anime Series",
        "browse|movie|popular|anime" to "Anime Films",
        "trending|day" to "Trending Today",
        "trending|week" to "Trending This Week",
    )

    private fun dbg(msg: String) {
        if (BikiniFlixSettings.debugLog) {
            Log.d(TAG, msg)
            BikiniFlixSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- http

    private fun webHeaders(): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    private fun mediaHeaders(): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "*/*",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    private suspend fun apiGet(path: String): JSONObject {
        val res = app.get("$SITE/api$path", headers = webHeaders(), timeout = 30L)
        if (res.code !in 200..299) throw ErrorLoadingException("BikiniFlix API ${res.code}: $path")
        return JSONObject(res.text)
    }

    // ---------------------------------------------------------------- parsing

    private fun imageUrl(path: String?, size: String = "w500"): String? {
        if (path.isNullOrBlank()) return null
        if (path.startsWith("http")) return path
        return "$IMAGE/$size$path"
    }

    private fun itemSearch(o: JSONObject): SearchResponse? {
        val id = o.optInt("id", 0).takeIf { it > 0 } ?: return null
        val type = o.optString("type").ifBlank { "movie" }
        val title = o.optString("name").trim().ifBlank { return null }
        val url = "$SITE/title/$type/$id"
        val year = o.optString("year").take(4).toIntOrNull()
        val poster = imageUrl(o.optString("poster").ifBlank { null })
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

    private fun parseItems(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = ArrayList<SearchResponse>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { itemSearch(it)?.let(out::add) }
        }
        return out
    }

    private fun tagsOf(t: JSONObject): List<String> {
        val out = ArrayList<String>()
        val genres = t.optJSONArray("genres") ?: return out
        for (i in 0 until genres.length()) genres.optString(i).trim().takeIf { it.isNotEmpty() }?.let(out::add)
        return out
    }

    private fun relatedOf(t: JSONObject): List<SearchResponse> = parseItems(t.optJSONArray("related"))

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        var items = emptyList<SearchResponse>()
        var hasNext = false
        try {
            when (parts[0]) {
                "browse" -> {
                    val type = parts.getOrElse(1) { "movie" }
                    val sort = parts.getOrElse(2) { "popular" }
                    val anime = parts.getOrNull(3) == "anime"
                    val q = StringBuilder("?sort=$sort&page=$page")
                    if (anime) q.append("&anime=true")
                    val json = apiGet("/browse/$type$q")
                    items = parseItems(json.optJSONArray("items"))
                    hasNext = page < json.optInt("pages", 0)
                }

                "trending" -> {
                    val window = parts.getOrElse(1) { "day" }
                    val json = apiGet("/trending?window=$window")
                    val combined = ArrayList<SearchResponse>()
                    combined.addAll(parseItems(json.optJSONArray("movies")))
                    combined.addAll(parseItems(json.optJSONArray("tv")))
                    items = combined
                }
            }
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${items.size} items (hasNext=$hasNext)")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        try {
            var page = 1
            var pages = 1
            while (page <= 3 && page <= pages) {
                val json = apiGet("/search?q=${URLEncoder.encode(q, "UTF-8")}&page=$page")
                parseItems(json.optJSONArray("items")).forEach { out[it.url] = it }
                pages = json.optInt("pages", 1)
                page++
            }
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
        }
        dbg("search '$q' -> ${out.size} results")
        return out.values.toList()
    }

    // ---------------------------------------------------------------- details

    private val titleCache = ConcurrentHashMap<String, JSONObject>()

    private suspend fun titleJson(type: String, id: Int): JSONObject {
        val key = "$type:$id"
        titleCache[key]?.let { return it }
        val json = apiGet("/title/$type/$id")
        titleCache[key] = json
        return json
    }

    private fun idFromUrl(url: String): Pair<String, Int>? {
        val rest = url.substringAfter("/title/", url).substringBefore("?").trim('/')
        val type = rest.substringBefore("/").ifBlank { return null }
        val id = rest.substringAfter("/", "").substringBefore("+").toIntOrNull() ?: return null
        return type to id
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val (type, id) = idFromUrl(url) ?: return null
        dbg("load $type/$id")
        val t = titleJson(type, id)
        val title = t.optString("name").trim().ifBlank { return null }
        val anime = t.optBoolean("isAnime", false)
        val poster = imageUrl(t.optString("poster").ifBlank { null })
        val backdrop = imageUrl(t.optString("backdrop").ifBlank { null }, "w780")
        val plot = t.optString("overview").ifBlank { null }
        val tags = tagsOf(t)
        val year = t.optString("year").take(4).toIntOrNull()
        val rating = t.optDouble("rating", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val actors = ArrayList<ActorData>()
        val cast = t.optJSONArray("cast")
        if (cast != null) {
            for (i in 0 until cast.length()) {
                val c = cast.optJSONObject(i) ?: continue
                val actorName = c.optString("name").trim().ifBlank { continue }
                actors.add(ActorData(Actor(actorName)))
            }
        }
        val recommendations = relatedOf(t)

        if (type != "tv") {
            val playData = "movie|$id"
            return newMovieLoadResponse(title, url, if (anime) TvType.AnimeMovie else TvType.Movie, playData) {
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
        val seasonNumbers = ArrayList<Int>()
        val seasonList = t.optJSONArray("seasonList")
        if (seasonList != null) {
            for (i in 0 until seasonList.length()) {
                val n = seasonList.optJSONObject(i)?.optInt("number", 0) ?: 0
                if (n > 0 && !seasonNumbers.contains(n)) seasonNumbers.add(n)
            }
        }
        if (seasonNumbers.isEmpty()) {
            for (n in 1..t.optInt("seasons", 0)) seasonNumbers.add(n)
        }
        if (seasonNumbers.isEmpty()) seasonNumbers.add(1)
        val seasons = seasonNumbers.take(MAX_SEASONS)
        dbg("tv $id seasons=${seasonNumbers.size} (fetching ${seasons.size})")

        for (chunk in seasons.chunked(5)) {
            val fetched = coroutineScope {
                chunk.map { sn ->
                    async {
                        sn to try {
                            apiGet("/title/tv/$id/season/$sn")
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
                    val no = e.optInt("number", i + 1)
                    val data = "tv|$id|$sn|$no"
                    val ep = newEpisode(data, {
                        this.name = e.optString("name").trim().ifBlank { "Episode $no" }
                        this.season = sn
                        this.episode = no
                        this.posterUrl = imageUrl(e.optString("still").ifBlank { null }) ?: poster
                        this.description = e.optString("overview").ifBlank { null }
                        this.runTime = (e.optInt("runtime", 0) * 60).takeIf { it > 0 }
                    }, fix = false)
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

    private suspend fun fetchMedia(
        source: String,
        type: String,
        id: Int,
        season: String?,
        episode: String?,
        t: JSONObject,
    ): JSONObject? {
        val path = "/$source/$type/$id" +
            if (type == "tv" && season != null && episode != null) "/$season/$episode" else ""
        val params = LinkedHashMap<String, String>()
        if (source == "source1") {
            params["format"] = "png"
            t.optString("name").takeIf { it.isNotBlank() }?.let { params["title"] = it }
            t.optString("year").takeIf { it.isNotBlank() }?.let { params["year"] = it }
            t.optString("imdbId").takeIf { it.isNotBlank() }?.let { params["imdb"] = it }
        }
        val query = if (params.isEmpty()) "" else
            "?" + params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val res = app.get("$MEDIA$path$query", headers = mediaHeaders(), timeout = 30L)
        if (res.code !in 200..299) {
            dbg("$source $type/$id$path -> HTTP ${res.code}")
            return null
        }
        return try {
            JSONObject(res.text)
        } catch (e: Throwable) {
            dbg("$source $type/$id bad json: ${e.message}")
            null
        }
    }

    private suspend fun emitLink(
        url: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback.invoke(
            newExtractorLink(name, label, url, ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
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
        // Cloudstream may put mainUrl in front of episode data (titles saved by older versions).
        val type = parts[0].substringAfterLast('/')
        val id = parts.getOrNull(1)?.toIntOrNull() ?: return false
        val season = parts.getOrNull(2)
        val episode = parts.getOrNull(3)
        dbg("loadLinks $type/$id s=$season e=$episode")

        val t = try {
            titleJson(type, id)
        } catch (e: Throwable) {
            dbg("title fetch for playback failed: ${e.message}")
            JSONObject()
        }

        val found = ArrayList<Pair<String, JSONObject>>()
        for (source in listOf("source1", "source4")) {
            val media = try {
                fetchMedia(source, type, id, season, episode, t)
            } catch (e: Throwable) {
                dbg("$source failed: ${e.message}")
                null
            } ?: continue
            if (media.optString("url").isNotBlank()) found.add(source to media)
        }
        if (found.isEmpty()) throw ErrorLoadingException("BikiniFlix: no playable source for this title")

        // Every source is offered, so there is another one to pick when the first does not play.
        // A stream that does not need the PNG-XOR decoder goes first.
        val captionsSeen = HashSet<String>()
        for ((source, media) in found.sortedBy { it.second.optString("encoded") == "png-xor-a5" }) {
            val encoded = media.optString("encoded")
            val asset = media.optString("url").let { if (it.startsWith("http")) it else MEDIA + it }
            dbg("using $source (encoded=$encoded) $asset")

            val captions = media.optJSONArray("captions")
            for (i in 0 until (captions?.length() ?: 0)) {
                val c = captions?.optJSONObject(i) ?: continue
                val raw = c.optString("url")
                if (raw.isBlank() || !captionsSeen.add(raw)) continue
                val label = c.optString("label").ifBlank { c.optString("language") }.ifBlank { "Unknown" }
                subtitleCallback.invoke(newSubtitleFile(label, if (raw.startsWith("http")) raw else MEDIA + raw))
            }

            if (encoded == "png-xor-a5") {
                val local = BikiniFlixProxy.playlist(asset)
                dbg("png-xor stream -> $local")
                emitLink(local, "$name · Bikini 4 Multi", callback)
            } else {
                emitLink(asset, "$name · Bikini ${source.last()}", callback)
            }
        }
        return true
    }
}
