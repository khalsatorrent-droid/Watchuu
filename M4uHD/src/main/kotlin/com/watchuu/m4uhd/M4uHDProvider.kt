package com.watchuu.m4uhd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * M4uHD (m4uhd.vip) - movies and TV series.
 *
 * Each server button carries an opaque id. Posting it to /ajax with the page's CSRF token
 * returns an iframe. The site's own player builds its stream address in scrambled
 * JavaScript, so that page is opened in a hidden WebView and the playlist request is caught.
 */
class M4uHDProvider : MainAPI() {
    override var mainUrl = "https://m4uhd.vip"
    override var name = "M4uHD"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies" to "New Movies",
        "tv-series" to "TV Series",
        "best-movies" to "Best Movies",
        "best-tvshows" to "Best TV Shows",
        "category/action" to "Action",
        "category/comedy" to "Comedy",
        "category/drama" to "Drama",
        "category/horror" to "Horror",
        "category/thriller" to "Thriller",
    )

    private val yearTag = Regex("\\((?:TV Series )?((?:19|20)\\d{2})[^)]*\\)")
    private val tokenTag = Regex("_token\\s*:\\s*['\"]([^'\"]+)")
    private val episodeTag = Regex("S(\\d+)\\s*-?\\s*E(\\d+)", RegexOption.IGNORE_CASE)

    // ---------------------------------------------------------------- catalogue

    /** Pages use a <base> tag, so relative addresses hang off the site root. */
    private fun abs(href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        else -> "$mainUrl/${href.trimStart('/')}"
    }

    private fun cleanTitle(raw: String): String = raw.replace(yearTag, "").trim()

    private fun cards(doc: Document): List<SearchResponse> =
        doc.select("a.movie-card-link").mapNotNull { toCard(it) }.distinctBy { it.url }

    private fun toCard(a: Element): SearchResponse? {
        val raw = a.attr("title").trim()
        val title = cleanTitle(raw).ifEmpty { return null }
        val href = abs(a.attr("href"))
        val year = yearTag.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val poster = a.selectFirst("img")?.attr("src")?.ifBlank { null }?.let { abs(it) }
        return if (href.contains("/tv-series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}" + if (page > 1) "/page/$page" else ""
        val doc = app.get(url, timeout = 25L).document
        val next = doc.selectFirst("a[href$=/page/${page + 1}]") != null
        return newHomePageResponse(request.name, cards(doc), hasNext = next)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val slug = query.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (slug.isEmpty()) return emptyList()
        return cards(app.get("$mainUrl/search/$slug", timeout = 25L).document)
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val doc = app.get(url, timeout = 25L).document
        val raw = doc.selectFirst("li.breadcrumb-item.active")?.text()?.trim() ?: return null
        val title = cleanTitle(raw).ifEmpty { return null }
        val year = yearTag.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val poster = doc.selectFirst("img.movie-poster")?.attr("src")?.ifBlank { null }?.let { abs(it) }
        val plot = doc.selectFirst("p.movie-description")?.text()?.trim()
        val tags = doc.select(".movie-details a[href*=/category/]").map { it.text().trim(' ', ',') }
        val imdb = poster?.let { Regex("tt\\d{6,}").find(it)?.value }

        val buttons = doc.select("button.episode[idepisode]")
        if (buttons.isEmpty()) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                addImdbId(imdb)
            }
        }

        val episodes = buttons.mapNotNull { b ->
            val match = episodeTag.find(b.text()) ?: return@mapNotNull null
            newEpisode("$url#${b.attr("idepisode")}") {
                this.season = match.groupValues[1].toInt()
                this.episode = match.groupValues[2].toInt()
            }
        }.sortedWith(compareBy({ it.season }, { it.episode }))

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            addImdbId(imdb)
        }
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { cb ->
            loadLinksRaw(data, subtitleCallback, cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data.substringBefore('#')
        val episodeId = data.substringAfter('#', "")
        val page = app.get(pageUrl, timeout = 25L)
        val token = tokenTag.find(page.text)?.groupValues?.get(1) ?: return false
        val cookies = page.cookies

        suspend fun post(path: String, field: String, value: String): Document = app.post(
            "$mainUrl/$path",
            data = mapOf(field to value, "_token" to token),
            referer = pageUrl,
            cookies = cookies,
            headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
            timeout = 25L,
        ).document

        val servers = if (episodeId.isEmpty()) page.document else post("ajaxtv", "idepisode", episodeId)
        val embeds = servers.select(".diplayer[data]").amap { button ->
            try {
                post("ajax", "m4uhd", button.attr("data")).selectFirst("iframe")?.attr("src")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }.filterNotNull().filter { it.isNotBlank() }.map { abs(it) }.distinct()
            .sortedByDescending { Abyss.isAbyss(it) } // needs no WebView, so it is ready first

        // One WebView at a time: several hidden pages at once are slow on TVs and phones.
        var found = false
        for (embed in embeds) {
            try {
                if (URI(embed.substringBefore('?')).path.startsWith("/play/")) {
                    found = ownPlayer(embed, subtitleCallback, callback) || found
                } else if (Abyss.isAbyss(embed)) {
                    found = Abyss.links(embed, "$mainUrl/", name, callback) || found
                } else {
                    loadExtractor(embed, "$mainUrl/", subtitleCallback) { found = true; callback(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Try the next server.
            }
        }
        return found
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? =
        Abyss.interceptor(extractorLink)

    private suspend fun ownPlayer(
        embed: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(embed, referer = "$mainUrl/", timeout = 20L).text
        Regex("data_subs\\s*=\\s*'(\\[.*?])'").find(html)?.groupValues?.get(1)?.let { json ->
            runCatching {
                val list = JSONArray(json)
                for (i in 0 until list.length()) {
                    val o = list.getJSONObject(i)
                    val file = o.optString("file").ifBlank { continue }
                    subtitleCallback(newSubtitleFile(o.optString("label").ifBlank { "English" }, file))
                }
            }
        }

        val stream = app.get(
            embed,
            referer = "$mainUrl/",
            // With useOkhttp the player's POST would be repeated without its body and fail.
            interceptor = WebViewResolver(STREAM, useOkhttp = false, timeout = 30_000L),
        ).url
        if (!STREAM.containsMatchIn(stream)) return false
        val uri = URI(embed)
        callback(
            newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                this.referer = "${uri.scheme}://${uri.host}/"
                this.quality = Qualities.P1080.value.takeIf { html.contains("1080p", true) }
                    ?: Qualities.Unknown.value
            }
        )
        return true
    }

    companion object {
        private val STREAM = Regex("\\.m3u8|://m3u8[^/]*/hls/\\d+/", RegexOption.IGNORE_CASE)
    }
}
