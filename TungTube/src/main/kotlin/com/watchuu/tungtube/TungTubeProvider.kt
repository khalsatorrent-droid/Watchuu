package com.watchuu.tungtube

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import com.watchuu.common.WatchuuStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * TungTube (media.tung.download) - movies, TV series and anime.
 *
 * The site is a catalogue over public torrent indexes, but nothing is downloaded on the device:
 * its own server keeps a cache of popular torrents and hands out a plain HTTP stream.
 *
 *   GET  /api/home                         -> hero + rows
 *   GET  /api/browse/{movie|tv}?page=N     -> 20 cards (genre=, lang= optional)
 *   GET  /api/search?q=                    -> cards
 *   GET  /api/title/{movie|tv}/{id}        -> details, seasons
 *   GET  /api/season/{id}/{number}         -> episodes
 *   GET  /api/pass                         -> tt_bp anti-bot cookie (needs Cookie: tt_js=1)
 *   GET  /api/streams/{movie|tv}/{id}      -> torrent candidates (cached, browser, exact, ...)
 *   POST /api/play {info_hash, magnet, ...} -> {state: ready, url: https://v.tung.download/v/...}
 *
 * Streams and Play need the pass cookie; a 403 with X-TT-Pass: renew gets a fresh one and retries.
 */
class TungTubeProvider : MainAPI() {
    companion object {
        private const val TAG = "TungTube"
        private const val SITE = "https://media.tung.download"
        private const val IMAGE = "https://image.tmdb.org/t/p/"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val LOWER_LINKS = 2
        private const val MAX_PER_GROUP = 2
        private const val TOP_BUDGET_MS = 40_000L
        private const val LOWER_BUDGET_MS = 55_000L
        private const val EXTRA_BUDGET_MS = 16_000L
        private const val CHECK_MS = 14_000L
        private const val CHECK_BYTES = 4_000_000L
        /** Playback loads three pieces side by side, the check uses one connection. */
        private const val CHECK_SHARE = 0.6
    }

    override var mainUrl = SITE
    override var name = "TungTube"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "home|Trending this week" to "Trending This Week",
        "home|Popular movies" to "Popular Movies",
        "home|Popular shows" to "Popular Shows",
        "home|Top rated movies" to "Top Rated Movies",
        "home|Top rated shows" to "Top Rated Shows",
        "home|Anime" to "Anime Highlights",
        "browse|movie" to "Movies",
        "browse|tv" to "TV Shows",
        "anime|tv" to "Anime Shows",
        "anime|movie" to "Anime Movies",
    )

    private val jsonMedia = "application/json".toMediaType()
    private val titleUrl = Regex("/title/(movie|tv)/(\\d+)")
    private val resolutionTag = Regex("(?i)(?<![0-9])(2160|1440|1080|720|576|540|480|360|240|144)p(?![0-9])")

    // ---------------------------------------------------------------- http

    private fun apiHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> = linkedMapOf(
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "User-Agent" to UA,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
    ) + extra

    private val passLock = Mutex()

    @Volatile
    private var passCookie: String? = null

    /** /api/pass only gives the cookie when the request already carries tt_js=1 (which the site's script sets). */
    private suspend fun freshPass(): String {
        val res = app.get(
            "$mainUrl/api/pass",
            headers = apiHeaders(mapOf("Accept" to "*/*", "Cookie" to "tt_js=1")),
            timeout = 25L,
        )
        val fromJar = res.cookies["tt_bp"]?.takeIf { it.isNotBlank() }
        val fromHeader = Regex("(?:^|[;,]\\s*)tt_bp=([^;,\\s]+)")
            .find(res.headers.values("set-cookie").joinToString("; "))
            ?.groupValues?.get(1)
        val bp = fromJar ?: fromHeader
        if (res.code !in 200..299 || bp.isNullOrBlank()) {
            throw ErrorLoadingException("TungTube did not hand out a session pass (HTTP ${res.code})")
        }
        val cookie = "tt_js=1; tt_bp=$bp"
        passCookie = cookie
        Log.d(TAG, "got a new session pass")
        return cookie
    }

    private suspend fun cookie(): String {
        passCookie?.let { return it }
        return passLock.withLock { passCookie ?: freshPass() }
    }

    private suspend fun renewPass(old: String): String = passLock.withLock {
        val current = passCookie
        if (current != null && current != old) current else freshPass()
    }

    private data class Answer(val code: Int, val text: String, val passHeader: String)

    /** GET (body == null) or POST with the pass cookie; renews the pass once if the site refuses it. */
    private suspend fun authed(path: String, body: JSONObject? = null, timeout: Long = 45L): Answer {
        var cookie = cookie()
        var renewed = false
        while (true) {
            val headers = apiHeaders(
                if (body == null) mapOf("Cookie" to cookie)
                else mapOf("Cookie" to cookie, "Content-Type" to "application/json", "Accept" to "application/json")
            )
            val res = if (body == null) {
                app.get("$mainUrl$path", headers = headers, timeout = timeout)
            } else {
                app.post(
                    "$mainUrl$path",
                    headers = headers,
                    requestBody = body.toString().toRequestBody(jsonMedia),
                    timeout = timeout,
                )
            }
            if (res.code == 403 && !renewed) {
                Log.d(TAG, "pass refused on $path (X-TT-Pass=${res.headers["X-TT-Pass"]}); renewing")
                cookie = renewPass(cookie)
                renewed = true
                continue
            }
            return Answer(res.code, res.text, res.headers["X-TT-Pass"].orEmpty())
        }
    }

    private suspend fun getJson(url: String, timeout: Long = 30L): JSONObject? = try {
        val res = app.get(url, headers = apiHeaders(), timeout = timeout)
        if (res.code in 200..299) runCatching { JSONObject(res.text) }.getOrNull() else null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.d(TAG, "GET $url failed: ${e.message}")
        null
    }

    // ---------------------------------------------------------------- json helpers

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).trim().ifBlank { null } }

    private fun picture(path: String?, size: String): String? {
        val p = path?.trim().orEmpty()
        if (p.isEmpty()) return null
        return when {
            p.startsWith("http") -> p
            p.startsWith("/") -> "$IMAGE$size$p"
            else -> "$IMAGE$size/$p"
        }
    }

    private fun text(o: JSONObject, key: String): String =
        if (o.isNull(key)) "" else o.optString(key).trim()

    private fun yearOf(o: JSONObject): Int? = text(o, "year").take(4).toIntOrNull()

    private fun cleanList(vararg values: String?): List<String> =
        values.mapNotNull { it?.trim()?.ifBlank { null } }

    // ---------------------------------------------------------------- catalogue

    private fun card(o: JSONObject): SearchResponse? {
        val id = o.optInt("id", 0).takeIf { it > 0 } ?: return null
        val title = text(o, "title").ifBlank { return null }
        val tv = text(o, "type").equals("tv", true)
        val url = "$mainUrl/title/${if (tv) "tv" else "movie"}/$id"
        val poster = picture(text(o, "poster"), "w500")
        val year = yearOf(o)
        return if (tv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    @Volatile
    private var homeCache: JSONObject? = null

    @Volatile
    private var homeAt: Long = 0L
    private val homeLock = Mutex()

    private suspend fun home(): JSONObject? {
        val cached = homeCache
        if (cached != null && System.currentTimeMillis() - homeAt < 300_000L) return cached
        return homeLock.withLock {
            val again = homeCache
            if (again != null && System.currentTimeMillis() - homeAt < 300_000L) return@withLock again
            getJson("$mainUrl/api/home")?.also {
                homeCache = it
                homeAt = System.currentTimeMillis()
            }
        }
    }

    private suspend fun browse(path: String, query: String): JSONObject? {
        return try {
            val res = app.get("$mainUrl$path", headers = apiHeaders(), timeout = 30L)
            if (res.code !in 200..299) return null
            JSONObject().put("items", JSONArray(res.text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "browse $path failed: ${e.message}")
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data.split('|', limit = 2)
        val mode = data[0]
        val arg = data.getOrElse(1) { "" }
        val list: List<SearchResponse>
        val hasNext: Boolean
        when (mode) {
            "home" -> {
                if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
                val rows = home()?.optJSONArray("rows").objects().orEmpty()
                val row = rows.firstOrNull { text(it, "title").equals(arg, true) }
                    ?: rows.firstOrNull { text(it, "title").contains(arg, true) }
                list = row?.optJSONArray("items").objects().orEmpty().mapNotNull { card(it) }
                    .distinctBy { it.url }
                hasNext = false
            }
            "browse" -> {
                val media = if (arg == "tv") "tv" else "movie"
                val items = browse("/api/browse/$media?page=$page", "")?.optJSONArray("items").objects().orEmpty()
                list = items.mapNotNull { card(it) }.distinctBy { it.url }
                val lastPage = if (media == "movie") 49 else 50
                hasNext = items.size >= 20 && page < lastPage
            }
            "anime" -> {
                val media = if (arg == "movie") "movie" else "tv"
                val items = browse("/api/browse/$media?genre=16&lang=ja&page=$page", "")?.optJSONArray("items").objects().orEmpty()
                list = items.mapNotNull { card(it) }.distinctBy { it.url }
                hasNext = items.size >= 20 && page < 50
            }
            else -> {
                list = emptyList()
                hasNext = false
            }
        }
        return newHomePageResponse(request.name, list, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        return try {
            val res = app.get("$mainUrl/api/search?q=$encoded", headers = apiHeaders(), timeout = 30L)
            if (res.code !in 200..299) return emptyList()
            JSONArray(res.text).objects().mapNotNull { card(it) }.distinctBy { it.url }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "search '$q' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    /** Everything loadLinks needs; travels as the episode/movie data string. */
    private fun wanted(type: String, id: Int, season: Int, episode: Int, title: String): String =
        JSONObject()
            .put("type", type)
            .put("id", id)
            .put("season", season)
            .put("episode", episode)
            .put("title", title)
            .toString()

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val match = titleUrl.find(url) ?: return null
        val tv = match.groupValues[1] == "tv"
        val type = if (tv) "tv" else "movie"
        val id = match.groupValues[2].toIntOrNull() ?: return null
        val o = getJson("$mainUrl/api/title/$type/$id", timeout = 30L) ?: return null
        val title = text(o, "title").ifBlank { return null }
        val genres = o.optJSONArray("genres").strings()
        val anime = text(o, "original_language").equals("ja", true) &&
            genres.any { it.equals("Animation", true) || it.equals("Anime", true) }
        val cast = o.optJSONArray("cast").objects().mapNotNull { c ->
            val person = text(c, "name").ifBlank { return@mapNotNull null }
            ActorData(
                Actor(person, picture(text(c, "photo"), "w185")),
                roleString = text(c, "character").ifBlank { null },
            )
        }
        val recommendations = o.optJSONArray("recommendations").objects().mapNotNull { card(it) }
            .distinctBy { it.url }

        val response: LoadResponse = if (!tv) {
            newMovieLoadResponse(
                title, url, if (anime) TvType.AnimeMovie else TvType.Movie,
                wanted("movie", id, 0, 0, title),
            ) {}
        } else {
            val seasons = o.optJSONArray("seasons").objects()
                .filter { it.optInt("number", 0) > 0 && it.optInt("episodes", 0) > 0 }
            val episodes = coroutineScope {
                seasons.map { s ->
                    async {
                        val number = s.optInt("number")
                        val count = s.optInt("episodes", 0)
                        val listed = runCatching {
                            getJson("$mainUrl/api/season/$id/$number", timeout = 25L)
                                ?.optJSONArray("episodes").objects().orEmpty()
                        }.getOrDefault(emptyList())
                        val source = listed.ifEmpty {
                            (1..count).map { JSONObject().put("number", it) }
                        }
                        source.mapIndexedNotNull { index, e ->
                            val epNumber = e.optInt("number", index + 1).takeIf { it > 0 } ?: index + 1
                            val ep = newEpisode(wanted("tv", id, number, epNumber, title), fix = false)
                            ep.season = number
                            ep.episode = epNumber
                            ep.name = text(e, "name").ifBlank { "Episode $epNumber" }
                            ep.description = text(e, "overview").ifBlank { null }
                            ep.posterUrl = picture(text(e, "still"), "w300")
                            ep.runTime = e.optInt("runtime", 0).takeIf { it > 0 }
                            text(e, "air_date").takeIf { it.length >= 10 }?.let { date ->
                                runCatching { ep.addDate(date.take(10)) }
                            }
                            ep
                        }
                    }
                }.awaitAll().flatten()
            }
            newTvSeriesLoadResponse(title, url, if (anime) TvType.Anime else TvType.TvSeries, episodes) {
                showStatus = when (text(o, "status").lowercase()) {
                    "ended", "canceled", "cancelled" -> ShowStatus.Completed
                    "returning series", "in production", "planned", "pilot" -> ShowStatus.Ongoing
                    else -> null
                }
            }
        }

        val rating = o.optDouble("rating", 0.0)
        response.posterUrl = picture(text(o, "poster"), "w500")
        response.backgroundPosterUrl = picture(text(o, "backdrop"), "w1280")
        response.logoUrl = picture(text(o, "logo"), "w500")
        response.plot = text(o, "overview").ifBlank { null }
        response.year = yearOf(o)
        response.tags = genres.ifEmpty { null }
        response.score = if (rating > 0.0) Score.from10(rating) else null
        response.duration = o.optInt("runtime", 0).takeIf { it > 0 }
        response.actors = cast.ifEmpty { null }
        response.recommendations = recommendations.ifEmpty { null }
        text(o, "imdb_id").takeIf { it.startsWith("tt") }?.let { response.addImdbId(it) }
        text(o, "trailer").takeIf { it.isNotBlank() }?.let { response.addTrailer("https://www.youtube.com/watch?v=$it") }
        return response
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { cb ->
        links(data, isCasting, subtitleCallback, cb)
    }

    private class ReadyLink(
        val url: String,
        val quality: Int,
        val size: Long,
        val file: String,
        /** Length in seconds when the site can cut the film into short pieces, otherwise 0. */
        val pieces: Double,
    )

    private fun resolution(quality: String, vararg extra: String): Int? {
        resolutionTag.find(quality)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        for (s in extra) {
            resolutionTag.find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        Regex("(?i)(?<![a-z0-9])4k(?![a-z0-9])").find(quality + " " + extra.joinToString(" "))?.let { return 2160 }
        return null
    }

    private fun qualityValue(res: Int?): Int = when (res) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        576, 540, 480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        240 -> Qualities.P240.value
        144 -> Qualities.P144.value
        else -> Qualities.Unknown.value
    }

    private fun qualityLabel(quality: Int): String? = when (quality) {
        Qualities.P2160.value -> "4K"
        Qualities.P1440.value -> "1440p"
        Qualities.P1080.value -> "1080p"
        Qualities.P720.value -> "720p"
        Qualities.P480.value -> "480p"
        Qualities.P360.value -> "360p"
        Qualities.P240.value -> "240p"
        Qualities.P144.value -> "144p"
        else -> null
    }

    /** Android players decode H.264 and HEVC/H.265 (4K is almost always HEVC); AV1/VP9 are skipped. */
    private fun codecPlayable(o: JSONObject): Boolean {
        val c = text(o, "codec").lowercase()
        if (c.isEmpty()) return true
        return !(c.contains("av1") || c.contains("vp9") || c.contains("vp8"))
    }

    private val otherSound = Regex("(?i)(?<![a-z])(ita|multi|dual|hindi|rus|french|vff|german|spanish|latino|turko?)(?![a-z])")

    /**
     * Best first. The site's server fetches the film from the people sharing it while it plays, so how many
     * there are matters most. The size is only known for films: for a season it is that of all episodes.
     */
    private fun ranked(list: List<JSONObject>, tv: Boolean): List<JSONObject> = list.sortedWith(
        compareByDescending<JSONObject> { it.optBoolean("cached", false) }
            .thenBy { it.optBoolean("weak", false) }
            .thenByDescending { it.optInt("seeders", 0) >= 50 }
            .thenBy { otherSound.containsMatchIn(text(it, "title")) }
            .thenBy { if (tv) 0L else it.optLong("size", 0L).let { s -> if (s <= 0L) Long.MAX_VALUE else s } }
            .thenByDescending { it.optInt("seeders", 0) }
    )

    private fun piecesUrl(url: String) = url + (if ('?' in url) "&" else "?") + "qk=3&p=index.m3u8&c=1"

    /** The film as a list of short pieces, the way the site's own player opens it. */
    private suspend fun piecesLength(url: String): Double = try {
        val res = app.get(piecesUrl(url), headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L)
        val raw = res.okhttpResponse
        val list = withContext(Dispatchers.IO) {
            raw.use { if (it.isSuccessful && it.header("Content-Type").orEmpty().contains("mpegurl")) it.peekBody(4_000_000L).string() else "" }
        }
        if (!list.startsWith("#EXTM3U") || "#EXT-X-ENDLIST" !in list) 0.0
        else Regex("#EXTINF:([\\d.]+)").findAll(list).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.d(TAG, "no pieces: ${e.message}")
        0.0
    }

    private val checkClient by lazy {
        app.baseClient.newBuilder().callTimeout(CHECK_MS, TimeUnit.MILLISECONDS)
            .readTimeout(CHECK_MS, TimeUnit.MILLISECONDS).build()
    }

    /** The start of a film is always there; this reads a bit further on to see whether the rest keeps up. */
    private suspend fun keepsUp(link: ReadyLink, tv: Boolean): Boolean = withContext(Dispatchers.IO) {
        val seconds = if (link.pieces > 0) link.pieces else if (tv) 3_000.0 else 7_200.0
        val need = link.size / seconds
        // another spot each time: the server keeps what was read before, so the same one would always look fast
        val from = (link.size * Random.nextDouble(0.1, 0.9)).toLong()
        val asked = System.currentTimeMillis()
        var first = 0L
        var got = 0L
        try {
            val request = Request.Builder().url(link.url).header("User-Agent", UA).header("Referer", "$mainUrl/")
                .header("Range", "bytes=$from-${from + CHECK_BYTES - 1}").build()
            checkClient.newCall(request).execute().use { r ->
                if (r.code != 206) return@use
                val buffer = ByteArray(32_768)
                val input = r.body.byteStream()
                while (got < CHECK_BYTES) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (first == 0L) first = System.currentTimeMillis()
                    got += n
                }
            }
        } catch (e: IOException) {
            // out of time: what came until now counts
        }
        val pace = if (first == 0L) 0.0 else got * 1000.0 / maxOf(50L, System.currentTimeMillis() - first)
        val good = got >= 500_000L && pace >= need * CHECK_SHARE
        Log.d(TAG, "check ${link.file}: needs ${(need / 1000).toInt()} KB/s, got ${(pace / 1000).toInt()} KB/s " +
            "after ${if (first == 0L) -1 else first - asked} ms -> ${if (good) "keeps up" else "slow"}")
        good
    }

    private fun siteSubtitles(o: JSONObject, tv: Boolean, season: Int, episode: Int): List<Pair<String, String>> {
        val torrentId = o.optLong("torrent_id", 0L)
        if (torrentId <= 0L) return emptyList()
        val list = o.optJSONArray("subtitles").objects()
        if (list.isEmpty()) return emptyList()
        val picked = if (!tv) list else {
            val tag = Regex("(?i)(?:s0*$season[ ._-]*e0*$episode(?![0-9])|(?<![0-9])${season}x0*$episode(?![0-9]))")
            val matching = list.filter { tag.containsMatchIn(text(it, "name")) }
            matching.ifEmpty { list.take(1) }
        }
        return picked.mapNotNull { sub ->
            val subId = sub.optInt("id", 0)
            if (subId <= 0) null else "$mainUrl/api/subtitle/$torrentId/$subId" to text(sub, "name")
        }.take(3)
    }

    private suspend fun links(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val w = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val type = text(w, "type").takeIf { it == "tv" || it == "movie" } ?: "movie"
        val id = w.optInt("id", 0).takeIf { it > 0 } ?: return false
        val tv = type == "tv"
        val season = if (tv) w.optInt("season", 1) else 0
        val episode = if (tv) w.optInt("episode", 1) else 0
        val title = text(w, "title").ifBlank { "TungTube" }
        val label = if (tv) "$title S${season.toString().padStart(2, '0')}E${episode.toString().padStart(2, '0')}" else title

        // hevc=1: tell the site the player decodes H.265, so 4K and other HEVC sources are marked ready/browser.
        val query = if (tv) "?season=$season&episode=$episode&hevc=1" else "?hevc=1"
        val answer = try {
            authed("/api/streams/$type/$id$query", null, timeout = 40L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "streams failed: ${e.message}")
            return false
        }
        if (answer.code !in 200..299) {
            Log.d(TAG, "streams HTTP ${answer.code}")
            return false
        }
        val root = runCatching { JSONObject(answer.text) }.getOrNull() ?: return false
        val items = root.optJSONArray("items").objects()
            .filter { text(it, "info_hash").isNotBlank() && text(it, "magnet").isNotBlank() }
        if (items.isEmpty()) {
            Log.d(TAG, "no sources for $type/$id ($season/$episode)")
            return false
        }

        // Browser-friendly sources; fall back to everything if the site marks none so.
        val browserItems = items.filter { it.optBoolean("browser", false) && codecPlayable(it) }
        val pool = browserItems.ifEmpty { items.filter { codecPlayable(it) }.ifEmpty { items } }
        if (pool.isEmpty()) return false

        // One quality rung at a time, best first: 4K > 1440p > 1080p > 720p > everything else > unknown.
        val resOf = HashMap<String, Int>()
        for (it in pool) resOf[text(it, "info_hash")] = resolution(text(it, "quality"), text(it, "title")) ?: 0
        val groupKeys = pool.map { resOf[text(it, "info_hash")] ?: 0 }.distinct()
            .sortedWith(compareByDescending<Int> { it > 0 }.thenByDescending { it })
        val groups = groupKeys.map { key -> key to pool.filter { (resOf[text(it, "info_hash")] ?: 0) == key } }
        Log.d(TAG, "sources $type/$id S${season}E$episode: ${items.size} total, ${browserItems.size} browser; " +
            "rungs ${groups.joinToString { "${it.first}p:${it.second.size}" }}")

        // The server races the asked source against every other source not named in avoid and hands back
        // whichever is ready first, which may be another quality or one hardly anybody shares. So all others
        // go in avoid (fastest racers, cached + browser, first in case the server only reads the head of the list).
        val avoidOrder = items.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("cached", false) && it.optBoolean("browser", false) }
                .thenByDescending { it.optBoolean("cached", false) }
                .thenByDescending { it.optBoolean("browser", false) }
        ).map { text(it, "info_hash") }.distinct()

        fun allBut(target: String) = JSONArray(avoidOrder.filter { it != target })

        val started = System.currentTimeMillis()
        fun spent() = System.currentTimeMillis() - started

        /** Asks the site for this one source; null when it is not ready in time. */
        suspend fun open(item: JSONObject, gi: Int, tried: MutableSet<String>, budget: Long): ReadyLink? {
            val resKey = groups[gi].first
            val hash = text(item, "info_hash")
            if (!tried.add(hash)) return null
            for (poll in 0..1) {
                if (spent() > budget) return null
                val body = JSONObject()
                    .put("info_hash", hash)
                    .put("magnet", text(item, "magnet"))
                    .put("season", season)
                    .put("episode", episode)
                    .put("label", label)
                    .put("direct", true)
                    .put("tmdb", id)
                    .put("media", type)
                    .put("hevc", 1)
                    .put("avoid", allBut(hash))
                val ans = try {
                    authed("/api/play", body, timeout = 30L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.d(TAG, "play ${resKey}p ${hash.take(8)} failed: ${e.message}")
                    return null
                }
                val o = runCatching { JSONObject(ans.text) }.getOrNull()
                if (ans.code !in 200..299 || o == null) {
                    Log.d(TAG, "play ${resKey}p ${hash.take(8)} HTTP ${ans.code}: ${ans.text.take(120)}")
                    return null
                }
                when (text(o, "state")) {
                    "ready" -> {
                        val url = text(o, "url").ifBlank { return null }
                            .let { if (it.startsWith("http")) it else fixUrl(it) }
                        text(o, "raced").takeIf { it.isNotBlank() }?.let { tried.add(it) }
                        val file = text(o, "file").ifBlank { text(item, "title") }
                        val res = resolution(text(o, "file")) ?: resKey.takeIf { it > 0 }
                        for ((sub, _) in siteSubtitles(o, tv, season, episode).distinctBy { it.first }) {
                            subtitleCallback(newSubtitleFile("Subtitle", sub))
                        }
                        val link = ReadyLink(url, qualityValue(res), o.optLong("size", 0L), file, piecesLength(url))
                        Log.d(TAG, "ready ${resKey}p ${hash.take(8)} in ${spent()} ms, ${link.size / 1_000_000} MB, " +
                            "pieces ${link.pieces.toInt()} s: $file")
                        return link
                    }
                    "preparing" -> {
                        Log.d(TAG, "play ${resKey}p ${hash.take(8)} preparing ${text(o, "status")}")
                        if (text(o, "status") == "slow") return null
                        delay(500L) // the server already waited for the start of the film; ask again right away
                    }
                    else -> {
                        Log.d(TAG, "play ${resKey}p ${hash.take(8)}: ${text(o, "message").take(120)}")
                        return null
                    }
                }
            }
            return null
        }

        val names = HashMap<String, Int>()

        suspend fun give(link: ReadyLink, slow: Boolean) {
            val base = listOfNotNull(name, qualityLabel(link.quality), "(slow)".takeIf { slow }).joinToString(" ")
            val n = synchronized(names) { ((names[base] ?: 0) + 1).also { names[base] = it } }
            val shown = if (n == 1) base else "$base $n"
            // the player begins with the highest quality, and one that cannot keep up must not be that one
            val rank = if (slow) Qualities.Unknown.value else link.quality
            if (link.pieces > 0 && !isCasting) {
                val pieces = newExtractorLink(name, shown, piecesUrl(link.url), ExtractorLinkType.M3U8) {
                    this.referer = "$mainUrl/"
                    this.quality = rank
                    this.headers = mapOf("User-Agent" to UA)
                }
                callback(WatchuuStream.wrap(pieces, patient = true))
            }
            // the file itself has every sound track and subtitle in it; it comes over one connection, so when a
            // link fails the player goes to the next quality before this one
            callback(
                newExtractorLink(name, if (link.pieces > 0 && !isCasting) "$shown original file" else shown, link.url, ExtractorLinkType.VIDEO) {
                    this.referer = "$mainUrl/"
                    this.quality = if (link.pieces > 0 && !isCasting) Qualities.Unknown.value else rank
                    this.headers = mapOf("User-Agent" to UA)
                }
            )
        }

        // Asking for many sources at once slows all of them down on the site's server. So 4K is looked for next
        // to the lower qualities, but within each of the two one source after the other.
        val (top, lower) = groups.indices.partition { groups[it].first >= 1440 }

        val found = coroutineScope {
            val high = async {
                val tried = LinkedHashSet<String>()
                val slow = ArrayList<ReadyLink>()
                for (gi in top) for (item in ranked(groups[gi].second, tv).take(MAX_PER_GROUP)) {
                    if (spent() > TOP_BUDGET_MS - CHECK_MS) break
                    // 4K that the server does not have yet and hardly anybody shares comes in bursts at best
                    val doubtful = item.optBoolean("weak", false) ||
                        (!item.optBoolean("cached", false) && item.optInt("seeders", 0) < 100)
                    if (doubtful && slow.isNotEmpty()) continue
                    val link = open(item, gi, tried, TOP_BUDGET_MS) ?: continue
                    if (!doubtful && keepsUp(link, tv)) {
                        give(link, slow = false)
                        return@async 1
                    }
                    slow += link
                }
                slow.firstOrNull()?.let { give(it, slow = true) }
                slow.size
            }
            val low = async {
                val tried = LinkedHashSet<String>()
                var count = 0
                for (gi in lower) {
                    if (count >= LOWER_LINKS) break
                    for (item in ranked(groups[gi].second, tv).take(MAX_PER_GROUP)) {
                        if (spent() > LOWER_BUDGET_MS) break
                        // a second link is worth a short wait only
                        if (count > 0 && (spent() > EXTRA_BUDGET_MS || !item.optBoolean("cached", false))) break
                        val link = if (count == 0) open(item, gi, tried, LOWER_BUDGET_MS)
                        else withTimeoutOrNull(EXTRA_BUDGET_MS - spent()) { open(item, gi, tried, EXTRA_BUDGET_MS) }
                        give(link ?: continue, slow = false)
                        count++
                        break
                    }
                }
                count
            }
            high.await() + low.await()
        }
        Log.d(TAG, "$found source(s) for $type/$id S${season}E$episode in ${spent()} ms")
        return found > 0
    }
}
