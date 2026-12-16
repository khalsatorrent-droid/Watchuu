package com.watchuu.dashreels

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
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
 * Dashreels (dashtoon.ai) — short-form vertical drama episodes.
 *
 * Architecture:
 *   Firebase anonymous auth → app bearer token → REST catalogue.
 *   Video: BytePlus VOD — the API returns a `fetchedVideoModel` JSON blob
 *   containing PlayInfoList with CDN stream URLs.
 *
 * The "loophole": the API returns video data for ALL episodes (including
 * locked ones). The lock is enforced client-side only via the crosswalk
 * paywall UI. This extension simply ignores the locked flag and parses
 * the stream URLs from fetchedVideoModel.
 */
class DashreelsProvider : MainAPI() {
    override var mainUrl = "https://lb.dashtoon.ai"
    override var name = "Dashreels"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama)

    private val TAG = "Dashreels"
    private val firebaseApiKey = "AIzaSyBB2OR7JTj5Wx6BXUKFwYBJyQD2Z3Cvuvg"
    private val appVersion = "1.1.93"

    // cached auth
    private var bearerToken: String? = null
    private var deviceId: String? = null

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (DashreelsSettings.debugLog) {
            Log.d(TAG, msg)
            DashreelsSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- auth

    private fun headers(): Map<String, String> {
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "appVersion" to appVersion,
            "X-Country" to "IN",
        )
        deviceId?.let { h["deviceId"] = it }
        bearerToken?.let { h["Authorization"] = "Bearer $it" }
        return h
    }

    /**
     * Firebase anonymous sign-in → create user → generate token.
     * Returns a bearer token for the Dashreels API.
     */
    private suspend fun authenticate() {
        if (bearerToken != null) return
        if (deviceId == null) deviceId = UUID.randomUUID().toString()
        dbg("Auth: starting Firebase anonymous sign-in")

        // 1. Firebase anonymous auth
        val fbBody = """{"returnSecureToken":true}"""
        val fbUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$firebaseApiKey"
        val fbResp = app.post(fbUrl,
            requestBody = fbBody.toRequestBody("application/json".toMediaType()),
            headers = mapOf("Content-Type" to "application/json")).text
        val fbJson = JSONObject(fbResp)
        val idToken = fbJson.optString("idToken")
        val uid = fbJson.optString("localId")
        dbg("Auth: Firebase uid=$uid idToken=${idToken.take(20)}...")

        if (idToken.isBlank()) {
            dbg("Auth: Firebase returned no idToken: $fbResp")
            throw ErrorLoadingException("Dashreels: Firebase auth failed")
        }

        // 2. Create user on Dashreels
        val createBody = JSONObject().apply {
            put("firebaseToken", idToken)
            put("deviceId", deviceId)
            put("platform", "android")
        }.toString()
        val createUrl = "$mainUrl/reels/api/v1/user/create"
        val createResp = app.post(createUrl,
            requestBody = createBody.toRequestBody("application/json".toMediaType()),
            headers = mapOf("Content-Type" to "application/json",
                "appVersion" to appVersion, "deviceId" to deviceId!!)).text
        dbg("Auth: user/create response=${createResp.take(300)}")

        // 3. Generate bearer token
        val tokenBody = JSONObject().apply {
            put("firebaseToken", idToken)
        }.toString()
        val tokenUrl = "$mainUrl/reels/api/v1/user/generate-token"
        val tokenResp = app.post(tokenUrl,
            requestBody = tokenBody.toRequestBody("application/json".toMediaType()),
            headers = mapOf("Content-Type" to "application/json",
                "appVersion" to appVersion, "deviceId" to deviceId!!)).text
        val tokenJson = JSONObject(tokenResp)
        // token might be in data.token, token, or data.accessToken
        bearerToken = tokenJson.optJSONObject("data")?.optString("token")?.ifBlank { null }
            ?: tokenJson.optJSONObject("data")?.optString("accessToken")?.ifBlank { null }
            ?: tokenJson.optString("token")?.ifBlank { null }
            ?: tokenJson.optString("accessToken")?.ifBlank { null }

        if (bearerToken == null) {
            dbg("Auth: no token found in: $tokenResp")
            // try using the Firebase idToken directly as bearer
            bearerToken = idToken
            dbg("Auth: falling back to Firebase idToken as bearer")
        } else {
            dbg("Auth: bearer token obtained: ${bearerToken!!.take(20)}...")
        }
    }

    private suspend fun ensureAuth() {
        if (bearerToken == null) authenticate()
    }

    private suspend fun apiGet(path: String): String {
        ensureAuth()
        val url = if (path.startsWith("http")) path else "$mainUrl$path"
        dbg("GET $url")
        val resp = app.get(url, headers = headers()).text
        dbg("GET $url -> ${resp.take(500)}")
        return resp
    }

    private suspend fun apiPost(path: String, body: String = "{}"): String {
        ensureAuth()
        val url = if (path.startsWith("http")) path else "$mainUrl$path"
        dbg("POST $url body=${body.take(200)}")
        val resp = app.post(url,
            requestBody = body.toRequestBody("application/json".toMediaType()),
            headers = headers()).text
        dbg("POST $url -> ${resp.take(500)}")
        return resp
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "HOME_PAGE_V2" to "Home",
        "explore" to "Explore",
    )

    private fun parseShowFromJson(obj: JSONObject): SearchResponse? {
        val showId = obj.optString("showId").ifBlank { obj.optString("id") }.ifBlank { return null }
        val title = obj.optString("title").ifBlank {
            obj.optString("showName").ifBlank {
                obj.optString("name").ifBlank { return null }
            }
        }
        val poster = obj.optString("thumbnail").ifBlank {
            obj.optString("coverImage").ifBlank { null }
        }
        val totalEps = obj.optInt("totalReels", 0).takeIf { it > 0 }
            ?: obj.optInt("totalEpisodes", 0).takeIf { it > 0 }

        return newAnimeSearchResponse(title, "$mainUrl/show/$showId", TvType.AsianDrama) {
            this.posterUrl = poster
            totalEps?.let { addSub(it) }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureAuth()
        val items = mutableListOf<SearchResponse>()

        when (request.data) {
            "HOME_PAGE_V2" -> {
                val resp = apiGet("/reels/api/v1/layout/HOME_PAGE_V2")
                val json = JSONObject(resp)
                // The layout response may have sections with shows
                val data = json.optJSONObject("data") ?: json
                // Try different possible structures
                val sections = data.optJSONArray("sections")
                    ?: data.optJSONArray("layouts")
                    ?: data.optJSONArray("rows")
                if (sections != null) {
                    for (i in 0 until minOf(sections.length(), 10)) {
                        val section = sections.optJSONObject(i) ?: continue
                        val shows = section.optJSONArray("shows")
                            ?: section.optJSONArray("items")
                            ?: section.optJSONArray("data")
                            ?: continue
                        for (j in 0 until shows.length()) {
                            val show = shows.optJSONObject(j) ?: continue
                            parseShowFromJson(show)?.let { items.add(it) }
                        }
                    }
                }
                // Also try flat array of shows
                if (items.isEmpty()) {
                    val shows = data.optJSONArray("shows")
                        ?: data.optJSONArray("items")
                    if (shows != null) {
                        for (i in 0 until shows.length()) {
                            val show = shows.optJSONObject(i) ?: continue
                            parseShowFromJson(show)?.let { items.add(it) }
                        }
                    }
                }
                // Try top-level array
                if (items.isEmpty()) {
                    try {
                        val arr = JSONArray(resp)
                        for (i in 0 until arr.length()) {
                            val show = arr.optJSONObject(i) ?: continue
                            parseShowFromJson(show)?.let { items.add(it) }
                        }
                    } catch (_: Throwable) {}
                }
            }
            "explore" -> {
                val resp = apiGet("/reels/api/v2/shows/explore")
                val json = JSONObject(resp)
                val data = json.optJSONObject("data") ?: json
                val shows = data.optJSONArray("shows")
                    ?: data.optJSONArray("items")
                    ?: data.optJSONArray("data")
                if (shows != null) {
                    for (i in 0 until shows.length()) {
                        val show = shows.optJSONObject(i) ?: continue
                        parseShowFromJson(show)?.let { items.add(it) }
                    }
                }
                if (items.isEmpty()) {
                    try {
                        val arr = JSONArray(json.optString("data", resp))
                        for (i in 0 until arr.length()) {
                            val show = arr.optJSONObject(i) ?: continue
                            parseShowFromJson(show)?.let { items.add(it) }
                        }
                    } catch (_: Throwable) {}
                }
            }
        }

        // deduplicate by url
        val seen = HashSet<String>()
        val unique = items.filter { seen.add(it.url) }
        return newHomePageResponse(HomePageList(request.name, unique), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureAuth()
        // Try explore endpoint with query or classifiers
        val items = mutableListOf<SearchResponse>()

        // Search via explore
        val resp = try {
            apiGet("/reels/api/v2/shows/explore?q=${java.net.URLEncoder.encode(query, "UTF-8")}")
        } catch (_: Throwable) {
            // fallback: try classifiers
            apiGet("/reels/api/v1/shows/classifiers")
        }

        val json = JSONObject(resp)
        val data = json.optJSONObject("data") ?: json
        val shows = data.optJSONArray("shows")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("data")
        if (shows != null) {
            for (i in 0 until shows.length()) {
                val show = shows.optJSONObject(i) ?: continue
                parseShowFromJson(show)?.let { items.add(it) }
            }
        }

        // Filter locally by title
        val lq = query.lowercase()
        return if (items.any { it.name.lowercase().contains(lq) }) {
            items.filter { it.name.lowercase().contains(lq) }
        } else items
    }

    // ---------------------------------------------------------------- show details

    override suspend fun load(url: String): LoadResponse {
        ensureAuth()
        val showId = url.substringAfterLast("/show/").substringBefore("/").substringBefore("?")
        dbg("Loading show: $showId")

        val resp = apiGet("/reels/api/v1/reels/show/$showId")
        val json = JSONObject(resp)
        dbg("Show response keys: ${json.keys().asSequence().toList()}")

        val data = json.optJSONObject("data") ?: json
        val showData = data.optJSONObject("show") ?: data.optJSONObject("showData") ?: data

        val title = showData.optString("title").ifBlank {
            showData.optString("showName").ifBlank {
                showData.optString("name").ifBlank { "Dashreels Show" }
            }
        }
        val plot = showData.optString("description").ifBlank {
            showData.optString("synopsis").ifBlank { null }
        }
        val poster = showData.optString("thumbnail").ifBlank {
            showData.optString("coverImage").ifBlank { null }
        }

        // Parse episodes/reels
        val episodes = mutableListOf<Episode>()
        val reels = data.optJSONArray("reels")
            ?: data.optJSONArray("episodes")
            ?: showData.optJSONArray("reels")
            ?: showData.optJSONArray("episodes")

        if (reels != null) {
            dbg("Found ${reels.length()} reels")
            for (i in 0 until reels.length()) {
                val reel = reels.optJSONObject(i) ?: continue
                val reelId = reel.optString("reelId").ifBlank { reel.optString("id") }
                val seq = reel.optInt("reelSequence", i + 1)
                val locked = reel.optBoolean("locked", false)
                val thumb = reel.optString("thumbnail").ifBlank { poster }

                // Store the entire reel JSON as episode data for playback
                val epData = JSONObject().apply {
                    put("showId", showId)
                    put("reelId", reelId)
                    put("seq", seq)
                    put("reel", reel)  // full reel data for stream extraction
                }.toString()

                dbg("Reel $seq: id=$reelId locked=$locked " +
                    "hasVideoId=${reel.has("videoId")} " +
                    "hasPlayAuth=${reel.has("playAuth")} " +
                    "hasFetchedVideoModel=${reel.has("fetchedVideoModel")}")

                episodes.add(newEpisode(epData) {
                    this.name = "Episode $seq" + if (locked) " 🔓" else ""
                    this.season = 1
                    this.episode = seq
                    this.posterUrl = thumb
                })
            }
        }

        // If no reels in initial response, try fetching more
        if (episodes.isEmpty()) {
            dbg("No reels in initial response, trying next endpoint")
            try {
                val nextResp = apiGet("/reels/api/v1/shows/next/$showId")
                val nextJson = JSONObject(nextResp)
                val nextData = nextJson.optJSONObject("data") ?: nextJson
                val nextReels = nextData.optJSONArray("reels") ?: nextData.optJSONArray("episodes")
                if (nextReels != null) {
                    dbg("Found ${nextReels.length()} reels from next endpoint")
                    for (i in 0 until nextReels.length()) {
                        val reel = nextReels.optJSONObject(i) ?: continue
                        val reelId = reel.optString("reelId").ifBlank { reel.optString("id") }
                        val seq = reel.optInt("reelSequence", i + 1)
                        val locked = reel.optBoolean("locked", false)
                        val thumb = reel.optString("thumbnail").ifBlank { poster }

                        val epData = JSONObject().apply {
                            put("showId", showId)
                            put("reelId", reelId)
                            put("seq", seq)
                            put("reel", reel)
                        }.toString()

                        episodes.add(newEpisode(epData) {
                            this.name = "Episode $seq" + if (locked) " 🔓" else ""
                            this.season = 1
                            this.episode = seq
                            this.posterUrl = thumb
                        })
                    }
                }
            } catch (e: Throwable) {
                dbg("Next endpoint error: ${e.message}")
            }
        }

        val tags = mutableListOf<String>()
        showData.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).ifBlank { null }?.let { tags.add(it) }
            }
        }
        showData.optString("language").ifBlank { null }?.let { tags.add(it) }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.ifEmpty { null }
        }
    }

    // ---------------------------------------------------------------- playback

    /**
     * Extract stream URLs from the BytePlus VOD fetchedVideoModel JSON.
     * The model structure varies, so we try multiple known field paths:
     *   - Data.VideoList[].MainUrl / BackupUrl
     *   - PlayInfoList[].MainUrl / BackupUrl
     *   - VideoList[].MainPlayUrl / BackupPlayUrl
     *   - Direct url/playUrl fields
     */
    private suspend fun extractStreamsFromVideoModel(
        modelJson: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        dbg("Parsing fetchedVideoModel (${modelJson.length} chars)")
        dbg("VideoModel preview: ${modelJson.take(1000)}")

        val model = try {
            JSONObject(modelJson)
        } catch (_: Throwable) {
            dbg("fetchedVideoModel is not valid JSON")
            return 0
        }

        var count = 0
        val seen = HashSet<String>()

        suspend fun emitUrl(url: String, label: String, quality: Int = Qualities.Unknown.value): Boolean {
            if (url.isBlank() || !url.startsWith("http") || !seen.add(url)) return false
            val isHls = url.contains(".m3u8", true)
            val isDash = url.contains(".mpd", true)
            val type = when {
                isHls -> ExtractorLinkType.M3U8
                isDash -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            callback.invoke(
                newExtractorLink("Dashreels", "Dashreels - $label", url, type) {
                    this.quality = quality
                    this.referer = ""
                }
            )
            count++
            return true
        }

        fun qualityFromObj(obj: JSONObject): Int {
            val h = obj.optInt("Height", 0).takeIf { it > 0 }
                ?: obj.optInt("vHeight", 0).takeIf { it > 0 }
                ?: obj.optInt("height", 0).takeIf { it > 0 }
            val w = obj.optInt("Width", 0).takeIf { it > 0 }
                ?: obj.optInt("vWidth", 0).takeIf { it > 0 }
                ?: obj.optInt("width", 0).takeIf { it > 0 }
            val def = obj.optString("Definition").ifBlank {
                obj.optString("definition").ifBlank { null }
            }
            // Try resolution label
            if (def != null) {
                Regex("""(\d{3,4})""").find(def)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            }
            if (h != null && h > 0) return h
            if (w != null && w > 0) {
                // approximate height from width (9:16 vertical video)
                return (w * 16 / 9)
            }
            val bitrate = obj.optLong("Bitrate", 0).takeIf { it > 0 }
                ?: obj.optLong("bitrate", 0).takeIf { it > 0 }
            if (bitrate != null && bitrate > 0) {
                return when {
                    bitrate > 4_000_000 -> 1080
                    bitrate > 2_000_000 -> 720
                    bitrate > 1_000_000 -> 480
                    else -> 360
                }
            }
            return Qualities.Unknown.value
        }

        suspend fun processVideoList(arr: JSONArray, prefix: String) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val quality = qualityFromObj(item)
                val codec = item.optString("Codec").ifBlank {
                    item.optString("codecType").ifBlank {
                        item.optString("codec").ifBlank { "" }
                    }
                }
                val label = "${prefix}${if (codec.isNotBlank()) " $codec" else ""} ${quality}p"
                    .trim().replace("  ", " ")

                // Try all known URL fields
                for (key in listOf("MainUrl", "MainPlayUrl", "mainUrl", "mainPlayUrl",
                    "BackupUrl", "BackupPlayUrl", "backupUrl", "backupPlayUrl", "playUrl", "url")) {
                    val url = item.optString(key).ifBlank { null }
                    if (url != null && url.startsWith("http")) {
                        val tag = if (key.contains("Backup", true)) "$label (backup)" else label
                        emitUrl(url, tag, quality)
                    }
                }

                // URLs might be in a nested array
                for (key in listOf("urls", "Urls", "URLList")) {
                    val urls = item.optJSONArray(key) ?: continue
                    for (j in 0 until urls.length()) {
                        val u = urls.optString(j).ifBlank { null }
                            ?: urls.optJSONObject(j)?.optString("url")?.ifBlank { null }
                            ?: urls.optJSONObject(j)?.optString("Url")?.ifBlank { null }
                        if (u != null && u.startsWith("http")) {
                            emitUrl(u, "$label #${j+1}", quality)
                        }
                    }
                }
            }
        }

        // Path 1: Data.VideoList
        model.optJSONObject("Data")?.let { d ->
            d.optJSONArray("VideoList")?.let { processVideoList(it, "VOD") }
            d.optJSONArray("PlayInfoList")?.let { processVideoList(it, "VOD") }
        }

        // Path 2: top-level VideoList / PlayInfoList
        model.optJSONArray("VideoList")?.let { processVideoList(it, "VOD") }
        model.optJSONArray("PlayInfoList")?.let { processVideoList(it, "VOD") }

        // Path 3: nested inside Result
        model.optJSONObject("Result")?.let { r ->
            r.optJSONArray("VideoList")?.let { processVideoList(it, "VOD") }
            r.optJSONArray("PlayInfoList")?.let { processVideoList(it, "VOD") }
            r.optJSONObject("Data")?.let { d ->
                d.optJSONArray("VideoList")?.let { processVideoList(it, "VOD") }
                d.optJSONArray("PlayInfoList")?.let { processVideoList(it, "VOD") }
            }
        }

        // Path 4: VideoInfos (from BytePlus SDK BareVideoModel)
        model.optJSONArray("VideoInfos")?.let { processVideoList(it, "VOD") }
        model.optJSONArray("videoInfos")?.let { processVideoList(it, "VOD") }

        // Path 5: direct url at top level
        for (key in listOf("playUrl", "url", "videoUrl", "streamUrl", "MainUrl", "mainUrl")) {
            val url = model.optString(key).ifBlank { null }
            if (url != null && url.startsWith("http")) {
                emitUrl(url, "Direct", Qualities.Unknown.value)
            }
        }

        dbg("Extracted $count stream(s) from fetchedVideoModel")
        return count
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureAuth()
        dbg("loadLinks called with data length=${data.length}")

        val epJson = try {
            JSONObject(data)
        } catch (_: Throwable) {
            dbg("Episode data is not JSON: ${data.take(100)}")
            return false
        }

        val showId = epJson.optString("showId")
        val reelId = epJson.optString("reelId")
        val seq = epJson.optInt("seq", 0)
        val reel = epJson.optJSONObject("reel") ?: JSONObject()
        dbg("Playing show=$showId reel=$reelId seq=$seq")

        var found = 0

        // 1. Try fetchedVideoModel from the reel data we already have
        val fetchedModel = reel.optString("fetchedVideoModel").ifBlank { null }
            ?: reel.optJSONObject("fetchedVideoModel")?.toString()
        if (fetchedModel != null) {
            dbg("Found fetchedVideoModel in cached reel data")
            found += extractStreamsFromVideoModel(fetchedModel, callback)
        }

        // 2. Try videoId + playAuth (BytePlus VOD direct play)
        if (found == 0) {
            val videoId = reel.optString("videoId").ifBlank { null }
            val playAuth = reel.optString("playAuth").ifBlank { null }
            if (videoId != null) {
                dbg("Found videoId=$videoId playAuth=${playAuth?.take(20)}...")
                // playAuth might itself be a video model
                if (playAuth != null && (playAuth.startsWith("{") || playAuth.startsWith("ey"))) {
                    val decoded = if (playAuth.startsWith("ey")) {
                        try {
                            String(android.util.Base64.decode(playAuth, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
                        } catch (_: Throwable) { playAuth }
                    } else playAuth
                    found += extractStreamsFromVideoModel(decoded, callback)
                }
            }
        }

        // 3. Re-fetch the show data to get fresh reel info (API may return more data with auth)
        if (found == 0 && showId.isNotBlank()) {
            dbg("Re-fetching show data for fresh stream URLs")
            try {
                val resp = apiGet("/reels/api/v1/reels/show/$showId")
                val json = JSONObject(resp)
                val showData = json.optJSONObject("data") ?: json
                val reels = showData.optJSONArray("reels")
                    ?: showData.optJSONArray("episodes")
                dbg("Re-fetch: got ${reels?.length() ?: 0} reels")

                if (reels != null) {
                    // Find our specific reel
                    for (i in 0 until reels.length()) {
                        val r = reels.optJSONObject(i) ?: continue
                        val rid = r.optString("reelId").ifBlank { r.optString("id") }
                        val rseq = r.optInt("reelSequence", -1)
                        if (rid == reelId || rseq == seq) {
                            dbg("Found matching reel in re-fetch: id=$rid seq=$rseq")
                            dbg("Reel keys: ${r.keys().asSequence().toList()}")

                            // Log ALL fields for debugging
                            r.keys().forEach { key ->
                                val v = r.opt(key)
                                val preview = v?.toString()?.take(200) ?: "null"
                                dbg("  Reel.$key = $preview")
                            }

                            val fm = r.optString("fetchedVideoModel").ifBlank { null }
                                ?: r.optJSONObject("fetchedVideoModel")?.toString()
                            if (fm != null) {
                                found += extractStreamsFromVideoModel(fm, callback)
                            }

                            // Try direct video URL fields on the reel itself
                            if (found == 0) {
                                for (key in listOf("videoUrl", "url", "playUrl", "streamUrl", "hlsUrl", "mp4Url")) {
                                    val url = r.optString(key).ifBlank { null }
                                    if (url != null && url.startsWith("http")) {
                                        val isHls = url.contains(".m3u8", true)
                                        callback.invoke(
                                            newExtractorLink("Dashreels", "Dashreels - Direct", url,
                                                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                                this.quality = Qualities.Unknown.value
                                                this.referer = ""
                                            }
                                        )
                                        found++
                                    }
                                }
                            }

                            // Try videoId + playAuth from fresh data
                            if (found == 0) {
                                val vid = r.optString("videoId").ifBlank { null }
                                val pa = r.optString("playAuth").ifBlank { null }
                                if (vid != null && pa != null) {
                                    dbg("Fresh videoId=$vid playAuth=${pa.take(30)}...")
                                    if (pa.startsWith("{") || pa.startsWith("ey")) {
                                        val decoded = if (pa.startsWith("ey")) {
                                            try {
                                                String(android.util.Base64.decode(pa, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
                                            } catch (_: Throwable) { pa }
                                        } else pa
                                        found += extractStreamsFromVideoModel(decoded, callback)
                                    }
                                }
                            }

                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                dbg("Re-fetch error: ${e.message}")
            }
        }

        // 4. Try fetching individual reel by ID
        if (found == 0 && reelId.isNotBlank()) {
            dbg("Trying individual reel endpoint")
            for (endpoint in listOf(
                "/reels/api/v1/reel/$reelId",
                "/reels/api/v1/reels/$reelId",
            )) {
                try {
                    val resp = apiGet(endpoint)
                    val json = JSONObject(resp)
                    val rd = json.optJSONObject("data") ?: json
                    dbg("Individual reel response keys: ${rd.keys().asSequence().toList()}")

                    val fm = rd.optString("fetchedVideoModel").ifBlank { null }
                        ?: rd.optJSONObject("fetchedVideoModel")?.toString()
                    if (fm != null) {
                        found += extractStreamsFromVideoModel(fm, callback)
                        if (found > 0) break
                    }

                    for (key in listOf("videoUrl", "url", "playUrl", "streamUrl", "hlsUrl")) {
                        val url = rd.optString(key).ifBlank { null }
                        if (url != null && url.startsWith("http")) {
                            callback.invoke(
                                newExtractorLink("Dashreels", "Dashreels - Direct", url,
                                    if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                    this.quality = Qualities.Unknown.value
                                    this.referer = ""
                                }
                            )
                            found++
                            break
                        }
                    }
                    if (found > 0) break
                } catch (e: Throwable) {
                    dbg("Individual reel endpoint $endpoint error: ${e.message}")
                }
            }
        }

        val report = if (found > 0) "OK: $found link(s) for show=$showId ep=$seq"
            else "FAILED: no streams found for show=$showId ep=$seq"
        dbg(report)
        DashreelsSettings.lastLinkReport = report

        if (found == 0) {
            DashreelsSettings.toast("Dashreels: no streams found — check debug log for API response structure")
        }
        return found > 0
    }
}
