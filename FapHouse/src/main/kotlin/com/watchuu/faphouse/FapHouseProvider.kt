package com.watchuu.faphouse

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * FapHouse (faphouse2.com) - adult video site.
 *
 * The site is server rendered, so listings, search and video pages are scraped
 * from HTML. Playback URLs live in the video page:
 *   - anonymous visitors get the public trailer (mp4 on video-nss.fhcdnmedia.online),
 *   - a logged-in session can get the full video.
 * The optional "session cookies" setting is sent with every request so a premium
 * account can be used. Nothing is bypassed server side - the site simply refuses
 * full streams without an entitled session.
 */
class FapHouseProvider : MainAPI() {
    override var mainUrl = "https://faphouse2.com"
    override var name = "FapHouse"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val TAG = "FapHouse"
    private val userAgent = "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (FapHouseSettings.debugLog) {
            Log.d(TAG, msg)
            FapHouseSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun headers(): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        val cookies = FapHouseSettings.cookies.trim()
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
        throw lastError ?: ErrorLoadingException("FapHouse: request failed")
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "/videos" to "Latest",
        "/best" to "Best",
        "/c/indian/videos" to "Indian",
        "/c/desi/videos" to "Desi",
        "/c/japanese/videos" to "Japanese",
        "/c/russian/videos" to "Russian",
        "/c/milf/videos" to "MILF",
        "/c/teen/videos" to "Teen",
        "shorts" to "Shorts (Free)",
    )

    /** CloudStream pages are 1-based, the site's page query too (page 1 has no param). */
    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        val sep = if (base.contains("?")) "&" else "?"
        return "$base${sep}page=$page"
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a.t-vl[href]")
            ?: selectFirst("a[href^='/videos/']")
            ?: return null
        val href = a.attr("href").substringBefore('#').trim()
        if (!href.startsWith("/videos/")) return null

        val title = selectFirst("div.t-tc")?.attr("title")?.trim()?.ifBlank { null }
            ?: selectFirst("a.t-tv")?.text()?.trim()?.ifBlank { null }
            ?: return null

        val poster = selectFirst("img.t-i")?.attr("src")?.ifBlank { null }
            ?: selectFirst("img[src]")?.attr("src")?.ifBlank { null }

        return newMovieSearchResponse(title, "$mainUrl$href", TvType.NSFW) {
            this.posterUrl = poster?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
        }
    }

    private fun cards(doc: Document): List<SearchResponse> =
        doc.select("div[data-el=Thumb]")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

    private val nextMomentRegex = Regex("\"nextMomentUrl\":\"([^\"]+)\"")

    /**
     * The shorts feed is a swipe chain: each page embeds one free full clip and the
     * URL of the next one. Walk it a few steps to fill a home row.
     */
    private suspend fun loadShorts(limit: Int): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        var next: String? = "$mainUrl/shorts"
        while (out.size < limit) {
            val current = next ?: break
            if (!seen.add(current)) break
            val html = apiGet(current)
            val doc = Jsoup.parse(html)
            val title = doc.selectFirst("[data-testid=video-title]")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()?.ifBlank { null }
            val poster = doc.selectFirst("video[poster]")?.attr("poster")?.ifBlank { null }
                ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.ifBlank { null }
            if (title != null) {
                out.add(newMovieSearchResponse(title, current, TvType.NSFW) { this.posterUrl = poster })
            }
            val raw = nextMomentRegex.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
            next = when {
                raw == null -> null
                raw.startsWith("http") -> raw
                raw.startsWith("/") -> "$mainUrl$raw"
                else -> "$mainUrl/$raw"
            }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "shorts") {
            val items = try {
                loadShorts(limit = 6)
            } catch (e: Throwable) {
                dbg("shorts failed: ${e.message}")
                emptyList()
            }
            dbg("main page ${request.name} page $page -> ${items.size} shorts")
            return newHomePageResponse(request.name, items, false)
        }
        val url = pageUrl("$mainUrl${request.data}", page)
        var hasNext = false
        val items = try {
            val doc = Jsoup.parse(apiGet(url))
            val parsed = cards(doc)
            hasNext = doc.select("a[href]").any { it.attr("href").contains("page=${page + 1}") }
            parsed
        } catch (e: Throwable) {
            dbg("main page ${request.name} failed: ${e.message}")
            emptyList()
        }
        dbg("main page ${request.name} page $page -> ${items.size} videos")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isBlank()) return emptyList()
        return try {
            val doc = Jsoup.parse(apiGet("$mainUrl/search/videos?q=$q"))
            val items = cards(doc)
            dbg("search '$query' -> ${items.size} videos")
            items
        } catch (e: Throwable) {
            dbg("search '$query' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- video details

    override suspend fun load(url: String): LoadResponse {
        dbg("load $url")
        if (url.contains("/shorts/")) {
            val doc = Jsoup.parse(apiGet(url))
            val title = doc.selectFirst("[data-testid=video-title]")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()?.ifBlank { null }
                ?: "FapHouse Short"
            val poster = doc.selectFirst("video[poster]")?.attr("poster")?.ifBlank { null }
            val tags = mutableListOf<String>()
            doc.select("[data-testid=categories-list] a").forEach { t ->
                val v = t.text().trim()
                if (v.isNotBlank()) tags.add(v)
            }
            doc.select("a[href^='/models/']").forEach { a ->
                val v = a.text().trim()
                if (v.isNotBlank()) tags.add(v)
            }
            return newMovieLoadResponse(title, url, TvType.NSFW, url) {
                this.posterUrl = poster
                this.tags = tags.distinct().take(20)
            }
        }

        val doc = Jsoup.parse(apiGet(url))

        val title = doc.selectFirst("h1.video__title")?.let { h1 ->
            val clone = h1.clone()
            clone.select("span").remove()
            clone.text().trim()
        }?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()?.ifBlank { null }
            ?: "FapHouse Video"

        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content")?.trim()?.ifBlank { null }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()?.ifBlank { null }

        val tags = mutableListOf<String>()
        doc.select("a.vid-c").forEach { t ->
            val v = t.text().trim()
            if (v.isNotBlank()) tags.add(v)
        }
        doc.select(".video-info-details a[href^='/models/'], .video-info-details a[href^='/studios/']").forEach { a ->
            val v = a.text().trim()
            if (v.isNotBlank()) tags.add(v)
        }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.distinct().take(20)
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

    private fun isWantedMedia(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (url.contains("/heat-preview/", true)) return false
        if (url.contains("thumb-ah.fhcdnmedia", true)) return false
        return url.contains(".mp4", true) || url.contains(".m3u8", true)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data
        dbg("loadLinks $pageUrl")

        val html = try {
            apiGet(pageUrl)
        } catch (e: Throwable) {
            dbg("video page failed: ${e.message}")
            FapHouseSettings.lastLinkReport = "FAILED: could not load $pageUrl (${e.message})"
            return false
        }
        val doc = Jsoup.parse(html)

        val media = LinkedHashSet<String>()

        doc.select("video[src], video source[src], source[src]").forEach { el ->
            val src = el.attr("src").trim()
            if (src.isNotBlank()) media.add(src.replace("&amp;", "&"))
        }
        doc.select("video[data-fallback]").forEach { el ->
            val src = el.attr("data-fallback").trim()
            if (src.isNotBlank()) media.add(src.replace("&amp;", "&"))
        }

        Regex("""https?://[^"'<>\s\\]+?\.(?:mp4|m3u8)[^"'<>\s\\]*""")
            .findAll(html.replace("\\/", "/"))
            .map { it.value.replace("&amp;", "&") }
            .filter { isWantedMedia(it) }
            .forEach { media.add(it) }

        val links = media
            .filter { isWantedMedia(it) }
            .distinct()
            .sortedWith(compareBy<String>({ it.contains("/trailer/", true) }, { -qualityOf(it) }))
            .take(20)

        dbg("media URLs: ${links.size}")
        links.forEach { url ->
            val quality = qualityOf(url)
            val isTrailer = url.contains("/trailer/", true)
            val label = buildString {
                append(name)
                if (isTrailer) append(" Trailer")
                if (quality != Qualities.Unknown.value) append(" ${quality}p")
            }
            callback.invoke(
                newExtractorLink(name, label, url, if (url.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.quality = quality
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("User-Agent" to userAgent)
                }
            )
        }

        var found = links.isNotEmpty()

        // Any player iframe (present when a session unlocks a different player).
        val iframes = doc.select("iframe[src]").map { it.attr("src").trim() }
            .filter { it.startsWith("http") }
            .filter { url -> listOf("googletagmanager", "google", "doubleclick", "facebook", "amazon-adsystem", "criteo", "taboola", "outbrain").none { url.contains(it, true) } }
            .distinct()
            .take(5)
        for (iframe in iframes) {
            dbg("iframe $iframe")
            try {
                if (loadExtractor(iframe, "$mainUrl/", subtitleCallback, callback)) found = true
            } catch (e: Throwable) {
                dbg("iframe extractor failed: ${e.message}")
            }
        }

        FapHouseSettings.lastLinkReport = if (found) {
            "OK: ${links.size} direct link(s), ${iframes.size} iframe(s)\n${links.joinToString("\n")}"
        } else {
            "FAILED: no playable media found on $pageUrl"
        }

        if (!found) {
            val premium = html.contains("Get full video") || html.contains("video-purchase")
            if (premium && FapHouseSettings.cookies.isBlank()) {
                FapHouseSettings.toast("FapHouse: premium video - add your session cookies in settings")
            } else {
                FapHouseSettings.toast("FapHouse: no playable media found")
            }
        }

        return found
    }
}
