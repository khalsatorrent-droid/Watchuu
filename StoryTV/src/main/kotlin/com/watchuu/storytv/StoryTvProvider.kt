package com.watchuu.storytv

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Story TV (storytv.asia) - short-form vertical drama episodes.
 *
 * API: https://api.appsdone.online (guest access works with default headers only, no JWT).
 * Catalogue: feedservice section listings. Search: searchservice.
 * Video: feedservice episode metadata returns signed HLS (master.m3u8) URLs.
 *
 * Episodes are served without any subscription check to anonymous clients, so the
 * extension ignores the app's client-side paywall and plays every episode the
 * backend hands out (the modded APK's "premium unlocked" behaviour).
 */
class StoryTvProvider : MainAPI() {
    override var mainUrl = "https://api.appsdone.online"
    override var name = "StoryTV"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama)

    private val TAG = "StoryTV"
    private val appVersion = "60"

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (StoryTvSettings.debugLog) {
            Log.d(TAG, msg)
            StoryTvSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun headers(): Map<String, String> = mapOf(
        "appVersion" to appVersion,
        "platform" to "0",
        "deviceId" to StoryTvSettings.deviceId,
        "osName" to "Android 15 (API 35)",
        "ts" to System.currentTimeMillis().toString(),
        "network_type" to "WIFI",
        "Accept" to "application/json",
        "User-Agent" to "okhttp/4.12.0",
    )

    private suspend fun apiGet(path: String): String {
        val url = if (path.startsWith("http")) path else "$mainUrl$path"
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
        throw lastError ?: ErrorLoadingException("StoryTV: request failed")
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "575" to "For You",
        "576" to "Trending Now",
        "577" to "New Releases",
        "580" to "Originals",
        "1" to "Popular",
        "3" to "More Dramas",
        "600" to "Explore More",
    )

    private fun optIntLenient(obj: JSONObject?, key: String): Int {
        if (obj == null) return 0
        return when (val v = obj.opt(key)) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: 0
            else -> 0
        }
    }

    private fun parseShowCard(obj: JSONObject?): SearchResponse? {
        if (obj == null) return null
        val id = obj.optString("id").ifBlank { obj.optString("showId") }.ifBlank { return null }
        val title = obj.optString("title").ifBlank { obj.optString("showTitle") }.ifBlank { return null }
        val poster = obj.optString("imageUrl").ifBlank { null }
        val count = listOf(
            optIntLenient(obj, "numOfEpisodes"),
            optIntLenient(obj.optJSONObject("watchInfo"), "totalEpisodes"),
        ).firstOrNull { it > 0 }

        return newAnimeSearchResponse(title, "$mainUrl/show/$id", TvType.AsianDrama) {
            this.posterUrl = poster
            count?.let { addSub(it) }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageSize = 30
        // CloudStream counts pages from 1, the Story TV API from 0.
        val apiPage = (page - 1).coerceAtLeast(0)
        val shows = try {
            val resp = apiGet("/feedservice/v1/shows/${request.data}?page=$apiPage&size=$pageSize")
            val content = JSONObject(resp).optJSONObject("data")?.optJSONArray("content") ?: JSONArray()
            (0 until content.length()).mapNotNull { parseShowCard(content.optJSONObject(it)) }
        } catch (e: Throwable) {
            dbg("main page ${request.name} failed: ${e.message}")
            emptyList()
        }
        dbg("main page ${request.name} page $page (api $apiPage) -> ${shows.size} shows")
        return newHomePageResponse(HomePageList(request.name, shows), shows.size >= pageSize)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (page in 0 until 3) {
            try {
                val resp = apiGet("/searchservice/v1/search/$encoded?page=$page&size=30")
                val content = JSONObject(resp).optJSONObject("data")?.optJSONArray("content") ?: break
                if (content.length() == 0) break
                for (i in 0 until content.length()) {
                    val show = parseShowCard(content.optJSONObject(i)) ?: continue
                    if (seen.add(show.url)) out.add(show)
                }
            } catch (e: Throwable) {
                dbg("search '$query' page $page failed: ${e.message}")
                break
            }
        }
        dbg("search '$query' -> ${out.size} shows")
        return out
    }

    // ---------------------------------------------------------------- show details

    override suspend fun load(url: String): LoadResponse {
        val showId = url.substringBefore("?").trimEnd('/').substringAfterLast("/")
        dbg("load show $showId")

        val show = JSONObject(apiGet("/feedservice/v1/show/$showId")).optJSONObject("data")
            ?: throw ErrorLoadingException("StoryTV: show $showId not found")

        val title = show.optString("title").ifBlank { "Story TV" }
        val poster = show.optString("imageUrl").ifBlank { null }
        val meta = show.optJSONObject("metadata")

        val tags = mutableListOf<String>()
        meta?.optString("genre")?.ifBlank { null }?.let { tags.add(it) }
        meta?.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).ifBlank { null }?.let { tags.add(it) }
            }
        }

        val episodes = mutableListOf<Episode>()
        try {
            val listData = JSONObject(apiGet("/feedservice/v1/episode/list/$showId")).optJSONObject("data")
            val items = listData?.optJSONArray("data")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val ep = items.optJSONObject(i) ?: continue
                    val index = ep.optInt("index", i + 1)
                    val locked = ep.optBoolean("lock", false)
                    val epTitle = ep.optString("epTitle").ifBlank { index.toString() }
                    val data = JSONObject().apply {
                        put("showId", showId)
                        put("index", index)
                    }.toString()
                    episodes.add(newEpisode(data) {
                        this.name = if (epTitle == index.toString()) "Episode $index"
                        else "Episode $index - $epTitle"
                        if (locked) this.name += " 🔓"
                        this.season = 1
                        this.episode = index
                        this.posterUrl = poster
                    })
                }
            }
        } catch (e: Throwable) {
            dbg("episode/list $showId failed: ${e.message}")
        }

        if (episodes.isEmpty()) {
            // fall back to the counts carried by the show payload
            val total = listOf(
                optIntLenient(show.optJSONObject("watchInfo"), "totalEpisodes"),
                optIntLenient(show, "numOfEpisodes"),
                optIntLenient(show, "episodes"),
            ).firstOrNull { it > 0 } ?: 0
            dbg("no episode list for $showId, falling back to $total episodes")
            for (i in 1..total) {
                val data = JSONObject().apply {
                    put("showId", showId)
                    put("index", i)
                }.toString()
                episodes.add(newEpisode(data) {
                    this.name = "Episode $i"
                    this.season = 1
                    this.episode = i
                    this.posterUrl = poster
                })
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.tags = tags.ifEmpty { null }
        }
    }

    // ---------------------------------------------------------------- playback

    /**
     * Fetch a fresh signed HLS URL for one episode. The metadata endpoint returns a
     * sliding window of episodes around the cursor; the first cursor that contains
     * the requested index wins.
     *
     * Some shows answer 1001 ("This Drama is not available") for every cursor (the
     * backend marks them premium/region-locked for guests), so a failed cursor must
     * not stop the remaining attempts.
     */
    private suspend fun fetchEpisodeUrl(showId: String, index: Int): String? {
        val cursors = listOf(index + 1, index, index + 2, index - 1, index + 3)
        var lastError = ""
        for (cursor in cursors.filter { it > 0 }.distinct()) {
            try {
                val json = JSONObject(apiGet("/feedservice/v1/episode/metadata/$showId?cursor=$cursor&dir=next"))
                val code = json.optInt("code", -1)
                if (code != 200) {
                    lastError = "${json.optString("message")} (code $code)"
                    continue
                }
                val content = json.optJSONObject("data")?.optJSONArray("content") ?: continue
                for (i in 0 until content.length()) {
                    val item = content.optJSONObject(i) ?: continue
                    if (item.optInt("index", -1) == index) {
                        val url = item.optString("epsUrl").ifBlank { null }
                        if (url != null) return url
                    }
                }
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
                dbg("metadata request failed: $lastError")
            }
        }
        if (lastError.isNotBlank()) dbg("metadata unavailable: $lastError")
        return null
    }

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
        val ep = try {
            JSONObject(data)
        } catch (_: Throwable) {
            dbg("bad episode data: ${data.take(120)}")
            return false
        }
        val showId = ep.optString("showId")
        val index = ep.optInt("index", 1)
        dbg("loadLinks show=$showId ep=$index")

        // Fresh signed HLS URL from the metadata pager.
        var epsUrl = fetchEpisodeUrl(showId, index)

        // First episode fallback: the show payload always carries a signed URL for episode 1.
        if (epsUrl.isNullOrBlank() && index == 1) {
            for (path in listOf("/feedservice/v1/show/$showId", "/feedservice/v1/showInfo/$showId")) {
                try {
                    val show = JSONObject(apiGet(path)).optJSONObject("data")
                    epsUrl = show?.optString("epUrl")?.ifBlank { null }
                    if (epsUrl != null) {
                        dbg("using $path epUrl fallback for episode 1")
                        break
                    }
                } catch (e: Throwable) {
                    dbg("show fallback $path failed: ${e.message}")
                }
            }
        }

        val url = epsUrl
        if (url.isNullOrBlank()) {
            dbg("no episode URL for show=$showId ep=$index")
            StoryTvSettings.lastLinkReport = "FAILED: no URL for show=$showId ep=$index"
            StoryTvSettings.toast("StoryTV: episode $index is not available from the backend")
            return false
        }

        callback.invoke(
            newExtractorLink("StoryTV", "StoryTV", url, ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
                this.referer = ""
            }
        )
        StoryTvSettings.lastLinkReport = "OK: show=$showId ep=$index -> ${url.take(140)}"
        return true
    }
}
