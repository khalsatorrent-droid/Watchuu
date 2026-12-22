package com.watchuu.familypornhd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * familypornhd.com - WordPress ("bimber" theme). Listings are article cards; each post embeds a
 * "Fire HLS Player" (firevideoplayer.com) iframe such as https://<host>/video/<hash>. The player
 * exposes the stream with a POST to /player/index.php?data=<hash>&do=getVideo whose JSON carries
 * "securedLink" - the signed master.m3u8 - so no decryption is needed.
 */
class FamilyPornHDProvider : MainAPI() {
    override var mainUrl = FamilyPornHDSettings.siteUrl
    override var name = "FamilyPornHD"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    /** Every page goes through the Cloudflare bypass (saved cookie -> hidden browser -> solver). */
    private suspend fun fetch(url: String): String = FamilyPornHDBrowser.get(url, "$mainUrl/")

    // "" is the site root (latest). Each row pages with /<path>/page/N/.
    override val mainPage = mainPageOf(
        "" to "Latest",
        "category/family-therapy-porn2/" to "Family Therapy",
        "category/stepsiblingscaughtporn/" to "Step Siblings Caught",
        "category/mypervyfamilyporn/" to "My Pervy Family",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = mainUrl.trimEnd('/') + "/" + request.data.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val url = if (page > 1) "${base}page/$page/" else base

        val doc = Jsoup.parse(fetch(url))
        val items = doc.cards().mapNotNull { it.toSearchResult() }.distinctBy { it.url }
        val hasNext = items.isNotEmpty() &&
            doc.selectFirst("link[rel=next], .nav-links a.next, .g1-pagination a.next, a.g1-load-more[href]") != null

        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = Jsoup.parse(fetch("$mainUrl/?s=$q"))
        return doc.cards().mapNotNull { it.toSearchResult() }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = Jsoup.parse(fetch(url))
        val title = (doc.selectFirst("h1.entry-title")?.text() ?: doc.selectFirst("h1")?.text()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: "Video").trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst("meta[name=og:image]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst(".entry-content img, article img, .g1-featured img")?.let { img ->
                listOf("data-src", "data-original", "src").firstNotNullOfOrNull { attr ->
                    img.attr(attr).trim().takeIf { it.isNotEmpty() }
                }
            }?.let { resolveImage(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst(".entry-content p")?.text()
        val tags = doc.select("a[rel=tag], a[href*=/category/]").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct()

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
        }.withPosterHeaders()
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
        val html = fetch(data)
        var found = false

        // Fire HLS Player embeds: https://<host>/(video|embed|v|e)/<hash> (slashes may be escaped)
        val embedRe = Regex("""https?:(?:\\?/){2}([a-z0-9.\-]+)(?:\\?/)(?:video|embed|v|e)(?:\\?/)([A-Za-z0-9]{16,})""", RegexOption.IGNORE_CASE)
        val seen = HashSet<String>()
        embedRe.findAll(html).forEach { m ->
            val host = m.groupValues[1].lowercase()
            val hash = m.groupValues[2]
            if (host.contains("familypornhd")) return@forEach
            if (!seen.add("$host/$hash")) return@forEach
            val link = resolveFirePlayer(host, hash, data)
            if (link != null) {
                callback.invoke(
                    newExtractorLink(name, name, link, ExtractorLinkType.M3U8) {
                        this.referer = "https://$host/"
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("Origin" to "https://$host")
                    }
                )
                found = true
            }
        }

        // fallback: hand any other iframe to Cloudstream's built-in extractors
        if (!found) {
            Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                val src = m.groupValues[1].replace("&amp;", "&")
                if (src.startsWith("http") && !src.contains("familypornhd")) {
                    if (loadExtractor(src, "$mainUrl/", subtitleCallback, callback)) found = true
                }
            }
        }

        return found
    }

    /** POST the player's getVideo endpoint and pull the signed master.m3u8 out of its JSON. */
    private suspend fun resolveFirePlayer(host: String, hash: String, pageRef: String): String? {
        return try {
            val embedUrl = "https://$host/video/$hash"
            // priming GET sets the fireplayer_player cookie the POST expects
            val cookies = try {
                app.get(embedUrl, referer = pageRef).cookies
            } catch (_: Exception) {
                emptyMap()
            }
            val body = app.post(
                "https://$host/player/index.php?data=$hash&do=getVideo",
                headers = mapOf(
                    "Origin" to "https://$host",
                    "Referer" to embedUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "*/*",
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                ),
                cookies = cookies,
                data = mapOf("hash" to hash, "r" to "$mainUrl/")
            ).text
            (Regex(""""securedLink"\s*:\s*"([^"]+)"""").find(body)
                ?: Regex(""""(?:videoSource|file)"\s*:\s*"([^"]+\.m3u8[^"]*)"""").find(body))
                ?.groupValues?.get(1)?.replace("\\/", "/")?.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }

    /** bimber grid cards are <li class="g1-collection-item">; other layouts use <article>. */
    private fun Element.cards() = select("li.g1-collection-item").ifEmpty { select("article") }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("h3 a, .entry-title a, a[rel=bookmark]") ?: return null
        val href = a.attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = a.text().trim().ifBlank { a.attr("title").trim() }.takeIf { it.isNotBlank() } ?: return null
        val poster = pickImage(this)
        return newMovieSearchResponse(title, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
        }.withPosterHeaders()
    }

    /**
     * Attach the headers the thumbnail requests need.
     *
     * The artwork lives on the same Cloudflare-protected host as the pages, so without the user
     * agent, referer and clearance cookie the image requests are refused and the cards render
     * blank. Set by reflection so that an app whose API does not expose posterHeaders still loads
     * the plugin and simply shows plain posters, instead of failing to install.
     */
    private fun <T : Any> T.withPosterHeaders(): T {
        runCatching {
            val headers = FamilyPornHDBrowser.posterHeaders()
            javaClass.methods.firstOrNull { m ->
                m.name == "setPosterHeaders" && m.parameterTypes.size == 1
            }?.invoke(this, headers)
        }
        return this
    }

    /**
     * Posters.
     *
     * The old version only accepted urls containing "/wp-content/uploads/", which fails as soon as
     * the theme lazy-loads through a CDN, an image proxy or a differently named folder — the card
     * then renders with no artwork. This looks at the real image attributes first (data-src /
     * data-srcset / srcset / src, plus inline background-image), falls back to scanning the card,
     * accepts absolute, protocol-relative and host-relative urls, and picks the largest candidate.
     */
    private val imgUrlRe = Regex(
        """(?:(?:https?:)?//[^\s"',<>()\\]+?\.(?:jpe?g|png|webp|gif|avif)(?:\?[^\s"',<>()\\]*)?|/wp-content/[^\s"',<>()\\]+?\.(?:jpe?g|png|webp|gif|avif)(?:\?[^\s"',<>()\\]*)?)""",
        RegexOption.IGNORE_CASE
    )
    private val sizeRe = Regex("""-(\d+)x(\d+)\.(?:jpe?g|png|webp|gif|avif)""", RegexOption.IGNORE_CASE)
    private val junkImageRe = Regex(
        """favicon|cropped-|/logo|light-normal|avatar|spinner|placeholder|gravatar|/emoji/|blank\.|pixel""",
        RegexOption.IGNORE_CASE
    )

    private fun pickImage(card: Element): String? {
        val raw = mutableListOf<String>()

        card.select("img").forEach { img ->
            for (attr in listOf("data-src", "data-original", "data-lazy-src", "data-srcset", "srcset", "src")) {
                val value = img.attr(attr).trim()
                if (value.isNotEmpty()) raw += imgUrlRe.findAll(value).map { it.value }
            }
            val style = img.attr("style")
            if (style.isNotEmpty()) raw += imgUrlRe.findAll(style).map { it.value }
        }
        card.select("[style*=background]").forEach { el ->
            raw += imgUrlRe.findAll(el.attr("style")).map { it.value }
        }
        // Last resort: anything image-shaped anywhere in the card markup.
        if (raw.isEmpty()) raw += imgUrlRe.findAll(card.outerHtml()).map { it.value }

        return raw.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !junkImageRe.containsMatchIn(it) }
            .map { resolveImage(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .maxByOrNull { imageScore(it) }
    }

    private fun resolveImage(url: String): String {
        val u = url.replace("\\/", "/")
        return when {
            u.startsWith("//") -> "https:$u"
            u.startsWith("http") -> u
            u.startsWith("/") -> "$mainUrl$u"
            else -> fixUrl(u)
        }
    }

    /** A sized thumbnail wins by area; an unsized url is usually the full-size original. */
    private fun imageScore(url: String): Int {
        val m = sizeRe.find(url) ?: return 1_000_000
        val w = m.groupValues[1].toIntOrNull() ?: 0
        val h = m.groupValues[2].toIntOrNull() ?: 0
        return w * h
    }
}
