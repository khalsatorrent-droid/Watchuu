package com.watchuu.pahenime

import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.ConcurrentHashMap

/**
 * Pahenime (pahenime.com) - anime streaming.
 *
 * API:
 *   GET  /api/anime?page=N[&sort=]        -> {data:[...], pagination}
 *   POST /api/catalog/find {q}           -> search results
 *   GET  /api/anime/{uuid}               -> {series, episodes, related}
 *   GET  /api/episode/{episodeId}        -> episode + playlist
 *   GET  /api/browser-session            -> a session cookie; everything under /stream needs it
 *   GET  /stream/metadata/{episodeId}    -> servers, resolutions, audio tracks
 *   POST /stream/playback-token/{episodeId} -> {token}
 *   POST /stream/start/{episodeId}       -> {streamUrl} (image-wrapped HLS), wants that token
 *
 * The stream is HLS disguised as images (PNG playlists, JPEG segments); the
 * PahenimeProxy localhost server strips the image headers before handing it to
 * ExoPlayer, so every episode and quality can be played.
 */
class PahenimeProvider : MainAPI() {
    companion object {
        private const val TAG = "Pahenime"
        const val SITE = "https://pahenime.com"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override var mainUrl = SITE
    override var name = "Pahenime"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "anime|" to "Latest Episodes",
    )

    private val jsonMedia = "application/json".toMediaType()
    private val cf by lazy { CloudflareKiller() }

    private fun dbg(msg: String) {
        if (PahenimeSettings.debugLog) {
            Log.d(TAG, msg)
            PahenimeSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- http

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$SITE/",
        "Origin" to SITE,
        "X-Requested-With" to "XMLHttpRequest",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
    )

    private suspend fun apiGet(path: String): String {
        val res = app.get("$SITE$path", headers = headers(), timeout = 60L, interceptor = cf)
        if (res.code !in 200..299) throw ErrorLoadingException("Pahenime ${res.code}: $path")
        return res.text
    }

    // ---------------------------------------------------------------- parsing

    private fun animeSearch(o: JSONObject): SearchResponse? {
        val id = o.optString("id").ifBlank { o.optString("uuid") }.ifBlank { return null }
        val title = o.optString("english_title").ifBlank { o.optString("name") }.trim().ifBlank { return null }
        val poster = o.optString("cover_image").ifBlank { null }
        return newTvSeriesSearchResponse(title, "$SITE/anime?id=$id", TvType.Anime) {
            this.posterUrl = poster
            this.year = o.optInt("season_year", 0).takeIf { it > 0 }
        }
    }

    private fun items(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { animeSearch(it)?.let { e -> out[e.url] = e } }
        return out.values.toList()
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sort = request.data.substringAfter("|", "")
        var list = emptyList<SearchResponse>()
        var hasNext = false
        try {
            val j = JSONObject(
                apiGet("/api/anime?page=$page" + if (sort.isNotBlank()) "&sort=$sort" else "")
            )
            list = items(j.optJSONArray("data"))
            val totalPages = j.optJSONObject("pagination")?.optInt("total_pages", 0) ?: 0
            hasNext = page < totalPages
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${list.size} (hasNext=$hasNext)")
        return newHomePageResponse(request.name, list, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            val res = app.post(
                "$SITE/api/catalog/find",
                headers = headers() + ("Content-Type" to "application/json"),
                requestBody = JSONObject().put("q", q).toString().toRequestBody(jsonMedia),
                timeout = 60L,
                interceptor = cf,
            )
            items(JSONArray(res.text))
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val id = url.substringAfter("id=", "").substringBefore("&").trim()
        if (id.isBlank()) return null
        if (Regex("^[0-9a-f]{64}$").matches(id)) return loadEpisode(id, url)
        dbg("load anime $id")
        val j = JSONObject(apiGet("/api/anime/$id"))
        val s = j.optJSONObject("series") ?: return null
        val title = s.optString("english_title").ifBlank { s.optString("name") }.trim().ifBlank { return null }
        val plot = s.optString("description").ifBlank { null }?.let { Jsoup.parse(it).text().trim().ifBlank { null } }
        val tags = s.optString("genre").split(",").map { it.trim() }.filter { it.isNotEmpty() }

        val episodes = ArrayList<com.lagradost.cloudstream3.Episode>()
        val eps = j.optJSONArray("episodes") ?: JSONArray()
        for (i in 0 until eps.length()) {
            val e = eps.optJSONObject(i) ?: continue
            val epId = e.optString("id").ifBlank { continue }
            val no = e.optString("episode_number").toIntOrNull() ?: (i + 1)
            val ep = newEpisode(epId, fix = false)
            // Plain name so the real episode title can be filled in from ani.zip; dual-audio
            // episodes show a Japanese and an English link instead of a "(Dub)" suffix.
            ep.name = "Episode $no"
            ep.episode = no
            ep.season = 1
            ep.posterUrl = e.optString("thumbnail").ifBlank { null }
            episodes.add(ep)
        }
        dbg("anime '$title' episodes=${episodes.size}")

        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = s.optString("cover_image").ifBlank { null }
            this.backgroundPosterUrl = s.optString("banner_image").ifBlank { null }
            this.plot = plot
            this.tags = tags.ifEmpty { null }
            this.year = s.optInt("season_year", 0).takeIf { it > 0 }
            this.score = s.optInt("anilist_score", 0).takeIf { it > 0 }?.let { Score.from10(it / 10.0) }
        }
    }

    /** A /player?id=<episodeId> deep link becomes a single playable entry. */
    private suspend fun loadEpisode(id: String, url: String): LoadResponse? {
        dbg("load episode $id")
        val j = JSONObject(apiGet("/api/episode/$id"))
        val cur = j.optJSONObject("current") ?: return null
        val series = cur.optString("english_title").ifBlank { cur.optString("series_name") }
        val no = cur.optString("episode_number")
        val title = listOf(series, if (no.isNotBlank()) "Episode $no" else "")
            .filter { it.isNotBlank() }.joinToString(" - ")
        return newMovieLoadResponse(title.ifBlank { "Pahenime Episode" }, url, TvType.AnimeMovie, id) {
            this.posterUrl = cur.optString("thumbnail")
                .ifBlank { cur.optString("cover_image").ifBlank { null } }
        }
    }

    // ---------------------------------------------------------------- playback

    private fun qOf(label: String): Int = when (label.lowercase()) {
        "1080p" -> Qualities.P1080.value
        "720p" -> Qualities.P720.value
        "480p" -> Qualities.P480.value
        "360p" -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private val sessionLock = Mutex()
    @Volatile private var session: Map<String, String> = emptyMap()

    /** The cookie the site's own player fetches before anything under /stream answers. */
    private suspend fun session(renew: Map<String, String>? = null): Map<String, String> = sessionLock.withLock {
        // several requests can be refused at once: only the first of them fetches a new one
        if (session.isEmpty() || session === renew) {
            val res = app.get("$SITE/api/browser-session", headers = headers(), timeout = 30L, interceptor = cf)
            session = res.cookies.toMap()
            dbg("session ${res.code}: ${session.keys}")
        }
        session
    }

    private class Answer(val code: Int, val text: String)

    /** A request under /stream with the session, renewed once when the site refuses it. */
    private suspend fun stream(path: String, body: JSONObject? = null, post: Boolean = body != null): Answer {
        var used = session()
        var answer = Answer(0, "")
        for (attempt in 0..1) {
            val h = headers() + ("Content-Type" to "application/json")
            val res = if (post) {
                app.post(
                    "$SITE$path", headers = h, cookies = used,
                    requestBody = (body?.toString() ?: "").toRequestBody(jsonMedia), timeout = 60L, interceptor = cf,
                )
            } else {
                app.get("$SITE$path", headers = headers(), cookies = used, timeout = 60L, interceptor = cf)
            }
            answer = Answer(res.code, res.text)
            if (res.code != 401 && res.code != 403) break
            dbg("$path refused: ${res.code} ${answer.text.take(80)}")
            if (attempt == 0) used = session(used)
        }
        return answer
    }

    /** Has the site prepare the stream on one of its servers: its address there, or null when the site gives none. */
    private suspend fun startStream(w: PahenimeProxy.Watch, server: String): String? {
        val token = JSONObject(stream("/stream/playback-token/${w.episode}", post = true).text).optString("token")
        val body = JSONObject()
            .put("quality", w.quality)
            .put("audioIndex", w.audio)
            .put("serverUrl", server)
            .put("playbackToken", token)
        val answer = stream("/stream/start/${w.episode}", body)
        val url = JSONObject(answer.text).optString("streamUrl").ifBlank { null }
        if (url == null) dbg("start ${w.quality}: ${answer.code} ${answer.text.take(120)}")
        return url
    }

    private class Known(val at: Long, val json: JSONObject)
    private val known = ConcurrentHashMap<String, Known>()

    /** The episode's servers, qualities and audio tracks (kept for ten minutes). */
    private suspend fun metadata(epId: String): JSONObject {
        val now = System.currentTimeMillis()
        known[epId]?.takeIf { now - it.at < 10 * 60_000L }?.let { return it.json }
        val j = JSONObject(stream("/stream/metadata/$epId").text)
        if (known.size > 100) known.clear()
        if ((j.optJSONArray("resolutions")?.length() ?: 0) > 0) known[epId] = Known(now, j)
        return j
    }

    private fun serversOf(meta: JSONObject): List<String> {
        val a = meta.optJSONArray("servers") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() } }
    }

    init {
        PahenimeProxy.log = { dbg(it) }
        PahenimeProxy.starter = { w, server -> runBlocking { withTimeoutOrNull(25_000L) { startStream(w, server) } } }
        PahenimeProxy.servers = { ep -> runBlocking { withTimeoutOrNull(20_000L) { serversOf(metadata(ep)) } }.orEmpty() }
        PahenimeProxy.open()
    }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val epId = data.trim()
        if (epId.isBlank()) return false
        dbg("loadLinks episode=$epId")

        val meta = metadata(epId)
        PahenimeProxy.checkServers(serversOf(meta))
        val qualities = ArrayList<String>()
        val resolutions = meta.optJSONArray("resolutions")
        if (resolutions != null) for (i in 0 until resolutions.length()) {
            resolutions.optJSONObject(i)?.optString("quality")?.takeIf { it.isNotBlank() }?.let(qualities::add)
        }
        val named = qualities.isNotEmpty()
        if (!named) qualities.addAll(listOf("1080p", "720p", "480p"))

        // Audio tracks: the site's player offers one per language on dual-audio episodes. The key
        // name is not documented, so read whichever array is present; fall back to track 0.
        val audios = ArrayList<Pair<Int, String>>()
        val audioArr = listOf("audioTracks", "audio_tracks", "audios", "audio", "tracks")
            .firstNotNullOfOrNull { meta.optJSONArray(it) }
        if (audioArr != null) for (i in 0 until audioArr.length()) {
            when (val a = audioArr.opt(i)) {
                is JSONObject -> audios += a.optInt("index", i) to
                    a.optString("label").ifBlank { a.optString("name") }
                        .ifBlank { a.optString("language") }.ifBlank { a.optString("lang") }
                is String -> audios += i to a
                else -> audios += i to ""
            }
        }
        if (audios.isEmpty()) audios += 0 to ""
        dbg("audio tracks: ${audios.joinToString { "${it.first}=${it.second}" }}")

        val jobs = qualities.flatMap { q -> audios.mapIndexed { n, a -> Triple(q, a, n) } }
        val emitted = jobs.amap { (quality, audio, n) ->
            try {
                val watch = PahenimeProxy.Watch(epId, quality, audio.first)
                // a quality the site did not name is only offered when there is a stream
                if (!named && !PahenimeProxy.exists(watch)) return@amap 0
                val local = PahenimeProxy.playlist(watch)
                val audioLabel = if (audios.size > 1) " · " + audio.second.ifBlank { "Audio ${n + 1}" } else ""
                callback.invoke(
                    newExtractorLink(name, "$name $quality$audioLabel · Hardsub", local, ExtractorLinkType.M3U8) {
                        this.quality = qOf(quality)
                        this.referer = "$SITE/"
                        this.headers = mapOf("Referer" to "$SITE/", "User-Agent" to UA)
                    }
                )
                1
            } catch (e: Throwable) {
                dbg("stream $quality/audio ${audio.first} failed: ${e.message}")
                0
            }
        }.sum()
        // the best one is made ready before it is played, as the site's own player does
        if (named) PahenimeProxy.prepare(PahenimeProxy.Watch(epId, qualities.maxByOrNull { qOf(it) } ?: qualities[0], audios[0].first))
        dbg("loadLinks emitted=$emitted")
        if (emitted == 0) throw ErrorLoadingException("Pahenime: no stream available for this episode")
        return true
    }
}
