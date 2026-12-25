package com.watchuu.moviebox

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.watchuu.moviebox.MovieBoxSettings
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://api6.aoneroom.com"
    override var name = "MovieBox"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    companion object {
        private const val TAG = "MovieBox"
        private const val BFF = "/wefeed-mobile-bff"
        private const val SECRET = "76iRl07s0xSN9jqmEWAt79EBJZulIQIsV64FZr2O"
        private const val UA = "okhttp/4.12.0"
        private const val JSON_TYPE = "application/json"
        private const val CERT = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
        private const val PKG = "com.community.oneroom"
        private const val VER_NAME = "4.0.05.1217.02"
        private const val VER_CODE = 50020135
        private val PLAY_HOSTS = listOf(
            "https://api6.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api5.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://api3.aoneroom.com",
        )
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        MovieBoxSettings.log(msg)
    }

    private val secretBytes: ByteArray by lazy { Base64.decode(SECRET, Base64.DEFAULT) }
    private val deviceId = UUID.randomUUID().toString()
    private val gaid = UUID.randomUUID().toString()

    @Volatile private var token: String = ""
    @Volatile private var tokenAt: Long = 0L

    // ================================================================ signing helpers

    private fun md5Hex(b: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(b)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun clientBuild(): String {
        val nonce = "${System.currentTimeMillis() * 1000 + (0..999).random()}${(0..999).random()}"
        return "$nonce.${md5Hex((CERT + "oneroom" + nonce).toByteArray())}-"
    }

    private fun clientInfo(build: String): String = JSONObject()
        .put("package_name", PKG)
        .put("version_name", VER_NAME)
        .put("version_code", VER_CODE)
        .put("X-Client-Build", build)
        .put("os", "android")
        .put("os_version", "14")
        .put("install_ch", "ps")
        .put("device_id", deviceId)
        .put("install_store", "ps")
        .put("gaid", gaid)
        .put("brand", "")
        .put("model", "Pixel 8")
        .put("system_language", "en")
        .put("net", "NETWORK_WIFI")
        .put("region", "US")
        .put("timezone", try { TimeZone.getDefault().id } catch (_: Exception) { "UTC" })
        .put("sp_code", "")
        .toString()

    private fun clientToken(): String {
        val ts = System.currentTimeMillis().toString()
        return "$ts,${md5Hex(ts.reversed().toByteArray())}"
    }

    private fun signature(
        method: String, path: String, query: List<Pair<String, String>>,
        accept: String, contentType: String, body: ByteArray?, ts: Long
    ): String {
        val decoded = LinkedHashMap<String, String>()
        for ((k, v) in query) {
            try {
                val name = URLDecoder.decode(k, "UTF-8")
                if (name.isNotEmpty()) decoded[name] = URLDecoder.decode(v, "UTF-8")
            } catch (_: Exception) {}
        }
        val canonicalQuery = decoded.entries.sortedBy { it.key }
            .joinToString("&") { "${it.key}=${it.value}" }
        val signedPath = if (canonicalQuery.isNotEmpty()) "$path?$canonicalQuery" else path

        val canonical = listOf(
            method, accept, contentType,
            body?.size?.toString() ?: "",
            ts.toString(),
            body?.let { md5Hex(it) } ?: "",
            signedPath
        ).joinToString("\n")

        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(secretBytes, "HmacMD5"))
        return Base64.encodeToString(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    // ================================================================ low-level request

    private data class Resp(val code: Int, val text: String, val headers: okhttp3.Headers)

    private suspend fun request(
        base: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        accept: String? = JSON_TYPE,
        contentType: String = "",
        body: String? = null,
        auth: String = token,
        timeout: Long = 20L,
    ): Resp {
        val ts = System.currentTimeMillis()
        val bodyBytes = body?.toByteArray(Charsets.UTF_8)
        val method = if (body != null) "POST" else "GET"
        val sig = signature(method, path, query, accept ?: "", contentType, bodyBytes, ts)
        val build = clientBuild()

        val headers = linkedMapOf(
            "User-Agent" to UA,
            "X-Play-Mode" to "2",
            "X-Family-Mode" to "0",
            "X-Idle-Data" to "1",
            "X-Client-Info" to clientInfo(build),
            "X-Client-Status" to "0",
            "x-tr-signature" to "$ts|2|$sig",
            "X-Client-Build" to build,
        )
        if (accept != null) headers["Accept"] = accept
        if (contentType.isNotEmpty()) headers["Content-Type"] = contentType

        // Key: when authed send Authorization, when not authed send X-Client-Token
        if (auth.isNotEmpty()) {
            headers["Authorization"] = "Bearer $auth"
        } else {
            headers["X-Client-Token"] = clientToken()
        }

        val qs = query.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        val url = "$base$path" + if (qs.isNotEmpty()) "?$qs" else ""

        log(">> $method $url auth=${if (auth.isNotEmpty()) auth.take(12) + "…" else "NONE"}")

        val r = if (body != null) {
            app.post(url, headers = headers,
                requestBody = body.toRequestBody(contentType.ifEmpty { JSON_TYPE }.toMediaType()),
                timeout = timeout)
        } else {
            app.get(url, headers = headers, timeout = timeout)
        }

        log("<< ${r.code} body=${r.text.take(500)}")
        return Resp(r.code, r.text, r.headers)
    }

    // ================================================================ token bootstrap

    private suspend fun ensureToken(force: Boolean = false): String {
        if (!force && token.isNotEmpty() && System.currentTimeMillis() - tokenAt < 3_600_000L) return token
        log("Bootstrapping token via bottom-tab…")
        val r = request(
            mainUrl,
            "$BFF/subject-api/bottom-tab",
            query = listOf("host" to "moviebox.ph"),
            accept = JSON_TYPE,
            auth = "",   // empty = no auth = sends X-Client-Token instead
        )
        val xUser = r.headers["X-User"] ?: r.headers["x-user"]
        log("X-User header: ${xUser?.take(200)}")
        if (xUser.isNullOrBlank()) {
            log("ERROR: No X-User header in response. HTTP=${r.code} body=${r.text.take(500)}")
            return ""
        }
        val t = try { JSONObject(xUser).optString("token", "") } catch (e: Exception) {
            log("ERROR: Failed to parse X-User JSON: ${e.message}")
            ""
        }
        if (t.isNotEmpty()) {
            token = t
            tokenAt = System.currentTimeMillis()
            log("Token acquired: ${t.take(20)}…")
        } else {
            log("ERROR: Token field empty in X-User")
        }
        return t
    }

    private suspend fun authed(block: suspend () -> Resp): Resp? {
        try { ensureToken() } catch (e: Exception) { log("ERROR ensureToken: ${e.message}") }
        var r = try { block() } catch (e: Exception) {
            log("ERROR authed request: ${e.message}")
            return null
        }
        if (r.code == 401) {
            log("Got 401, forcing token refresh")
            try { ensureToken(force = true) } catch (e: Exception) { log("ERROR token refresh: ${e.message}") }
            r = try { block() } catch (e: Exception) {
                log("ERROR authed retry: ${e.message}")
                return null
            }
        }
        return r
    }

    // ================================================================ response parsing

    private fun data(r: Resp?): JSONObject? {
        if (r == null || r.code !in 200..299) {
            log("ERROR: HTTP ${r?.code}")
            return null
        }
        val o = try { JSONObject(r.text) } catch (e: Exception) {
            log("ERROR: JSON parse error: ${e.message} — ${r.text.take(300)}")
            return null
        }
        if (o.optInt("code", -1) != 0) {
            log("ERROR: API error code=${o.optInt("code")} msg=${o.optString("msg")} body=${r.text.take(500)}")
            return null
        }
        return o.optJSONObject("data")
    }

    private fun JSONArray?.objs(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    // ================================================================ subject parsing

    data class LinkData(val id: String, val type: Int)
    data class EpisodeData(val subjectId: String, val se: Int, val ep: Int)

    private fun subjectOf(o: JSONObject): SearchResponse? {
        val id = o.optString("subjectId").takeIf { it.isNotBlank() && it != "null" } ?: return null
        val cover = o.optJSONObject("cover")?.optString("url")?.takeIf { it.startsWith("http") }
        val title = o.optString("title").trim().ifBlank { "Untitled" }
        val subjectType = o.optInt("subjectType", 1)
        val year = o.optString("releaseDate").take(4).toIntOrNull()

        val tvType = when (subjectType) {
            2, 7 -> TvType.TvSeries
            else -> TvType.Movie
        }
        return if (tvType == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, LinkData(id, subjectType).toJson()) {
                this.posterUrl = cover
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, LinkData(id, subjectType).toJson()) {
                this.posterUrl = cover
                this.year = year
            }
        }
    }

    private fun parseSubjects(d: JSONObject?): List<SearchResponse> {
        if (d == null) {
            log("parseSubjects: data is NULL")
            return emptyList()
        }
        log("parseSubjects: keys=${d.keys().asSequence().toList()}")
        val out = mutableListOf<SearchResponse>()
        for (key in listOf("items", "subjectList", "list", "results", "data", "subjects")) {
            for (o in d.optJSONArray(key).objs()) {
                subjectOf(o)?.let { out.add(it) }
                // Grouped results with nested subject lists
                for (inner in listOf("subjects", "subjectList", "items", "list")) {
                    o.optJSONArray(inner).objs().mapNotNullTo(out) { subjectOf(it) }
                }
                // Sometimes subject is nested one level
                o.optJSONObject("subject")?.let { subjectOf(it) }?.let { out.add(it) }
            }
        }
        log("parseSubjects: found ${out.size} subjects")
        return out.distinctBy { it.url }
    }

    // ================================================================ main page

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "MOVIE" to "Movies",
        "TVSHOW" to "TV Shows",
        "ANIME" to "Anime",
        "daily" to "Daily Picks",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when (request.data) {
            "trending" -> fetchTrending(page)
            "daily" -> fetchDaily()
            else -> fetchCategory(request.data, page)
        }
        log("mainPage[${request.data}] page=$page → ${items.size} items")
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 20
        )
    }

    private suspend fun fetchTrending(page: Int): List<SearchResponse> {
        val r = authed {
            request(mainUrl, "$BFF/subject-api/trending/v2",
                query = listOf("page" to page.toString(), "pageSize" to "20", "host" to "moviebox.ph"))
        }
        return parseSubjects(data(r))
    }

    private suspend fun fetchCategory(category: String, page: Int): List<SearchResponse> {
        val r = authed {
            request(mainUrl, "$BFF/subject-api/list",
                query = listOf("category" to category, "page" to page.toString(), "pageSize" to "20", "host" to "moviebox.ph"))
        }
        return parseSubjects(data(r))
    }

    private suspend fun fetchDaily(): List<SearchResponse> {
        val r = authed {
            request(mainUrl, "$BFF/subject-api/daily-movie-rec",
                query = listOf("host" to "moviebox.ph"))
        }
        return parseSubjects(data(r))
    }

    // ================================================================ search

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val body = JSONObject().put("page", 1).put("perPage", 30).put("keyword", query).toString()
        val r = authed {
            request(mainUrl, "$BFF/subject-api/search/v2",
                accept = JSON_TYPE, contentType = "application/json; charset=utf-8", body = body)
        }
        return parseSubjects(data(r))
    }

    // ================================================================ load (details)

    override suspend fun load(url: String): LoadResponse {
        val linkData = parseJson<LinkData>(url)
        val r = authed {
            request(mainUrl, "$BFF/subject-api/get",
                query = listOf("subjectId" to linkData.id, "host" to "moviebox.ph"))
        }
        val d = data(r) ?: throw ErrorLoadingException("Failed to load details")
        val subject = d.optJSONObject("subject") ?: d

        val title = subject.optString("title").ifBlank { subject.optString("name") }.ifBlank { "Untitled" }
        val cover = subject.optJSONObject("cover")?.optString("url")
            ?: subject.optJSONObject("coverOrg")?.optString("url")
        val backdrop = subject.optJSONObject("coverLandscape")?.optString("url")
            ?: subject.optJSONObject("coverWide")?.optString("url")
        val description = subject.optString("description").ifBlank { subject.optString("desc") }
        val year = subject.optString("releaseDate").take(4).toIntOrNull()
        val rating = subject.optDouble("score", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val subjectType = subject.optInt("subjectType", linkData.type)

        val genres = mutableListOf<String>()
        (subject.optJSONArray("genres") ?: subject.optJSONArray("tags"))?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.opt(i)
                if (g is JSONObject) g.optString("name").takeIf { it.isNotBlank() }?.let { genres.add(it) }
                else if (g is String && g.isNotBlank()) genres.add(g)
            }
        }

        val actors = mutableListOf<ActorData>()
        (subject.optJSONArray("staffList") ?: subject.optJSONArray("cast"))?.let { arr ->
            for (i in 0 until minOf(arr.length(), 15)) {
                val c = arr.optJSONObject(i) ?: continue
                val n = c.optString("name").takeIf { it.isNotBlank() } ?: continue
                val img = c.optJSONObject("avatar")?.optString("url")
                val role = c.optString("role").ifBlank { c.optString("character") }
                actors.add(ActorData(Actor(n, img?.takeIf { it.startsWith("http") }), roleString = role.takeIf { it.isNotBlank() }))
            }
        }

        return if (subjectType == 1) {
            newMovieLoadResponse(title, url, TvType.Movie, EpisodeData(linkData.id, 0, 0).toJson()) {
                this.posterUrl = cover
                this.backgroundPosterUrl = backdrop
                this.plot = description.takeIf { it.isNotBlank() }
                this.year = year
                this.score = rating
                this.tags = genres.takeIf { it.isNotEmpty() }
                this.actors = actors.takeIf { it.isNotEmpty() }
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, fetchEpisodes(linkData.id)) {
                this.posterUrl = cover
                this.backgroundPosterUrl = backdrop
                this.plot = description.takeIf { it.isNotBlank() }
                this.year = year
                this.score = rating
                this.tags = genres.takeIf { it.isNotEmpty() }
                this.actors = actors.takeIf { it.isNotEmpty() }
            }
        }
    }

    private suspend fun fetchEpisodes(subjectId: String): List<Episode> {
        val episodes = mutableListOf<Episode>()

        val r = authed {
            request(mainUrl, "$BFF/subject-api/season-info/v2",
                query = listOf("subjectId" to subjectId, "host" to "moviebox.ph"))
        }
        val d = data(r)
        val seasons = d?.optJSONArray("seasons") ?: d?.optJSONArray("list") ?: d?.optJSONArray("items")

        if (seasons != null) {
            for (s in 0 until seasons.length()) {
                val sObj = seasons.optJSONObject(s) ?: continue
                val sNum = sObj.optInt("seasonNumber", sObj.optInt("season", s + 1))
                val epArr = sObj.optJSONArray("episodes") ?: sObj.optJSONArray("list") ?: sObj.optJSONArray("items") ?: continue

                for (e in 0 until epArr.length()) {
                    val eObj = epArr.optJSONObject(e) ?: continue
                    val eNum = eObj.optInt("episodeNumber", eObj.optInt("episode", eObj.optInt("index", e + 1)))
                    val eTitle = eObj.optString("name").ifBlank { eObj.optString("title") }
                    val thumb = eObj.optJSONObject("cover")?.optString("url")

                    episodes.add(newEpisode(EpisodeData(subjectId, sNum, eNum).toJson()) {
                        this.name = eTitle.ifBlank { "Episode $eNum" }
                        this.season = sNum
                        this.episode = eNum
                        this.posterUrl = thumb?.takeIf { it.startsWith("http") }
                    })
                }
            }
        }

        // Fallback: resource/v2
        if (episodes.isEmpty()) {
            log("No season-info, trying resource/v2")
            val rr = authed {
                request(mainUrl, "$BFF/subject-api/resource/v2",
                    query = listOf("subjectId" to subjectId, "host" to "moviebox.ph"))
            }
            val rd = data(rr)
            (rd?.optJSONArray("list") ?: rd?.optJSONArray("resources") ?: rd?.optJSONArray("items"))?.let { arr ->
                for (i in 0 until arr.length()) {
                    val res = arr.optJSONObject(i) ?: continue
                    val eNum = res.optInt("episode", res.optInt("index", i + 1))
                    val season = res.optInt("season", 1)
                    val eTitle = res.optString("name").ifBlank { res.optString("title") }

                    episodes.add(newEpisode(EpisodeData(subjectId, season, eNum).toJson()) {
                        this.name = eTitle.ifBlank { "Episode $eNum" }
                        this.season = season
                        this.episode = eNum
                    })
                }
            }
        }

        log("fetchEpisodes($subjectId) → ${episodes.size} episodes")
        return episodes
    }

    // ================================================================ load links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val epData = parseJson<EpisodeData>(data)
        var found = false

        val q = listOf(
            "subjectId" to epData.subjectId,
            "se" to epData.se.toString(),
            "ep" to epData.ep.toString(),
            "isVip" to "true",
        )

        for (host in PLAY_HOSTS) {
            try {
                val r = authed {
                    request(host, "$BFF/subject-api/play-info/v2", query = q,
                        accept = JSON_TYPE, contentType = JSON_TYPE, timeout = 8L)
                }
                val d = data(r)
                val streams = d?.optJSONArray("streams").objs()
                log("play-info/v2 $host → ${streams.size} streams")

                for (s in streams) {
                    val url = s.optString("url").trim()
                    if (!url.startsWith("http")) continue
                    val format = s.optString("format").uppercase()
                    val resolutions = s.optString("resolutions")
                    val qualityLabel = resolutions.split(",")
                        .filter { it.trim().matches(Regex("\\d{2,4}")) }
                        .take(3).joinToString("/") { "${it.trim()}p" }.ifBlank { "Auto" }

                    val type = when (format) {
                        "HLS", "M3U8" -> ExtractorLinkType.M3U8
                        "DASH", "MPD" -> ExtractorLinkType.DASH
                        else -> when {
                            url.contains(".m3u8") -> ExtractorLinkType.M3U8
                            url.contains(".mpd") -> ExtractorLinkType.DASH
                            else -> ExtractorLinkType.VIDEO
                        }
                    }

                    val quality = when {
                        resolutions.contains("2160") -> Qualities.P2160.value
                        resolutions.contains("1080") -> Qualities.P1080.value
                        resolutions.contains("720") -> Qualities.P720.value
                        resolutions.contains("480") -> Qualities.P480.value
                        else -> Qualities.Unknown.value
                    }

                    val cookie = s.optString("signCookie").trim()
                    val hdrs = if (cookie.isNotEmpty()) mapOf("Cookie" to cookie) else emptyMap()

                    callback(newExtractorLink(name, "$name $qualityLabel", url, type) {
                        this.quality = quality
                        this.referer = "$mainUrl/"
                        this.headers = hdrs
                    })
                    found = true
                }
                if (found) break
            } catch (e: Exception) { log("ERROR play-info/v2 $host: ${e.message}") }
        }

        // Fallback: play-info v1
        if (!found) {
            try {
                val r = authed {
                    request(mainUrl, "$BFF/subject-api/play-info",
                        query = listOf("subjectId" to epData.subjectId, "se" to epData.se.toString(), "ep" to epData.ep.toString()))
                }
                for (s in data(r)?.optJSONArray("streams").objs()) {
                    val url = s.optString("url").trim()
                    if (!url.startsWith("http")) continue
                    val type = when {
                        url.contains(".m3u8") -> ExtractorLinkType.M3U8
                        url.contains(".mpd") -> ExtractorLinkType.DASH
                        else -> ExtractorLinkType.VIDEO
                    }
                    callback(newExtractorLink(name, name, url, type) { this.referer = "$mainUrl/" })
                    found = true
                }
            } catch (e: Exception) { log("ERROR play-info v1: ${e.message}") }
        }

        // Subtitles
        loadSubtitles(epData, subtitleCallback)
        log("loadLinks(${epData.subjectId} S${epData.se}E${epData.ep}) found=$found")
        return found
    }

    private suspend fun loadSubtitles(epData: EpisodeData, callback: (SubtitleFile) -> Unit) {
        try {
            val r = authed {
                request(mainUrl, "$BFF/subject-api/get-stream-captions",
                    query = listOf("subjectId" to epData.subjectId, "host" to "moviebox.ph"))
            }
            val d = data(r)
            for (c in d?.optJSONArray("extCaptions").objs() + d?.optJSONArray("captions").objs() + d?.optJSONArray("list").objs()) {
                val url = c.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = c.optString("lanName").ifBlank { c.optString("language").ifBlank { c.optString("lan").ifBlank { "Unknown" } } }
                callback(SubtitleFile(lang, url))
            }
        } catch (e: Exception) { log("ERROR stream-captions: ${e.message}") }

        try {
            val r = authed {
                request(mainUrl, "$BFF/subject-api/get-ext-captions",
                    query = listOf("subjectId" to epData.subjectId, "host" to "moviebox.ph"))
            }
            val d = data(r)
            for (c in d?.optJSONArray("list").objs() + d?.optJSONArray("captions").objs()) {
                val url = c.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = c.optString("lanName").ifBlank { c.optString("language").ifBlank { "Unknown" } }
                callback(SubtitleFile("$lang (Ext)", url))
            }
        } catch (e: Exception) { log("ERROR ext-captions: ${e.message}") }
    }
}
