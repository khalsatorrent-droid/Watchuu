package com.watchuu.dramabox

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * DramaBox (dramaboxdb.com) - short vertical dramas.
 *
 * The app API (dramaboxdb.com hosts) signs every request with a device keystore
 * key and is not reachable without the app, so this provider reads the official
 * Next.js web app. Its pages embed __NEXT_DATA__ with the catalogue, the chapter
 * list and the signed playback URLs of every chapter the site serves without an
 * account (usually the first 7-14). VIP chapters are marked but not playable.
 */
class DramaBoxProvider : MainAPI() {
    override var mainUrl = "https://www.dramaboxdb.com"
    override var name = "DramaBox"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama)

    private val TAG = "DramaBox"
    private val userAgent = "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (DramaBoxSettings.debugLog) {
            Log.d(TAG, msg)
            DramaBoxSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun headers(): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        val cookies = DramaBoxSettings.cookies.trim()
        if (cookies.isNotEmpty()) h["Cookie"] = cookies
        return h
    }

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
        throw lastError ?: ErrorLoadingException("DramaBox: request failed")
    }

    // ---------------------------------------------------------------- parsing

    private fun pageProps(html: String): JSONObject? {
        val script = Jsoup.parse(html).selectFirst("script#__NEXT_DATA__") ?: return null
        return try {
            JSONObject(script.data()).optJSONObject("props")?.optJSONObject("pageProps")
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseBooks(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("bookId").ifBlank { o.optString("id") }
            val title = o.optString("bookName").ifBlank { o.optString("name") }
            if (id.isBlank() || title.isBlank()) continue
            val cover = o.optString("cover").ifBlank { null }
            val sr = newTvSeriesSearchResponse(title, "$mainUrl/movie/$id/x", TvType.AsianDrama) {
                this.posterUrl = cover
            }
            if (seen.add(sr.url)) out.add(sr)
        }
        return out
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "home" to "Home",
        "channel:trending" to "Trending",
        "channel:must-sees" to "Must Sees",
        "channel:hidden-gems" to "Hidden Gems",
        "genre:161" to "Romance",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        var hasNext = false
        val items = try {
            when {
                request.data == "home" -> if (page > 1) emptyList() else {
                    val pp = pageProps(apiGet("$mainUrl/"))
                    val list = mutableListOf<SearchResponse>()
                    list.addAll(parseBooks(pp?.optJSONArray("bigList")))
                    val small = pp?.optJSONArray("smallData")
                    if (small != null) {
                        for (i in 0 until small.length()) {
                            list.addAll(parseBooks(small.optJSONObject(i)?.optJSONArray("items")))
                        }
                    }
                    list.distinctBy { it.url }
                }
                request.data.startsWith("channel:") -> if (page > 1) emptyList() else {
                    val slug = request.data.substringAfter("channel:")
                    val pp = pageProps(apiGet("$mainUrl/channel/$slug"))
                    parseBooks(pp?.optJSONObject("moreData")?.optJSONArray("items"))
                }
                request.data.startsWith("genre:") -> {
                    val gid = request.data.substringAfter("genre:")
                    val pp = pageProps(apiGet(if (page <= 1) "$mainUrl/genres/$gid" else "$mainUrl/genres/$gid/$page"))
                    hasNext = page < (pp?.optInt("pages", 1) ?: 1)
                    parseBooks(pp?.optJSONArray("bookList"))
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
            val pp = pageProps(apiGet("$mainUrl/search?searchValue=$q"))
            val items = parseBooks(pp?.optJSONArray("bookList"))
            dbg("search '$query' -> ${items.size} items")
            items
        } catch (e: Throwable) {
            dbg("search '$query' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse {
        dbg("load $url")
        val bookId = url.substringAfter("/movie/").substringBefore("/")
        val pp = pageProps(apiGet("$mainUrl/movie/$bookId/x"))
        val book = pp?.optJSONObject("bookInfo")
        val chapters = pp?.optJSONArray("chapterList")

        val title = book?.optString("bookName")?.ifBlank { null } ?: "DramaBox"
        val poster = book?.optString("cover")?.ifBlank { null }
        val plot = book?.optString("introduction")?.ifBlank { null }

        val tags = mutableListOf<String>()
        book?.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).ifBlank { null }?.let { tags.add(it) }
            }
        }
        book?.optString("typeTwoName")?.ifBlank { null }?.let { tags.add(it) }
        book?.optString("language")?.ifBlank { null }?.let { tags.add(it) }

        val episodes = mutableListOf<Episode>()
        if (chapters != null) {
            for (i in 0 until chapters.length()) {
                val c = chapters.optJSONObject(i) ?: continue
                val cid = c.optString("id")
                if (cid.isBlank()) continue
                val idx = c.optInt("index", i)
                val locked = c.optString("unlock").lowercase() != "true"
                val data = JSONObject().apply {
                    put("bookId", bookId)
                    put("chapterId", cid)
                }.toString()
                episodes.add(newEpisode(data) {
                    this.name = "Episode ${idx + 1}" + if (locked) " 🔒" else ""
                    this.season = 1
                    this.episode = idx + 1
                    this.posterUrl = c.optString("cover").ifBlank { poster }
                })
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.distinct().take(20)
        }
    }

    // ---------------------------------------------------------------- playback

    private suspend fun emit(url: String, hls: Boolean, callback: (ExtractorLink) -> Unit): Boolean {
        if (url.isBlank()) return false
        callback.invoke(
            newExtractorLink(name, "$name ${if (hls) "HLS" else "Video"}", url,
                if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.quality = Qualities.Unknown.value
                this.referer = "$mainUrl/"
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
    ): Boolean {
        dbg("loadLinks ${data.take(200)}")
        val obj = try {
            JSONObject(data)
        } catch (_: Throwable) {
            return false
        }
        val bookId = obj.optString("bookId")
        val chapterId = obj.optString("chapterId")
        if (bookId.isBlank() || chapterId.isBlank()) return false

        val chapters = try {
            pageProps(apiGet("$mainUrl/movie/$bookId/x"))?.optJSONArray("chapterList")
        } catch (e: Throwable) {
            dbg("chapter refresh failed: ${e.message}")
            null
        } ?: return false

        var target: JSONObject? = null
        for (i in 0 until chapters.length()) {
            val c = chapters.optJSONObject(i) ?: continue
            if (c.optString("id") == chapterId) {
                target = c
                break
            }
        }
        val chapter = target ?: return false

        var ok = false
        val hls = chapter.optString("m3u8Url")
        val mp4 = chapter.optString("mp4")
        if (hls.isNotBlank()) ok = emit(hls, true, callback) || ok
        if (mp4.isNotBlank()) ok = emit(mp4, false, callback) || ok

        DramaBoxSettings.lastLinkReport = if (ok) "OK: chapter $chapterId" else "VIP: chapter $chapterId has no public stream"
        if (!ok) DramaBoxSettings.toast("DramaBox: VIP episode - needs a DramaBox account")
        return ok
    }
}
