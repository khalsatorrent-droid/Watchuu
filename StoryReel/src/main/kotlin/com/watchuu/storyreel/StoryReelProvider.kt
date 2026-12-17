package com.watchuu.storyreel

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * StoryReel (storyreel.life) — short-form vertical drama episodes.
 *
 * Auth: Firebase anonymous sign-in → initLogin with idToken → app token
 *       OR tourist/device mode as fallback.
 * Catalogue: homeData/getTabHomeData returns tabs with show modules.
 * Search: search/searchPageV2 returns matching shows.
 * Show details: hiShortPlay/shortPlayDetail returns show info.
 * Episodes: hiDrama/dramaListV5 returns episode list with videoUrl.
 *
 * The "loophole": the API returns videoUrl containing direct HLS m3u8
 * URLs for ALL episodes including locked ones. The lock is enforced
 * client-side only. This extension ignores the lock flag and extracts
 * stream URLs from the videoUrl JSON field (480p/720p/1080p).
 */
class StoryReelProvider : MainAPI() {
    override var mainUrl = "https://prod-api.storyreel.life"
    override var name = "StoryReel"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama)

    private val TAG = "StoryReel"
    private val firebaseApiKey = "AIzaSyCwhdrh3fhkwN5rNzXNrMqnkIx_ivUNO_c"
    private var apiBase = "https://prod-api.storyreel.life/prod-api/16/app"

    // androidVersion header value — MUST match the value used in the login signature concat
    private val APP_VERSION = "2.28.0"

    // cached auth — deviceId is persistent (StoryReelSettings), token cached in settings
    private var bearerToken: String? = null
    private val deviceId: String get() = StoryReelSettings.deviceId
    private val authMutex = kotlinx.coroutines.sync.Mutex()

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (StoryReelSettings.debugLog) {
            Log.d(TAG, msg)
            StoryReelSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- auth

    /**
     * Common headers — these are the EXACT header keys the app's CommonParamsInterceptor
     * (com.android.tv.storyreel.manager.api.base.wis) adds to every request.
     * Confirmed by decompiling wis$ur.ur(): the interceptor builds a HashMap with these
     * keys and adds each via Request.Builder.addHeader(key, value).
     *
     * CRITICAL corrections from reverse engineering:
     * - token header is "Authorization" (NOT "Token")
     * - "deviceId", "clientPlatform", "appId" are lowercase/camelCase (not DeviceId/Platform/Appid)
     */
    private fun headers(): Map<String, String> {
        val did = deviceId
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "isEncrypt" to "false",
            "channel" to "google",
            "gaid" to "",
            "deviceId" to did,
            "clientPlatform" to "android",
            "TraceId" to UUID.randomUUID().toString(),
            "language" to "en",
            "locale" to "en_US",
            "timeZone" to java.util.TimeZone.getDefault().id,
            "model" to "AFTKA",
            "systemVersion" to "9",
            "androidVersion" to APP_VERSION,
            "mcc" to "310",
            "environment" to "prod",
            "buildValue" to "2028000",
            "hasProxy" to "false",
            "resolution" to "1920x1080",
            "system_country_code" to "US",
            "isR" to "false",
            "isE" to "false",
            "isD" to "false",
            "appId" to "16",
        )
        bearerToken?.let { h["Authorization"] = it }
        return h
    }

    /**
     * Helper to POST JSON and return raw text, logging truncated response.
     */
    /**
     * POST to the API. Non-whitelisted (data) endpoints have their body RC4-encrypted
     * (isEncrypt=true) and their response RC4-decrypted — matching the app's interceptor.
     * Login endpoints are plaintext (validated by the TraceParam signature instead).
     */
    private suspend fun apiPost(
        url: String,
        body: String = "{}",
        extraHeaders: Map<String, String> = emptyMap(),
        encrypt: Boolean = true
    ): String {
        suspend fun doPost(): String {
            val rc4 = StoryReelSettings.rc4Key
            val wireBody = if (encrypt) StoryReelCrypto.signHex(body, rc4) else body
            val hdrs = headers().toMutableMap()
            hdrs["isEncrypt"] = if (encrypt) "true" else "false"
            val raw = app.post(
                url,
                requestBody = wireBody.toRequestBody("application/json;charset=utf-8".toMediaType()),
                headers = hdrs + extraHeaders
            ).text
            // Decrypt encrypted responses. Server wraps the encrypted payload as
            // {"result":"<hex>"} where hex = RC4(json). Plain responses (errors,
            // Spring 500) have no "result" field and pass through unchanged.
            if (encrypt && raw.isNotBlank()) {
                try {
                    val resultHex = JSONObject(raw).optString("result", "")
                    if (resultHex.isNotBlank() && resultHex.matches(Regex("^[0-9a-fA-F]+$"))) {
                        val dec = StoryReelCrypto.decryptHex(resultHex, rc4)
                        dbg("POST $url -> [decrypted] ${dec.take(220)}")
                        return dec
                    }
                } catch (e: Exception) {
                    dbg("POST $url -> [decrypt failed] ${e.message}")
                }
            }
            dbg("POST $url -> ${raw.take(200)}")
            return raw
        }

        var resp = doPost()
        // 20001 = token empty, 20002 = token error → stale/invalid token: re-login once and retry.
        if (!url.contains("/login/") && isTokenError(resp)) {
            dbg("apiPost: token error, clearing + re-authenticating")
            bearerToken = null
            StoryReelSettings.clearAuth()
            authenticate()
            if (bearerToken != null) resp = doPost()
        }
        return resp
    }

    private fun isTokenError(resp: String): Boolean = try {
        val s = JSONObject(resp).optInt("status", -1)
        s == 20001 || s == 20002
    } catch (e: Exception) { false }

    /**
     * Helper to GET and return raw text, logging truncated response.
     */
    private suspend fun apiGet(url: String): String {
        val resp = app.get(url, headers = headers()).text
        dbg("GET $url -> ${resp.take(200)}")
        return resp
    }

    /**
     * Extract token from API response.
     * CONFIRMED by reverse engineering (ApiFactory.sce): success is status == 0.
     * ReelServerResult { int status; String message; Object data }.
     * Token lives at data.token (ReelRegisterTouristResult.token).
     */
    private fun extractToken(resp: String): String? {
        return try {
            val json = JSONObject(resp)
            if (json.optInt("status", -1) != 0) return null
            val data = json.optJSONObject("data") ?: return null
            data.optString("token").takeIf { it.isNotBlank() }?.let { return it }
            data.optJSONObject("userResponse")?.optString("token")?.takeIf { it.isNotBlank() }?.let { return it }
            null
        } catch (e: Exception) {
            null
        }
    }

    /** True if an API response indicates success (status == 0). */
    private fun isOk(resp: String): Boolean = try {
        JSONObject(resp).optInt("status", -1) == 0
    } catch (e: Exception) { false }

    /**
     * Auth flow — EXACT replication of the app's signed tourist login.
     *
     * initLogin is @FormUrlEncoded(deviceCode, seq, secretKey) but the interceptor
     * (wis) converts it to JSON on the wire (plain form gets 415), and signs it:
     *
     *   rc4key     = random 32 chars
     *   secretKey  = Base64(RSA/PKCS1(rc4key, serverPubKey))          [t5.ova.ova]
     *   concat     = deviceCode + seq + secretKey + androidVersion    [form values + androidVersion]
     *   TraceParam = hex(RC4(MD5hex(concat), rc4key))                 [t5.ov.to(t5.to.ur(concat), rc4key)]
     *
     * TraceParam goes in as an HTTP header. Success is status == 0.
     */
    private suspend fun authenticate() {
        if (bearerToken != null) return
        // Reuse a previously cached token (persisted) if present.
        StoryReelSettings.authToken?.let { bearerToken = it; return }

        // Serialize logins so concurrent tab loads don't each start a separate login
        // (that race bound the token to one device UUID while data requests used another).
        authMutex.withLock {
            if (bearerToken != null) return
            StoryReelSettings.authToken?.let { bearerToken = it; return }

            val dc = deviceId                 // stable, persistent
            val rc4 = StoryReelSettings.rc4Key // stable, persistent
            dbg("Auth: starting, deviceCode=$dc")

            val endpoints = listOf(
                "login/v4/initLogin",
                "login/v3/umbrellaLogin",
                "login/loginMobile"
            )
            for (ep in endpoints) {
                try {
                    val seq = UUID.randomUUID().toString()
                    val (secretKey, traceParam) =
                        StoryReelCrypto.buildLoginSignature(dc, seq, APP_VERSION, rc4)
                    val body = JSONObject().apply {
                        put("deviceCode", dc)
                        put("seq", seq)
                        put("secretKey", secretKey)
                    }.toString()
                    val resp = apiPost("$apiBase/$ep", body, mapOf("TraceParam" to traceParam), encrypt = false)
                    extractToken(resp)?.let {
                        bearerToken = it
                        StoryReelSettings.authToken = it
                        dbg("Auth: GOT TOKEN from $ep: ${it.take(30)}...")
                        return
                    }
                    dbg("Auth: $ep -> ${resp.take(300)}")
                } catch (e: Exception) {
                    dbg("Auth: $ep error: ${e.message}")
                }
            }
            dbg("Auth: ALL METHODS FAILED — will try data endpoints without token")
        }
    }

    // ---------------------------------------------------------------- home

    override val mainPage = mainPageOf(
        "home" to "Home",
        "hot" to "Hot",
        "new" to "New"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        authenticate()
        dbg("MainPage: category=${request.name} page=$page hasToken=${bearerToken != null}")

        val shows = mutableListOf<SearchResponse>()

        try {
            // getTabHomeData — real @Field params: newbieShowType, installTime,
            // isCodeStarted, experimentKey, experimentParam.
            // The app's interceptor sends form values as JSON STRINGS, so every value
            // here must be a string (native int/long/bool crashes the server with 500).
            val homeBody = JSONObject().apply {
                put("newbieShowType", "1")
                put("installTime", System.currentTimeMillis().toString())
                put("isCodeStarted", "false")
                put("experimentKey", "")
                put("experimentParam", "")
            }.toString()

            val respText = apiPost("$apiBase/homeData/getTabHomeData", homeBody)
            val json = try { JSONObject(respText) } catch (e: Exception) {
                dbg("MainPage: response not JSON: ${respText.take(300)}")
                JSONObject()
            }
            dbg("MainPage: response status=${json.optInt("status", -1)}")

            val data = json.optJSONObject("data")

            // Parse modules (sections) from home data
            val modules = data?.optJSONArray("modules") ?: data?.optJSONArray("list")
            if (modules != null) {
                for (i in 0 until modules.length()) {
                    val module = modules.optJSONObject(i) ?: continue
                    val shortPlays = module.optJSONArray("shortPlayList")
                        ?: module.optJSONArray("list")
                        ?: module.optJSONArray("shortPlays")

                    if (shortPlays != null) {
                        for (j in 0 until shortPlays.length()) {
                            val show = shortPlays.optJSONObject(j) ?: continue
                            parseShow(show)?.let { shows.add(it) }
                        }
                    }

                    // Also check if the module itself is a show
                    if (shortPlays == null) {
                        parseShow(module)?.let { shows.add(it) }
                    }
                }
            }

            // Also try flat data array
            val dataArray = data?.optJSONArray("shortPlayList")
                ?: data?.optJSONArray("list")
            if (dataArray != null) {
                for (i in 0 until dataArray.length()) {
                    val show = dataArray.optJSONObject(i) ?: continue
                    parseShow(show)?.let { shows.add(it) }
                }
            }

            // If home data didn't work, try getHomeClassList for categories
            if (shows.isEmpty()) {
                dbg("MainPage: home data empty, trying class list")
                val classResp = apiPost("$apiBase/homeData/getHomeClassList")
                val classJson = try { JSONObject(classResp) } catch (e: Exception) { JSONObject() }
                val classList = classJson.optJSONObject("data")?.optJSONArray("list")
                if (classList != null) {
                    for (i in 0 until classList.length()) {
                        val cls = classList.optJSONObject(i) ?: continue
                        val classId = cls.optString("id", "")
                        if (classId.isNotBlank()) {
                            try {
                                val classBody = JSONObject().apply {
                                    put("classId", classId)
                                    put("pageNum", "1")
                                    put("pageSize", "20")
                                }.toString()
                                val listResp = apiPost("$apiBase/homeData/getShortPlayListByClassId", classBody)
                                val listJson = try { JSONObject(listResp) } catch (e: Exception) { JSONObject() }
                                val listData = listJson.optJSONObject("data")?.optJSONArray("list")
                                if (listData != null) {
                                    for (j in 0 until listData.length()) {
                                        val show = listData.optJSONObject(j) ?: continue
                                        parseShow(show)?.let { shows.add(it) }
                                    }
                                }
                            } catch (e: Exception) {
                                dbg("MainPage: classId=$classId failed: ${e.message}")
                            }
                        }
                    }
                }
            }

            // Final fallback: try search with empty query to list popular
            if (shows.isEmpty()) {
                dbg("MainPage: all methods empty, trying popular search")
                val rankBody = JSONObject().apply {
                    put("pageNum", "1")
                    put("pageSize", "30")
                    put("experimentKey", "")
                    put("experimentParam", "")
                }.toString()
                val searchResp = apiPost("$apiBase/search/searchRankingV2", rankBody)
                val searchJson = try { JSONObject(searchResp) } catch (e: Exception) { JSONObject() }
                val searchData = searchJson.optJSONObject("data")
                val topList = searchData?.optJSONArray("topResponseList")
                    ?: searchData?.optJSONArray("list")
                if (topList != null) {
                    for (i in 0 until topList.length()) {
                        val item = topList.optJSONObject(i) ?: continue
                        parseShow(item)?.let { shows.add(it) }
                    }
                }
            }

        } catch (e: Exception) {
            dbg("MainPage: error: ${e.message}")
        }

        // Deduplicate by show ID
        val unique = shows.distinctBy { it.url }
        dbg("MainPage: returning ${unique.size} shows (from ${shows.size} total)")

        return newHomePageResponse(
            HomePageList(request.name, unique, isHorizontalImages = true),
            hasNext = unique.size >= 20
        )
    }

    // ---------------------------------------------------------------- search

    override suspend fun search(query: String): List<SearchResponse> {
        authenticate()
        dbg("Search: query='$query'")

        val results = mutableListOf<SearchResponse>()

        try {
            // searchPageV2 — real @Field params: pageNum, pageSize, searchText (string values).
            val searchBody = JSONObject().apply {
                put("pageNum", "1")
                put("pageSize", "50")
                put("searchText", query)
            }.toString()

            val resp = apiPost("$apiBase/search/searchPageV2", searchBody)
            val json = try { JSONObject(resp) } catch (e: Exception) { JSONObject() }
            dbg("Search: searchPageV2 response status=${json.optInt("status", -1)}")

            val data = json.optJSONObject("data")
            val shortPlays = data?.optJSONArray("shortPlays")
                ?: data?.optJSONArray("list")
                ?: data?.optJSONArray("shortPlayList")
            if (shortPlays != null) {
                for (i in 0 until shortPlays.length()) {
                    val show = shortPlays.optJSONObject(i) ?: continue
                    parseShow(show)?.let { results.add(it) }
                }
            }

            // Also try searchPage (v1) if v2 didn't return results
            if (results.isEmpty()) {
                dbg("Search: v2 empty, trying v1")
                val v1Body = JSONObject().apply {
                    put("pageNum", "1")
                    put("pageSize", "50")
                    put("searchText", query)
                }.toString()

                val v1Resp = apiPost("$apiBase/search/searchPage", v1Body)
                val v1Json = try { JSONObject(v1Resp) } catch (e: Exception) { JSONObject() }
                val v1Data = v1Json.optJSONObject("data")
                val v1List = v1Data?.optJSONArray("shortPlays")
                    ?: v1Data?.optJSONArray("list")
                if (v1List != null) {
                    for (i in 0 until v1List.length()) {
                        val show = v1List.optJSONObject(i) ?: continue
                        parseShow(show)?.let { results.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            dbg("Search: error: ${e.message}")
        }

        val unique = results.distinctBy { it.url }
        dbg("Search: returning ${unique.size} results")
        return unique
    }

    // ---------------------------------------------------------------- load show

    override suspend fun load(url: String): LoadResponse {
        authenticate()
        val shortPlayId = url.substringAfterLast("/")
        dbg("Load: shortPlayId=$shortPlayId")

        // shortPlayDetail — real @Field params: scene, businessId (string values)
        val detailBody = JSONObject().apply {
            put("scene", "1")
            put("businessId", shortPlayId)
        }.toString()
        val detailResp = apiPost("$apiBase/hiShortPlay/shortPlayDetail", detailBody)
        val detailJson = try { JSONObject(detailResp) } catch (e: Exception) { JSONObject() }
        dbg("Load: shortPlayDetail response status=${detailJson.optInt("status", -1)}")

        val data = detailJson.optJSONObject("data") ?: JSONObject()

        val showName = data.optString("shortPlayName", data.optString("title", "Unknown"))
        val coverUrl = data.optString("coverUrl", "")
        val description = data.optString("description", data.optString("introduction", ""))
        val totalEpisodes = data.optInt("totalEpisodeNum", 0)
        val score = data.optString("score", "")

        dbg("Load: name=$showName totalEpisodes=$totalEpisodes")

        // Get episodes
        val episodes = mutableListOf<Episode>()

        try {
            // dramaListV5 — real @Field params: shortPlayId, pageNum, pageSize (string values)
            val dramaBody = JSONObject().apply {
                put("shortPlayId", shortPlayId)
                put("pageNum", "1")
                put("pageSize", "500")
            }.toString()
            val dramaResp = apiPost("$apiBase/hiDrama/dramaListV5", dramaBody)
            val dramaJson = try { JSONObject(dramaResp) } catch (e: Exception) { JSONObject() }
            dbg("Load: dramaListV5 response status=${dramaJson.optInt("status", -1)}")

            val dramaData = dramaJson.optJSONObject("data")
            val dramaList = dramaData?.optJSONArray("dramaListResponseList")
                ?: dramaData?.optJSONArray("list")
                ?: dramaData?.optJSONArray("episodes")

            if (dramaList != null) {
                dbg("Load: found ${dramaList.length()} episodes in dramaListV5")
                for (i in 0 until dramaList.length()) {
                    val ep = dramaList.optJSONObject(i) ?: continue
                    val epNum = ep.optInt("episodeNum", i + 1)
                    val epId = ep.optString("id", ep.optString("dramaId", "$i"))
                    val videoUrl = ep.optString("videoUrl", "")
                    val isLocked = ep.optBoolean("isLock", false) || ep.optBoolean("isVip", false)

                    // Store the full episode data as JSON in the episode data field
                    val epData = JSONObject().apply {
                        put("id", epId)
                        put("shortPlayId", shortPlayId)
                        put("episodeNum", epNum)
                        put("videoUrl", videoUrl)
                        put("shortPlayName", showName)
                    }.toString()

                    episodes.add(newEpisode(epData) {
                        this.name = "Episode $epNum${if (isLocked) " 🔓" else ""}"
                        this.season = 1
                        this.episode = epNum
                    })
                }
            }

            // If dramaListV5 didn't work, try dramaDetailV3
            if (episodes.isEmpty()) {
                dbg("Load: dramaListV5 empty, trying dramaDetailV3")
                val ddBody = JSONObject().apply {
                    put("scene", "1")
                    put("businessId", shortPlayId)
                    put("videoType", "0")
                }.toString()
                val ddResp = apiPost("$apiBase/hiDrama/dramaDetailV3", ddBody)
                val ddJson = try { JSONObject(ddResp) } catch (e: Exception) { JSONObject() }
                val ddData = ddJson.optJSONObject("data")
                val ddList = ddData?.optJSONArray("dramaList")
                    ?: ddData?.optJSONArray("list")

                if (ddList != null) {
                    dbg("Load: found ${ddList.length()} episodes in dramaDetailV3")
                    for (i in 0 until ddList.length()) {
                        val ep = ddList.optJSONObject(i) ?: continue
                        val epNum = ep.optInt("episodeNum", i + 1)
                        val epId = ep.optString("id", ep.optString("dramaId", "$i"))
                        val videoUrl = ep.optString("videoUrl", "")

                        val epData = JSONObject().apply {
                            put("id", epId)
                            put("shortPlayId", shortPlayId)
                            put("episodeNum", epNum)
                            put("videoUrl", videoUrl)
                            put("shortPlayName", showName)
                        }.toString()

                        episodes.add(newEpisode(epData) {
                            this.name = "Episode $epNum"
                            this.season = 1
                            this.episode = epNum
                        })
                    }
                }
            }

            // Final fallback: try playSlideV3
            if (episodes.isEmpty()) {
                dbg("Load: trying playSlideV3 fallback")
                // playSlideV3 — real @Field params: scene, dreamId, previousEpisodes, nextEpisodes, videoType
                val playBody = JSONObject().apply {
                    put("scene", "1")
                    put("dreamId", shortPlayId)
                    put("previousEpisodes", "0")
                    put("nextEpisodes", "500")
                    put("videoType", "0")
                }.toString()
                val playResp = apiPost("$apiBase/forYou/playSlideV3", playBody)
                val playJson = try { JSONObject(playResp) } catch (e: Exception) { JSONObject() }
                val playData = playJson.optJSONObject("data")
                val playList = playData?.optJSONArray("list")
                    ?: playData?.optJSONArray("episodes")

                if (playList != null) {
                    dbg("Load: found ${playList.length()} episodes in playSlideV3")
                    for (i in 0 until playList.length()) {
                        val ep = playList.optJSONObject(i) ?: continue
                        val epNum = ep.optInt("episodeNum", i + 1)
                        val epId = ep.optString("id", ep.optString("dramaId", "$i"))
                        val videoUrl = ep.optString("videoUrl", "")

                        val epData = JSONObject().apply {
                            put("id", epId)
                            put("shortPlayId", shortPlayId)
                            put("episodeNum", epNum)
                            put("videoUrl", videoUrl)
                            put("shortPlayName", showName)
                        }.toString()

                        episodes.add(newEpisode(epData) {
                            this.name = "Episode $epNum"
                            this.season = 1
                            this.episode = epNum
                        })
                    }
                }
            }
        } catch (e: Exception) {
            dbg("Load: error loading episodes: ${e.message}")
        }

        episodes.sortBy { it.episode }
        dbg("Load: total ${episodes.size} episodes")

        val plot = buildString {
            if (description.isNotBlank()) append(description)
            if (score.isNotBlank() && score != "0" && score != "0.0") {
                if (isNotBlank()) append("\n\n")
                append("Rating: $score")
            }
            if (totalEpisodes > 0) {
                if (isNotBlank()) append("\n")
                append("Total Episodes: $totalEpisodes")
            }
        }

        return newTvSeriesLoadResponse(
            name = showName,
            url = url,
            type = TvType.AsianDrama,
            episodes = episodes
        ) {
            this.posterUrl = coverUrl
            this.plot = plot
        }
    }

    // ---------------------------------------------------------------- load links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        authenticate()
        dbg("LoadLinks: parsing episode data")

        val epJson = try {
            JSONObject(data)
        } catch (e: Exception) {
            dbg("LoadLinks: failed to parse episode data: ${e.message}")
            return false
        }

        val shortPlayId = epJson.optString("shortPlayId", "")
        val episodeNum = epJson.optInt("episodeNum", 0)
        val epId = epJson.optString("id", "")
        var videoUrlStr = epJson.optString("videoUrl", "")
        val showName = epJson.optString("shortPlayName", "StoryReel")

        dbg("LoadLinks: shortPlayId=$shortPlayId ep=$episodeNum id=$epId videoUrl=${videoUrlStr.take(100)}")

        var linksFound = 0

        // Method 1: Parse videoUrl JSON (contains 480p/720p/1080p HLS links)
        if (videoUrlStr.isNotBlank()) {
            linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
        }

        // Method 2: If no links from stored data, re-fetch the episode
        if (linksFound == 0 && shortPlayId.isNotBlank()) {
            dbg("LoadLinks: re-fetching episode data")

            // Try dramaDetailV3 for this specific episode
            if (epId.isNotBlank()) {
                try {
                    val ddBody = JSONObject().apply {
                        put("scene", "1")
                        put("businessId", shortPlayId)
                        put("videoType", "0")
                    }.toString()
                    val ddResp = apiPost("$apiBase/hiDrama/dramaDetailV3", ddBody)
                    val ddJson = try { JSONObject(ddResp) } catch (e: Exception) { JSONObject() }
                    val ddData = ddJson.optJSONObject("data")
                    videoUrlStr = ddData?.optString("videoUrl", "") ?: ""
                    if (videoUrlStr.isNotBlank()) {
                        linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
                    }
                } catch (e: Exception) {
                    dbg("LoadLinks: dramaDetailV3 refetch failed: ${e.message}")
                }
            }
        }

        // Method 3: Try playSlideV3 to get fresh video URLs
        if (linksFound == 0 && shortPlayId.isNotBlank()) {
            try {
                dbg("LoadLinks: trying playSlideV3")
                val body = JSONObject().apply {
                    put("scene", "1")
                    put("dreamId", shortPlayId)
                    put("previousEpisodes", "0")
                    put("nextEpisodes", "500")
                    put("videoType", "0")
                }.toString()

                val resp = apiPost("$apiBase/forYou/playSlideV3", body)
                val json = try { JSONObject(resp) } catch (e: Exception) { JSONObject() }
                val data = json.optJSONObject("data")

                // Try to find the specific episode
                val list = data?.optJSONArray("list") ?: data?.optJSONArray("episodes")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val ep = list.optJSONObject(i) ?: continue
                        val num = ep.optInt("episodeNum", -1)
                        if (num == episodeNum || list.length() == 1) {
                            videoUrlStr = ep.optString("videoUrl", "")
                            if (videoUrlStr.isNotBlank()) {
                                linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
                            }
                            break
                        }
                    }
                }

                // Also check if videoUrl is directly on data
                if (linksFound == 0) {
                    videoUrlStr = data?.optString("videoUrl", "") ?: ""
                    if (videoUrlStr.isNotBlank()) {
                        linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
                    }
                }
            } catch (e: Exception) {
                dbg("LoadLinks: playSlideV3 failed: ${e.message}")
            }
        }

        // Method 4: Try the encrypt variant
        if (linksFound == 0 && shortPlayId.isNotBlank()) {
            try {
                dbg("LoadLinks: trying encrypt/playSlideV3")
                val body = JSONObject().apply {
                    put("scene", "1")
                    put("dreamId", shortPlayId)
                    put("previousEpisodes", "0")
                    put("nextEpisodes", "500")
                    put("videoType", "0")
                }.toString()

                val resp = apiPost("$apiBase/forYou/playSlideV3", body)
                val json = try { JSONObject(resp) } catch (e: Exception) { JSONObject() }
                val data = json.optJSONObject("data")

                val list = data?.optJSONArray("list") ?: data?.optJSONArray("episodes")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val ep = list.optJSONObject(i) ?: continue
                        videoUrlStr = ep.optString("videoUrl", "")
                        if (videoUrlStr.isNotBlank()) {
                            linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                dbg("LoadLinks: encrypt/playSlideV3 failed: ${e.message}")
            }
        }

        // Method 5: Try dramaListV5 to re-fetch all episodes and find this one
        if (linksFound == 0 && shortPlayId.isNotBlank()) {
            try {
                dbg("LoadLinks: re-fetching via dramaListV5")
                val dlBody = JSONObject().apply {
                    put("shortPlayId", shortPlayId)
                    put("pageNum", "1")
                    put("pageSize", "500")
                }.toString()
                val resp = apiPost("$apiBase/hiDrama/dramaListV5", dlBody)
                val json = try { JSONObject(resp) } catch (e: Exception) { JSONObject() }
                val list = json.optJSONObject("data")?.optJSONArray("dramaListResponseList")
                    ?: json.optJSONObject("data")?.optJSONArray("list")

                if (list != null) {
                    for (i in 0 until list.length()) {
                        val ep = list.optJSONObject(i) ?: continue
                        val num = ep.optInt("episodeNum", -1)
                        if (num == episodeNum) {
                            videoUrlStr = ep.optString("videoUrl", "")
                            if (videoUrlStr.isNotBlank()) {
                                linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                dbg("LoadLinks: dramaListV5 refetch failed: ${e.message}")
            }
        }

        val report = "Episode: $showName E$episodeNum\nLinks found: $linksFound"
        StoryReelSettings.lastLinkReport = report
        dbg("LoadLinks: $report")
        return linksFound > 0
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Parse videoUrl JSON string containing HLS m3u8 URLs.
     * Format: {"video_720":"https://...m3u8","video_1080":"https://...m3u8","video_480":"https://...m3u8"}
     */
    private suspend fun extractFromVideoUrl(
        videoUrlStr: String,
        showName: String,
        episodeNum: Int,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        try {
            val videoJson = JSONObject(videoUrlStr)
            dbg("LoadLinks: videoUrl has ${videoJson.length()} quality options")

            val qualityMap = mapOf(
                "video_1080" to Qualities.P1080.value,
                "video_720" to Qualities.P720.value,
                "video_480" to Qualities.P480.value,
                "video_360" to Qualities.P360.value,
                "video_240" to Qualities.P240.value
            )

            for (key in videoJson.keys()) {
                val url = videoJson.optString(key, "")
                if (url.isBlank() || !url.contains("m3u8")) continue

                val quality = qualityMap[key] ?: Qualities.Unknown.value
                val qualityLabel = key.replace("video_", "").uppercase() + "p"

                callback.invoke(
                    newExtractorLink(
                        source = "StoryReel",
                        name = "StoryReel $qualityLabel",
                        url = url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = quality
                        this.referer = mainUrl
                    }
                )
                count++
                dbg("LoadLinks: added $qualityLabel link: ${url.take(80)}...")
            }
        } catch (e: Exception) {
            // videoUrl might be a direct URL, not JSON
            dbg("LoadLinks: videoUrl is not JSON, trying as direct URL")
            if (videoUrlStr.contains("m3u8") || videoUrlStr.contains("mp4")) {
                val type = if (videoUrlStr.contains("m3u8")) ExtractorLinkType.M3U8
                           else ExtractorLinkType.VIDEO

                callback.invoke(
                    newExtractorLink(
                        source = "StoryReel",
                        name = "StoryReel",
                        url = videoUrlStr,
                        type = type
                    ) {
                        this.quality = Qualities.Unknown.value
                        this.referer = mainUrl
                    }
                )
                count++
                dbg("LoadLinks: added direct URL: ${videoUrlStr.take(80)}...")
            }
        }
        return count
    }

    /**
     * Parse a show JSON object into a SearchResponse.
     */
    private fun parseShow(show: JSONObject): SearchResponse? {
        val id = show.optString("shortPlayId", show.optString("id", ""))
        val name = show.optString("shortPlayName", show.optString("title", show.optString("name", "")))
        if (id.isBlank() || name.isBlank()) return null

        val coverUrl = show.optString("coverUrl", show.optString("cover", ""))
        val totalEps = show.optInt("totalEpisodeNum", 0)

        return newAnimeSearchResponse(
            name = name,
            url = "$mainUrl/show/$id",
            type = TvType.AsianDrama
        ) {
            this.posterUrl = coverUrl
            if (totalEps > 0) {
                addSub(totalEps)
            }
        }
    }
}
