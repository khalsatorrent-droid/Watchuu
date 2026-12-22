package com.watchuu.moovlix

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Moovlix (lumiaura.in) - Hindi web series, movies and reels.
 *
 * The API is a plain JSON REST backend and read endpoints need no account.
 * Video cards marked "Membership" still include their full `video_link` in
 * /api/user/video-card/{uid}, so the app's premium paywall is only a client-side
 * check - the extension just plays those links.
 */
class MoovlixProvider : MainAPI() {
    override var mainUrl = "https://temp.lumiaura.in"
    override var name = "Moovlix"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val TAG = "Moovlix"
    private val userAgent = "Dart/3.5 (dart:io)"

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (MoovlixSettings.debugLog) {
            Log.d(TAG, msg)
            MoovlixSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "application/json",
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
        throw lastError ?: ErrorLoadingException("Moovlix: request failed")
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "home" to "Home",
        "banners" to "Featured",
        "search:indian" to "Indian",
        "search:hindi" to "Hindi",
        "search:series" to "Web Series",
        "reels" to "Reels",
    )

    private fun parseCard(obj: JSONObject?): SearchResponse? {
        if (obj == null) return null
        val uid = obj.optString("uid").ifBlank { return null }
        val title = obj.optString("title").ifBlank { return null }
        val poster = obj.optString("portrait_img").ifBlank {
            obj.optString("banner_img").ifBlank { null }
        }
        return newMovieSearchResponse(title, "$mainUrl/video/$uid", TvType.NSFW) {
            this.posterUrl = poster
        }
    }

    private fun cardsFrom(arr: JSONArray): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val sr = parseCard(arr.optJSONObject(i)) ?: continue
            if (seen.add(sr.url)) out.add(sr)
        }
        return out
    }

    private suspend fun homeCards(page: Int): Pair<List<SearchResponse>, Boolean> {
        val arr = JSONArray(apiGet("/api/user/section/paginated?page=$page&limit=8"))
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val section = arr.optJSONObject(i) ?: continue
            val mappings = section.optJSONArray("mappings") ?: continue
            for (j in 0 until mappings.length()) {
                val card = mappings.optJSONObject(j)?.optJSONObject("video_card") ?: continue
                val sr = parseCard(card) ?: continue
                if (seen.add(sr.url)) out.add(sr)
            }
        }
        return out to (arr.length() >= 8)
    }

    private suspend fun reelCards(): List<SearchResponse> {
        val arr = JSONArray(apiGet("/api/admin/reels/random"))
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val mp4 = o.optString("url").ifBlank { continue }
            val title = o.optString("name").ifBlank { "Reel" }
            val wrapped = "$mainUrl/reel?u=" + URLEncoder.encode(mp4, "UTF-8") +
                "&t=" + URLEncoder.encode(title, "UTF-8")
            out.add(newMovieSearchResponse(title, wrapped, TvType.NSFW) {})
        }
        return out
    }

    private suspend fun bannerCards(): List<SearchResponse> {
        val arr = JSONArray(apiGet("/api/user/banners"))
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val vid = o.optString("video_uid").ifBlank { continue }
            val title = o.optString("title").ifBlank { "Featured" }
            val poster = o.optString("banner_img").ifBlank { o.optString("portrait_img").ifBlank { null } }
            out.add(newMovieSearchResponse(title, "$mainUrl/video/$vid", TvType.NSFW) {
                this.posterUrl = poster
            })
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        var hasNext = false
        val items = try {
            when {
                request.data == "home" -> homeCards(page).let { (list, more) ->
                    hasNext = more
                    list
                }
                request.data == "banners" -> if (page > 1) emptyList() else bannerCards()
                request.data == "reels" -> if (page > 1) emptyList() else reelCards()
                request.data.startsWith("search:") -> if (page > 1) emptyList() else {
                    val q = URLEncoder.encode(request.data.substringAfter("search:"), "UTF-8").replace("+", "%20")
                    cardsFrom(JSONArray(apiGet("/api/user/search-videos?search=$q")))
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
            val items = cardsFrom(JSONArray(apiGet("/api/user/search-videos?search=$q")))
            dbg("search '$query' -> ${items.size} items")
            items
        } catch (e: Throwable) {
            dbg("search '$query' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    private fun param(query: String, key: String): String =
        query.split("&").firstOrNull { it.startsWith("$key=") }
            ?.substringAfter("=")
            ?.let { URLDecoder.decode(it, "UTF-8") } ?: ""

    override suspend fun load(url: String): LoadResponse {
        dbg("load $url")
        if (url.contains("/reel?")) {
            val query = url.substringAfter("/reel?", "")
            val mp4 = param(query, "u")
            val title = param(query, "t").ifBlank { "Reel" }
            return newMovieLoadResponse(title, url, TvType.NSFW, mp4)
        }

        val uid = url.substringBefore("?").trimEnd('/').substringAfterLast("/")
        val card = JSONObject(apiGet("/api/user/video-card/$uid"))
        val title = card.optString("title").ifBlank { "Moovlix" }
        val poster = card.optString("portrait_img").ifBlank {
            card.optString("banner_img").ifBlank { null }
        }
        val plot = card.optString("description").ifBlank {
            card.optString("preview_text").ifBlank { null }
        }

        val tags = mutableListOf<String>()
        card.optString("tags").split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { tags.add(it) }
        card.optJSONObject("category")?.optString("name")?.ifBlank { null }?.let { tags.add(it) }
        card.optJSONObject("channel")?.optString("name")?.ifBlank { null }?.let { tags.add(it) }
        card.optString("language").trim().ifBlank { null }?.let { tags.add(it) }

        val episodes = mutableListOf<Episode>()
        val videos = card.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val data = JSONObject().apply {
                    put("uid", uid)
                    put("index", i)
                }.toString()
                episodes.add(newEpisode(data) {
                    this.name = v.optString("name").ifBlank { "Part ${i + 1}" }
                    this.season = 1
                    this.episode = i + 1
                    this.posterUrl = v.optString("thumbnail").ifBlank { poster }
                })
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.distinct().take(20)
        }
    }

    // ---------------------------------------------------------------- playback

    private suspend fun emit(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        if (url.isBlank()) return false
        val hls = url.contains(".m3u8", true)
        callback.invoke(
            newExtractorLink(name, "$name ${if (hls) "HLS" else "Video"}", url,
                if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.quality = Qualities.Unknown.value
                this.referer = ""
                this.headers = mapOf("User-Agent" to userAgent)
            }
        )
        return true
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
        dbg("loadLinks ${data.take(200)}")

        // reels carry their direct media URL
        if (data.startsWith("http://") || data.startsWith("https://")) {
            val ok = emit(data, callback)
            MoovlixSettings.lastLinkReport = if (ok) "OK: $data" else "FAILED: blank reel URL"
            return ok
        }

        val obj = try {
            JSONObject(data)
        } catch (_: Throwable) {
            dbg("bad episode data")
            return false
        }
        val uid = obj.optString("uid")
        val index = obj.optInt("index", 0)

        val link = try {
            val card = JSONObject(apiGet("/api/user/video-card/$uid"))
            val videos = card.optJSONArray("videos") ?: return false
            if (videos.length() == 0) return false
            val v = videos.optJSONObject(index.coerceIn(0, videos.length() - 1)) ?: return false
            v.optString("video_link")
        } catch (e: Throwable) {
            dbg("video-card $uid failed: ${e.message}")
            ""
        }

        val ok = emit(link, callback)
        MoovlixSettings.lastLinkReport = if (ok) "OK: $uid[$index] -> ${link.take(140)}"
        else "FAILED: no video link for $uid[$index]"
        if (!ok) MoovlixSettings.toast("Moovlix: no video link for this episode")
        return ok
    }
}
