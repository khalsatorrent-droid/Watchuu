package com.watchuu.moviebox

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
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
        private val PLAY_HOSTS = listOf(
            "https://api6.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api5.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://api3.aoneroom.com",
        )
    }

    private val hmacKey: ByteArray by lazy {
        Base64.decode(SECRET, Base64.NO_WRAP)
    }

    @Volatile private var token: String = ""
    @Volatile private var tokenAt: Long = 0L

    // ================================================================ signing

    private fun md5Hex(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun hmacMd5Base64(key: ByteArray, data: String): String {
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key, "HmacMD5"))
        return Base64.encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    // ================================================================ low-level request

    private data class Resp(val code: Int, val text: String, val headers: okhttp3.Headers)

    /**
     * Signed request matching the official client's identity.
     * [auth] = bearer token; pass "" to skip Authorization header (bootstrap).
     */
    private suspend fun request(
        host: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        accept: String? = JSON_TYPE,
        contentType: String? = null,
        body: String? = null,
        auth: String? = null,
        timeout: Long = 15L,
    ): Resp {
        val ts = System.currentTimeMillis().toString()
        val clientToken = "$ts,${md5Hex(ts.reversed())}"

        val bodyBytes = body?.toByteArray(Charsets.UTF_8)
        val bodyLen = bodyBytes?.size?.toString() ?: ""
        val bodyMd5 = if (bodyBytes != null && bodyBytes.isNotEmpty()) md5Hex(body!!) else ""
        val ct = if (bodyBytes != null) (contentType ?: "application/json;charset=UTF-8") else ""

        val sortedQuery = query.sortedBy { it.first }.joinToString("&") { "${it.first}=${it.second}" }
        val canonUrl = if (sortedQuery.isNotEmpty()) "$path?$sortedQuery" else path

        val canonical = listOf(
            if (body != null) "POST" else "GET",
            accept ?: "",
            ct,
            bodyLen,
            ts,
            bodyMd5,
            canonUrl,
        ).joinToString("\n")

        val sig = hmacMd5Base64(hmacKey, canonical)

        val headers = mutableMapOf(
            "User-Agent" to UA,
            "x-client-token" to clientToken,
            "x-tr-signature" to "$ts|2|$sig",
        )
        if (accept != null) headers["Accept"] = accept
        if (ct.isNotEmpty()) headers["Content-Type"] = ct

        val effectiveAuth = auth ?: token
        if (effectiveAuth.isNotEmpty()) headers["Authorization"] = "Bearer $effectiveAuth"

        val url = "$host$path" + if (sortedQuery.isNotEmpty()) "?$sortedQuery" else ""

        Log.d(TAG, ">> ${if (body != null) "POST" else "GET"} $url auth=${effectiveAuth.take(12)}…")

        val r = if (bodyBytes != null) {
            app.post(url, headers = headers, requestBody = bodyBytes.toRequestBody(ct.toMediaType()), timeout = timeout)
        } else {
            app.get(url, headers = headers, timeout = timeout)
        }

        Log.d(TAG, "<< ${r.code} body=${r.text.take(200)}")
        return Resp(r.code, r.text, r.headers)
    }

    // ================================================================ token bootstrap

    /** Bootstrap guest bearer from /bottom-tab (no auth needed). */
    private suspend fun ensureToken(force: Boolean = false) {
        if (!force && token.isNotEmpty() && System.currentTimeMillis() - tokenAt < 3_600_000L) return
        Log.d(TAG, "Bootstrapping token via bottom-tab…")
        val r = request(
            mainUrl,
            "$BFF/subject-api/bottom-tab",
            query = listOf("host" to "moviebox.ph"),
            accept = JSON_TYPE,
            auth = "",   // no auth for bootstrap
        )
        val xUser = r.headers["X-User"] ?: r.headers["x-user"]
        Log.d(TAG, "x-user header: ${xUser?.take(100)}")
        if (xUser.isNullOrBlank()) return
        val t = try { JSONObject(xUser).optString("token", "") } catch (_: Exception) { "" }
        if (t.isNotEmpty()) {
            token = t
            tokenAt = System.currentTimeMillis()
            Log.d(TAG, "Token acquired: ${t.take(20)}…")
        } else {
            Log.e(TAG, "Failed to extract token from x-user")
        }
    }

    /** Run [block] with auth, retry once on 401. */
    private suspend fun authed(block: suspend () -> Resp): Resp {
        ensureToken()
        var r = block()
        if (r.code == 401) {
            Log.d(TAG, "Got 401, forcing token refresh")
            ensureToken(force = true)
            r = block()
        }
        return r
    }

    // ================================================================ response parsing

    /** Extract { "data": … } from a successful response (code==0). */
    private fun data(r: Resp): JSONObject? {
        if (r.code !in 200..299) {
            Log.e(TAG, "HTTP ${r.code}")
            return null
        }
        val o = try { JSONObject(r.text) } catch (e: Exception) {
            Log.e(TAG, "JSON parse error: ${e.message} — text: ${r.text.take(100)}")
            return null
        }
        val apiCode = o.optInt("code", -1)
        if (apiCode != 0) {
            Log.e(TAG, "API error code=$apiCode msg=${o.optString("msg")}")
            return null
        }
        return o.optJSONObject("data")
    }

    private fun JSONArray?.objs(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    // ================================================================ subject parsing

    data class LinkData(
        val id: String,
        val type: Int,     // 1=movie, 2=series
    )

    data class EpisodeData(
        val subjectId: String,
        val se: Int,
        val ep: Int,
    )

    private fun subjectOf(o: JSONObject): SearchResponse? {
        val id = o.optString("subjectId").takeIf { it.isNotBlank() && it != "null" }
            ?: o.optString("id").takeIf { it.isNotBlank() && it != "null" }
            ?: return null
        val title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { "Untitled" }
        val subjectType = o.optInt("subjectType", 1) // 1=movie, 2=series, 7=short
        val cover = o.optJSONObject("cover")?.optString("url")?.takeIf { it.startsWith("http") }
            ?: o.optString("coverUrl").takeIf { it.startsWith("http") }
        val year = o.optString("releaseDate").take(4).toIntOrNull()
            ?: o.optInt("year").takeIf { it > 0 }

        val tvType = when (subjectType) {
            2 -> TvType.TvSeries
            7 -> TvType.TvSeries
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

    /** Parse subjects from a data object — handles nested group structures. */
    private fun parseSubjects(d: JSONObject?): List<SearchResponse> {
        if (d == null) return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (key in listOf("items", "subjectList", "list", "results", "data", "subjects")) {
            for (o in d.optJSONArray(key).objs()) {
                subjectOf(o)?.let { out.add(it) }
                // search/v2 and trending can have grouped results with nested subject lists
                for (inner in listOf("subjects", "subjectList", "items", "list")) {
                    o.optJSONArray(inner).objs().mapNotNullTo(out) { subjectOf(it) }
                }
            }
        }
        return out.distinctBy { (it as? MovieSearchResponse)?.url ?: (it as? TvSeriesSearchResponse)?.url ?: it.name }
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
        Log.d(TAG, "mainPage[${request.data}] page=$page → ${items.size} items")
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
            ?: subject.optString("coverUrl")
        val backdrop = subject.optJSONObject("coverLandscape")?.optString("url")
            ?: subject.optJSONObject("coverWide")?.optString("url")
        val description = subject.optString("description").ifBlank { subject.optString("desc") }
        val year = subject.optString("releaseDate").take(4).toIntOrNull()
            ?: subject.optInt("year").takeIf { it > 0 }
        val rating = subject.optDouble("score", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val subjectType = subject.optInt("subjectType", linkData.type)

        val genres = mutableListOf<String>()
        val genreArr = subject.optJSONArray("genres") ?: subject.optJSONArray("tags")
        if (genreArr != null) {
            for (i in 0 until genreArr.length()) {
                val g = genreArr.opt(i)
                if (g is JSONObject) g.optString("name").takeIf { it.isNotBlank() }?.let { genres.add(it) }
                else if (g is String && g.isNotBlank()) genres.add(g)
            }
        }

        val actors = mutableListOf<ActorData>()
        val castArr = subject.optJSONArray("staffList") ?: subject.optJSONArray("cast")
        if (castArr != null) {
            for (i in 0 until minOf(castArr.length(), 15)) {
                val c = castArr.optJSONObject(i) ?: continue
                val actorName = c.optString("name").takeIf { it.isNotBlank() } ?: continue
                val actorImg = c.optJSONObject("avatar")?.optString("url") ?: c.optString("avatarUrl")
                val role = c.optString("role").ifBlank { c.optString("character") }
                actors.add(ActorData(Actor(actorName, actorImg.takeIf { it.startsWith("http") }), roleString = role.takeIf { it.isNotBlank() }))
            }
        }

        val isMovie = subjectType == 1

        return if (isMovie) {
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
            val episodes = fetchEpisodes(linkData.id)
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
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

        if (seasons != null && seasons.length() > 0) {
            for (s in 0 until seasons.length()) {
                val seasonObj = seasons.optJSONObject(s) ?: continue
                val seasonNum = seasonObj.optInt("seasonNumber", seasonObj.optInt("season", s + 1))
                val epList = seasonObj.optJSONArray("episodes")
                    ?: seasonObj.optJSONArray("list")
                    ?: seasonObj.optJSONArray("items")

                if (epList != null) {
                    for (e in 0 until epList.length()) {
                        val epObj = epList.optJSONObject(e) ?: continue
                        val epNum = epObj.optInt("episodeNumber", epObj.optInt("episode", epObj.optInt("index", e + 1)))
                        val epTitle = epObj.optString("name").ifBlank { epObj.optString("title") }
                        val epThumb = epObj.optJSONObject("cover")?.optString("url")

                        episodes.add(newEpisode(EpisodeData(subjectId, seasonNum, epNum).toJson()) {
                            this.name = epTitle.ifBlank { "Episode $epNum" }
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epThumb?.takeIf { it.startsWith("http") }
                        })
                    }
                }
            }
        }

        // Fallback: resource/v2
        if (episodes.isEmpty()) {
            Log.d(TAG, "No season-info episodes, trying resource/v2")
            val rr = authed {
                request(mainUrl, "$BFF/subject-api/resource/v2",
                    query = listOf("subjectId" to subjectId, "host" to "moviebox.ph"))
            }
            val rd = data(rr)
            val resList = rd?.optJSONArray("list") ?: rd?.optJSONArray("resources") ?: rd?.optJSONArray("items")

            if (resList != null) {
                for (i in 0 until resList.length()) {
                    val res = resList.optJSONObject(i) ?: continue
                    val epNum = res.optInt("episode", res.optInt("index", i + 1))
                    val season = res.optInt("season", 1)
                    val epTitle = res.optString("name").ifBlank { res.optString("title") }

                    episodes.add(newEpisode(EpisodeData(subjectId, season, epNum).toJson()) {
                        this.name = epTitle.ifBlank { "Episode $epNum" }
                        this.season = season
                        this.episode = epNum
                    })
                }
            }
        }

        Log.d(TAG, "fetchEpisodes($subjectId) → ${episodes.size} episodes")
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

        val q = mutableListOf(
            "subjectId" to epData.subjectId,
            "se" to epData.se.toString(),
            "ep" to epData.ep.toString(),
            "isVip" to "true",
            "host" to "moviebox.ph",
        )

        // Try play-info/v2 across hosts
        for (host in PLAY_HOSTS) {
            try {
                val r = authed {
                    request(host, "$BFF/subject-api/play-info/v2", query = q, accept = JSON_TYPE, contentType = JSON_TYPE, timeout = 8L)
                }
                val d = data(r)
                val streams = d?.optJSONArray("streams").objs()
                Log.d(TAG, "play-info/v2 from $host → ${streams.size} streams")

                for (s in streams) {
                    val url = s.optString("url").trim()
                    if (!url.startsWith("http")) continue
                    val format = s.optString("format").uppercase()
                    val resolutions = s.optString("resolutions")
                    val qualityLabel = resolutions.split(",").filter { it.trim().matches(Regex("\\d{2,4}")) }
                        .take(3).joinToString("/") { "${it.trim()}p" }.ifBlank { "Auto" }

                    val type = when (format) {
                        "HLS", "M3U8" -> ExtractorLinkType.M3U8
                        "DASH", "MPD" -> ExtractorLinkType.DASH
                        else -> if (url.contains(".m3u8")) ExtractorLinkType.M3U8
                            else if (url.contains(".mpd")) ExtractorLinkType.DASH
                            else ExtractorLinkType.VIDEO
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

                    callback(newExtractorLink(
                        name, "$name $qualityLabel", url, type
                    ) {
                        this.quality = quality
                        this.referer = "$mainUrl/"
                        this.headers = hdrs
                    })
                    found = true
                }
                if (found) break
            } catch (_: Exception) {}
        }

        // Fallback: play-info v1
        if (!found) {
            try {
                val r = authed {
                    request(mainUrl, "$BFF/subject-api/play-info",
                        query = listOf("subjectId" to epData.subjectId, "se" to epData.se.toString(), "ep" to epData.ep.toString()))
                }
                val d = data(r)
                val streams = d?.optJSONArray("streams").objs()
                for (s in streams) {
                    val url = s.optString("url").trim()
                    if (!url.startsWith("http")) continue
                    val type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8
                        else if (url.contains(".mpd")) ExtractorLinkType.DASH
                        else ExtractorLinkType.VIDEO
                    callback(newExtractorLink(name, name, url, type) {
                        this.referer = "$mainUrl/"
                    })
                    found = true
                }
            } catch (_: Exception) {}
        }

        // Subtitles
        loadSubtitles(epData, subtitleCallback)

        Log.d(TAG, "loadLinks(${epData.subjectId} S${epData.se}E${epData.ep}) found=$found")
        return found
    }

    private suspend fun loadSubtitles(epData: EpisodeData, callback: (SubtitleFile) -> Unit) {
        // Find streamId from first stream if available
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
        } catch (_: Exception) {}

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
        } catch (_: Exception) {}
    }
}
