package com.watchuu.moviebox

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * MovieBox+ (com.community.oneroom) — CloudStream extension.
 *
 * Backend: wefeed-mobile-bff REST API on aoneroom.com
 * Content types: Movie, TvSeries (seasons/episodes), Live TV
 * Player: Aliyun-hosted HLS/MP4 streams
 * Subtitles: internal captions + OpenSubtitles fallback
 *
 * The app normally signs requests via Transsion GateWaySdk, but the
 * BFF endpoints respond to plain requests with a device-like UA.
 * If signing becomes required, capture headers with mitmproxy.
 */
class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://i-api.aoneroom.com"
    override var name = "MovieBox"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private val bff = "/wefeed-mobile-bff"
    private val imgCdn = "https://test-acdn.aoneroom.com"

    /* ---- fallback hosts if the primary is blocked ---- */
    private val apiHosts = listOf(
        "https://i-api.aoneroom.com",
        "https://api3.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api6.aoneroom.com",
        "https://api4sg.aoneroom.com",
    )

    private val defaultHeaders = mapOf(
        "User-Agent" to "okhttp/4.12.0",
        "Accept" to "application/json",
        "Accept-Language" to "en",
    )

    // ---------------------------------------------------------------- helpers

    /** POST JSON to the BFF and return parsed JSONObject body */
    private suspend fun bffPost(
        path: String,
        body: Map<String, Any?> = emptyMap(),
    ): JSONObject {
        val json = JSONObject(body).toString()
        val resp = app.post(
            "$mainUrl$bff$path",
            headers = defaultHeaders,
            requestBody = json.toRequestBody("application/json".toMediaType()),
        )
        return JSONObject(resp.text)
    }

    /** GET from the BFF with query params */
    private suspend fun bffGet(
        path: String,
        params: Map<String, String> = emptyMap(),
    ): JSONObject {
        val url = "$mainUrl$bff$path"
        val resp = app.get(url, headers = defaultHeaders, params = params)
        return JSONObject(resp.text)
    }

    /** Safe int from JSON */
    private fun JSONObject.intOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

    /** Safe string from JSON */
    private fun JSONObject.str(key: String): String? =
        if (has(key) && !isNull(key)) optString(key)?.takeIf { it.isNotBlank() } else null

    /** Best cover image URL */
    private fun coverUrl(obj: JSONObject?): String? {
        if (obj == null) return null
        return obj.str("url") ?: obj.str("urlOrg") ?: obj.str("urlSmall")
    }

    /** Convert category string to TvType */
    private fun categoryToType(cat: String?): TvType = when (cat?.uppercase()) {
        "MOVIE" -> TvType.Movie
        "TVSHOW", "TV", "ANIME" -> TvType.TvSeries
        "LIVE" -> TvType.Live
        else -> TvType.Movie
    }

    /** Parse a subject JSON into a SearchResponse */
    private fun parseSubject(obj: JSONObject): SearchResponse? {
        val id = obj.str("id") ?: obj.str("subjectId") ?: return null
        val title = obj.str("name") ?: obj.str("title") ?: "Untitled"
        val cover = coverUrl(obj.optJSONObject("cover"))
            ?: coverUrl(obj.optJSONObject("coverOrg"))
            ?: obj.str("coverUrl")
        val category = obj.str("category")
        val type = categoryToType(category)
        val year = obj.intOrNull("year")

        return newMovieSearchResponse(title, LinkData(id, category ?: "MOVIE").toJson()) {
            this.posterUrl = cover
            this.year = year
        }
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
        val resp = bffGet("/subject-api/trending/v2", mapOf(
            "page" to page.toString(),
            "pageSize" to "20",
        ))
        return parseSubjectList(resp)
    }

    private suspend fun fetchCategory(category: String, page: Int): List<SearchResponse> {
        val resp = bffGet("/subject-api/list", mapOf(
            "category" to category,
            "page" to page.toString(),
            "pageSize" to "20",
        ))
        return parseSubjectList(resp)
    }

    private fun parseSubjectList(resp: JSONObject): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()

        // Try data.list, data.items, data.subjects, data directly as array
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

    // ---------------------------------------------------------------- search

    override suspend fun search(query: String): List<SearchResponse> {
        val resp = bffGet("/subject-api/search/v2", mapOf(
            "keyword" to query,
            "page" to "1",
            "pageSize" to "30",
        ))
        return parseSubjectList(resp)
    }

    // ---------------------------------------------------------------- load (details)

    override suspend fun load(url: String): LoadResponse {
        val linkData = parseJson<LinkData>(url)
        val subjectId = linkData.id

        val resp = bffGet("/subject-api/get", mapOf("id" to subjectId))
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
        val rating = subject.optDouble("score", 0.0)
        val category = subject.str("category") ?: linkData.category
        val duration = subject.intOrNull("duration") // in minutes

        // Genres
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

        // Cast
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
            // Fetch seasons/episodes
            val episodes = fetchEpisodes(subjectId)
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = cover
                this.backgroundPosterUrl = backdrop
                this.plot = description
                this.year = year
                this.score = if (rating > 0) (rating * 1000).toInt() else null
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
                this.score = if (rating > 0) (rating * 1000).toInt() else null
                this.tags = genres
                this.actors = actors
                this.duration = duration
            }
        }
    }

    private suspend fun fetchEpisodes(subjectId: String): List<Episode> {
        val episodes = mutableListOf<Episode>()

        // Get season info
        val resp = bffGet("/subject-api/season-info/v2", mapOf("subjectId" to subjectId))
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

        // If no seasons found, try resource list directly
        if (episodes.isEmpty()) {
            val resResp = bffGet("/subject-api/resource/v2", mapOf("subjectId" to subjectId))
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

        // 1) Get stream resources
        foundLinks = loadStreamLinks(epData, callback) || foundLinks

        // 2) Get subtitles
        loadSubtitles(epData, subtitleCallback)

        return foundLinks
    }

    private suspend fun loadStreamLinks(
        epData: EpisodeData,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false

        // Try play-info endpoint first (direct stream URL)
        try {
            val params = mutableMapOf(
                "subjectId" to epData.subjectId,
            )
            if (epData.resourceId != null) {
                params["resourceId"] = epData.resourceId
            }
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }

            val resp = bffGet("/subject-api/play-info/v2", params)
            val data = resp.optJSONObject("data") ?: resp

            // Parse play URLs from various possible response shapes
            found = extractPlayUrls(data, callback) || found
        } catch (_: Exception) {}

        // Fallback: resource endpoint
        if (!found) {
            try {
                val params = mutableMapOf("subjectId" to epData.subjectId)
                if (epData.season > 0) {
                    params["season"] = epData.season.toString()
                    params["episode"] = epData.episode.toString()
                }

                val resp = bffGet("/subject-api/resource/v2", params)
                val data = resp.optJSONObject("data") ?: resp
                val list = data.optJSONArray("list")
                    ?: data.optJSONArray("resources")
                    ?: data.optJSONArray("items")

                if (list != null) {
                    for (i in 0 until list.length()) {
                        val res = list.optJSONObject(i) ?: continue
                        found = extractPlayUrls(res, callback) || found

                        // If resource has a nested playUrl object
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

    private fun extractPlayUrls(
        data: JSONObject,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false

        // Single URL fields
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
                this.referer = mainUrl
            })
            found = true
        }

        // Multiple definitions array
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
                    this.referer = mainUrl
                })
                found = true
            }
        }

        return found
    }

    private fun detectQuality(obj: JSONObject, url: String): Int {
        // From explicit field
        val defStr = obj.str("definition") ?: obj.str("quality") ?: obj.str("resolution") ?: ""
        return when {
            defStr.contains("4k", true) || defStr.contains("2160") -> Qualities.P2160.value
            defStr.contains("1080") || defStr.contains("fhd", true) -> Qualities.P1080.value
            defStr.contains("720") || defStr.contains("hd", true) -> Qualities.P720.value
            defStr.contains("480") || defStr.contains("sd", true) -> Qualities.P480.value
            defStr.contains("360") -> Qualities.P360.value
            // From URL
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
        // 1) Internal captions
        try {
            val params = mutableMapOf("subjectId" to epData.subjectId)
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }
            val resp = bffGet("/subject-api/get-stream-captions", params)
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

        // 2) External captions
        try {
            val params = mutableMapOf("subjectId" to epData.subjectId)
            if (epData.season > 0) {
                params["season"] = epData.season.toString()
                params["episode"] = epData.episode.toString()
            }
            val resp = bffGet("/subject-api/get-ext-captions", params)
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
