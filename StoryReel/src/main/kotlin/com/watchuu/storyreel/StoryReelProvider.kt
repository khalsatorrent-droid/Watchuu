package com.watchuu.storyreel

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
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
    private val apiBase = "https://prod-api.storyreel.life/prod-api/16/app"

    // cached auth
    private var bearerToken: String? = null
    private var deviceId: String? = null

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (StoryReelSettings.debugLog) {
            Log.d(TAG, msg)
            StoryReelSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- auth

    /**
     * Common headers matching the app's CommonParamsInterceptor.
     * The StoryReel API rejects requests (code=0) without these headers.
     */
    private fun headers(): Map<String, String> {
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "DeviceId" to (deviceId ?: ""),
            "Platform" to "android",
            "AppVersion" to "2.28.0",
            "LanguageCode" to "en",
            "DeviceType" to "2",
            "PackageName" to "com.storyreel.tv.android",
            "Appid" to "16",
            "DeviceBrand" to "Amazon",
            "DeviceModel" to "AFTKA",
            "Timezone" to java.util.TimeZone.getDefault().id,
            "countryCode" to "US",
            "regionCode" to "US",
            "versionCode" to "2028000",
        )
        bearerToken?.let { h["Token"] = it }
        return h
    }

    /**
     * Auth flow:
     * 1. Try initLogin with loginType=7 (anonymous/tourist) and no loginToken
     *    — this creates a tourist account on the server and returns a token.
     * 2. If that fails, try deviceUserInfo to register the device.
     * 3. If Firebase anonymous auth works (not disabled), use that path.
     * All requests include full common headers matching the real app.
     */
    private suspend fun authenticate() {
        if (bearerToken != null) return
        if (deviceId == null) deviceId = UUID.randomUUID().toString()
        dbg("Auth: starting, deviceId=$deviceId")

        // Method 1: initLogin as tourist (loginType=7, no token)
        try {
            val initBody = JSONObject().apply {
                put("loginType", 7)
            }.toString()

            val initResp = app.post(
                "$apiBase/login/v4/initLogin",
                requestBody = initBody.toRequestBody("application/json".toMediaType()),
                headers = headers()
            ).text
            val initJson = JSONObject(initResp)
            val code = initJson.optInt("code", -1)
            dbg("Auth: initLogin(type=7) response code=$code msg=${initJson.optString("msg")}")

            if (code == 1) {
                val data = initJson.optJSONObject("data")
                val token = data?.optString("token")
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    dbg("Auth: Got token from initLogin: ${token.take(20)}...")
                    return
                }
            }
        } catch (e: Exception) {
            dbg("Auth: initLogin failed: ${e.message}")
        }

        // Method 2: deviceUserInfo (registers device, may return user info with token)
        try {
            val resp = app.post(
                "$apiBase/hiUser/deviceUserInfo",
                requestBody = "{}".toRequestBody("application/json".toMediaType()),
                headers = headers()
            ).text
            val json = JSONObject(resp)
            val code = json.optInt("code", -1)
            dbg("Auth: deviceUserInfo response code=$code msg=${json.optString("msg")}")

            if (code == 1) {
                val data = json.optJSONObject("data")
                val token = data?.optString("token")
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    dbg("Auth: Got token from deviceUserInfo: ${token.take(20)}...")
                    return
                }
                // Even without token, deviceUserInfo might register us — try initLogin again
                dbg("Auth: deviceUserInfo ok but no token, retrying initLogin")
                try {
                    val initBody = JSONObject().apply {
                        put("loginType", 7)
                    }.toString()
                    val initResp = app.post(
                        "$apiBase/login/v4/initLogin",
                        requestBody = initBody.toRequestBody("application/json".toMediaType()),
                        headers = headers()
                    ).text
                    val initJson = JSONObject(initResp)
                    val retryData = initJson.optJSONObject("data")
                    val retryToken = retryData?.optString("token")
                    if (!retryToken.isNullOrBlank()) {
                        bearerToken = retryToken
                        dbg("Auth: Got token from initLogin retry: ${retryToken.take(20)}...")
                        return
                    }
                } catch (e: Exception) {
                    dbg("Auth: initLogin retry failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            dbg("Auth: deviceUserInfo failed: ${e.message}")
        }

        // Method 3: Try umbrellaLogin as tourist
        try {
            val umbrellaBody = JSONObject().apply {
                put("loginType", 7)
            }.toString()

            val umbrellaResp = app.post(
                "$apiBase/login/v3/umbrellaLogin",
                requestBody = umbrellaBody.toRequestBody("application/json".toMediaType()),
                headers = headers()
            ).text
            val umbrellaJson = JSONObject(umbrellaResp)
            val code = umbrellaJson.optInt("code", -1)
            dbg("Auth: umbrellaLogin response code=$code")

            if (code == 1) {
                val data = umbrellaJson.optJSONObject("data")
                val token = data?.optString("token")
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    dbg("Auth: Got token from umbrellaLogin: ${token.take(20)}...")
                    return
                }
            }
        } catch (e: Exception) {
            dbg("Auth: umbrellaLogin failed: ${e.message}")
        }

        // Method 4: Firebase anonymous sign-in (may work if not disabled)
        try {
            dbg("Auth: trying Firebase anonymous sign-in")
            val fbBody = """{"returnSecureToken":true}"""
            val fbUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$firebaseApiKey"
            val fbResp = app.post(
                fbUrl,
                requestBody = fbBody.toRequestBody("application/json".toMediaType()),
                headers = mapOf("Content-Type" to "application/json")
            ).text
            val fbJson = JSONObject(fbResp)
            val idToken = fbJson.optString("idToken")
            dbg("Auth: Firebase response: ${if (idToken.isNotBlank()) "got idToken" else fbResp.take(100)}")

            if (idToken.isNotBlank()) {
                // Use Firebase token with initLogin
                val initBody = JSONObject().apply {
                    put("loginType", 7)
                    put("loginToken", idToken)
                }.toString()

                val initResp = app.post(
                    "$apiBase/login/v4/initLogin",
                    requestBody = initBody.toRequestBody("application/json".toMediaType()),
                    headers = headers()
                ).text
                val initJson = JSONObject(initResp)
                val data = initJson.optJSONObject("data")
                val token = data?.optString("token")
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    dbg("Auth: Got app token via Firebase+initLogin: ${token.take(20)}...")
                    return
                }

                // Use Firebase idToken as direct bearer
                bearerToken = idToken
                dbg("Auth: Using Firebase idToken directly")
                return
            }
        } catch (e: Exception) {
            dbg("Auth: Firebase auth failed: ${e.message}")
        }

        // Method 5: Try getUserInfo with device headers (might return session)
        try {
            val resp = app.post(
                "$apiBase/login/v4/getUserInfo",
                requestBody = "{}".toRequestBody("application/json".toMediaType()),
                headers = headers()
            ).text
            val json = JSONObject(resp)
            val code = json.optInt("code", -1)
            dbg("Auth: getUserInfo response code=$code")

            if (code == 1) {
                val data = json.optJSONObject("data")
                val token = data?.optString("token")
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    dbg("Auth: Got token from getUserInfo: ${token.take(20)}...")
                    return
                }
            }
        } catch (e: Exception) {
            dbg("Auth: getUserInfo failed: ${e.message}")
        }

        // Last resort — no token, but try requests anyway with just headers
        dbg("Auth: All methods exhausted, proceeding without token")
    }

    // ---------------------------------------------------------------- home

    override val mainPage = mainPageOf(
        "home" to "Home",
        "hot" to "Hot",
        "new" to "New"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        authenticate()
        dbg("MainPage: category=${request.name} page=$page")

        val shows = mutableListOf<SearchResponse>()

        try {
            // Get home tabs data
            val tabId = when (request.name) {
                "Hot" -> "2"
                "New" -> "3"
                else -> "1" // Home tab
            }

            val url = "$apiBase/homeData/getTabHomeData?tabId=$tabId&page=${page + 1}&pageSize=30"
            val resp = app.get(url, headers = headers()).text
            val json = JSONObject(resp)
            dbg("MainPage: response code=${json.optInt("code")}")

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
                val classResp = app.get(
                    "$apiBase/homeData/getHomeClassList",
                    headers = headers()
                ).text
                val classJson = JSONObject(classResp)
                val classList = classJson.optJSONObject("data")?.optJSONArray("list")
                if (classList != null) {
                    for (i in 0 until classList.length()) {
                        val cls = classList.optJSONObject(i) ?: continue
                        val classId = cls.optString("id", "")
                        if (classId.isNotBlank()) {
                            try {
                                val listResp = app.get(
                                    "$apiBase/homeData/getShortPlayListByClassId?classId=$classId&page=1&pageSize=20",
                                    headers = headers()
                                ).text
                                val listJson = JSONObject(listResp)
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
                val searchResp = app.get(
                    "$apiBase/search/searchRankingV2",
                    headers = headers()
                ).text
                val searchJson = JSONObject(searchResp)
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
            // Try searchPageV2
            val searchBody = JSONObject().apply {
                put("keyword", query)
                put("page", 1)
                put("pageSize", 50)
            }.toString()

            val resp = app.post(
                "$apiBase/search/searchPageV2",
                requestBody = searchBody.toRequestBody("application/json".toMediaType()),
                headers = headers()
            ).text
            val json = JSONObject(resp)
            dbg("Search: searchPageV2 response code=${json.optInt("code")}")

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
                    put("keyword", query)
                    put("page", 1)
                    put("pageSize", 50)
                }.toString()

                val v1Resp = app.post(
                    "$apiBase/search/searchPage",
                    requestBody = v1Body.toRequestBody("application/json".toMediaType()),
                    headers = headers()
                ).text
                val v1Json = JSONObject(v1Resp)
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

        // Get show details
        val detailResp = app.get(
            "$apiBase/hiShortPlay/shortPlayDetail?shortPlayId=$shortPlayId",
            headers = headers()
        ).text
        val detailJson = JSONObject(detailResp)
        dbg("Load: shortPlayDetail response code=${detailJson.optInt("code")}")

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
            // Try dramaListV5
            val dramaResp = app.get(
                "$apiBase/hiDrama/dramaListV5?shortPlayId=$shortPlayId&page=1&pageSize=500",
                headers = headers()
            ).text
            val dramaJson = JSONObject(dramaResp)
            dbg("Load: dramaListV5 response code=${dramaJson.optInt("code")}")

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
                val ddResp = app.get(
                    "$apiBase/hiDrama/dramaDetailV3?shortPlayId=$shortPlayId",
                    headers = headers()
                ).text
                val ddJson = JSONObject(ddResp)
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
                val playResp = app.get(
                    "$apiBase/forYou/playSlideV3?shortPlayId=$shortPlayId&page=1&pageSize=500",
                    headers = headers()
                ).text
                val playJson = JSONObject(playResp)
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
                    val ddResp = app.get(
                        "$apiBase/hiDrama/dramaDetailV3?shortPlayId=$shortPlayId&dramaId=$epId",
                        headers = headers()
                    ).text
                    val ddJson = JSONObject(ddResp)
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
                    put("shortPlayId", shortPlayId.toIntOrNull() ?: shortPlayId)
                    put("episodeNum", episodeNum)
                }.toString()

                val resp = app.post(
                    "$apiBase/forYou/playSlideV3",
                    requestBody = body.toRequestBody("application/json".toMediaType()),
                    headers = headers()
                ).text
                val json = JSONObject(resp)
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
                    put("shortPlayId", shortPlayId.toIntOrNull() ?: shortPlayId)
                    put("episodeNum", episodeNum)
                }.toString()

                val resp = app.post(
                    "$apiBase/forYou/encrypt/playSlideV3",
                    requestBody = body.toRequestBody("application/json".toMediaType()),
                    headers = headers()
                ).text
                val json = JSONObject(resp)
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
                val resp = app.get(
                    "$apiBase/hiDrama/dramaListV5?shortPlayId=$shortPlayId&page=1&pageSize=500",
                    headers = headers()
                ).text
                val json = JSONObject(resp)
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
