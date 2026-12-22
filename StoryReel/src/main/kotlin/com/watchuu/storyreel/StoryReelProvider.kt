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
            // searchPage (v1) — the reliable one. Its "data" is a DIRECT JSON ARRAY of shows.
            // (searchPageV2 requires equitySubTypes/conditionCodes we don't have.)
            val v1Body = JSONObject().apply {
                put("pageNum", "1")
                put("pageSize", "50")
                put("searchText", query)
            }.toString()
            val v1Resp = apiPost("$apiBase/search/searchPage", v1Body)
            val v1Json = try { JSONObject(v1Resp) } catch (e: Exception) { JSONObject() }
            // data can be a direct array, or an object wrapping the list.
            val v1Arr = v1Json.optJSONArray("data")
                ?: v1Json.optJSONObject("data")?.optJSONArray("shortPlays")
                ?: v1Json.optJSONObject("data")?.optJSONArray("list")
            if (v1Arr != null) {
                for (i in 0 until v1Arr.length()) {
                    val show = v1Arr.optJSONObject(i) ?: continue
                    parseShow(show)?.let { results.add(it) }
                }
            }
            dbg("Search: searchPage returned ${results.size} results")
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
        val coverUrl = listOf("coverId", "frameExtractionCover", "coverUrl", "cover")
            .map { data.optString(it, "") }
            .firstOrNull { it.startsWith("http") } ?: ""
        val description = listOf("summary", "description", "introduction", "recommendContent")
            .map { data.optString(it, "") }
            .firstOrNull { it.isNotBlank() } ?: ""
        val totalEpisodes = data.optInt("totalEpisodeNum", data.optInt("episodeTotal", 0))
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
                    // lock: 2 = locked, 1 = unlocked (ReelEpisode.STATUS_LOCKED)
                    val isLocked = ep.optInt("lock", 1) == 2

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
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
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

        dbg("LoadLinks: shortPlayId=$shortPlayId ep=$episodeNum id=$epId")

        var linksFound = 0

        // If dramaListV5 happened to include a videoUrl, use it directly.
        if (videoUrlStr.isNotBlank()) {
            linksFound += extractFromVideoUrl(videoUrlStr, showName, episodeNum, callback)
        }

        // Check video URL cache first — these survive tourist resets since
        // video URLs aren't account-locked.
        if (linksFound == 0 && epId.isNotBlank()) {
            val cached = StoryReelSettings.getCachedVideoUrl(epId)
            if (cached != null) {
                dbg("LoadLinks: using CACHED videoUrl for ep $episodeNum ($epId)")
                linksFound += extractFromVideoUrl(cached, showName, episodeNum, callback)
            }
        }

        // Primary path: playSlideV3 returns the playable stream for an episode — even
        // locked ones (the loophole). Real @Field params (from PlayerRemoteStore):
        //   scene      = shortPlayId (as string)
        //   dreamId    = the EPISODE drama id (int, "id" from dramaListV5) — NOT shortPlayId
        //   previousEpisodes / nextEpisodes = window sizes
        //   videoType  = 1 (normal)
        if (linksFound == 0 && epId.isNotBlank()) {
            dbg("LoadLinks: playSlideV3 scene=$shortPlayId dreamId=$epId")
            var vu = fetchVideoUrl(shortPlayId, epId)

            // Locked episode → empty videoUrl. The server unlocks only sequentially
            // ("unlock the previous episode first"), so unlock every locked episode up
            // to this one, in order, using the gold/ad bypass. Then re-fetch.
            if (vu.isBlank()) {
                dbg("LoadLinks: videoUrl empty (locked) — unlocking sequentially up to ep $episodeNum")
                unlockUpTo(shortPlayId, episodeNum)

                // After unlockUpTo, check cache first — the wide fetchVideoUrl window
                // during unlock may have already cached this episode's URL
                val cachedAfter = StoryReelSettings.getCachedVideoUrl(epId)
                if (cachedAfter != null) {
                    dbg("LoadLinks: found in cache after unlock chain")
                    vu = cachedAfter
                } else {
                    vu = fetchVideoUrl(shortPlayId, epId)
                }
            }

            if (vu.isNotBlank()) {
                linksFound += extractFromVideoUrl(vu, showName, episodeNum, callback)
            } else {
                dbg("LoadLinks: still no videoUrl after unlock attempt")
            }
        }

        val report = "Episode: $showName E$episodeNum\nLinks found: $linksFound"
        StoryReelSettings.lastLinkReport = report
        dbg("LoadLinks: $report")
        return linksFound > 0
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Fetch an episode's stream via playSlideV3 and return its videoUrl JSON (or "").
     * scene = shortPlayId, dreamId = episode drama id.
     */
    private suspend fun fetchVideoUrl(shortPlayId: String, epId: String): String {
        return try {
            // Use a wider window to opportunistically cache nearby episodes' video URLs.
            // This is key for the tourist-reset strategy: if we can fetch ep 20's URL
            // while asking about ep 19, we don't need to unlock ep 20 at all.
            val body = JSONObject().apply {
                put("scene", shortPlayId)
                put("dreamId", epId)
                put("previousEpisodes", "0")
                put("nextEpisodes", "10")
                put("videoType", "1")
            }.toString()
            val resp = apiPost("$apiBase/forYou/playSlideV3", body)
            val data = JSONObject(resp).optJSONObject("data") ?: return ""
            val candidates = mutableListOf<JSONObject>()
            data.optJSONObject("currentEpisodesReponse")?.let { candidates.add(it) }
            data.optJSONArray("nextEpisodesReponse")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { candidates.add(it) }
            }
            data.optJSONArray("previousEpisodesReponse")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { candidates.add(it) }
            }

            // Cache ALL video URLs from the response — they survive tourist resets
            for (c in candidates) {
                val cId = c.optString("id", "")
                val cVu = c.optString("videoUrl", "")
                if (cId.isNotBlank() && cVu.isNotBlank()) {
                    StoryReelSettings.cacheVideoUrl(cId, cVu)
                }
            }

            val match = candidates.firstOrNull { it.optString("id") == epId } ?: candidates.firstOrNull()
            match?.optString("videoUrl", "") ?: ""
        } catch (e: Exception) {
            dbg("fetchVideoUrl error: ${e.message}")
            ""
        }
    }

    // ---------------------------------------------------------------- coin farming
    // ModDailyBonus endpoints: sign-in, watch-time tasks, task-center tasks, app tasks.
    // All use the same RC4 encryption. Calling these tops up the gold/coin balance
    // so dramaUnLockByGoldV3 can unlock episodes without hitting the ad-watch cap.

    // Track how many tourist resets we've done this session to cap runaway loops.
    private var touristResetCount = 0
    private val MAX_TOURIST_RESETS = 10

    /** Get current coin balance. Returns -1 on failure. */
    private suspend fun getBalance(): Long {
        try {
            val resp = apiPost("$apiBase/hiUser/getUserBalance", "{}")
            val json = JSONObject(resp)
            if (json.optInt("status", -1) == 0) {
                val data = json.optJSONObject("data") ?: return -1
                val bonus = data.optLong("bonus", data.optLong("gold", data.optLong("coins", -1)))
                dbg("getBalance: $bonus coins")
                return bonus
            }
        } catch (e: Exception) {
            dbg("getBalance error: ${e.message}")
        }
        return -1
    }

    /**
     * Farm all available coins — exact replication of ModDailyBonus.runFarm():
     * daily sign-in, watch-time rewards, task-center rewards, app-task rewards.
     * Called once per session when gold unlock reports insufficient coins.
     */
    private suspend fun farmCoins() {

        val balanceBefore = getBalance()
        dbg("farmCoins: starting, balance=$balanceBefore")

        // 1) Daily sign-in — exact ModDailyBonus.farmSign():
        //    getSignInfoV3({"caseId":"1"}) → find today's record → doSignV2({"signDate":"yyyyMMdd"})
        try {
            val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
            val signInfo = apiPost("$apiBase/sig/getSignInfoV3", """{"caseId":"1"}""")
            dbg("farmCoins: signInfo -> ${signInfo.take(200)}")
            val signJson = JSONObject(signInfo)
            if (signJson.optInt("status", -1) == 0) {
                val data = signJson.optJSONObject("data")
                val records = data?.optJSONArray("signRecords")
                if (records != null) {
                    for (i in 0 until records.length()) {
                        val rec = records.optJSONObject(i) ?: continue
                        val day = rec.optString("day", "")
                        val isSigned = rec.optBoolean("isSign", false)
                        if (day == today && !isSigned) {
                            val claimBody = JSONObject().apply {
                                put("signDate", today)
                            }.toString()
                            val claimResp = apiPost("$apiBase/sig/doSignV2", claimBody)
                            dbg("farmCoins: doSign($today) -> ${claimResp.take(200)}")
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            dbg("farmCoins: sign-in error: ${e.message}")
        }

        // 2) Watch-time task rewards — exact ModDailyBonus.farmWatchTime():
        //    getTaskConfigV2 → collect pending taskIds → receiveRewardV2({"taskIds":[...], "day":"..."})
        try {
            val taskConfig = apiPost("$apiBase/hiWatchTimeTask/getTaskConfigV2", "{}")
            dbg("farmCoins: watchTimeConfig -> ${taskConfig.take(200)}")
            val taskJson = JSONObject(taskConfig)
            if (taskJson.optInt("status", -1) == 0) {
                val data = taskJson.optJSONObject("data")
                val dayStr = data?.optString("day", "") ?: ""
                val tasks = data?.optJSONArray("list")
                if (tasks != null) {
                    val pendingIds = JSONArray()
                    for (i in 0 until tasks.length()) {
                        val task = tasks.optJSONObject(i) ?: continue
                        val isReceive = task.optBoolean("isReceive", false)
                        if (!isReceive && task.has("taskId")) {
                            pendingIds.put(task.get("taskId"))
                        }
                    }
                    dbg("farmCoins: watchTime pending=${pendingIds.length()} day=$dayStr")
                    if (pendingIds.length() > 0) {
                        val claimBody = JSONObject().apply {
                            put("taskIds", pendingIds)
                            put("day", dayStr)
                        }.toString()
                        val claimResp = apiPost("$apiBase/hiWatchTimeTask/receiveRewardV2", claimBody)
                        dbg("farmCoins: watchTimeReceive -> ${claimResp.take(200)}")
                    }
                }
            }
        } catch (e: Exception) {
            dbg("farmCoins: watch-time error: ${e.message}")
        }

        // 3) Task center rewards — exact ModDailyBonus.farmTaskCenter():
        //    getTaskCenterConfigListV2({"taskType":N,"taskCategory":M}) for each combo
        //    → collect completed tasks → receiveRewardsV2({"taskId":id})
        try {
            // The mod iterates over taskType/taskCategory combos; try common ones
            for (tt in listOf(1, 2, 3)) {
                for (tc in listOf(1, 2)) {
                    try {
                        val centerBody = JSONObject().apply {
                            put("taskType", tt.toString())
                            put("taskCategory", tc.toString())
                        }.toString()
                        val centerResp = apiPost("$apiBase/hiTaskCenterConfig/getTaskCenterConfigListV2", centerBody)
                        val centerJson = try { JSONObject(centerResp) } catch (e: Exception) { continue }
                        if (centerJson.optInt("status", -1) != 0) continue
                        val data = centerJson.optJSONObject("data") ?: continue
                        val modules = data.optJSONArray("taskConfigModuleResponseList") ?: continue
                        for (i in 0 until modules.length()) {
                            val task = modules.optJSONObject(i) ?: continue
                            if (!task.has("taskId")) continue
                            val taskId = task.get("taskId")
                            val completedCount = task.optInt("completedCount", 0)
                            val sumCount = task.optInt("sumCount", 0)
                            val isCompleted = task.optInt("isCompleted", 0)
                            // Try to claim if there's progress
                            if (completedCount > 0 || isCompleted > 0) {
                                val claimBody = JSONObject().apply {
                                    put("taskId", taskId)
                                }.toString()
                                val claimResp = apiPost("$apiBase/hiTaskCenterConfig/receiveRewardsV2", claimBody)
                                dbg("farmCoins: taskCenter($taskId) -> ${claimResp.take(150)}")
                            }
                        }
                    } catch (e: Exception) {
                        // some combos may 500, that's fine
                    }
                }
            }
        } catch (e: Exception) {
            dbg("farmCoins: task-center error: ${e.message}")
        }

        // 4) App task rewards — exact ModDailyBonus.farmAppTask():
        //    getAppTaskList → data.taskModuleResponseList[].appTaskReponseList[]
        //    → receiveRewards({"taskId":id}) for each claimable task
        try {
            val appResp = apiPost("$apiBase/hiAppTask/getAppTaskList", "{}")
            dbg("farmCoins: appTasks -> ${appResp.take(200)}")
            val appJson = JSONObject(appResp)
            if (appJson.optInt("status", -1) == 0) {
                val data = appJson.optJSONObject("data")
                val modules = data?.optJSONArray("taskModuleResponseList")
                if (modules != null) {
                    for (i in 0 until modules.length()) {
                        val module = modules.optJSONObject(i) ?: continue
                        val tasks = module.optJSONArray("appTaskReponseList")
                            ?: module.optJSONArray("appTaskResponseList")
                            ?: continue
                        for (j in 0 until tasks.length()) {
                            val task = tasks.optJSONObject(j) ?: continue
                            if (!task.has("id")) continue
                            val taskId = task.get("id")
                            val taskTimes = task.optInt("taskTimes", 0)
                            val completeTimes = task.optInt("completeTaskTimes", 0)
                            val received = task.optInt("receiveRewardsNum", 0)
                            // Skip tasks that require social binding (taskType check)
                            val taskName = task.optString("taskName", "")
                            val taskType = task.opt("taskType")
                            if (taskName.contains("bind", true) || taskName.contains("follow", true)
                                || taskName.contains("share", true)) {
                                dbg("farmCoins: skip bind-like task $taskId '$taskName'")
                                continue
                            }
                            // Claim if completable
                            try {
                                val claimBody = JSONObject().apply {
                                    put("taskId", taskId)
                                }.toString()
                                val claimResp = apiPost("$apiBase/hiAppTask/receiveRewards", claimBody)
                                dbg("farmCoins: appTask($taskId '$taskName') -> ${claimResp.take(150)}")
                            } catch (e: Exception) {
                                dbg("farmCoins: appTask error: ${e.message}")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            dbg("farmCoins: app-task error: ${e.message}")
        }

        val balanceAfter = getBalance()
        dbg("farmCoins: done, balance=$balanceAfter (was $balanceBefore)")
    }

    // ---------------------------------------------------------------- unlock

    /**
     * Unlock a single episode. Tries the GOLD/coins endpoint first
     * (dramaUnLockByGoldV3) — it has no daily cap — then falls back to the
     * ad-complete bypass (watchAdCompleteV4, capped ~10/day). If gold reports
     * insufficient coins (20021), farms all available coin sources and retries.
     * businessId = episode id. An "already unlocked" response counts as success.
     */
    /**
     * Tourist reset — mirrors the app's clearAndCreateTouristForTest():
     * generates a new device identity (timestamp-based deviceId + fresh RC4 key),
     * re-logins as a fresh tourist, farms coins on the new account.
     * Video URLs aren't account-locked — only the unlock gate is — so previously
     * watched episodes still work after identity swap.
     */
    private suspend fun resetTourist(): Boolean {
        if (touristResetCount >= MAX_TOURIST_RESETS) {
            dbg("resetTourist: hit max resets ($MAX_TOURIST_RESETS), stopping")
            return false
        }
        touristResetCount++
        dbg("resetTourist: reset #$touristResetCount — generating new identity")

        // 1) New identity: deviceId = timestamp, new RC4 key, clear auth + unlocked set
        StoryReelSettings.resetIdentity()
        bearerToken = null

        // 2) Re-login as fresh tourist
        authenticate()
        if (bearerToken == null) {
            dbg("resetTourist: re-login FAILED")
            return false
        }
        dbg("resetTourist: re-login OK, token=${bearerToken?.take(20)}...")

        // 3) Farm coins on the new account (~400+ coins)
        farmCoins()
        val bal = getBalance()
        dbg("resetTourist: farmed on new account, balance=$bal")
        return bal > 0
    }

    private suspend fun unlockEpisode(epId: String): Boolean {
        if (StoryReelSettings.isUnlocked(epId)) return true

        // 1) Gold unlock — unlimited. status 0 = unlocked now; 20020 = already unlocked.
        val body = JSONObject().apply {
            put("businessId", epId)
            put("autoUnlock", "true")
        }.toString()

        try {
            val resp = apiPost("$apiBase/hiDrama/dramaUnLockByGoldV3", body)
            val st = try { JSONObject(resp).optInt("status", -1) } catch (e: Exception) { -1 }
            if (st == 0 || st == 20020 || resp.contains("has been unlocked", true) || resp.contains("已解锁")) {
                StoryReelSettings.markUnlocked(epId)
                dbg("unlockEpisode($epId): gold OK (status=$st)")
                return true
            }
            // 20021 = insufficient coins → farm first, then tourist reset if still broke
            if (st == 20021 || resp.contains("insufficient", true) || resp.contains("recharge", true)) {
                dbg("unlockEpisode($epId): insufficient coins, farming...")
                farmCoins()
                // Retry gold after farming
                val resp2 = apiPost("$apiBase/hiDrama/dramaUnLockByGoldV3", body)
                val st2 = try { JSONObject(resp2).optInt("status", -1) } catch (e: Exception) { -1 }
                if (st2 == 0 || st2 == 20020 || resp2.contains("has been unlocked", true)) {
                    StoryReelSettings.markUnlocked(epId)
                    dbg("unlockEpisode($epId): gold OK after farming (status=$st2)")
                    return true
                }

                // Still insufficient → TOURIST RESET: new identity + re-farm.
                // Return false so unlockUpTo detects the reset and restarts from ep 1.
                dbg("unlockEpisode($epId): still broke after farming, doing tourist reset...")
                if (resetTourist()) {
                    dbg("unlockEpisode($epId): tourist reset done, need sequential re-unlock from ep 1")
                    return false // signal caller to restart
                }
            } else {
                dbg("unlockEpisode($epId): gold -> ${resp.take(120)}")
            }
        } catch (e: Exception) {
            dbg("unlockEpisode($epId): gold error ${e.message}")
        }

        // 2) Ad-complete bypass — capped per day, last resort.
        try {
            val adBody = JSONObject().apply {
                put("businessId", epId)
                put("autoUnlock", "true")
                put("needNext", "false")
            }.toString()
            val resp = apiPost("$apiBase/ad/watchAdCompleteV4", adBody)
            if (isOk(resp)) {
                StoryReelSettings.markUnlocked(epId)
                dbg("unlockEpisode($epId): ad OK")
                return true
            }
            dbg("unlockEpisode($epId): ad -> ${resp.take(120)}")
        } catch (e: Exception) {
            dbg("unlockEpisode($epId): ad error ${e.message}")
        }
        return false
    }

    /**
     * The server unlocks only in order ("unlock the previous episode first"), so to play
     * episode N we unlock every episode up to N in ascending order. We skip episodes
     * already in our persisted unlocked-set (the API's lock field stays stale after
     * unlock), and skip genuinely-free episodes (lock != 2) without spending a call.
     *
     * KEY OPTIMIZATION: after a tourist reset, we DON'T re-unlock episodes whose video
     * URLs we already cached from previous accounts. The video URL cache survives resets
     * (video URLs aren't account-locked). We only need to unlock the FIRST episode we
     * don't have a cached URL for, then continue sequentially from there. The server
     * enforces sequential order per-account, but free episodes (status 20020) don't
     * cost coins, so we walk through those quickly.
     */
    private suspend fun unlockUpTo(shortPlayId: String, targetEpisodeNum: Int) {
        try {
            val body = JSONObject().apply {
                put("shortPlayId", shortPlayId)
                put("pageNum", "1")
                put("pageSize", "500")
            }.toString()
            val resp = apiPost("$apiBase/hiDrama/dramaListV5", body)
            val list = JSONObject(resp).optJSONObject("data")?.optJSONArray("dramaListResponseList")
                ?: return
            data class Ep(val num: Int, val id: String)
            val eps = (0 until list.length()).mapNotNull { i ->
                list.optJSONObject(i)?.let { Ep(it.optInt("episodeNum"), it.optString("id")) }
            }.sortedBy { it.num }

            // Check if the TARGET episode already has a cached video URL.
            // If so, we don't need to unlock anything — the URL works regardless of account.
            val targetEp = eps.firstOrNull { it.num == targetEpisodeNum }
            if (targetEp != null && StoryReelSettings.hasVideoUrl(targetEp.id)) {
                dbg("unlockUpTo: target ep $targetEpisodeNum already has cached video URL!")
                return
            }

            dbg("unlockUpTo: need to unlock up to ep $targetEpisodeNum")

            var i = 0
            while (i < eps.size) {
                val ep = eps[i]
                if (ep.num > targetEpisodeNum) break

                // Skip if already unlocked on THIS account
                if (StoryReelSettings.isUnlocked(ep.id)) { i++; continue }

                if (!unlockEpisode(ep.id)) {
                    // Check if a tourist reset happened (unlock set was cleared).
                    // If so, restart from the beginning on the new identity.
                    val anyStillMarked = eps.take(i).any { StoryReelSettings.isUnlocked(it.id) }
                    if (!anyStillMarked && i > 0) {
                        dbg("unlockUpTo: tourist reset detected, restarting from ep 1")
                        i = 0
                        continue
                    }
                    dbg("unlockUpTo: stopped at ep ${ep.num} (${ep.id})")
                    break
                }

                // After unlocking, immediately fetch and cache the video URL
                // so if we tourist-reset later, this episode is covered.
                if (!StoryReelSettings.hasVideoUrl(ep.id)) {
                    val vu = fetchVideoUrl(shortPlayId, ep.id)
                    if (vu.isNotBlank()) {
                        dbg("unlockUpTo: cached video URL for ep ${ep.num}")
                    }
                }

                i++
            }
        } catch (e: Exception) {
            dbg("unlockUpTo error: ${e.message}")
        }
    }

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

        // StoryReel's cover field is "coverId" (a full URL), with a few fallbacks.
        val coverUrl = listOf("coverId", "frameExtractionCover", "coverUrl", "cover", "coverImage")
            .map { show.optString(it, "") }
            .firstOrNull { it.startsWith("http") } ?: ""
        val totalEps = show.optInt("totalEpisodeNum", show.optInt("episodeTotal", 0))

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
