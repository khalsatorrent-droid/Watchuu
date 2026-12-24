package com.watchuu.mmshunt

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * MMSHunt (mmshunt.net) — built from the capture of 2026-11-09 14:15.
 *
 * An Invision Community forum, so the layout is its own:
 *
 *   listing   li.cForumRow -> a[href=/topic/<id>-<slug>/], thumbnail in .tthumb_wrap
 *   paging    path: /forum/<id>-<slug>/page/<n>
 *   search    /search/?&q=<query>&search_and_or=or
 *   detail    /topic/<id>-<slug>/  title from h1, poster og:image
 *
 * The video is never embedded. Each topic's first post is a list of links to file hosts, which is
 * what the capture shows:
 *
 *   https://d.torupload.com/…            https://krakenfiles.com/view/…/file.html
 *   https://vids.st/v/4007               https://luluvdo.com/…      (four of them)
 *   https://vidara.to/v/…                …
 *
 * so every external link in the post is handed to Cloudstream's own extractors rather than parsed
 * here - luluvdo, streamtape, vids.st and the rest each have one, and that is the only thing that
 * can turn those pages into a stream. Links to hosts with no extractor are dropped rather than
 * offered as dead entries, and anything that is already a direct mp4/m3u8 is taken as-is.
 */
class MmshuntProvider : MainAPI() {
    override var mainUrl = "https://mmshunt.net"
    override var name = "MMSHunt"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    private val cf = CloudflareKiller()

    override val mainPage = mainPageOf(
        "forum/11-desi-latest-videos-hd-sd" to "Desi Latest Videos",
        "forum/12-desi-old-videos-hdsd" to "Desi Old Videos",
        "forum/15-desi-latest-semi-nude-masked-no-face-videospics" to "Semi Nude Masked",
        "forum/16-overseas-desi-videosphotos" to "Overseas Desi",
        "forum/17-desi-models-webcam-girls-lust-webmovies" to "Models & Webcam",
        "forum/18-live-streams-tango-videos" to "Live Streams & Tango"
    )

    private fun userAgent(): String = UA

    /** cookies the site has handed to this session; the image requests need them too */
    private val sessionCookies = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Invision's csrf key, taken from a form on any page - the pager's ajax calls carry it */
    @Volatile
    private var csrfKey: String? = null

    /** the first item of the last page served, so a repeated answer is never shown as new */
    @Volatile
    private var lastFirstItem: String? = null

    private suspend fun fetch(
        url: String,
        referer: String = "$mainUrl/",
        ajax: Boolean = false
    ): String? = runCatching {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = userAgent()
        headers["Accept-Language"] = "en-US,en;q=0.9"
        headers["Referer"] = referer
        if (ajax) {
            // this is what the site's own pager sends; without it Invision answers a later page
            // with the first page in full, which reads as pagination silently stopping
            headers["X-Requested-With"] = "XMLHttpRequest"
            headers["Accept"] = "application/json, text/javascript, */*; q=0.01"
        } else {
            headers["Accept"] = "text/html,application/xhtml+xml,*/*;q=0.8"
        }
        val res = app.get(
            url,
            headers = headers,
            interceptor = cf,
            timeout = 30L
        )
        res.cookies.forEach { (k, v) -> if (k.isNotBlank()) sessionCookies[k] = v }
        val text = res.text
        Regex("""name=["']csrfKey["']\s+value=["']([a-f0-9]{20,})["']""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.let { csrfKey = it }
        text
    }.getOrNull()?.takeIf { body ->
        // page 2 and beyond can come back as an ajax fragment with no <html> wrapper, so the
        // check is "is this the page's content", not "is this a whole document"
        body.contains("<html", true) ||
            body.contains("tthumb_gal_item", true) ||
            body.contains("ipsDataItem", true) ||
            body.contains("commentContent", true)
    }

    // ── Listings ───────────────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = "$mainUrl/${request.data.trim('/')}"

        if (page <= 1) {
            val html = fetch("$base/") ?: return newHomePageResponse(request.name, emptyList(), false)
            val items = cards(Jsoup.parse(html))
            return newHomePageResponse(request.name, items, hasNext = pagesAfter(html, page, items))
        }

        /**
         * Later pages are the site's own pager calls. Its ajax list form is
         *
         *   /forum/<id>-<slug>/page/<n>/?listResort=1&csrfKey=<key>
         *
         * and it also sends X-Requested-With: XMLHttpRequest. Without that header Invision answers
         * a later page with the first page in full, which is why paging used to stop after a few
         * pages. Every form is tried in turn, a repeat of the previous page is rejected, and if
         * nothing answers the first page is reloaded to refresh the csrf key and the call retried.
         */
        // what the previous page started with, so a repeated answer is caught even deep in the list
        val previousFirst = lastFirstItem

        val attempts = ArrayList<Pair<String, Boolean>>() // url to isAjax
        csrfKey?.let { attempts.add("$base/page/$page/?listResort=1&csrfKey=$it" to true) }
        attempts.add("$base/page/$page/?listResort=1" to true)
        attempts.add("$base/page/$page/" to false)

        for ((url, ajax) in attempts) {
            val html = fetch(url, referer = url, ajax = ajax) ?: continue
            val items = cards(Jsoup.parse(html))
            if (items.isEmpty()) continue
            if (previousFirst != null && items.first().url == previousFirst) continue
            lastFirstItem = items.first().url
            return newHomePageResponse(request.name, items, hasNext = pagesAfter(html, page, items))
        }

        // nothing answered: reload the first page to refresh the csrf key, then try once more
        fetch("$base/")
        csrfKey?.let { key ->
            val url = "$base/page/$page/?listResort=1&csrfKey=$key"
            val html = fetch(url, referer = url, ajax = true)
            if (html != null) {
                val items = cards(Jsoup.parse(html))
                if (items.isNotEmpty() && items.first().url != previousFirst) {
                    lastFirstItem = items.first().url
                    return newHomePageResponse(request.name, items, hasNext = pagesAfter(html, page, items))
                }
            }
        }

        return newHomePageResponse(request.name, emptyList(), false)
    }

    /** the pager states how many pages there are; fall back to "there were items" */
    private fun pagesAfter(html: String, page: Int, items: List<SearchResponse>): Boolean {
        val total = Regex("""data-ipsPagination-pages=["']?(\d+)""").find(html)
            ?.groupValues?.get(1)?.toIntOrNull()
        return if (total != null) page < total else items.isNotEmpty()
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()

        // Invision's search wants a csrf key in the url it generates, but answers ?q= on its own.
        // Keep fetching until there are no more pages.
        val all = ArrayList<SearchResponse>()
        var p = 1
        while (true) {
            val pageParam = if (p == 1) "" else "&page=$p"
            val html = fetch("$mainUrl/search/?&q=$q$pageParam&search_and_or=or") ?: break
            val items = cards(Jsoup.parse(html))
            if (items.isEmpty()) break
            all.addAll(items)
            if (!pagesAfter(html, p, items)) break
            p++
        }
        return all.distinctBy { it.url }
    }

    private suspend fun cards(doc: org.jsoup.nodes.Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()

        // The forum listing is a grid of div.tthumb_gal_item, not the li rows used elsewhere on the
        // site - and that grid is where the poster actually is:
        //
        //   <div class="tthumb_gal_item"><div class="tthumb_gal_border">
        //     <div class="tthumb_gal_item_img"><a href="/topic/…"><img src="…/topic_45792.thumb.jpg…">
        //
        // Those cards carry no data-background-src at all (that attribute only exists on the home
        // page's rows), which is why every poster came back empty. The li selectors stay as
        // fallbacks for search results and other listing types.
        //
        // plain loops rather than forEach: toSearchResult is suspend now, since it downloads the
        // poster to a local file, and a non-suspend lambda cannot call it
        for (row in doc.select(
            "div.tthumb_gal_item, li.cForumRow, li.ipsDataItem, li.ipsStreamItem, .ipsDataItem"
        )) {
            row.toSearchResult()?.let { out.add(it) }
        }

        // a search page may list bare topic links instead of rows
        if (out.isEmpty()) {
            for (a in doc.select("a[href*=/topic/]")) {
                a.toSearchResult()?.let { out.add(it) }
            }
        }
        return out.distinctBy { it.url }
    }

    /**
     * The tthumb plugin paints its thumbnail from a data attribute, not from an img:
     *
     *   <div class="tthumb_standard"
     *        data-background-src="https://mmshunt.net/uploads/monthly_2026_11/topic_45792.thumb.jpg...">
     *     <img ...>    <- injected later by the plugin, the 157x350 one
     *
     * The inline style holds only spacer.png, so reading style or src alone gives a placeholder.
     * data-background-src is asked for first, then a real img, then the style url, and the
     * ?do=tthumbGetImage endpoint only as a last resort.
     */
    private fun posterOf(card: Element): String? {
        card.selectFirst("[data-background-src]")
            ?.attr("data-background-src")?.trim()?.ifBlank { null }
            ?.let { return absolute(it) }

        card.selectFirst("img[data-src], img[src]")?.let { img ->
            listOf(img.attr("data-src"), img.attr("src"))
                .firstOrNull { it.isNotBlank() && !it.contains("spacer", true) && !it.startsWith("data:") }
                ?.let { return absolute(it) }
        }

        card.selectFirst("[style*=background-image]")?.attr("style")?.let { style ->
            Regex("""url\(\s*['"]?([^'")]+)['"]?\s*\)""").find(style)?.groupValues?.get(1)
                ?.takeIf { !it.contains("spacer", true) && !it.startsWith("data:") }
                ?.let { return absolute(it) }
        }

        card.selectFirst("[data-ipsHover-target]")?.attr("data-ipsHover-target")
            ?.trim()?.ifBlank { null }
            ?.let { return absolute(it) }

        return null
    }

    private fun absolute(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http") -> url
        else -> fixUrl(url)
    }

    /**
     * Posters are fetched here and handed to the app as a local file.
     *
     * The artwork sits behind the same Cloudflare as the pages, and whether the app's own image
     * loader applies posterHeaders is not something an extension can rely on - so instead of
     * pointing at a url that may be refused, the image is downloaded with the session's headers,
     * cached by its file name, and offered as file:///…. That removes the image request from the
     * app entirely: whatever the loader does, the bytes are already local.
     */
    private suspend fun posterFor(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (!url.startsWith("http")) return url

        val ctx = appContext ?: return url
        val name = url.substringAfterLast('/').substringBefore('?')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { url.hashCode().toString() }
        val dir = File(ctx.cacheDir, "mmshunt_posters").apply { mkdirs() }
        val file = File(dir, name)
        if (file.exists() && file.length() > 1024) return "file://${file.absolutePath}"

        return withContext(Dispatchers.IO) {
            runCatching {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 20_000
                conn.instanceFollowRedirects = true
                posterHeaders().forEach { (k, v) -> conn.setRequestProperty(k, v) }
                val code = conn.responseCode
                if (code !in 200..299) return@runCatching url
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                if (bytes.size < 512) return@runCatching url
                file.writeBytes(bytes)
                "file://${file.absolutePath}"
            }.getOrDefault(url)
        }
    }

    private fun posterHeaders(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = userAgent()
        h["Referer"] = "$mainUrl/"
        h["Accept"] = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        h["Accept-Language"] = "en-US,en;q=0.9"

        // the images sit behind the same Cloudflare as the pages, so they need the session the
        // pages earned - cf_clearance and the ips4_* cookies. Those live in the http jar, not in
        // the WebView's CookieManager, so both are read and merged.
        val harvested = sessionCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val jar = runCatching { android.webkit.CookieManager.getInstance().getCookie(mainUrl) }
            .getOrNull().orEmpty()
        val cookie = listOf(harvested, jar).filter { it.isNotBlank() }.joinToString("; ")
        if (cookie.isNotBlank()) h["Cookie"] = cookie
        return h
    }

    private suspend fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a[href*=/topic/]") ?: return null
        val href = a.attr("href").trim()
        if (href.isBlank()) return null

        val title = a.attr("title").trim().ifBlank { null }
            ?: selectFirst("div.tthumb_gal_title a[title]")?.attr("title")?.trim()?.ifBlank { null }
            ?: a.attr("alt").trim().ifBlank { null }
            ?: selectFirst("h4, h3, .ipsDataItem_title")?.text()?.trim()?.ifBlank { null }
            ?: a.text().trim().ifBlank { null }
            ?: return null

        val poster = posterFor(posterOf(this))

        return newMovieSearchResponse(title, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = posterHeaders()
        }
    }

    // ── Detail ─────────────────────────────────────────────────────────────────

    /** Extract all stream-candidate links from the first post. */
    private fun extractPostLinks(post: Element): List<String> {
        val hosts = LinkedHashMap<String, String>()
        post.select("a[href]").forEach { a ->
            val href = a.attr("href").replace("&amp;", "&").trim()
            if (!href.startsWith("http")) return@forEach
            if (href.contains("mmshunt.net", true)) return@forEach
            if (isNotMediaHost(href)) return@forEach
            if (hosts.containsKey(href)) return@forEach
            hosts[href] = hostLabel(href)
        }
        Regex("""https?://[^\s"'<>\\]+\.(?:mp4|m3u8)[^\s"'<>\\]*""")
            .findAll(post.html())
            .map { it.value.replace("&amp;", "&") }
            .forEach { url -> if (!hosts.containsKey(url)) hosts[url] = "direct" }
        return hosts.keys.toList()
    }

    /** Derive a short label from a hoster URL for the episode name. */
    private fun linkLabel(url: String, index: Int): String {
        val host = hostLabel(url)
        return "Link ${index + 1} — ${host.substringBefore('.').replaceFirstChar { it.uppercase() }}"
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = fetch(url) ?: return null
        val doc = Jsoup.parse(html)

        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: url.trimEnd('/').substringAfterLast('/').replace('-', ' ')
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            ?.let { posterFor(it) }
            ?: posterFor(posterOf(doc))
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }

        // Extract links from first post — each becomes a separate episode
        val post = doc.selectFirst("[data-role=commentContent]")
            ?: doc.selectFirst(".cPost_contentWrap")
        val streamLinks = post?.let { extractPostLinks(it) } ?: emptyList()

        if (streamLinks.isEmpty()) {
            return newMovieLoadResponse(title, url, TvType.NSFW, url) {
                this.posterUrl = poster
                this.plot = plot
                this.posterHeaders = posterHeaders()
            }
        }

        val episodes = streamLinks.mapIndexed { i, link ->
            newEpisode(link) {
                this.name = linkLabel(link, i)
                this.episode = i + 1
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.posterHeaders = posterHeaders()
        }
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
        // If data is a direct hoster URL (episode mode), resolve just that one link
        if (data.startsWith("http") && !data.contains("mmshunt.net", true)) {
            return resolveOneLink(data, data, subtitleCallback, callback)
        }

        // Fallback: data is a topic URL (movie mode), extract all links
        val html = fetch(data) ?: return false
        val doc = Jsoup.parse(html)
        val post = doc.selectFirst("[data-role=commentContent]")
            ?: doc.selectFirst(".cPost_contentWrap")
            ?: doc
        val links = extractPostLinks(post)
        if (links.isEmpty()) return false

        var found = false
        links.forEach { link ->
            if (resolveOneLink(link, data, subtitleCallback, callback)) found = true
        }
        return found
    }

    /** Resolve a single hoster link into extractor links. */
    private suspend fun resolveOneLink(
        link: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val label = hostLabel(link)

        // A direct file needs no extractor
        if (Regex("""\.(mp4|m3u8)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(link)) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name · $label",
                    url = link,
                    type = if (link.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf("Referer" to referer, "User-Agent" to userAgent(), "Accept" to "*/*")
                }
            )
            return true
        }

        // Try Cloudstream's extractors
        var found = false
        val got = mutableListOf<ExtractorLink>()
        runCatching { loadExtractor(link, referer, subtitleCallback) { got.add(it) } }

        // No extractor: read the page for a file or an embed
        if (got.isEmpty()) {
            resolveGeneric(link, referer).forEach { media ->
                callback.invoke(
                    newExtractorLink(
                        source = name, name = "$name · $label", url = media,
                        type = if (media.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = link
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("Referer" to link, "User-Agent" to userAgent(), "Accept" to "*/*")
                    }
                )
                found = true
            }
        }
        got.forEach { extracted ->
            callback.invoke(
                newExtractorLink(
                    source = extracted.source ?: name,
                    name = if (extracted.name.isBlank()) label else extracted.name,
                    url = extracted.url, type = extracted.type
                ) {
                    this.referer = extracted.referer.ifBlank { referer }
                    this.quality = extracted.quality
                    this.headers = extracted.headers
                }
            )
            found = true
        }
        return found
    }

    /** image hosts and social links sit in the same post; they are never a video */
    private val notMedia = listOf(
        "imagetwist", "imgur", "postimg", "pixhost", "imgbb", "ibb.co", "imagebam",
        "twitter.com", "x.com", "facebook", "instagram", "t.me", "telegram",
        "reddit.com", "discord", "whatsapp", "wa.me", "pinterest", "tumblr"
    )

    private fun isNotMediaHost(url: String): Boolean {
        val host = Regex("""^https?://([^/]+)""").find(url)?.groupValues?.get(1).orEmpty()
        return notMedia.any { host.contains(it, true) }
    }

    /**
     * Some of the hosts in these posts have no Cloudstream extractor. Rather than drop them, the
     * page is fetched and searched for a file or an embed: a direct mp4/m3u8, or an iframe whose
     * src can be handed to the extractors in turn. One level deep only, so this cannot run away.
     */
    private suspend fun resolveGeneric(url: String, referer: String): List<String> {
        val html = fetch(url, referer) ?: return emptyList()
        val out = LinkedHashSet<String>()

        Regex("""https?://[^\s"'<>\\]+\.(?:mp4|m3u8)[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.value.replace("&amp;", "&") }.forEach { out.add(it) }

        // an embed inside the page, tried through the extractors
        Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1] }.forEach { src ->
                val frame = if (src.startsWith("//")) "https:$src" else src
                if (!frame.startsWith("http")) return@forEach
                val got = mutableListOf<String>()
                runCatching {
                    loadExtractor(frame, url, { _ -> }) { link -> got.add(link.url) }
                }
                out.addAll(got)
            }

        return out.toList()
    }

    private fun hostLabel(url: String): String =
        Regex("""^https?://([^/]+)""").find(url)?.groupValues?.get(1)
            ?.removePrefix("www.") ?: "link"

    companion object {
        /** set by the plugin so posters can be cached on disk */
        @Volatile
        var appContext: android.content.Context? = null

        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.8078.47 Mobile Safari/537.36"
    }
}
