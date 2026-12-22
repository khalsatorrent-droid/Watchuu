package com.watchuu.camraja

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import java.net.URLEncoder
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * camraja.com - built from the capture of 2026-12-02 18:08.
 *
 * A WordPress site on the RetroTube theme, entirely behind Cloudflare's managed challenge, so
 * every camraja.com page goes through [CamrajaBrowser] (gear icon -> "Solve Cloudflare now").
 *
 *   listing   article.loop-video.thumb-block > a[href][title], img.video-main-thumb, span.duration
 *   paging    /page/<n>/ in front of any listing:  /page/2/,  /page/2/?filter=popular,
 *             /tag/couple/page/2/,  /page/2/?s=face   - and every paged page carries
 *             <link rel="next"> while there is a further page
 *   rows      /?filter=latest | popular | most-viewed | longest  (the site's own sort links)
 *             /tag/couple/, /tag/solo/, /tag/threesome/  (the most used tags in the capture)
 *   search    /?s=<query>
 *   detail    /<slug>/  h1.entry-title, og:image, itemprop=duration (P0DT0H17M20S),
 *             a.label tags, and 26 related cards
 *
 * Each post carries the same video on two hosts, both listed under "Download Links":
 *   lplaygo.com/<code>     - a LuluStream mirror, also the post's player iframe (lplaygo.com/e/<code>)
 *   mixdrop.top/f/<code>   - MixDrop
 */
class CamrajaProvider : MainAPI() {
    override var mainUrl = "https://camraja.com"
    override var name = "Camraja"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    override val mainPage = mainPageOf(
        "?filter=latest" to "Latest",
        "?filter=popular" to "Popular",
        "?filter=most-viewed" to "Most viewed",
        "?filter=longest" to "Longest",
        "tag/couple/" to "Couple shows",
        "tag/solo/" to "Solo shows",
        "tag/threesome/" to "Threesome shows",
    )

    private suspend fun fetch(url: String, referer: String = "$mainUrl/"): String? {
        val body = CamrajaBrowser.html(url, referer) ?: return null
        return if (looksLikePage(body)) body else null
    }

    private fun looksLikePage(body: String): Boolean =
        body.contains("loop-video", true) || body.contains("responsive-player", true) ||
            body.contains("entry-title", true) || body.contains("videos-list", true)

    /**
     * The url of page [page] of a listing. A path listing (`tag/couple/`) pages as
     * `tag/couple/page/2/`; a query listing (`?filter=popular`, `?s=x`) pages as `page/2/?filter=popular`.
     */
    private fun pageUrl(listing: String, page: Int): String {
        val query = if (listing.startsWith("?")) listing else ""
        val path = if (listing.startsWith("?")) "" else listing.trim('/')
        val base = if (path.isEmpty()) mainUrl else "$mainUrl/$path"
        return if (page <= 1) "$base/$query" else "$base/page/$page/$query"
    }

    /** True while the page links a following page (rel=next, or the theme's pagination arrow). */
    private fun hasNextPage(doc: Document, page: Int): Boolean {
        if (doc.selectFirst("link[rel=next]") != null) return true
        if (doc.selectFirst(".pagination a.next, a.next.page-numbers") != null) return true
        // the theme's numbered pager: is there a link to page + 1?
        return doc.select(".pagination a[href], .page-numbers[href]").any {
            it.attr("href").contains("/page/${page + 1}/")
        }
    }

    // ── Listings ───────────────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val html = fetch(pageUrl(request.data, page))
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val doc = Jsoup.parse(html, mainUrl)
        val items = cards(doc)
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = true),
            hasNext = items.isNotEmpty() && hasNextPage(doc, page)
        )
    }

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val html = fetch(pageUrl("?s=" + URLEncoder.encode(q, "UTF-8"), page))
            ?: return newSearchResponseList(emptyList(), false)
        val doc = Jsoup.parse(html, mainUrl)
        val items = cards(doc)
        return newSearchResponseList(items, items.isNotEmpty() && hasNextPage(doc, page))
    }

    private fun cards(doc: Document): List<SearchResponse> =
        doc.select("article.loop-video, article.thumb-block")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
        if (!href.startsWith(mainUrl)) return null

        val img = selectFirst("img")
        val title = a.attr("title").trim().ifBlank { null }
            ?: selectFirst("header span, .entry-header span")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null

        val poster = attr("data-main-thumb").ifBlank { null }
            ?: img?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = CamrajaBrowser.posterHeaders()
        }
    }

    // ── Detail ─────────────────────────────────────────────────────────────────

    override suspend fun load(url: String): LoadResponse? {
        val html = fetch(url) ?: return null
        val doc = Jsoup.parse(html, mainUrl)

        val title = doc.selectFirst("h1.entry-title")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: return null

        val poster = doc.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val tags = doc.select("a.label[href*=/tag/], a.label[href*=/actor]")
            .map { it.attr("title").ifBlank { it.text() }.trim() }
            .filter { it.isNotBlank() }.distinct()
        val minutes = isoMinutes(doc.selectFirst("meta[itemprop=duration]")?.attr("content"))
        val year = doc.selectFirst("meta[itemprop=uploadDate]")?.attr("content")?.take(4)?.toIntOrNull()

        // the related cards sit below the post; the post itself is not one of them
        val related = cards(doc).filter { it.url.trimEnd('/') != url.trimEnd('/') }

        // the hoster links travel with the item, so playing does not need the protected page again
        val links = hosterLinks(doc)

        return newMovieLoadResponse(title, url, TvType.NSFW, LinkData(url, links).toJson()) {
            this.posterUrl = poster
            this.posterHeaders = CamrajaBrowser.posterHeaders()
            this.plot = title
            this.tags = tags
            this.year = year
            this.duration = minutes
            this.recommendations = related
        }
    }

    data class LinkData(val page: String, val links: List<String>)

    /**
     * Every hoster url the post names: the player iframe, the "Download Links" anchors, and the
     * same links repeated in og:description (kept as a fallback for a page whose body was trimmed).
     */
    private fun hosterLinks(doc: Document): List<String> {
        val found = LinkedHashSet<String>()
        doc.select(".responsive-player iframe[src], .video-player iframe[src]").forEach { found.add(it.attr("src").trim()) }
        doc.select(".video-description a[href], .entry-content a[href]").forEach { found.add(it.attr("href").trim()) }
        val described = doc.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
        HOSTER.findAll(described).forEach { found.add(it.value) }
        return found.filter { HOSTER.matches(it) }.map { normalise(it) }.distinct()
    }

    /** lplaygo.com/<code>, lplaygo.com/e/<code> -> lplaygo.com/e/<code>; mixdrop /f/ -> /e/. */
    private fun normalise(url: String): String {
        val u = url.trim().replace("http://", "https://")
        Regex("""^https://(?:www\.)?lplaygo\.com/(?:e/|d/)?([a-z0-9]+)""", RegexOption.IGNORE_CASE).find(u)?.let {
            return "https://lplaygo.com/e/${it.groupValues[1]}"
        }
        return u.replace("/f/", "/e/")
    }

    private fun isoMinutes(iso: String?): Int? {
        val m = Regex("""P(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""").find(iso ?: return null) ?: return null
        val total = (m.groupValues[1].toIntOrNull() ?: 0) * 1440 + (m.groupValues[2].toIntOrNull() ?: 0) * 60 +
            (m.groupValues[3].toIntOrNull() ?: 0) + if ((m.groupValues[4].toIntOrNull() ?: 0) >= 30) 1 else 0
        return total.takeIf { it > 0 }
    }

    // ── Streams ────────────────────────────────────────────────────────────────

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
        val parsed = tryParseJson<LinkData>(data)
        val page = parsed?.page ?: data
        var links = parsed?.links.orEmpty()
        val report = StringBuilder()
        if (links.isEmpty()) {
            // an item saved before its links were known: read the post again
            val html = fetch(page)
            if (html == null) {
                CamrajaSettings.lastLinkReport = "Could not open the post (Cloudflare?): $page"
                return false
            }
            links = hosterLinks(Jsoup.parse(html, mainUrl))
        }
        report.append("Post: ").append(page).append('\n')

        var found = false
        for (link in links) {
            val got = when {
                link.contains("lplaygo.com", true) -> lulu(link, page, subtitleCallback, callback)
                else -> runCatching { loadExtractor(link, "$mainUrl/", subtitleCallback, callback) }.getOrDefault(false)
            }
            report.append(if (got) "ok   " else "none ").append(link).append('\n')
            if (got) found = true
        }
        if (links.isEmpty()) report.append("The post names no video host.\n")
        CamrajaSettings.lastLinkReport = report.toString().trim()
        return found
    }

    /**
     * lplaygo.com/e/<code> is the page the post itself plays: a packed JW Player setup whose
     * sources[0].file is an HLS master on the tnmr.org CDN, fetched with Referer/Origin lplaygo.com
     * (all as in the capture). Cloudstream's own LuluStream extractor (registered for lplaygo.com)
     * is the fallback; it reads the same player through the host's /dl endpoint instead.
     */
    private suspend fun lulu(
        embed: String,
        page: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val host = "https://lplaygo.com"
        val master = runCatching {
            val html = app.get(
                embed,
                referer = "$mainUrl/",
                headers = mapOf("User-Agent" to CamrajaBrowser.userAgent()),
                timeout = 20L
            ).text
            val script = getAndUnpack(html)
            FILE.find(script)?.groupValues?.get(1) ?: FILE.find(html)?.groupValues?.get(1)
        }.getOrNull()?.replace("\\/", "/")

        if (master != null && master.contains(".m3u8")) {
            // generateM3u8 labels each variant by the RESOLUTION its playlist states
            val links = runCatching {
                M3u8Helper.generateM3u8(
                    source = "$name · LuluStream",
                    streamUrl = master,
                    referer = "$host/",
                    headers = mapOf(
                        "Origin" to host,
                        "User-Agent" to CamrajaBrowser.userAgent()
                    )
                )
            }.getOrDefault(emptyList())
            if (links.isNotEmpty()) {
                links.forEach(callback)
                return true
            }
        }
        return runCatching { loadExtractor(embed, page, subtitleCallback, callback) }.getOrDefault(false)
    }

    private companion object {
        val HOSTER = Regex("""https?://(?:www\.)?(?:lplaygo\.com|mixdrop\.[a-z]+|mxdrop\.[a-z]+)/[A-Za-z0-9/_-]+""", RegexOption.IGNORE_CASE)
        val FILE = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']""")
    }
}
