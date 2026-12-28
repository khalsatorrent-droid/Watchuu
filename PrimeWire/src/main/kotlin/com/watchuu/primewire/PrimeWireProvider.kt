package com.watchuu.primewire

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.FilemoonV2
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.extractors.Vidmoly
import com.lagradost.cloudstream3.extractors.Voe
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * PrimeWire (primewire.mov) - movies and TV shows with links submitted by users.
 *
 * The list of servers is open JSON. The address behind each server is served after a
 * Cloudflare check, which CloudflareKiller lets the app's WebView pass once per session.
 */
class PrimeWireProvider : MainAPI() {
    override var mainUrl = "https://primewire.mov"
    override var name = "PrimeWire"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val cf by lazy { CloudflareKiller() }

    override val mainPage = mainPageOf(
        "type=movie&sort=Trending" to "Trending Movies",
        "type=tv&sort=Trending" to "Trending TV Shows",
        "type=movie&sort=Just+Added" to "Movies Just Added",
        "type=tv&sort=Just+Added" to "TV Shows Just Added",
        "type=movie&genre[]=Action" to "Action Movies",
        "type=movie&genre[]=Comedy" to "Comedy Movies",
        "type=movie&genre[]=Horror" to "Horror Movies",
        "type=movie&genre[]=Thriller" to "Thriller Movies",
    )

    private val yearTag = Regex("\\((\\d{4})\\)\\s*$")
    private val episodeTag = Regex("-season-(\\d+)-episode-(\\d+)")

    private suspend fun page(url: String): Document =
        app.get(url, interceptor = cf, timeout = 30L).document

    // ---------------------------------------------------------------- catalogue

    private fun cards(doc: Document): List<SearchResponse> =
        doc.select(".index_item > a[href]").mapNotNull { toCard(it) }.distinctBy { it.url }

    private fun toCard(a: Element): SearchResponse? {
        val path = a.attr("href")
        val raw = a.attr("title").trim()
        val title = raw.replace(yearTag, "").trim().ifEmpty { return null }
        val year = yearTag.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val poster = fixUrlNull(a.selectFirst("img")?.attr("src"))
        return when {
            path.startsWith("/tv/") -> newTvSeriesSearchResponse(title, fixUrl(path), TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            path.startsWith("/movie/") -> newMovieSearchResponse(title, fixUrl(path), TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
            else -> null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = page("$mainUrl/filter?${request.data}&page=$page")
        val next = doc.selectFirst("a[href*=page=${page + 1}&], a[href$=page=${page + 1}]") != null
        return newHomePageResponse(request.name, cards(doc), hasNext = next)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        // The site's search form sends this checksum along and refuses searches without it.
        val sum = MessageDigest.getInstance("SHA-1").digest((term + SEARCH_SALT).toByteArray())
            .joinToString("") { "%02x".format(it) }.take(10)
        return cards(page("$mainUrl/filter?s=${URLEncoder.encode(term, "UTF-8")}&ds=$sum"))
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val doc = page(url)
        val heading = doc.selectFirst("h1.titles a[title]")?.attr("title")?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val title = heading.replace(yearTag, "").trim().ifEmpty { return null }
        val year = yearTag.find(heading)?.groupValues?.get(1)?.toIntOrNull()
        val poster = fixUrlNull(doc.selectFirst(".show_thumb img")?.attr("src"))
        val plot = doc.selectFirst(".movie_info td[colspan] p")?.text()?.trim()?.ifEmpty { null }
        val tags = doc.select(".movie_info_genres a").map { it.text().trim() }
        val imdb = Regex("window\\.imdb_id\\s*=\\s*\"(tt\\d+)\"").find(doc.html())?.groupValues?.get(1)

        if (!url.contains("/tv/")) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                addImdbId(imdb)
            }
        }

        val episodes = doc.select(".tv_episode_item.released a[href*=-episode-]").mapNotNull { a ->
            val href = fixUrl(a.attr("href"))
            val match = episodeTag.find(href) ?: return@mapNotNull null
            newEpisode(href) {
                this.name = a.selectFirst(".tv_episode_name")?.text()?.trim(' ', '-')?.ifEmpty { null }
                this.season = match.groupValues[1].toInt()
                this.episode = match.groupValues[2].toInt()
                addDate(a.selectFirst(".tv_episode_airdate")?.text()?.trim(' ', '-'))
            }
        }.distinctBy { it.season to it.episode }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            addImdbId(imdb)
        }
    }

    // ---------------------------------------------------------------- playback

    private class Server(val name: String, val key: String)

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
        val target = page(data).selectFirst("#link_target") ?: return false
        var list = "$mainUrl/api/v1/s?type=${target.attr("type")}&s_id=${target.attr("s_id")}"
        target.attr("e_id").takeIf { it.isNotBlank() }?.let { list += "&e_id=$it" }

        val json = JSONObject(app.get(list, referer = data, interceptor = cf, timeout = 30L).text)
        val array = json.optJSONArray("servers") ?: return false
        val servers = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .map { Server(it.optString("name"), it.optString("key")) }
            .filter { it.key.isNotBlank() }
        if (servers.isEmpty()) return false

        // The first request clears the check on its own; the rest then share its cookie.
        var found = attempt(servers.first(), data, subtitleCallback, callback)
        servers.drop(1).chunked(6).forEach { group ->
            val any = group.amap { attempt(it, data, subtitleCallback, callback) }.any { it }
            found = found || any
        }
        return found
    }

    private suspend fun attempt(
        server: Server,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = try {
        val body = app.get(
            "$mainUrl/links/go/${server.key}?embed=true",
            referer = referer,
            interceptor = cf,
            timeout = 30L,
        ).text
        // After the check the WebView may hand the JSON back wrapped in a small HTML page.
        val link = JSONObject(body.substring(body.indexOf('{'), body.lastIndexOf('}') + 1))
            .optString("link")
        link.isNotBlank() && resolve(server.name, fixUrl(link), subtitleCallback, callback)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    private suspend fun resolve(
        server: String,
        link: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val counted: (ExtractorLink) -> Unit = { found = true; callback(it) }
        loadExtractor(link, "$mainUrl/", subtitleCallback, counted)
        if (found) return true

        // These hosts change domain often, so unknown domains are matched by server name.
        val extractor: ExtractorApi = when (server.lowercase()) {
            "voe" -> Voe()
            "dood" -> DoodLaExtractor()
            "vidmoly" -> Vidmoly()
            "streamwish" -> StreamWishExtractor()
            "filemoon" -> FilemoonV2()
            else -> return false
        }
        extractor.getUrl(link, "$mainUrl/", subtitleCallback, counted)
        return found
    }

    companion object {
        private const val SEARCH_SALT = "JyjId97F9PVqUPuMO0"
    }
}
