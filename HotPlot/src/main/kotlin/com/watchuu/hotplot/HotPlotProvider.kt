package com.watchuu.hotplot

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * HotPlot (hotplot.ai) - a short-drama aggregator with its own HLS catalogue.
 *
 * Everything is driven by the public web API:
 *  - /api/v1/shows?sort=<popular|new|trending|updated|hot|vip>&limit=&offset=&locale=en-US
 *  - /api/v1/search?q=&locale=en-US&limit=
 *  - /api/v1/pages/show?slug=            (show, episodes, related, progress...)
 *  - /api/v1/playback/sessions  POST {episode_id} -> signed HLS master + key id + subtitles
 *  - /api/v1/episodes/<episode>/subtitles/<locale>  (public WebVTT)
 *
 * Free/premium access:
 *  Guests only get the first ten episodes. Signed-in users get every episode in full. HotPlot's
 *  Android app signs in anonymously through POST https://1688.hotplot.net/api/v1/auth/app-auto
 *  (the app's own host, with the WebView's "HotPlotApp/<version> (Android)" user agent), which
 *  returns hp_device/hp_session cookies. The extension replays that flow once, stores the cookies,
 *  and then plays every episode full-length, ad-free, with all subtitle tracks.
 */
class HotPlotProvider : MainAPI() {
    companion object {
        private const val TAG = "HotPlot"
        const val MAIN_URL = "https://hotplot.ai"
        const val MIRROR_URL = "https://1688.hotplot.net"
        const val LOCALE = "en-US"

        // Exactly what the HotPlot Android WebView appends to its user agent.
        const val APP_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A.230805.001; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 " +
                "Mobile Safari/537.36 HotPlotApp/1.0.3 (Android)"

        private const val PAGE_SIZE = 20
        private const val SEARCH_LIMIT = 30
    }

    override var mainUrl = MAIN_URL
    override var name = "HotPlot"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries)

    override val mainPage = mainPageOf(
        "popular" to "Popular",
        "trending" to "Trending",
        "new" to "New Releases",
        "updated" to "Recently Updated",
        "hot" to "Hot Right Now",
        "vip" to "Premium Picks",
    )

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (HotPlotSettings.debugLog) {
            Log.d(TAG, msg)
            HotPlotSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- headers / session

    private fun appHeaders(base: String): Map<String, String> = mapOf(
        "User-Agent" to APP_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to base,
        "Referer" to "$base/$LOCALE",
    )

    private val sessionMutex = Mutex()

    @Volatile
    private var cachedCookies: Map<String, String>? = null

    /** Creates the anonymous app account and stores its cookies. */
    private suspend fun createAccount(): Map<String, String> {
        dbg("creating anonymous HotPlot account via app-auto")
        val res = app.post(
            "$MIRROR_URL/api/v1/auth/app-auto",
            headers = appHeaders(MIRROR_URL),
            requestBody = JSONObject().put("locale", LOCALE).toString()
                .toRequestBody("application/json".toMediaType()),
            timeout = 30L,
        )
        val fresh = res.cookies.filterKeys { it == "hp_device" || it == "hp_session" }
        if (res.code !in 200..299 || fresh["hp_session"].isNullOrBlank()) {
            dbg("app-auto failed: HTTP ${res.code} cookies=${fresh.keys}")
            throw ErrorLoadingException("HotPlot: could not create an account (HTTP ${res.code})")
        }
        HotPlotSettings.saveCookies(fresh)
        cachedCookies = fresh
        dbg("anonymous account ready (cookies: ${fresh.keys.joinToString()})")
        refreshAccountInfo(fresh)
        return fresh
    }

    private suspend fun refreshAccountInfo(cookies: Map<String, String>) {
        try {
            val res = app.get(
                "$MAIN_URL/api/v1/session",
                headers = appHeaders(MAIN_URL),
                cookies = cookies,
                timeout = 20L,
            )
            val user = JSONObject(res.text).optJSONObject("data")?.optJSONObject("user")
            if (user != null) {
                HotPlotSettings.saveAccount(
                    user.optString("display_name"),
                    user.optString("credits"),
                    user.optBoolean("is_vip", false),
                )
                dbg(
                    "account ${user.optString("display_name")} credits=${user.optString("credits")} " +
                        "vip=${user.optBoolean("is_vip", false)}"
                )
            }
        } catch (e: Throwable) {
            dbg("account info failed: ${e.message}")
        }
    }

    private suspend fun sessionValid(cookies: Map<String, String>): Boolean = try {
        val res = app.get(
            "$MAIN_URL/api/v1/session",
            headers = appHeaders(MAIN_URL),
            cookies = cookies,
            timeout = 20L,
        )
        res.code in 200..299 &&
            JSONObject(res.text).optJSONObject("data")?.optJSONObject("user") != null
    } catch (e: Throwable) {
        false
    }

    private suspend fun ensureCookies(forceNew: Boolean = false): Map<String, String> =
        sessionMutex.withLock {
            if (!forceNew) {
                val cached = cachedCookies
                if (cached != null) return@withLock cached
                val saved = HotPlotSettings.cookieMap()
                if (saved.isNotEmpty() && sessionValid(saved)) {
                    cachedCookies = saved
                    dbg("reusing stored HotPlot session")
                    return@withLock saved
                }
            }
            createAccount()
        }

    private suspend fun apiGet(path: String, retried: Boolean = false): String {
        val cookies = ensureCookies()
        val res = app.get(
            "$MAIN_URL$path",
            headers = appHeaders(MAIN_URL),
            cookies = cookies,
            timeout = 30L,
        )
        if (res.code == 401 && !retried) {
            dbg("session rejected (401), creating a new account")
            cachedCookies = null
            HotPlotSettings.clearAccount()
            return apiGet(path, retried = true)
        }
        if (res.code !in 200..299) throw ErrorLoadingException("HotPlot API ${res.code}: $path")
        return res.text
    }

    private suspend fun apiPost(path: String, body: JSONObject, retried: Boolean = false): String {
        val cookies = ensureCookies()
        val res = app.post(
            "$MAIN_URL$path",
            headers = appHeaders(MAIN_URL),
            cookies = cookies,
            requestBody = body.toString().toRequestBody("application/json".toMediaType()),
            timeout = 30L,
        )
        if (res.code == 401 && !retried) {
            dbg("session rejected (401), creating a new account")
            cachedCookies = null
            HotPlotSettings.clearAccount()
            return apiPost(path, body, retried = true)
        }
        if (res.code !in 200..299) throw ErrorLoadingException("HotPlot API ${res.code}: $path")
        return res.text
    }

    // ---------------------------------------------------------------- parsing helpers

    private fun dataOf(json: JSONObject): JSONObject = json.optJSONObject("data") ?: json

    private fun showSearch(o: JSONObject): SearchResponse? {
        val title = o.optString("title").trim().ifBlank { return null }
        val slug = o.optString("slug").trim().ifBlank { return null }
        return newTvSeriesSearchResponse(title, "$MAIN_URL/$LOCALE/shows/$slug", TvType.TvSeries) {
            this.posterUrl = o.optString("poster_url").ifBlank { null }
            this.episodes = o.optInt("episodes_published", 0).takeIf { it > 0 }
        }
    }

    private fun relatedSearch(item: JSONObject): SearchResponse? {
        val inner = item.optJSONObject("show") ?: item.optJSONObject("series") ?: item
        return showSearch(inner)
    }

    private fun tagsOf(show: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        val genres = show.optJSONArray("genres")
        if (genres != null) {
            for (i in 0 until genres.length()) {
                when (val g = genres.opt(i)) {
                    is String -> g.trim().takeIf { it.isNotEmpty() }?.let(out::add)
                    is JSONObject -> g.optString("name").ifBlank { g.optString("label") }
                        .trim().takeIf { it.isNotEmpty() }?.let(out::add)
                }
            }
        }
        show.optString("genre_label").trim().takeIf { it.isNotEmpty() }?.let(out::add)
        show.optString("organization_name").trim().takeIf { it.isNotEmpty() }?.let(out::add)
        show.optString("source_locale").trim().takeIf { it.isNotEmpty() }?.let { out.add("Source: $it") }
        return out.toList()
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val offset = (page - 1) * PAGE_SIZE
        val items = ArrayList<SearchResponse>()
        var hasNext = false
        try {
            val json = JSONObject(
                apiGet("/api/v1/shows?sort=${request.data}&limit=$PAGE_SIZE&offset=$offset&locale=$LOCALE")
            )
            val data = dataOf(json)
            val arr = data.optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { showSearch(it)?.let(items::add) }
            }
            val total = data.optInt("total", -1)
            hasNext = if (total >= 0) offset + arr.length() < total else arr.length() >= PAGE_SIZE
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${items.size} items (hasNext=$hasNext)")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = ArrayList<SearchResponse>()
        try {
            val json = JSONObject(
                apiGet("/api/v1/search?q=${URLEncoder.encode(q, "UTF-8")}&locale=$LOCALE&limit=$SEARCH_LIMIT")
            )
            val arr = dataOf(json).optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { showSearch(it)?.let(out::add) }
            }
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
        }
        dbg("search '$q' -> ${out.size} results")
        return out
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.substringAfter("/shows/", url).substringBefore("?").trim('/')
        if (slug.isBlank()) return null
        dbg("load slug=$slug")
        val json = JSONObject(apiGet("/api/v1/pages/show?slug=${URLEncoder.encode(slug, "UTF-8")}&locale=$LOCALE"))
        val data = json.optJSONObject("data") ?: return null
        val show = data.optJSONObject("show") ?: return null
        val title = show.optString("title").trim().ifBlank { return null }

        val episodes = ArrayList<Episode>()
        val eps = data.optJSONArray("episodes") ?: JSONArray()
        for (i in 0 until eps.length()) {
            val e = eps.optJSONObject(i) ?: continue
            if (!e.optBoolean("has_media", true)) continue
            val id = e.optString("id").trim().ifBlank { continue }
            val no = e.optInt("episode_no", i + 1)
            val ep = newEpisode(id, fix = false)
            ep.name = e.optString("title").trim().ifBlank { "Episode $no" }
            ep.episode = no
            ep.posterUrl = e.optString("thumbnail_url").ifBlank { null }
            ep.runTime = (e.optLong("duration_ms", 0L) / 1000L).toInt().takeIf { it > 0 }
            episodes.add(ep)
        }
        dbg("show '$title' episodes=${episodes.size}")

        val related = ArrayList<SearchResponse>()
        val rel = data.optJSONArray("related") ?: JSONArray()
        for (i in 0 until rel.length()) {
            rel.optJSONObject(i)?.let { relatedSearch(it)?.let(related::add) }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = show.optString("poster_url").ifBlank { null }
            this.backgroundPosterUrl = show.optString("backdrop_url").ifBlank { null }
            this.plot = show.optString("synopsis").ifBlank { null }
            this.tags = tagsOf(show)
            this.recommendations = if (related.isEmpty()) null else related
            this.year = show.optString("published_at").substringBefore("-").toIntOrNull()
        }
    }

    // ---------------------------------------------------------------- playback

    private fun qualityOf(width: Int, height: Int): Int {
        val size = if (width in 1..height) width else height
        return when {
            size >= 2160 -> Qualities.P2160.value
            size >= 1440 -> Qualities.P1440.value
            size >= 1080 -> Qualities.P1080.value
            size >= 720 -> Qualities.P720.value
            size >= 480 -> Qualities.P480.value
            size >= 360 -> Qualities.P360.value
            size >= 240 -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
    }

    /** Splits the HLS master into one link per resolution so the user can pick a quality. */
    private suspend fun masterVariants(masterUrl: String): List<Pair<Int, String>> {
        return try {
            val res = app.get(
                masterUrl,
                headers = mapOf("User-Agent" to APP_UA, "Referer" to "$MAIN_URL/"),
                timeout = 30L,
            )
            if (res.code !in 200..299) return emptyList()
            val out = ArrayList<Pair<Int, String>>()
            val base = masterUrl.substringBeforeLast("/")
            var pending: Int? = null
            for (raw in res.text.lines()) {
                val line = raw.trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val m = Regex("RESOLUTION=(\\d+)x(\\d+)").find(line)
                    pending = if (m != null) qualityOf(m.groupValues[1].toInt(), m.groupValues[2].toInt())
                    else Qualities.Unknown.value
                } else if (line.isNotEmpty() && !line.startsWith("#")) {
                    val url = if (line.startsWith("http")) line else "$base/${line.trimStart('/')}"
                    out.add((pending ?: Qualities.Unknown.value) to url)
                    pending = null
                }
            }
            out
        } catch (e: Throwable) {
            dbg("master playlist parse failed: ${e.message}")
            emptyList()
        }
    }

    private suspend fun emitLink(
        url: String,
        quality: Int,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback.invoke(
            newExtractorLink(name, label, url, ExtractorLinkType.M3U8) {
                this.quality = quality
                this.referer = "$MAIN_URL/"
                this.headers = mapOf(
                    "Referer" to "$MAIN_URL/",
                    "User-Agent" to APP_UA,
                )
            }
        )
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

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeId = try {
            val o = JSONObject(data)
            o.optString("id").ifBlank { o.optString("episode_id") }
        } catch (_: Throwable) {
            data
        }.substringBefore("|").trim().substringAfterLast("/")
        if (episodeId.isBlank()) return false
        dbg("loadLinks episode=$episodeId")

        val payload = JSONObject(apiPost("/api/v1/playback/sessions", JSONObject().put("episode_id", episodeId)))
        val d = payload.optJSONObject("data") ?: payload
        val manifest = listOf("manifest_url", "playback_url", "playbackUrl")
            .map { d.optString(it) }
            .firstOrNull { it.startsWith("http") }
        if (manifest.isNullOrBlank()) {
            val gate = d.optString("gate")
            val ent = d.optString("entitlement")
            dbg("no stream: gate=$gate entitlement=$ent")
            throw ErrorLoadingException(
                if (gate.isNotBlank()) "HotPlot: this episode needs sign-in ($gate)"
                else "HotPlot: no stream for this episode"
            )
        }
        dbg("manifest ok (entitlement=${d.optString("entitlement")}, mode=${d.optString("mode")})")

        val subs = d.optJSONArray("subtitles") ?: JSONArray()
        for (i in 0 until subs.length()) {
            val s = subs.optJSONObject(i) ?: continue
            val locale = s.optString("locale").ifBlank { s.optString("lang") }.ifBlank { "Unknown" }
            val raw = s.optString("url").ifBlank { s.optString("src") }
            if (raw.isBlank()) continue
            val full = if (raw.startsWith("http")) raw
            else MAIN_URL + if (raw.startsWith("/")) raw else "/$raw"
            subtitleCallback.invoke(newSubtitleFile(locale, full))
        }

        val variants = masterVariants(manifest)
        if (variants.isEmpty()) {
            emitLink(manifest, Qualities.Unknown.value, name, callback)
        } else {
            for ((quality, url) in variants) {
                val label = when (quality) {
                    Qualities.P2160.value -> "$name 4K"
                    Qualities.P1440.value -> "$name 1440p"
                    Qualities.P1080.value -> "$name 1080p"
                    Qualities.P720.value -> "$name 720p"
                    Qualities.P480.value -> "$name 480p"
                    Qualities.P360.value -> "$name 360p"
                    else -> name
                }
                emitLink(url, quality, label, callback)
            }
        }
        return true
    }
}
