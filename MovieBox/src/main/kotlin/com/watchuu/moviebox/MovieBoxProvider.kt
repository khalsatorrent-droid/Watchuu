package com.watchuu.moviebox

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MovieBox+ (com.community.oneroom) — CloudStream extension.
 *
 * Backend: wefeed-mobile-bff REST API on aoneroom.com
 * Auth: HMAC-MD5 request signing (x-client-token + x-tr-signature)
 *       + guest bearer token bootstrapped from x-user response header
 */
class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://api6.aoneroom.com"
    override var name = "MovieBox"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private val bff = "/wefeed-mobile-bff"

    private val apiHosts = listOf(
        "https://api6.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://api3.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api.inmoviebox.com",
    )

    /* HMAC-MD5 signing key (public constant from the official client) */
    private val hmacKey: ByteArray by lazy {
        Base64.decode("76iRl07s0xSN9jqmEWAt79EBJZulIQIsV64FZr2O", Base64.NO_WRAP)
    }

    /* Guest bearer token, bootstrapped on first request */
    @Volatile private var bearerToken: String? = null

    // ---------------------------------------------------------------- signing

    private fun md5Hex(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun hmacMd5Base64(key: ByteArray, data: String): String {
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key, "HmacMD5"))
        val raw = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    /** Build signed headers for a request */
    private fun buildSignedHeaders(
        method: String,
        path: String, // e.g. /wefeed-mobile-bff/subject-api/search/v2
        queryParams: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
    ): Map<String, String> {
        val ts = System.currentTimeMillis().toString()

        // x-client-token = "timestamp,md5(reversed_timestamp)"
        val clientToken = "$ts,${md5Hex(ts.reversed())}"

        // Canonical string: 7 newline-joined fields
        val accept = "application/json"
        val contentType = if (bodyBytes != null) "application/json;charset=UTF-8" else ""
        val bodyLen = bodyBytes?.size?.toString() ?: ""
        val bodyMd5 = if (bodyBytes != null && bodyBytes.isNotEmpty()) md5Hex(String(bodyBytes, Charsets.UTF_8)) else ""

        // path?sorted-query
        val sortedQuery = if (queryParams.isNotEmpty()) {
            queryParams.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        } else ""
        val canonicalUrl = if (sortedQuery.isNotEmpty()) "$path?$sortedQuery" else path

        val canonical = listOf(
            method.uppercase(),
            accept,
            contentType,
            bodyLen,
            ts,
            bodyMd5,
            canonicalUrl,
        ).joinToString("\n")

        val sig = hmacMd5Base64(hmacKey, canonical)
        val trSignature = "$ts|2|$sig"

        val headers = mutableMapOf(
            "User-Agent" to "MovieBoxPro/16.2.1 (Android 12; Pixel 6)",
            "Accept" to accept,
            "X-Client-Token" to clientToken,
            "x-tr-signature" to trSignature,
            "Referer" to "$mainUrl/",
        )
        if (bodyBytes != null) {
            headers["Content-Type"] = "application/json;charset=UTF-8"
        }
        bearerToken?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    /** Extract guest bearer from response's x-user header */
    private fun captureBearer(headers: okhttp3.Headers) {
        if (bearerToken == null) {
            val xUser = headers["X-User"] ?: headers["x-user"] ?: return
            val token = try {
                JSONObject(xUser).optString("token", "")
            } catch (_: Exception) { xUser }
            if (token.isNotEmpty()) {
                bearerToken = token
            }
        }
    }

    // ---------------------------------------------------------------- API helpers

    private suspend fun signedGet(
        path: String,
        params: Map<String, String> = emptyMap(),
    ): JSONObject {
        val fullPath = "$bff$path"
        val headers = buildSignedHeaders("GET", fullPath, queryParams = params)
        val query = if (params.isNotEmpty()) {
            "?" + params.entries.joinToString("&") { "${it.key}=${it.value}" }
        } else ""
        val resp = app.get("$mainUrl$fullPath$query", headers = headers)
        captureBearer(resp.headers)
        val text = resp.text
        if (text.isBlank() || text.trim().all { it.isDigit() }) {
            return JSONObject().put("error", text)
        }
        return try { JSONObject(text) } catch (_: Exception) { JSONObject().put("error", text) }
    }

    private suspend fun signedPost(
        path: String,
        body: Map<String, Any?> = emptyMap(),
    ): JSONObject {
        val fullPath = "$bff$path"
        val jsonStr = JSONObject(body).toString()
        val bodyBytes = jsonStr.toByteArray(Charsets.UTF_8)
        val headers = buildSignedHeaders("POST", fullPath, bodyBytes = bodyBytes)
        val resp = app.post(
            "$mainUrl$fullPath",
            headers = headers,
            requestBody = bodyBytes.toRequestBody("application/json;charset=UTF-8".toMediaType()),
        )
        captureBearer(resp.headers)
        val text = resp.text
        if (text.isBlank() || text.trim().all { it.isDigit() }) {
            return JSONObject().put("error", text)
        }
        return try { JSONObject(text) } catch (_: Exception) { JSONObject().put("error", text) }
    }

    // ---------------------------------------------------------------- JSON helpers

    private fun JSONObject.intOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

    private fun JSONObject.str(key: String): String? =
        if (has(key) && !isNull(key)) optString(key)?.takeIf { it.isNotBlank() } else null

    private fun coverUrl(obj: JSONObject?): String? {
        if (obj == null) return null
        return obj.str("url") ?: obj.str("urlOrg") ?: obj.str("urlSmall")
    }

    private fun categoryToType(cat: String?): TvType = when (cat?.uppercase()) {
        "MOVIE" -> TvType.Movie
        "TVSHOW", "TV", "ANIME" -> TvType.TvSeries
        "LIVE" -> TvType.Live
        else -> TvType.Movie
    }

    private fun parseSubject(obj: JSONObject): SearchResponse? {
        val id = obj.str("id") ?: obj.str("subjectId") ?: return null
        val title = obj.str("name") ?: obj.str("title") ?: "Untitled"
        val cover = coverUrl(obj.optJSONObject("cover"))
            ?: coverUrl(obj.optJSONObject("coverOrg"))
            ?: obj.str("coverUrl")
        val category = obj.str("category")
        val year = obj.intOrNull("year")

        return newMovieSearchResponse(title, LinkData(id, category ?: "MOVIE").toJson()) {
            this.posterUrl = cover
            this.year = year
        }
    }

    private fun parseSubjectList(resp: JSONObject): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val data = resp.optJSONObject("data") ?: resp
        val list = data.optJSONArray("list")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("subjects")
            ?: data.optJSONArray("data")
            ?: return results
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            parseSubject(obj)?.let { results.add(it) }
        }
        return results
    }

    // ---------------------------------------------------------------- data classes

    data class LinkData(
        val id: String,
        val category: String,
        val season: Int? = null,
        val episode: Int? = null,
        val resourceId: String? = null,
    )

    data class EpisodeData(
        val subjectId: String,
        val season: Int,
        val episode: Int,
        val resourceId: String? = null,
    )

    // ---------------------------------------------------------------- main page

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "MOVIE" to "Movies",
        "TVSHOW" to "TV Shows",
        "ANIME" to "Anime",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when (request.data) {
            "trending" -> fetchTrending(page)
            else -> fetchCategory(request.data, page)
        }
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 20
        )
    }

    private suspend fun fetchTrending(page: Int): List<SearchResponse> {
        val resp = signedGet("/subject-api/trending/v2", mapOf(
            "page" to page.toString(),
            "pageSize" to "20",
        ))
        return parseSubjectList(resp)
    }

    private suspend fun fetchCategory(category: String, page: Int): List<SearchResponse> {
        val resp = signedGet("/subject-api/list", mapOf(
            "category" to category,
            "page" to page.toString(),
            "pageSize" to "20",
        ))
        return parseSubjectList(resp)
    }

    // ---------------------------------------------------------------- search

    override suspend fun search(query: String): List<SearchResponse> {
        val resp = signedPost("/subject-api/search/v2", mapOf(
            "keyword" to query,
            "page" to 1,
            "perPage" to 30,
        ))
        return parseSubjectList(resp)
    }

    // ---------------------------------------------------------------- load (details)

    override suspend fun load(url: String): LoadResponse {
        val linkData = parseJson<LinkData>(url)
        val subjectId = linkData.id

        val resp = signedGet("/subject-api/get", mapOf("id" to subjectId))
        val data = resp.optJSONObject("data") ?: resp
        val subject = data.optJSONObject("subject") ?: data

        val title = subject.str("name") ?: subject.str("title") ?: "Untitled"
        val cover = coverUrl(subject.optJSONObject("cover"))
            ?: coverUrl(subject.optJSONObject("coverOrg"))
            ?: subject.str("coverUrl")
        val backdrop = coverUrl(subject.optJSONObject("coverLandscape"))
            ?: coverUrl(subject.optJSONObject("coverWide"))
        val description = subject.str("description") ?: subject.str("desc")
        val year = subject.intOrNull("year")
        val rating = subject.optDouble("score", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val category = subject.str("category") ?: linkData.category
        val duration = subject.intOrNull("duration")

        val genres = mutableListOf<String>()
        val genreArr = subject.optJSONArray("genres") ?: subject.optJSONArray("tags")
        if (genreArr != null) {
            for (i in 0 until genreArr.length()) {
                val g = genreArr.opt(i)
                if (g is JSONObject) {
                    g.str("name")?.let { genres.add(it) }
                } else if (g is String) {
                    genres.add(g)
                }
            }
        }

        val actors = mutableListOf<ActorData>()
        val castArr = subject.optJSONArray("staffList") ?: subject.optJSONArray("cast")
        if (castArr != null) {
            for (i in 0 until minOf(castArr.length(), 15)) {
                val c = castArr.optJSONObject(i) ?: continue
                val actorName = c.str("name") ?: continue
                val actorImg = coverUrl(c.optJSONObject("avatar")) ?: c.str("avatarUrl")
                val role = c.str("role") ?: c.str("character")
                actors.add(ActorData(Actor(actorName, actorImg), roleString = role))
            }
        }

        val type = categoryToType(category)

        return if (type == TvType.TvSeries) {
            val episodes = fetchEpisodes(subjectId)
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = cover
                this.backgroundPosterUrl = backdrop
                this.plot = description
                this.year = year
                this.score = rating
                this.tags = genres
                this.actors = actors
                this.duration = duration
            }
        } else {
            newMovieLoadResponse(
                title, url, TvType.Movie,
                EpisodeData(subjectId, 0, 0).toJson()
            ) {
                this.posterUrl = cover
                this.backgroundPosterUrl = backdrop
                this.plot = description
                this.year = year
                this.score = rating
                this.tags = genres
                this.actors = actors
                this.duration = duration
            }
        }
    }

    private suspend fun fetchEpisodes(subjectId: String): List<Episode> {
        val episodes = mutableListOf<Episode>()

        val resp = signedGet("/subject-api/season-info/v2", mapOf("subjectId" to subjectId))
        val data = resp.optJSONObject("data") ?: resp
        val seasons = data.optJSONArray("seasons")
            ?: data.optJSONArray("list")
            ?: data.optJSONArray("items")

        if (seasons != null && seasons.length() > 0) {
            for (s in 0 until seasons.length()) {
                val seasonObj = seasons.optJSONObject(s) ?: continue
                val seasonNum = seasonObj.intOrNull("seasonNumber")
                    ?: seasonObj.intOrNull("season")
                    ?: (s + 1)
                val epList = seasonObj.optJSONArray("episodes")
                    ?: seasonObj.optJSONArray("list")
                    ?: seasonObj.optJSONArray("items")

                if (epList != null) {
                    for (e in 0 until epList.length()) {
                        val epObj = epList.optJSONObject(e) ?: continue
                        val epNum = epObj.intOrNull("episodeNumber")
                            ?: epObj.intOrNull("episode")
                            ?: epObj.intOrNull("index")
                            ?: (e + 1)
                        val epTitle = epObj.str("name") ?: epObj.str("title")
                        val epThumb = coverUrl(epObj.optJSONObject("cover"))
                            ?: epObj.str("coverUrl")
                        val resourceId = epObj.str("resourceId") ?: epObj.str("id")

                        episodes.add(newEpisode(
                            EpisodeData(subjectId, seasonNum, epNum, resourceId).toJson()
                        ) {
                            this.name = epTitle ?: "Episode $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epThumb
                        })
                    }
                }
            }
        }

        if (episodes.isEmpty()) {
            val resResp = signedGet("/subject-api/resource/v2", mapOf("subjectId" to subjectId))
            val resData = resResp.optJSONObject("data") ?: resResp
            val resList = resData.optJSONArray("list")
                ?: resData.optJSONArray("resources")
                ?: resData.optJSONArray("items")

            if (resList != null) {
                for (i in 0 until resList.length()) {
                    val res = resList.optJSONObject(i) ?: continue
                    val epNum = res.intOrNull("episode") ?: res.intOrNull("index") ?: (i + 1)
                    val season = res.intOrNull("season") ?: 1
                    val epTitle = res.str("name") ?: res.str("title")
                    val resourceId = res.str("id") ?: res.str("resourceId")

                    episodes.add(newEpisode(
                        EpisodeData(subjectId, season, epNum, resourceId).toJson()
                    ) {
                        this.name = epTitle ?: "Episode $epNum"
                        this.season = season
                        this.episode = epNum
                    })
                }
            }
        }

        return episodes
    }

    // ---------------------------------------------------------------- load links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val epData = parseJson<EpisodeData>(data)
        var foundLinks = false

        foundLinks = loadStreamLinks(epData, callback) || foundLinks
        loadSubtitles(epData, subtitleCallback)

        return foundLinks
    }

    private suspend fun loadStreamLinks(
        epData: EpisodeData,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false

        try {
            val params = mutableMapOf("subjectId" to epData.subjectId)
            if (epData.resourceId != null) params["resourceId"] = epData.resourceId
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }

            val resp = signedGet("/subject-api/play-info/v2", params)
            val data = resp.optJSONObject("data") ?: resp
            found = extractPlayUrls(data, callback) || found
        } catch (_: Exception) {}

        if (!found) {
            try {
                val params = mutableMapOf("subjectId" to epData.subjectId)
                if (epData.season > 0) {
                    params["season"] = epData.season.toString()
                    params["episode"] = epData.episode.toString()
                }

                val resp = signedGet("/subject-api/resource/v2", params)
                val data = resp.optJSONObject("data") ?: resp
                val list = data.optJSONArray("list")
                    ?: data.optJSONArray("resources")
                    ?: data.optJSONArray("items")

                if (list != null) {
                    for (i in 0 until list.length()) {
                        val res = list.optJSONObject(i) ?: continue
                        found = extractPlayUrls(res, callback) || found
                        val playUrl = res.optJSONObject("playUrl")
                        if (playUrl != null) {
                            found = extractPlayUrls(playUrl, callback) || found
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        return found
    }

    private suspend fun extractPlayUrls(
        data: JSONObject,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false

        val urlKeys = listOf("url", "playUrl", "playerUrl", "streamUrl", "videoUrl", "hlsUrl", "mp4Url")
        for (key in urlKeys) {
            val url = data.str(key) ?: continue
            if (url.isBlank() || !url.startsWith("http")) continue

            val quality = detectQuality(data, url)
            val isM3u8 = url.contains(".m3u8") || url.contains("/m3u8")

            callback(newExtractorLink(
                name,
                "$name ${qualityLabel(quality)}",
                url,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.quality = quality
                this.referer = "$mainUrl/"
            })
            found = true
        }

        val defs = data.optJSONArray("definitions")
            ?: data.optJSONArray("qualities")
            ?: data.optJSONArray("playUrls")
            ?: data.optJSONArray("streams")

        if (defs != null) {
            for (i in 0 until defs.length()) {
                val def = defs.optJSONObject(i) ?: continue
                val url = def.str("url") ?: def.str("playUrl") ?: def.str("streamUrl") ?: continue
                if (url.isBlank() || !url.startsWith("http")) continue

                val quality = detectQuality(def, url)
                val label = def.str("definition") ?: def.str("quality") ?: def.str("name") ?: qualityLabel(quality)
                val isM3u8 = url.contains(".m3u8")

                callback(newExtractorLink(
                    name,
                    "$name $label",
                    url,
                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = quality
                    this.referer = "$mainUrl/"
                })
                found = true
            }
        }

        return found
    }

    private fun detectQuality(obj: JSONObject, url: String): Int {
        val defStr = obj.str("definition") ?: obj.str("quality") ?: obj.str("resolution") ?: ""
        return when {
            defStr.contains("4k", true) || defStr.contains("2160") -> Qualities.P2160.value
            defStr.contains("1080") || defStr.contains("fhd", true) -> Qualities.P1080.value
            defStr.contains("720") || defStr.contains("hd", true) -> Qualities.P720.value
            defStr.contains("480") || defStr.contains("sd", true) -> Qualities.P480.value
            defStr.contains("360") -> Qualities.P360.value
            url.contains("1080") -> Qualities.P1080.value
            url.contains("720") -> Qualities.P720.value
            url.contains("480") -> Qualities.P480.value
            else -> Qualities.Unknown.value
        }
    }

    private fun qualityLabel(q: Int): String = when (q) {
        Qualities.P2160.value -> "4K"
        Qualities.P1080.value -> "1080p"
        Qualities.P720.value -> "720p"
        Qualities.P480.value -> "480p"
        Qualities.P360.value -> "360p"
        else -> ""
    }

    // ---------------------------------------------------------------- subtitles

    private suspend fun loadSubtitles(
        epData: EpisodeData,
        callback: (SubtitleFile) -> Unit,
    ) {
        try {
            val params = mutableMapOf("subjectId" to epData.subjectId)
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }
            val resp = signedGet("/subject-api/get-stream-captions", params)
            val data = resp.optJSONObject("data") ?: resp
            val captions = data.optJSONArray("list")
                ?: data.optJSONArray("captions")
                ?: data.optJSONArray("subtitles")

            if (captions != null) {
                for (i in 0 until captions.length()) {
                    val cap = captions.optJSONObject(i) ?: continue
                    val url = cap.str("url") ?: cap.str("downloadUrl") ?: continue
                    val lang = cap.str("lanName") ?: cap.str("language") ?: cap.str("lan") ?: "Unknown"
                    callback(SubtitleFile(lang, url))
                }
            }
        } catch (_: Exception) {}

        try {
            val params = mutableMapOf("subjectId" to epData.subjectId)
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }
            val resp = signedGet("/subject-api/get-ext-captions", params)
            val data = resp.optJSONObject("data") ?: resp
            val captions = data.optJSONArray("list")
                ?: data.optJSONArray("captions")

            if (captions != null) {
                for (i in 0 until captions.length()) {
                    val cap = captions.optJSONObject(i) ?: continue
                    val url = cap.str("url") ?: cap.str("downloadUrl") ?: continue
                    val lang = cap.str("lanName") ?: cap.str("language") ?: "Unknown"
                    callback(SubtitleFile("$lang (Ext)", url))
                }
            }
        } catch (_: Exception) {}
    }
}
