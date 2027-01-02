package com.watchuu.koddo

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.InetAddress
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KoddoProvider : MainAPI() {
    override var mainUrl = "https://koddo.to"
    override var name = "Koddo"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "browse/popular/1?kind=movie" to "Popular Movies",
        "browse/popular/1?kind=series" to "Popular Series",
        "browse/animation/1?anim=anime" to "Anime",
        "browse/recent/1?kind=movie" to "New Movies",
        "browse/recent/1?kind=series" to "New Series",
    )

    private companion object {
        const val TAG = "Koddo"
        val CF_IPS = listOf("104.21.89.65", "172.67.156.228")
        val XOR_KEY = intArrayOf(17, 43, 91, 7)
        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }

    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname == "koddo.to") {
                    return CF_IPS.map { InetAddress.getByName(it) }
                }
                return Dns.SYSTEM.lookup(hostname)
            }
        })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun koddoGet(path: String): String {
        val url = "http://koddo.to/$path"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .build()
        for (attempt in 1..4) {
            val body = client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code} for $path")
                r.body.string()
            }
            if (!body.contains("webadmin/deny")) return body
            if (attempt < 4) Thread.sleep(300L + (Math.random() * 500).toLong())
        }
        throw IllegalStateException("ISP deny for $path")
    }

    private fun koddoJson(path: String): JSONObject = JSONObject(koddoGet(path))

    // ---- catalogue -------------------------------------------------------------------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val basePath = request.data
        val path = if (page > 1) basePath.replace("/1?", "/$page?") else basePath
        val items = runCatching {
            val root = koddoJson("v1/$path")
            Log.d(TAG, "getMainPage $path: ${root.toString().take(200)}")
            parseCards(root)
        }.onFailure { Log.e(TAG, "getMainPage $path: ${it.message}") }.getOrDefault(emptyList())
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val root = runCatching { koddoJson("v1/search/$enc?lang=en") }
            .onFailure { Log.e(TAG, "search $query: ${it.message}") }
            .getOrNull() ?: return emptyList()
        return parseCards(root, key = "results")
    }

    private fun parseCards(root: JSONObject, key: String = "items"): List<SearchResponse> {
        val arr = root.optJSONArray(key) ?: root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val card = card(o) ?: continue
            out.add(card)
        }
        return out
    }

    private fun card(o: JSONObject): SearchResponse? {
        val id = o.optString("id").takeIf { it.matches(Regex("[a-z0-9]{8}")) } ?: return null
        val kind = o.optString("kind").lowercase()
        val title = o.optString("name").ifBlank { return null }
        val poster = tmdbImage(o.optString("poster"))
        val year = o.optInt("year", 0).takeIf { it > 0 }
        return if (kind == "series") {
            newTvSeriesSearchResponse(title, "$mainUrl/series/$id", TvType.TvSeries) {
                posterUrl = poster
                if (year != null) this.year = year
            }
        } else {
            newMovieSearchResponse(title, "$mainUrl/movie/$id", TvType.Movie) {
                posterUrl = poster
                if (year != null) this.year = year
            }
        }
    }

    private fun tmdbImage(path: String?): String? {
        if (path.isNullOrBlank()) return null
        if (path.startsWith("http")) return path
        return "https://image.tmdb.org/t/p/w342$path"
    }

    // ---- details ---------------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse? {
        val rest = url.removePrefix(mainUrl).trim('/')
        val parts = rest.split('/')
        val kind = parts.getOrNull(0)?.lowercase() ?: return null
        val id = parts.getOrNull(1)?.takeIf { it.matches(Regex("[a-z0-9]{8}")) } ?: return null
        return when (kind) {
            "movie" -> loadMovie(id, url)
            "series" -> loadSeries(id, url)
            else -> null
        }
    }

    private suspend fun loadMovie(id: String, url: String): LoadResponse? {
        val d = runCatching { koddoJson("v1/movies/$id?lang=en") }.getOrNull() ?: return null
        val title = d.optString("name").ifBlank { "Movie" }
        val tmdbId = decodeTmdbId(d.optJSONArray("embed_ref"), id)
        val payload = payload("movie", id, tmdbId, null, null)
        return newMovieLoadResponse(title, url, TvType.Movie, payload) {
            posterUrl = tmdbImage(d.optString("poster"))
            backgroundPosterUrl = tmdbImage(d.optString("backdrop"))
            plot = d.optString("description").ifBlank { null }
            year = d.optInt("year", 0).takeIf { it > 0 }
            tags = stringList(d.optJSONArray("tags"))
            this.duration = d.optInt("runtime_min", 0).takeIf { it > 0 }
            this.score = d.optDouble("rating", 0.0).takeIf { it > 0 }?.let { Score.from10(it) }
        }
    }

    private suspend fun loadSeries(id: String, url: String): LoadResponse? {
        val d = runCatching { koddoJson("v1/series/$id?lang=en") }.getOrNull() ?: return null
        val title = d.optString("name").ifBlank { "TV Show" }
        val tmdbId = decodeTmdbId(d.optJSONArray("embed_ref"), id)
        val seasons = d.optJSONArray("seasons")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .filter { it.optInt("episode_count", 0) > 0 }
                .map { it.optInt("season", 0) }
                .filter { it > 0 }
                .distinct()
        } ?: emptyList()
        val episodes = fetchEpisodes(id, tmdbId, seasons)
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = tmdbImage(d.optString("poster"))
            backgroundPosterUrl = tmdbImage(d.optString("backdrop"))
            plot = d.optString("description").ifBlank { null }
            year = d.optInt("year", 0).takeIf { it > 0 }
            tags = stringList(d.optJSONArray("tags"))
            this.score = d.optDouble("rating", 0.0).takeIf { it > 0 }?.let { Score.from10(it) }
        }
    }

    private fun fetchEpisodes(koddoId: String, tmdbId: Int?, seasons: List<Int>): List<Episode> {
        if (seasons.isEmpty()) return emptyList()
        val out = ArrayList<Episode>()
        for (season in seasons) {
            val root = runCatching {
                koddoJson("v1/series/$koddoId/seasons/$season/episodes?lang=en")
            }.getOrNull() ?: continue
            val eps = root.optJSONArray("episodes") ?: continue
            for (i in 0 until eps.length()) {
                val ep = eps.optJSONObject(i) ?: continue
                val n = ep.optInt("episode", 0)
                if (n <= 0) continue
                out.add(
                    newEpisode(payload("series", koddoId, tmdbId, season, n)) {
                        name = ep.optString("name").ifBlank { "Episode $n" }
                        this.season = season
                        episode = n
                        posterUrl = tmdbImage(ep.optString("still"))
                    }
                )
            }
        }
        return out
    }

    // ---- embed_ref → TMDB ID ---------------------------------------------------------------

    private fun decodeTmdbId(embedRef: JSONArray?, koddoId: String): Int? {
        if (embedRef == null || embedRef.length() == 0) return null
        if (!koddoId.matches(Regex("[a-z0-9]{8}"))) return null
        val decoded = buildString {
            for (i in 0 until embedRef.length()) {
                val b = embedRef.optInt(i, 0)
                append((b xor XOR_KEY[i % XOR_KEY.size] xor koddoId[i % koddoId.length].code).toChar())
            }
        }
        val m = Regex("^([1-9]\\d*):([a-z0-9]{8})$").find(decoded) ?: return null
        if (m.groupValues[2] != koddoId) return null
        val id = m.groupValues[1].toIntOrNull() ?: return null
        return if (id > 0) id else null
    }

    // ---- streams ---------------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, ahead = !isCasting, probe = false) { cb ->
            loadLinksRaw(data, subtitleCallback, cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val tmdbId = o.optInt("tmdb", 0)
        if (tmdbId <= 0) return false
        val type = o.optString("type", "movie")
        val season = o.optInt("season", 0)
        val episode = o.optInt("episode", 0)
        val isMovie = type == "movie"

        val sent = AtomicInteger(0)
        val gate = Semaphore(4)

        data class Server(val id: String, val label: String, val url: String)

        val servers = buildList {
            add(Server("vidsrc", "VidSrc", if (isMovie) "https://vidsrc.sh/embed/movie/$tmdbId" else "https://vidsrc.sh/embed/tv/$tmdbId/$season/$episode"))
            add(Server("vidlink", "VidLink", buildString {
                append(if (isMovie) "https://vidlink.pro/movie/$tmdbId" else "https://vidlink.pro/tv/$tmdbId/$season/$episode")
                append("?icons=vid")
            }))
            add(Server("peach", "Peachify", if (isMovie) "https://peachify.top/embed/movie/$tmdbId" else "https://peachify.top/embed/tv/$tmdbId/$season/$episode"))
            add(Server("moviesapi", "MoviesAPI", if (isMovie) "https://moviesapi.to/movie/$tmdbId" else "https://moviesapi.to/tv/$tmdbId-$season-$episode"))
            add(Server("vidfast", "VidFast", if (isMovie) "https://vidfast.pro/movie/$tmdbId" else "https://vidfast.pro/tv/$tmdbId/$season/$episode"))
            add(Server("vsembed", "VidSrc2", buildString {
                append("https://vidsrc-embed.ru/embed/")
                append(if (isMovie) "movie?tmdb=$tmdbId" else "tv?tmdb=$tmdbId&season=$season&episode=$episode")
            }))
            add(Server("vidnest", "VidNest", if (isMovie) "https://vidnest.fun/movie/$tmdbId" else "https://vidnest.fun/tv/$tmdbId/$season/$episode"))
            add(Server("vidzee", "VidZee", if (isMovie) "https://player.vidzee.wtf/embed/movie/$tmdbId" else "https://player.vidzee.wtf/embed/tv/$tmdbId/$season/$episode"))
            add(Server("vidsync", "VidSync", buildString {
                append(if (isMovie) "https://vidsync.live/embed/movie/$tmdbId" else "https://vidsync.live/embed/tv/$tmdbId/$season/$episode")
                append("?autoPlay=true")
            }))
        }

        coroutineScope {
            servers.map { server ->
                async {
                    gate.withPermit {
                        try {
                            val count = extractServer(server.id, server.label, server.url, subtitleCallback, callback)
                            sent.addAndGet(count)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "${server.id}: ${e.message}")
                        }
                    }
                }
            }.awaitAll()
        }

        Log.d(TAG, "loadLinks tmdb=$tmdbId type=$type -> ${sent.get()} link(s)")
        return sent.get() > 0
    }

    private suspend fun extractServer(
        id: String,
        label: String,
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val html = app.get(
            embedUrl,
            headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"),
            timeout = 15L
        ).text
        var count = 0

        val m3u8s = M3U8_RE.findAll(html).map { it.groupValues[1] }.toList() +
            SOURCE_RE.findAll(html).mapNotNull { m ->
                val url = m.groupValues[1]
                if (url.contains(".m3u8") || url.contains("master")) url else null
            }.toList()

        val mp4s = SOURCE_RE.findAll(html).mapNotNull { m ->
            val url = m.groupValues[1]
            if (url.contains(".mp4") || (!url.contains(".m3u8") && !url.contains("master"))) url else null
        }.toList()

        val seen = HashSet<String>()
        for (url in m3u8s) {
            val clean = url.replace("\\/", "/").replace("&amp;", "&")
            if (!clean.startsWith("http") || !seen.add(clean)) continue
            callback(
                newExtractorLink(name, "$name $label", clean, ExtractorLinkType.M3U8) {
                    referer = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}/" }
                    this.headers = mapOf("User-Agent" to UA, "Referer" to referer.orEmpty(), "Origin" to referer.orEmpty().trimEnd('/'))
                }
            )
            count++
        }
        for (url in mp4s) {
            val clean = url.replace("\\/", "/").replace("&amp;", "&")
            if (!clean.startsWith("http") || !seen.add(clean)) continue
            val qualityMatch = QUALITY_RE.find(clean) ?: QUALITY_RE.find(url)
            callback(
                newExtractorLink(name, "$name $label", clean, ExtractorLinkType.VIDEO) {
                    referer = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}/" }
                    quality = qualityMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Qualities.Unknown.value
                }
            )
            count++
        }

        SUBTITLE_RE.findAll(html).forEach { m ->
            val subUrl = m.groupValues[1].replace("\\/", "/")
            if (subUrl.startsWith("http")) {
                val lang = m.groupValues.getOrNull(2)?.ifBlank { "English" } ?: "English"
                subtitleCallback(newSubtitleFile(lang, subUrl))
            }
        }

        if (count == 0) {
            val apiUrl = API_URL_RE.find(html)?.groupValues?.getOrNull(1)?.replace("\\/", "/")
            if (apiUrl != null && apiUrl.startsWith("http")) {
                val referer = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}/" }
                count += fetchApiSources(apiUrl, referer, label, subtitleCallback, callback)
            }
        }

        return count
    }

    private suspend fun fetchApiSources(
        apiUrl: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val text = app.get(
            apiUrl,
            headers = mapOf("User-Agent" to UA, "Referer" to referer, "X-Requested-With" to "XMLHttpRequest"),
            timeout = 15L
        ).text
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return 0
        var count = 0

        val sources = json.optJSONArray("sources") ?: json.optJSONArray("streams")
        if (sources != null) {
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val url = (s.optString("file").ifBlank { s.optString("url") }).replace("\\/", "/")
                if (!url.startsWith("http")) continue
                val isHls = url.contains(".m3u8") || s.optString("type").equals("hls", true)
                callback(
                    newExtractorLink(name, "$name $label", url, if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                        this.referer = referer
                        quality = getQualityFromName(s.optString("quality"))
                    }
                )
                count++
            }
        }

        val tracks = json.optJSONArray("tracks") ?: json.optJSONArray("subtitles")
        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (t.optString("kind").equals("thumbnails", true)) continue
                val url = t.optString("file").ifBlank { t.optString("url") }.replace("\\/", "/")
                if (!url.startsWith("http")) continue
                subtitleCallback(newSubtitleFile(t.optString("label").ifBlank { "English" }, url))
            }
        }

        return count
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
    }

    private fun payload(type: String, koddoId: String, tmdbId: Int?, season: Int?, episode: Int?): String =
        JSONObject().apply {
            put("type", type)
            put("id", koddoId)
            if (tmdbId != null) put("tmdb", tmdbId)
            if (season != null) put("season", season)
            if (episode != null) put("episode", episode)
        }.toString()

    private val M3U8_RE = Regex("""['"](https?://[^'"]+\.m3u8[^'"]*)['"]""")
    private val SOURCE_RE = Regex("""(?:src|file|source|url)\s*[:=]\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
    private val API_URL_RE = Regex("""(?:api[Uu]rl|sourceUrl|getSources)\s*[:=]\s*['"](https?://[^'"]+)['"]""")
    private val QUALITY_RE = Regex("""(2160|1440|1080|720|480|360)""")
    private val SUBTITLE_RE = Regex("""(?:subtitle|caption).*?['"](https?://[^'"]+\.(?:vtt|srt|ass)[^'"]*)['"].*?(?:label|language).*?['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
}
