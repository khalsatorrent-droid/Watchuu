package com.watchuu.arc018

import android.util.Log
import android.widget.Toast
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.extractors.ByseSX
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests
import java.net.Inet4Address
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * ARC018 (arc018.stream) - movies and TV series.
 *
 * Every movie and episode page carries a short-lived token; posting it to /ajax/ajax.php
 * returns the list of embed servers. Movies send it as "players", episodes as "players_show".
 */
class Arc018Provider : MainAPI() {
    override var mainUrl = "https://arc018.stream"
    override var name = "ARC018"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "watch-movies-online" to "Movies",
        "watch-series-online" to "TV Series",
        "top-imdb" to "Top IMDb",
    )

    private val seasonEpisode = Regex("/s(\\d+)-e(\\d+)", RegexOption.IGNORE_CASE)
    private val streamFile = Regex("file\\s*:\\s*[\"'](https?://[^\"']+\\.m3u8[^\"']*)")

    // ---------------------------------------------------------------- catalogue

    private fun cards(doc: Document): List<SearchResponse> =
        doc.select("a[href*=/watch-movie/], a[href*=/watch-series/]")
            .mapNotNull { toCard(it) }
            .distinctBy { it.url }

    private fun toCard(a: Element): SearchResponse? {
        val img = a.selectFirst("img") ?: return null
        val title = a.selectFirst("h3, h2")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img.attr("alt").substringBefore(" Online with").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val href = fixUrl(a.attr("href"))
        val poster = fixUrlNull(img.attr("data-src").ifBlank { img.attr("src") })
        return if (href.contains("/watch-series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}/" + if (page > 1) "page/$page/" else ""
        val doc = app.get(url, timeout = 25L).document
        val next = doc.selectFirst("a[href*=/${request.data}/page/${page + 1}/]") != null
        return newHomePageResponse(request.name, cards(doc), hasNext = next)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return emptyList()
        return cards(app.get("$mainUrl/search?keyword=$q", timeout = 25L).document)
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private fun schema(doc: Document): JSONObject =
        doc.select("script[type=application/ld+json]").firstNotNullOfOrNull { s ->
            runCatching { JSONObject(s.data()) }.getOrNull()
                ?.takeIf { it.optString("@type") in setOf("Movie", "TVSeries") }
        } ?: JSONObject()

    private suspend fun loadRaw(url: String): LoadResponse? {
        val doc = app.get(url, timeout = 25L).document
        val info = schema(doc)
        val title = info.optString("name").ifBlank {
            doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
                .substringAfter("Watch Online ").substringBefore(" (")
        }.trim().ifEmpty { return null }
        val poster = info.optString("image").ifBlank { null }
        val backdrop = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val plot = info.optString("description").ifBlank { null }
        val year = info.optString("datePublished").take(4).toIntOrNull()
            ?: Regex("-((?:19|20)\\d{2})-").find(url)?.groupValues?.get(1)?.toIntOrNull()
        val tags = info.optJSONArray("genre")?.let { g -> (0 until g.length()).map { g.optString(it) } }
        val rating = info.optJSONObject("aggregateRating")?.optDouble("ratingValue", 0.0)?.takeIf { it > 0.0 }
        val imdb = info.optJSONArray("sameAs")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?.firstNotNullOfOrNull { Regex("tt\\d{6,}").find(it)?.value }

        if (!url.contains("/watch-series/")) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = Regex("PT(\\d+)M").find(info.optString("duration"))?.groupValues?.get(1)?.toIntOrNull()
                this.score = Score.from10(rating)
                addImdbId(imdb)
            }
        }

        val slug = url.trimEnd('/').substringAfterLast('/')
        val episodes = doc.select("a[href*=/episode/$slug/]").mapNotNull { a ->
            val href = fixUrl(a.attr("href"))
            val match = seasonEpisode.find(href) ?: return@mapNotNull null
            newEpisode(href) {
                this.season = match.groupValues[1].toInt()
                this.episode = match.groupValues[2].toInt()
            }
        }.distinctBy { it.season to it.episode }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = Score.from10(rating)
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
        val page = app.get(data, timeout = 25L)
        val token = page.document.selectFirst("section[data-token]")?.attr("data-token")
            ?.takeIf { it.isNotBlank() } ?: return false
        val field = if (data.contains("/episode/")) "players_show" else "players"
        val body = app.post(
            "$mainUrl/ajax/ajax.php",
            data = mapOf(field to token),
            referer = data,
            cookies = page.cookies,
            headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
            timeout = 25L,
        ).text.trim()
        val servers = if (body.startsWith("[")) JSONArray(body) else JSONArray().put(JSONObject(body))

        return (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }.amap { server ->
            val link = server.optString("link").takeIf { it.isNotBlank() } ?: return@amap false
            try {
                resolve(fixUrl(link), server.optString("name"), subtitleCallback, callback)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        }.any { it }
    }

    /** Both hosts rotate their domains, so they are recognised by address shape, not by name. */
    private suspend fun resolve(
        link: String,
        server: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        loadSiteSubtitles(link, subtitleCallback)
        val uri = URI(link.substringBefore('?'))
        val origin = "${uri.scheme}://${uri.host}"

        if (uri.path.startsWith("/embed-")) {
            val file = playable(link, origin) ?: return false
            callback(
                newExtractorLink(name, "$name $server", file, ExtractorLinkType.M3U8) {
                    this.referer = "$origin/"
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }

        var found = false
        val counted: (ExtractorLink) -> Unit = { found = true; callback(it) }
        if (uri.path.startsWith("/e/")) {
            ByseSX().getUrl(link.substringBefore('?'), "$mainUrl/", subtitleCallback, counted)
        } else {
            loadExtractor(link, "$mainUrl/", subtitleCallback, counted)
        }
        return found
    }

    /** Prefers IPv4: the site is reachable over IPv6 but the video hosts are not. */
    private val ipv4 by lazy {
        val base = app.baseClient
        val dns = object : Dns {
            override fun lookup(hostname: String) = base.dns.lookup(hostname).let { all ->
                all.filterIsInstance<Inet4Address>().ifEmpty { all }
            }
        }
        Requests(base.newBuilder().dns(dns).build())
    }

    /**
     * The stream address of an embed page, only when it really answers with a playlist. Anything
     * else makes the player stop with "manifest malformed", which says nothing about the cause,
     * so the answer is shown instead.
     */
    private suspend fun playable(embed: String, origin: String): String? {
        var problem = ""
        for (client in listOf(app, ipv4)) {
            try {
                val page = client.get(embed, referer = "$mainUrl/", timeout = 20L)
                val file = streamFile.find(page.text)?.groupValues?.get(1)
                if (file == null) {
                    problem = describe("player page", page.code, page.headers["Content-Type"], page.text)
                    continue
                }
                val answer = client.get(file, referer = "$origin/", timeout = 15L)
                if (isPlaylist(answer.text)) {
                    remember(client, file, answer.text, "$origin/")
                    return file
                }
                problem = describe(URI(file.substringBefore('?')).host, answer.code, answer.headers["Content-Type"], answer.text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                problem = "${e.javaClass.simpleName}: ${e.message?.take(100)}"
            }
        }
        tell(problem)
        return null
    }

    private fun describe(where: String, code: Int, type: String?, body: String): String =
        "$where answered $code ${type.orEmpty()} \"${body.replace(Regex("<[^>]*>|\\s+"), " ").trim().take(90)}\""

    private fun isPlaylist(text: String) = text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")

    private val checked = ConcurrentHashMap<String, String>()

    /** Keeps the playlists that were just read, so the player does not have to load them again. */
    private suspend fun remember(client: Requests, master: String, text: String, referer: String) {
        if (checked.size > 40) checked.clear()
        checked[master] = text
        text.lines().filter { it.startsWith("http") && it.contains(".m3u8") }.distinct().take(6).amap { url ->
            try {
                val variant = client.get(url, referer = referer, timeout = 10L).text
                if (isPlaylist(variant)) checked[url] = variant
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The player will ask for it itself.
            }
        }
    }

    /** OkHttp may escape an address slightly differently from the playlist, so compare what it makes of both. */
    private fun lookup(url: String): String? =
        checked[url] ?: checked.entries.firstOrNull { it.key.toHttpUrlOrNull()?.toString() == url }?.value

    @Volatile private var toldAt = 0L

    private fun tell(problem: String) {
        Log.w(name, problem)
        val now = System.currentTimeMillis()
        if (now - toldAt < 20_000L) return
        toldAt = now
        try {
            CommonActivity.showToast("ARC018 v3: $problem", Toast.LENGTH_LONG)
        } catch (_: Throwable) {
        }
    }

    /** Answers playlist requests from [checked], and reports a video piece that is really a web page. */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val saved = lookup(request.url.toString())
        if (saved != null) {
            return@Interceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(saved.toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
        }
        val response = chain.proceed(request)
        val type = response.header("Content-Type").orEmpty()
        if (request.url.host != "127.0.0.1" && (!response.isSuccessful || type.contains("text/html"))) {
            val start = runCatching { response.peekBody(600).string() }.getOrDefault("")
            tell(describe(request.url.host + "/" + request.url.pathSegments.last(), response.code, type, start))
        }
        response
    }

    /** The embed address names a JSON list of subtitle files for the player. */
    private suspend fun loadSiteSubtitles(link: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val address = Regex("[?&](?:sub\\.info|subget)=([^&]+)").find(link)?.groupValues?.get(1) ?: return
        try {
            val list = JSONArray(app.get(java.net.URLDecoder.decode(address, "UTF-8"), timeout = 8L).text)
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val file = o.optString("file").ifBlank { o.optString("src") }.ifBlank { continue }
                subtitleCallback(newSubtitleFile(o.optString("label").ifBlank { "English" }, file))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Subtitles are optional.
        }
    }
}
