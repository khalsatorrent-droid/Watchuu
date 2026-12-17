package com.watchuu.movieshub

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Movies Hub (movieshubapk.xyz) - movies, web series and live TV.
 *
 * API base and key were recovered from the app's Firebase Remote Config
 * (SERVER_URL + "android/", API_KEY) and are sent as the x-api-key header.
 * All content endpoints answer without an account, and getMoviePlayLinks /
 * getEpisodes return every server, including the premium ones - so the app's
 * subscription gate is client-side only and the extension plays everything.
 */
class MoviesHubProvider : MainAPI() {
    override var mainUrl = "https://m4.techmirrorhublinks.homes/android"
    override var name = "MoviesHub"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private val TAG = "MoviesHub"
    private val apiKey = "UyRs7DBd2glz3Kuw"
    private val userAgent = "okhttp/4.12.0"

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (MoviesHubSettings.debugLog) {
            Log.d(TAG, msg)
            MoviesHubSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun headers(): Map<String, String> = mapOf(
        "x-api-key" to apiKey,
        "Accept" to "application/json",
        "User-Agent" to userAgent,
    )

    private suspend fun apiGet(path: String): String {
        val url = if (path.startsWith("http")) path else "$mainUrl/$path"
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                dbg("GET $url" + if (attempt > 0) " (retry)" else "")
                val resp = app.get(url, headers = headers(), timeout = 30L).text
                dbg("GET $url -> ${resp.take(300)}")
                return resp
            } catch (e: Throwable) {
                lastError = e
                dbg("GET $url failed: ${e.message}")
            }
        }
        throw lastError ?: ErrorLoadingException("MoviesHub: request failed")
    }

    private suspend fun plainGet(url: String): String =
        app.get(url, headers = mapOf("User-Agent" to userAgent, "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8"), timeout = 20L).text

    private fun param(query: String, key: String): String =
        query.split("&").firstOrNull { it.startsWith("$key=") }
            ?.substringAfter("=")
            ?.let { URLDecoder.decode(it, "UTF-8") } ?: ""

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "all_movies" to "Movies",
        "all_series" to "Web Series",
        "recent_movies" to "Recent Movies",
        "recent_series" to "Recent Web Series",
        "most_movies" to "Most Watched Movies",
        "genre:Bollywood" to "Bollywood",
        "live" to "Live TV",
    )

    private fun parseContent(o: JSONObject?): SearchResponse? {
        if (o == null) return null
        val id = o.optString("id").ifBlank { return null }
        val title = o.optString("name").ifBlank { return null }
        val poster = o.optString("poster").ifBlank { o.optString("banner").ifBlank { null } }
        val isSeries = o.optString("content_type") == "2"
        val url = if (isSeries) "$mainUrl/series/$id" else "$mainUrl/movie/$id"
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
        }
    }

    private fun parseLive(o: JSONObject?): SearchResponse? {
        if (o == null) return null
        val name = o.optString("name").ifBlank { return null }
        val stream = o.optString("url").ifBlank { return null }
        val wrapped = "$mainUrl/live?u=" + URLEncoder.encode(stream, "UTF-8") +
            "&n=" + URLEncoder.encode(name, "UTF-8") +
            "&a=" + URLEncoder.encode(o.optString("user_agent"), "UTF-8") +
            "&r=" + URLEncoder.encode(o.optString("referer"), "UTF-8") +
            "&c=" + URLEncoder.encode(o.optString("cookie"), "UTF-8")
        return newLiveSearchResponse(name, wrapped, TvType.Live) {
            this.posterUrl = o.optString("banner").ifBlank { null }
        }
    }

    private fun parseArray(text: String, live: Boolean = false): List<SearchResponse> {
        val arr = JSONArray(text)
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sr = if (live) parseLive(o) else parseContent(o)
            if (sr == null) continue
            if (seen.add(sr.url)) out.add(sr)
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        var hasNext = false
        val items = try {
            when {
                request.data == "trending" -> if (page > 1) emptyList() else parseArray(apiGet("getTrending"))
                request.data == "recent_movies" -> if (page > 1) emptyList() else parseArray(apiGet("getRecentContentList/Movies"))
                request.data == "recent_series" -> if (page > 1) emptyList() else parseArray(apiGet("getRecentContentList/WebSeries"))
                request.data == "most_movies" -> if (page > 1) emptyList() else parseArray(apiGet("getMostWatched/Movies/10"))
                request.data == "all_movies" -> {
                    val list = parseArray(apiGet("getAllMovies/$page"))
                    hasNext = list.isNotEmpty()
                    list
                }
                request.data == "all_series" -> {
                    val list = parseArray(apiGet("getAllWebSeries/$page"))
                    hasNext = list.isNotEmpty()
                    list
                }
                request.data == "live" -> if (page > 1) emptyList() else parseArray(apiGet("getFeaturedLiveTV"), live = true)
                request.data.startsWith("genre:") -> if (page > 1) emptyList() else {
                    val g = URLEncoder.encode(request.data.substringAfter("genre:"), "UTF-8").replace("+", "%20")
                    parseArray(apiGet("getContentsReletedToGenre/$g"))
                }
                else -> emptyList()
            }
        } catch (e: Throwable) {
            dbg("main page ${request.name} failed: ${e.message}")
            emptyList()
        }
        dbg("main page ${request.name} page $page -> ${items.size} items")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isBlank()) return emptyList()
        return try {
            val items = parseArray(apiGet("searchContent/$q/0"))
            dbg("search '$query' -> ${items.size} items")
            items
        } catch (e: Throwable) {
            dbg("search '$query' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    private fun tagsOf(o: JSONObject): List<String> {
        val tags = mutableListOf<String>()
        o.optString("genres").split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { tags.add(it) }
        o.optString("release_date").ifBlank { null }?.let { tags.add(it) }
        o.optString("runtime").ifBlank { null }?.let { tags.add(it) }
        o.optJSONObject("custom_tag")?.optString("custom_tags_name")?.ifBlank { null }?.let { tags.add(it) }
        return tags.distinct().take(20)
    }

    private fun serverData(o: JSONObject): String = JSONObject().apply {
        put("url", o.optString("url"))
        put("type", o.optString("type"))
        put("name", o.optString("name"))
    }.toString()

    override suspend fun load(url: String): LoadResponse {
        dbg("load $url")
        if (url.contains("/live?")) {
            val query = url.substringAfter("/live?", "")
            val stream = param(query, "u")
            val title = param(query, "n").ifBlank { "Live TV" }
            val data = JSONObject().apply {
                put("url", stream)
                put("ua", param(query, "a"))
                put("rf", param(query, "r"))
                put("cookie", param(query, "c"))
            }.toString()
            return newLiveStreamLoadResponse(title, url, data)
        }

        val id = url.substringBefore("?").trimEnd('/').substringAfterLast("/")

        if (url.contains("/series/")) {
            val details = JSONObject(apiGet("getWebSeriesDetails/$id"))
            val title = details.optString("name").ifBlank { "Web Series" }
            val poster = details.optString("poster").ifBlank { details.optString("banner").ifBlank { null } }
            val plot = details.optString("description").ifBlank { null }

            val episodes = mutableListOf<Episode>()
            try {
                val seasons = JSONArray(apiGet("getSeasons/$id"))
                for (si in 0 until seasons.length()) {
                    val season = seasons.optJSONObject(si) ?: continue
                    val sid = season.optString("id").ifBlank { continue }
                    try {
                        val eps = JSONArray(apiGet("getEpisodes/$sid/0"))
                        for (j in 0 until eps.length()) {
                            val e = eps.optJSONObject(j) ?: continue
                            val u = e.optString("url").ifBlank { continue }
                            val nm = e.optString("Episoade_Name").ifBlank { "Episode ${j + 1}" }
                            val order = e.optString("episoade_order").toIntOrNull() ?: (j + 1)
                            val data = JSONObject().apply {
                                put("url", u)
                                put("type", e.optString("source"))
                                put("name", nm)
                            }.toString()
                            episodes.add(newEpisode(data) {
                                this.name = "S${si + 1} E$order: $nm"
                                this.season = si + 1
                                this.episode = order
                                this.posterUrl = e.optString("episoade_image").ifBlank { poster }
                            })
                        }
                    } catch (e: Throwable) {
                        dbg("season $sid failed: ${e.message}")
                    }
                }
            } catch (e: Throwable) {
                dbg("seasons failed: ${e.message}")
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tagsOf(details)
            }
        }

        // movie
        val details = JSONObject(apiGet("getMovieDetails/$id"))
        val title = details.optString("name").ifBlank { "Movie" }
        val poster = details.optString("poster").ifBlank { details.optString("banner").ifBlank { null } }
        val plot = details.optString("description").ifBlank { null }

        val episodes = mutableListOf<Episode>()
        try {
            val links = JSONArray(apiGet("getMoviePlayLinks/$id/0"))
            for (i in 0 until links.length()) {
                val l = links.optJSONObject(i) ?: continue
                if (l.optString("url").isBlank()) continue
                val nm = l.optString("name").ifBlank { "Server ${i + 1}" }
                episodes.add(newEpisode(serverData(l)) {
                    this.name = nm
                    this.season = 1
                    this.episode = i + 1
                    this.posterUrl = poster
                })
            }
        } catch (e: Throwable) {
            dbg("play links failed: ${e.message}")
        }

        return newTvSeriesLoadResponse(title, url, TvType.Movie, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tagsOf(details)
        }
    }

    // ---------------------------------------------------------------- playback

    private fun qualityOf(url: String): Int {
        val u = url.lowercase()
        return when {
            u.contains("2160") || u.contains("4k") -> Qualities.P2160.value
            u.contains("1440") -> Qualities.P1440.value
            u.contains("1080") -> Qualities.P1080.value
            u.contains("720") -> Qualities.P720.value
            u.contains("480") -> Qualities.P480.value
            u.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private suspend fun emit(url: String, headers: Map<String, String>, callback: (ExtractorLink) -> Unit): Boolean {
        if (!url.startsWith("http")) return false
        val hls = url.contains(".m3u8", true)
        val quality = qualityOf(url)
        callback.invoke(
            newExtractorLink(name, "$name ${if (quality != Qualities.Unknown.value) "${quality}p" else "Video"}", url,
                if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.quality = quality
                this.referer = headers["Referer"] ?: ""
                this.headers = headers
            }
        )
        return true
    }

    private suspend fun resolveEmbed(
        url: String,
        headers: Map<String, String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val wrapped: (ExtractorLink) -> Unit = { link ->
            found = true
            callback.invoke(link)
        }
        try {
            if (loadExtractor(url, "$mainUrl/", subtitleCallback, wrapped)) return true
        } catch (e: Throwable) {
            dbg("extractor failed for $url: ${e.message}")
        }
        try {
            val html = plainGet(url)
            val media = Regex("""https?://[^"'<>\s\\]+?\.(?:mp4|m3u8)[^"'<>\s\\]*""")
                .findAll(html)
                .map { it.value.replace("&amp;", "&") }
                .filter { !it.contains("/heat-preview/", true) }
                .distinct()
                .take(10)
                .toList()
            dbg("embed fallback $url -> ${media.size} media url(s)")
            for (m in media) {
                if (emit(m, headers, callback)) found = true
            }
        } catch (e: Throwable) {
            dbg("embed fetch failed for $url: ${e.message}")
        }
        return found
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        dbg("loadLinks ${data.take(200)}")

        val obj = try { JSONObject(data) } catch (_: Throwable) { null }
        val url = obj?.optString("url")?.ifBlank { null }
            ?: data.takeIf { it.startsWith("http") }
            ?: return false
        val type = obj?.optString("type") ?: ""

        val headers = mutableMapOf("User-Agent" to userAgent)
        obj?.optString("ua")?.ifBlank { null }?.let { headers["User-Agent"] = it }
        obj?.optString("rf")?.ifBlank { null }?.let { headers["Referer"] = it }
        obj?.optString("cookie")?.ifBlank { null }?.let { headers["Cookie"] = it }

        val ok = if (url.contains(".mp4", true) || url.contains(".m3u8", true) ||
            type.equals("Mp4", true) || type.equals("M3u8", true) || type.equals("HLS", true)) {
            emit(url, headers, callback)
        } else {
            resolveEmbed(url, headers, subtitleCallback, callback)
        }

        MoviesHubSettings.lastLinkReport = if (ok) "OK: ${type.ifBlank { "media" }} -> ${url.take(160)}"
        else "FAILED: no link for ${url.take(160)}"
        if (!ok) MoviesHubSettings.toast("MoviesHub: this server did not return a playable link")
        return ok
    }
}
