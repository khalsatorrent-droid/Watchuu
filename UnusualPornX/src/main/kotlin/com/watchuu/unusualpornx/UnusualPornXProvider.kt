package com.watchuu.unusualpornx

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import com.watchuu.common.WatchuuLinks
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * unusualpornx.com - a KVS (Kernel Video Sharing) tube site.
 *
 *   listing   div.item > a[href*=/video/], 20 per page; the poster is img[data-original]
 *   paging    /<list>/<page>/, and ?from_videos=<page> for a search
 *   video     the page's flashvars: video_url, video_alt_url, video_alt_url2 ... each with a
 *             "<name>_text" label. The addresses are plain (no function/0 scrambling) and signed,
 *             so they are read again for every playback.
 *
 * Private videos only open for logged-in members of the site, so they are left out of the lists.
 */
class UnusualPornXProvider : MainAPI() {
    override var mainUrl = "https://unusualpornx.com"
    override var name = "UnusualPornX"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    override val mainPage = mainPageOf(
        "latest-updates" to "Latest",
        "most-popular" to "Most Viewed",
        "top-rated" to "Top Rated",
        "categories/tentacles" to "Tentacles",
        "categories/futanari" to "Futanari",
        "categories/monsters" to "Monsters",
        "categories/time-stop" to "Time Stop",
        "categories/mind-control" to "Mind Control",
        "categories/parasites" to "Parasites",
        "categories/transformation" to "Transformation",
        "categories/demons" to "Demons",
        "categories/vampires" to "Vampires",
        "categories/zombies-undead" to "Zombies & Undead",
        "categories/ghosts" to "Ghosts",
        "categories/dark-rituals" to "Dark Rituals",
        "categories/sex-robots" to "Sex Robots",
        "categories/sci-fi-experiments" to "Sci-Fi Experiments",
        "categories/cosplay-parody" to "Cosplay & Parody",
        "categories/psycho-maniac" to "Psycho & Maniac",
        "categories/unusual-people" to "Unusual People",
        "categories/dark-taboo" to "Dark Taboo",
        "categories/extreme-filth" to "Extreme Filth",
    )

    private val pageHeaders = mapOf("User-Agent" to USER_AGENT, "Accept-Language" to "en-US,en;q=0.9")

    /** The page's html, null when it could not be read (the site answers 404 with other videos on the page). */
    private suspend fun fetch(url: String): String? = try {
        app.get(url, headers = pageHeaders, referer = "$mainUrl/", timeout = 25L).takeIf { it.isSuccessful }?.text
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------ lists

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}/" + if (page > 1) "$page/" else ""
        val doc = fetch(url)?.let { Jsoup.parse(it) } ?: return newHomePageResponse(request.name, emptyList(), false)
        return newHomePageResponse(HomePageList(request.name, cards(doc), isHorizontalImages = true), hasNext(doc))
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return null
        val url = "$mainUrl/search/?q=$q" + if (page > 1) "&from_videos=$page" else ""
        val doc = fetch(url)?.let { Jsoup.parse(it) } ?: return null
        return newSearchResponseList(cards(doc), hasNext(doc))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items.orEmpty()

    private fun hasNext(doc: Document): Boolean = doc.selectFirst(".pagination li.next a") != null

    private fun cards(root: Element): List<SearchResponse> =
        root.select("div.item:not(.private) > a[href*=/video/]").mapNotNull { a ->
            val title = a.selectFirst("strong.title")?.text()?.trim()?.ifBlank { null }
                ?: a.attr("title").trim().ifBlank { null }
                ?: return@mapNotNull null
            val poster = a.selectFirst("img")?.let { img ->
                img.attr("data-original").ifBlank { img.attr("src") }
            }?.takeIf { it.startsWith("http") }
            newMovieSearchResponse(title, fixUrl(a.attr("href")), TvType.NSFW) {
                this.posterUrl = poster
                if (a.selectFirst(".is-hd") != null) this.quality = SearchQuality.HD
            }
        }.distinctBy { it.url }

    // ------------------------------------------------------------------ video page

    /** One quoted value of the player's settings. */
    private fun flashvar(html: String, key: String): String? =
        Regex("\\b$key:\\s*'((?:[^'\\\\]|\\\\.)*)'").find(html)?.groupValues?.get(1)
            ?.replace("\\'", "'")?.trim()?.ifBlank { null }

    private fun listVar(html: String, key: String): List<String> =
        flashvar(html, key).orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    override suspend fun load(url: String): LoadResponse? {
        val html = fetch(url) ?: return null
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: return null
        val length = Regex("\"duration\":\\s*\"PT(\\d+)H(\\d+)M").find(html)
            ?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }?.takeIf { it > 0 }
        val related = doc.selectFirst("#list_videos_related_videos_items")?.let { cards(it) }.orEmpty()
            .filter { it.url != url }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            this.plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
            this.year = Regex("\"uploadDate\":\\s*\"(\\d{4})").find(html)?.groupValues?.get(1)?.toIntOrNull()
            this.duration = length
            this.tags = (listVar(html, "video_categories") + listVar(html, "video_tags")).distinct().take(25).ifEmpty { null }
            this.recommendations = related.ifEmpty { null }
            addActors(listVar(html, "video_models"))
        }
    }

    // ------------------------------------------------------------------ playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = WatchuuLinks.process(data, subtitleCallback, callback) { links(data, it) }

    private suspend fun links(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        val html = fetch(data) ?: return false
        var found = false
        for (key in listOf("video_url", "video_alt_url", "video_alt_url2", "video_alt_url3", "video_alt_url4", "video_alt_url5")) {
            val url = flashvar(html, key)?.takeIf { it.startsWith("http") } ?: continue
            val label = flashvar(html, "${key}_text").orEmpty()
            // the short clip shown when hovering a thumbnail
            if (label.contains("preview", true)) continue
            found = true
            callback(
                newExtractorLink(source = name, name = name, url = url, type = ExtractorLinkType.VIDEO) {
                    this.referer = "$mainUrl/"
                    this.quality = getQualityFromName(label)
                    this.headers = mapOf("User-Agent" to USER_AGENT)
                }
            )
        }
        return found
    }
}
