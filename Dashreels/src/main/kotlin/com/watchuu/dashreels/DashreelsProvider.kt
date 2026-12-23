package com.watchuu.dashreels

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
 * Dashreels (dashtoon.ai) — short-form vertical drama episodes.
 *
 * Auth: Firebase anonymous sign-in → idToken → /user/create or /user/generate-token
 * Catalogue: /v2/shows/explore + /v2/home + /v1/layout/HOME_PAGE_V2
 * Video: BytePlus VOD — the API returns fetchedVideoModel with stream URLs.
 *
 * Lock model:
 * - lockData.locked=true, lockType=subscription → premium only
 * - lockData.locked=true, lockType=ad → watch ad to unlock
 * - lockData.locked=false → free
 *
 * v21: Testing premium header bypass — the MOD APK patches isPremiumMember=true
 * which may be sent to the server as a header/param to unlock video URLs.
 * Also added diagnostic logging to dump locked reel video fields.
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
    private var firebaseIdToken: String? = null
    private var firebaseUid: String? = null
    private var deviceId: String? = null
    private var trialAttempted = false
    private var premiumLocked = false   // set once we confirm server blocks locked content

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
            "isPremiumMember" to "true",
            "X-Premium" to "true",
        )
        deviceId?.let { h["deviceId"] = it }
        bearerToken?.let { h["Authorization"] = "Bearer $it" }
        return h
    }

    /**
     * Full auth flow matching the actual app:
     * 1. Firebase anonymous sign-in → get idToken + uid
     * 2. POST /user/create with idToken to register and get app token
     * 3. POST /user/generate-token as fallback
     * 4. If both fail, use Firebase idToken directly as Bearer
     */
    private suspend fun authenticate(forceNew: Boolean = false) {
        if (bearerToken != null && !forceNew) return
        if (forceNew) {
            bearerToken = null
            firebaseIdToken = null
            firebaseUid = null
            // keep trialAttempted and premiumLocked — retrying never helps
        }
        if (deviceId == null) deviceId = UUID.randomUUID().toString()
        dbg("Auth: starting Firebase anonymous sign-in (forceNew=$forceNew)")

        // Step 1: Firebase anonymous sign-in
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

        firebaseIdToken = idToken
        firebaseUid = uid

        // Step 2: Try user/create to register and get app token
        try {
            val createBody = JSONObject().apply {
                put("idToken", idToken)
                put("uid", uid)
                put("name", "")
                put("platform", "android")
                put("deviceId", deviceId)
                put("country", "IN")
                put("language", "hi")
                put("source", "anonymous")
                put("isPremiumMember", true)
                put("subscriptionPurchaseState", 1)
            }.toString()
            dbg("Auth: POST user/create")
            val createResp = app.post("$mainUrl/reels/api/v1/user/create",
                requestBody = createBody.toRequestBody("application/json".toMediaType()),
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $idToken",
                    "appVersion" to appVersion,
                    "X-Country" to "IN",
                    "deviceId" to deviceId!!
                )).text
            dbg("Auth: user/create -> ${createResp.take(500)}")
            val createJson = JSONObject(createResp)
            val appToken = createJson.optString("token").ifBlank {
                createJson.optString("accessToken").ifBlank {
                    createJson.optJSONObject("data")?.optString("token")?.ifBlank { null }
                }
            }
            if (!appToken.isNullOrBlank()) {
                bearerToken = appToken
                dbg("Auth: using app token from user/create")
                return
            }
        } catch (e: Throwable) {
            dbg("Auth: user/create failed: ${e.message}")
        }

        // Step 3: Try generate-token
        try {
            val tokenBody = JSONObject().apply {
                put("idToken", idToken)
                put("uid", uid)
            }.toString()
            dbg("Auth: POST generate-token")
            val tokenResp = app.post("$mainUrl/reels/api/v1/user/generate-token",
                requestBody = tokenBody.toRequestBody("application/json".toMediaType()),
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $idToken",
                    "appVersion" to appVersion,
                    "X-Country" to "IN",
                    "deviceId" to deviceId!!
                )).text
            dbg("Auth: generate-token -> ${tokenResp.take(500)}")
            val tokenJson = JSONObject(tokenResp)
            val genToken = tokenJson.optString("token").ifBlank {
                tokenJson.optString("accessToken").ifBlank { null }
            }
            if (!genToken.isNullOrBlank()) {
                bearerToken = genToken
                dbg("Auth: using token from generate-token")
                return
            }
        } catch (e: Throwable) {
            dbg("Auth: generate-token failed: ${e.message}")
        }

        // Step 4: Fallback to Firebase idToken directly
        bearerToken = idToken
        dbg("Auth: falling back to Firebase idToken as bearer")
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

    private suspend fun apiPost(path: String, body: String): String {
        ensureAuth()
        val url = if (path.startsWith("http")) path else "$mainUrl$path"
        dbg("POST $url body=${body.take(300)}")
        val resp = app.post(url,
            headers = headers(),
            requestBody = body.toRequestBody("application/json".toMediaType())
        ).text
        dbg("POST $url -> ${resp.take(500)}")
        return resp
    }

    /**
     * Try to get trial/promo access for locked episodes.
     * Calls trial-promo and grant-access endpoints.
     */
    private suspend fun tryTrialAccess() {
        if (trialAttempted) return
        trialAttempted = true
        dbg("Trying trial/promo access...")

        // Try trial-promo
        try {
            val resp = apiPost("/reels/api/v1/subscription/trial-promo", "{}")
            dbg("trial-promo response: ${resp.take(500)}")
        } catch (e: Throwable) {
            dbg("trial-promo failed: ${e.message}")
        }

        // Try grant-access
        try {
            val resp = apiPost("/reels/api/v1/subscription/grant-access", "{}")
            dbg("grant-access response: ${resp.take(500)}")
        } catch (e: Throwable) {
            dbg("grant-access failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "explore" to "Explore",
    )

    /**
     * Parse a show from the API's JSON format.
     */
    private fun parseShowFromJson(obj: JSONObject): SearchResponse? {
        val showId = obj.optString("id").ifBlank {
            obj.optString("showId").ifBlank { return null }
        }
        val title = obj.optString("name").ifBlank {
            obj.optString("title").ifBlank {
                obj.optString("showName").ifBlank { return null }
            }
        }

        var poster = obj.optString("thumbnailUrl").ifBlank { null }
        if (poster.isNullOrBlank()) {
            poster = obj.optString("thumbnail").ifBlank { null }
        }
        if (poster.isNullOrBlank()) {
            val metadata = obj.optJSONArray("metadata")
            if (metadata != null) {
                for (i in 0 until metadata.length()) {
                    val m = metadata.optJSONObject(i) ?: continue
                    if (m.optString("type") == "THUMBNAIL_4X5") {
                        poster = m.optString("value").ifBlank { null }
                        break
                    }
                }
            }
        }

        val totalEps = obj.optInt("totalReels", 0).takeIf { it > 0 }
            ?: obj.optInt("totalEpisodes", 0).takeIf { it > 0 }

        return newAnimeSearchResponse(title, "$mainUrl/show/$showId", TvType.AsianDrama) {
            this.posterUrl = poster
            totalEps?.let { addSub(it) }
        }
    }

    /** Parse shows from an API response string (array or object) */
    private fun parseShowsFromResponse(resp: String): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        try {
            val arr = JSONArray(resp)
            for (i in 0 until arr.length()) {
                val show = arr.optJSONObject(i) ?: continue
                parseShowFromJson(show)?.let { items.add(it) }
            }
            return items
        } catch (_: Throwable) {}
        try {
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
        } catch (_: Throwable) {
            dbg("Failed to parse response: ${resp.take(200)}")
        }
        return items
    }

    /** Fetch all shows from multiple endpoints to build a full catalogue */
    private suspend fun fetchAllShows(): List<SearchResponse> {
        val all = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        fun addUnique(shows: List<SearchResponse>) {
            for (s in shows) {
                if (seen.add(s.url.substringAfterLast("/show/"))) all.add(s)
            }
        }

        // 1. Server-side search with wildcard
        try {
            val searchBody = JSONObject().apply {
                put("showClassifiers", """{"count":50,"offset":0}""")
                put("query", "*")
                put("page", 0)
                put("pageSize", 50)
            }.toString()
            val resp = apiPost("/reels/api/v2/shows/search", searchBody)
            addUnique(parseShowsFromResponse(resp))
            dbg("Search '*' returned ${all.size} shows")
        } catch (e: Throwable) {
            dbg("Search '*' failed: ${e.message}")
        }

        // 2. Explore
        try {
            val resp = apiGet("/reels/api/v2/shows/explore")
            addUnique(parseShowsFromResponse(resp))
            dbg("Total after explore: ${all.size}")
        } catch (e: Throwable) {
            dbg("Explore failed: ${e.message}")
        }

        // 3. Web home v2
        try {
            val homeResp = apiGet("/reels/api/v2/home?loadAllTabs=true&invalidateCache=false")
            val homeJson = JSONObject(homeResp)

            fun scanShows(arr: JSONArray?) {
                if (arr == null) return
                val parsed = mutableListOf<SearchResponse>()
                for (i in 0 until arr.length()) {
                    val show = arr.optJSONObject(i) ?: continue
                    parseShowFromJson(show)?.let { parsed.add(it) }
                }
                addUnique(parsed)
            }

            scanShows(homeJson.optJSONArray("shows"))
            homeJson.optJSONArray("tabs")?.let { tabs ->
                for (t in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(t) ?: continue
                    val sections = tab.optJSONArray("sections") ?: continue
                    for (s in 0 until sections.length()) {
                        val sec = sections.optJSONObject(s) ?: continue
                        scanShows(sec.optJSONArray("shows"))
                    }
                }
            }
            dbg("Total after home: ${all.size}")
        } catch (e: Throwable) {
            dbg("Web home failed: ${e.message}")
        }

        // 4. HOME_PAGE_V2 — mobile layout, fetch missing show IDs
        try {
            val homeResp = apiGet("/reels/api/v1/layout/HOME_PAGE_V2")
            val homeJson = JSONObject(homeResp)
            val sections = homeJson.optJSONArray("layoutSubSections")
            if (sections != null) {
                val missingIds = mutableListOf<String>()
                for (i in 0 until sections.length()) {
                    val sec = sections.optJSONObject(i) ?: continue
                    val ids = sec.optJSONArray("entityIds") ?: continue
                    for (j in 0 until ids.length()) {
                        val id = ids.optString(j).ifBlank { null } ?: continue
                        if (id !in seen) {
                            missingIds.add(id)
                            seen.add(id)
                        }
                    }
                }
                dbg("HOME_PAGE_V2: ${missingIds.size} new show IDs")
                for (id in missingIds) {
                    try {
                        val showResp = apiGet("/reels/api/v1/reels/show/$id")
                        val showJson = try { JSONObject(showResp) } catch (_: Throwable) { continue }
                        val showData = showJson.optJSONObject("show") ?: showJson
                        parseShowFromJson(showData)?.let { all.add(it) }
                    } catch (_: Throwable) {}
                }
            }
        } catch (e: Throwable) {
            dbg("HOME_PAGE_V2 failed: ${e.message}")
        }

        return all
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureAuth()
        val shows = fetchAllShows()
        return newHomePageResponse(HomePageList(request.name, shows), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureAuth()
        val lq = query.lowercase()
        val seen = HashSet<String>()
        val merged = mutableListOf<SearchResponse>()

        // 1. Server-side search
        try {
            val searchBody = JSONObject().apply {
                put("showClassifiers", """{"count":50,"offset":0}""")
                put("query", query.ifBlank { "*" })
                put("page", 0)
                put("pageSize", 50)
            }.toString()
            val resp = apiPost("/reels/api/v2/shows/search", searchBody)
            for (r in parseShowsFromResponse(resp)) {
                if (seen.add(r.url)) merged.add(r)
            }
            dbg("Server search '$query': ${merged.size}")
        } catch (e: Throwable) {
            dbg("Server search failed: ${e.message}")
        }

        // 2. Client-side filter from home catalogue
        try {
            val homeResp = apiGet("/reels/api/v2/home?loadAllTabs=true&invalidateCache=false")
            val homeJson = JSONObject(homeResp)

            fun scanShow(show: JSONObject) {
                val name = show.optString("name").ifBlank { return }
                if (name.lowercase().contains(lq)) {
                    parseShowFromJson(show)?.let {
                        if (seen.add(it.url)) merged.add(it)
                    }
                }
            }

            homeJson.optJSONArray("shows")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { scanShow(it) }
            }
            homeJson.optJSONArray("tabs")?.let { tabs ->
                for (t in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(t) ?: continue
                    val sections = tab.optJSONArray("sections") ?: continue
                    for (s in 0 until sections.length()) {
                        val sec = sections.optJSONObject(s) ?: continue
                        val shows = sec.optJSONArray("shows") ?: continue
                        for (i in 0 until shows.length()) shows.optJSONObject(i)?.let { scanShow(it) }
                    }
                }
            }
        } catch (e: Throwable) {
            dbg("Home search failed: ${e.message}")
        }

        // 3. Fallback: explore
        if (merged.isEmpty()) {
            try {
                for (item in fetchAllShows()) {
                    if (item.name.lowercase().contains(lq) && seen.add(item.url)) merged.add(item)
                }
            } catch (_: Throwable) {}
        }

        return merged.ifEmpty { fetchAllShows() }
    }

    // ---------------------------------------------------------------- show details

    private val showMetaCache = HashMap<String, JSONObject>()
    private var metaCacheLoaded = false

    private suspend fun showMeta(showId: String): JSONObject? {
        showMetaCache[showId]?.let { return it }
        if (!metaCacheLoaded) {
            metaCacheLoaded = true
            try {
                val arr = JSONArray(apiGet("/reels/api/v2/shows/explore"))
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val id = s.optString("id").ifBlank { s.optString("showId") }
                    if (id.isNotBlank()) showMetaCache[id] = s
                }
                dbg("show metadata cache: ${showMetaCache.size}")
            } catch (e: Throwable) {
                dbg("show metadata fetch failed: ${e.message}")
            }
        }
        return showMetaCache[showId]
    }

    private fun posterOf(show: JSONObject?): String? {
        if (show == null) return null
        show.optString("thumbnailUrl").ifBlank { null }?.let { return it }
        val md = show.optJSONArray("metadata") ?: return null
        var fallback: String? = null
        for (i in 0 until md.length()) {
            val m = md.optJSONObject(i) ?: continue
            val v = m.optString("value").ifBlank { null } ?: continue
            when (m.optString("type")) {
                "THUMBNAIL_4X5" -> return v
                "THUMBNAIL_5X8" -> fallback = v
            }
        }
        return fallback
    }

    private fun tagsOf(show: JSONObject?): List<String> {
        if (show == null) return emptyList()
        val out = ArrayList<String>()
        for (k in listOf("genres", "tropes", "tags")) {
            val arr = show.optJSONArray(k) ?: continue
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(out::add)
            }
        }
        return out.distinct()
    }

    private fun yearOf(show: JSONObject?): Int? {
        val ms = show?.optLong("releasedAt", 0L) ?: 0L
        if (ms <= 0) return null
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(java.util.Calendar.YEAR)
    }

    override suspend fun load(url: String): LoadResponse {
        ensureAuth()
        val showId = url.substringAfterLast("/show/").substringBefore("/").substringBefore("?")
        dbg("Loading show: $showId")

        val resp = apiGet("/reels/api/v1/reels/show/$showId")
        dbg("Show raw response length: ${resp.length}")

        val json = try { JSONObject(resp) } catch (_: Throwable) {
            try {
                val arr = JSONArray(resp)
                return buildLoadResponseFromReelArray(arr, showId, url)
            } catch (_: Throwable) {
                throw ErrorLoadingException("Dashreels: could not parse show response")
            }
        }

        dbg("Show response top-level keys: ${json.keys().asSequence().toList()}")

        val showData = json.optJSONObject("show")
            ?: json.optJSONObject("data")?.optJSONObject("show")
            ?: json.optJSONObject("data")
            ?: json

        val meta = showMeta(showId)
        val title = showData.optString("name").ifBlank {
            showData.optString("title").ifBlank {
                showData.optString("showName").ifBlank {
                    meta?.optString("name").orEmpty().ifBlank { "Dashreels Show" }
                }
            }
        }
        val plot = showData.optString("description").ifBlank {
            showData.optString("synopsis").ifBlank {
                meta?.optString("description").orEmpty().ifBlank { null }
            }
        }

        var poster = showData.optString("thumbnailUrl").ifBlank { null }
        if (poster.isNullOrBlank()) poster = posterOf(meta)
        if (poster.isNullOrBlank()) poster = showData.optString("thumbnail").ifBlank { null }
        if (poster.isNullOrBlank()) {
            val metadata = showData.optJSONArray("metadata")
            if (metadata != null) {
                for (i in 0 until metadata.length()) {
                    val m = metadata.optJSONObject(i) ?: continue
                    if (m.optString("type") == "THUMBNAIL_4X5") {
                        poster = m.optString("value").ifBlank { null }
                        break
                    }
                }
            }
        }

        val episodes = mutableListOf<Episode>()
        val reels = findReelsArray(json)

        if (reels != null) {
            dbg("Found ${reels.length()} reels")
            for (i in 0 until reels.length()) {
                val r = reels.optJSONObject(i) ?: continue
                addEpisodeFromReel(r, showId, poster, i, episodes)
            }
        } else {
            dbg("No reels array found in show response")
            logJsonStructure(json, "root", 0)
        }

        // If no reels found, try the /shows/next endpoint
        if (episodes.isEmpty()) {
            dbg("No reels in show response, trying /shows/next/$showId")
            try {
                val nextResp = apiGet("/reels/api/v1/shows/next/$showId")
                val nextReels = findReelsInResponse(nextResp)
                if (nextReels != null) {
                    for (i in 0 until nextReels.length()) {
                        val r = nextReels.optJSONObject(i) ?: continue
                        addEpisodeFromReel(r, showId, poster, i, episodes)
                    }
                }
            } catch (e: Throwable) {
                dbg("Next endpoint error: ${e.message}")
            }
        }

        // Count free vs locked for description
        var freeCount = 0
        var lockedCount = 0
        if (reels != null) {
            for (i in 0 until reels.length()) {
                val r = reels.optJSONObject(i) ?: continue
                val locked = r.optBoolean("locked", false) ||
                    r.optJSONObject("lockData")?.optBoolean("locked", false) == true
                if (locked) lockedCount++ else freeCount++
            }
        }

        val tags = mutableListOf<String>()
        showData.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).ifBlank { null }?.let { tags.add(it) }
        }
        showData.optJSONArray("tropes")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).ifBlank { null }?.let { tags.add(it) }
        }
        showData.optJSONArray("metadata")?.let { md ->
            for (i in 0 until md.length()) {
                val m = md.optJSONObject(i) ?: continue
                if (m.optString("type") == "LANGUAGE") {
                    m.optString("value").ifBlank { null }?.let { tags.add(it) }
                }
            }
        }
        tagsOf(meta).forEach { if (it !in tags) tags.add(it) }

        // Build enriched plot with free/locked info
        val lockInfo = if (freeCount > 0 || lockedCount > 0)
            "📊 $freeCount free · $lockedCount premium" else null
        val enrichedPlot = listOfNotNull(lockInfo, plot).joinToString("\n\n")

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = enrichedPlot.ifBlank { null }
            this.tags = tags.ifEmpty { null }
            this.year = yearOf(meta)
        }
    }

    /** Search for a reels/episodes JSON array anywhere in the response object */
    private fun findReelsArray(json: JSONObject): JSONArray? {
        for (key in listOf("reels", "episodes", "data", "items")) {
            json.optJSONArray(key)?.let { arr ->
                if (arr.length() > 0 && arr.optJSONObject(0) != null) {
                    val first = arr.optJSONObject(0)!!
                    if (first.has("reelId") || first.has("reelSequence") ||
                        first.has("videoId") || first.has("fetchedVideoModel") ||
                        first.has("locked") || first.has("lockData")) {
                        return arr
                    }
                }
            }
        }
        json.optJSONObject("data")?.let { data ->
            for (key in listOf("reels", "episodes", "items")) {
                data.optJSONArray(key)?.let { return it }
            }
            data.optJSONObject("show")?.let { show ->
                for (key in listOf("reels", "episodes")) {
                    show.optJSONArray(key)?.let { return it }
                }
            }
        }
        json.optJSONObject("show")?.let { show ->
            for (key in listOf("reels", "episodes")) {
                show.optJSONArray(key)?.let { return it }
            }
        }
        return null
    }

    private fun findReelsInResponse(resp: String): JSONArray? {
        return try {
            val arr = JSONArray(resp)
            if (arr.length() > 0) arr else null
        } catch (_: Throwable) {
            try { findReelsArray(JSONObject(resp)) } catch (_: Throwable) { null }
        }
    }

    private suspend fun buildLoadResponseFromReelArray(arr: JSONArray, showId: String, url: String): LoadResponse {
        val meta = showMeta(showId)
        val poster = posterOf(meta)
        val episodes = mutableListOf<Episode>()
        for (i in 0 until arr.length()) {
            val reel = arr.optJSONObject(i) ?: continue
            addEpisodeFromReel(reel, showId, poster, i, episodes)
        }
        return newTvSeriesLoadResponse(
            meta?.optString("name").orEmpty().ifBlank { "Dashreels Show" },
            url, TvType.AsianDrama, episodes
        ) {
            this.posterUrl = poster
            this.plot = meta?.optString("description").orEmpty().ifBlank { null }
            this.tags = tagsOf(meta).ifEmpty { null }
            this.year = yearOf(meta)
        }
    }

    private fun addEpisodeFromReel(
        reel: JSONObject, showId: String, fallbackPoster: String?,
        index: Int, episodes: MutableList<Episode>
    ) {
        val reelId = reel.optString("reelId").ifBlank {
            reel.optString("id").ifBlank { return }
        }
        val seq = reel.optInt("reelSequence",
            reel.optInt("sequence", index + 1))
        val locked = reel.optBoolean("locked", false) ||
            reel.optJSONObject("lockData")?.optBoolean("locked", false) == true
        val lockType = reel.optJSONObject("lockData")?.optString("lockType")?.ifBlank { null }
        val thumb = reel.optString("thumbnail").ifBlank {
            reel.optString("thumbnailUrl").ifBlank { fallbackPoster }
        }

        val epData = JSONObject().apply {
            put("showId", showId)
            put("reelId", reelId)
            put("seq", seq)
            put("reel", reel)
        }.toString()

        // Lock indicator: 🔓 subscription, 📺 ad-locked, nothing if free
        val lockLabel = when {
            !locked -> ""
            lockType == "ad" -> " 📺"
            lockType == "subscription" || lockType == "SUBSCRIPTION" -> " 🔓"
            locked -> " 🔒"
            else -> ""
        }

        dbg("Reel $seq: id=$reelId locked=$locked lockType=$lockType")

        episodes.add(newEpisode(epData) {
            this.name = "Episode $seq$lockLabel"
            this.season = 1
            this.episode = seq
            this.posterUrl = thumb
        })
    }

    private fun logJsonStructure(obj: JSONObject, prefix: String, depth: Int) {
        if (depth > 3) return
        obj.keys().forEach { key ->
            when (val v = obj.opt(key)) {
                is JSONObject -> {
                    dbg("$prefix.$key = {object, keys=${v.keys().asSequence().toList().joinToString(",")}}")
                    logJsonStructure(v, "$prefix.$key", depth + 1)
                }
                is JSONArray -> {
                    dbg("$prefix.$key = [array, length=${v.length()}" +
                        (if (v.length() > 0) ", first=${v.opt(0)?.toString()?.take(100)}" else "") + "]")
                }
                else -> {
                    dbg("$prefix.$key = ${v?.toString()?.take(150) ?: "null"}")
                }
            }
        }
    }

    // ---------------------------------------------------------------- playback

    /**
     * Extract stream URLs from the BytePlus VOD fetchedVideoModel JSON.
     */
    private suspend fun extractStreamsFromVideoModel(
        modelJson: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        dbg("Parsing fetchedVideoModel (${modelJson.length} chars)")
        dbg("VideoModel preview: ${modelJson.take(2000)}")

        val model = try {
            JSONObject(modelJson)
        } catch (_: Throwable) {
            try {
                JSONObject(modelJson.replace("\\\"", "\"").replace("\\\\", "\\"))
            } catch (_: Throwable) {
                dbg("fetchedVideoModel parse failed")
                return 0
            }
        }

        dbg("VideoModel top-level keys: ${model.keys().asSequence().toList()}")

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
            if (h != null && h > 0) return h
            if (w != null && w > 0) return (w * 16 / 9)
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
                    item.optString("codecType").ifBlank { "" }
                }
                val label = "${prefix}${if (codec.isNotBlank()) " $codec" else ""} ${quality}p".trim()

                for (key in listOf("MainUrl", "MainPlayUrl", "mainUrl", "mainPlayUrl",
                    "BackupUrl", "BackupPlayUrl", "backupUrl", "backupPlayUrl",
                    "playUrl", "url", "FileUrl", "fileUrl")) {
                    val url = item.optString(key).ifBlank { null }
                    if (url != null && url.startsWith("http")) {
                        val tag = if (key.contains("Backup", true)) "$label (backup)" else label
                        emitUrl(url, tag, quality)
                    }
                }

                for (key in listOf("urls", "Urls", "URLList")) {
                    val urls = item.optJSONArray(key) ?: continue
                    for (j in 0 until urls.length()) {
                        val u = urls.optString(j).ifBlank { null }
                            ?: urls.optJSONObject(j)?.optString("url")?.ifBlank { null }
                        if (u != null && u.startsWith("http")) {
                            emitUrl(u, "$label #${j+1}", quality)
                        }
                    }
                }
            }
        }

        // Try every known nesting path for video lists
        val videoListPaths = listOf(
            model.optJSONArray("VideoList"),
            model.optJSONArray("PlayInfoList"),
            model.optJSONArray("videoInfos"),
            model.optJSONArray("VideoInfos"),
            model.optJSONObject("Data")?.optJSONArray("VideoList"),
            model.optJSONObject("Data")?.optJSONArray("PlayInfoList"),
            model.optJSONObject("Result")?.optJSONArray("VideoList"),
            model.optJSONObject("Result")?.optJSONArray("PlayInfoList"),
            model.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("VideoList"),
            model.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList"),
        )

        for (arr in videoListPaths) {
            if (arr != null && arr.length() > 0) processVideoList(arr, "VOD")
        }

        // Direct URL at top level
        for (key in listOf("playUrl", "url", "videoUrl", "streamUrl", "MainUrl", "mainUrl",
            "MainPlayUrl", "FileUrl")) {
            val url = model.optString(key).ifBlank { null }
            if (url != null && url.startsWith("http")) emitUrl(url, "Direct")
        }

        if (count == 0) {
            dbg("No streams found in VideoModel, full structure:")
            logJsonStructure(model, "VM", 0)
        }

        dbg("Extracted $count stream(s) from fetchedVideoModel")
        return count
    }

    /**
     * Try to extract video URLs from a reel JSON object.
     * Returns number of links found.
     */
    private suspend fun extractFromReel(
        reel: JSONObject,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        var found = 0

        // Subtitles
        val subUrl = reel.optString("subtitleUrl").ifBlank { null }
        if (subUrl != null && subUrl.startsWith("http")) {
            subtitleCallback.invoke(SubtitleFile("Hindi", subUrl))
            dbg("Added subtitle: $subUrl")
        }

        // Diagnostic: dump video-related fields for locked reels
        val isReelLocked = reel.optBoolean("locked", false) ||
            reel.optJSONObject("lockData")?.optBoolean("locked", false) == true
        if (isReelLocked) {
            val vUrl = reel.optString("videoUrl", "(missing)")
            val vMap = reel.optJSONObject("videoLinksMap")
            val vModel = reel.optString("fetchedVideoModel", "(missing)")
            val vId = reel.optString("videoId", "(missing)")
            dbg("DIAG locked reel: videoUrl=${vUrl.take(80)} videoLinksMap=${vMap?.length() ?: "null"} fetchedVideoModel=${if (vModel.length > 10) "${vModel.length}chars" else vModel} videoId=$vId")
            // Dump all keys of the reel JSON
            val keys = reel.keys().asSequence().toList()
            dbg("DIAG locked reel keys: $keys")
        }

        // 1. fetchedVideoModel
        val fetchedModel = reel.optString("fetchedVideoModel").ifBlank { null }
            ?: reel.optJSONObject("fetchedVideoModel")?.toString()
        if (fetchedModel != null && fetchedModel.length > 5) {
            dbg("Found fetchedVideoModel (${fetchedModel.length} chars)")
            found += extractStreamsFromVideoModel(fetchedModel, callback)
        }

        // 2. videoId + playAuth (BytePlus VOD auth)
        if (found == 0) {
            val videoId = reel.optString("videoId").ifBlank { null }
            val playAuth = reel.optString("playAuth").ifBlank { null }
            if (videoId != null && playAuth != null) {
                dbg("Found videoId=$videoId")
                val decoded = if (playAuth.startsWith("ey")) {
                    try {
                        String(android.util.Base64.decode(playAuth,
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
                    } catch (_: Throwable) { playAuth }
                } else playAuth
                if (decoded.startsWith("{") || decoded.startsWith("[")) {
                    found += extractStreamsFromVideoModel(decoded, callback)
                }
            }
        }

        // 3. videoLinksMap
        if (found == 0) {
            val linksMap = reel.optJSONObject("videoLinksMap")
            if (linksMap != null && linksMap.length() > 0) {
                dbg("Found videoLinksMap with keys: ${linksMap.keys().asSequence().toList()}")
                linksMap.keys().forEach { qualityKey ->
                    val url = linksMap.optString(qualityKey).ifBlank { null }
                    if (url != null && url.startsWith("http")) {
                        val qualityInt = qualityKey.replace("p", "").toIntOrNull()
                            ?: Qualities.Unknown.value
                        val isHls = url.contains(".m3u8", true)
                        callback.invoke(
                            newExtractorLink("Dashreels", "Dashreels - $qualityKey", url,
                                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                this.quality = qualityInt
                                this.referer = ""
                            }
                        )
                        found++
                    }
                }
            }
        }

        // 4. Direct URL fields
        if (found == 0) {
            for (key in listOf("videoUrl", "url", "playUrl", "streamUrl", "hlsUrl", "mp4Url")) {
                val url = reel.optString(key).ifBlank { null }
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

        return found
    }

    /** Try to re-fetch a specific reel from the show API */
    private suspend fun reFetchReel(
        showId: String, reelId: String, seq: Int,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        if (showId.isBlank()) return 0
        dbg("Re-fetching show $showId for fresh stream URLs")
        try {
            val resp = apiGet("/reels/api/v1/reels/show/$showId")
            val reels = findReelsInResponse(resp) ?: return 0
            for (i in 0 until reels.length()) {
                val r = reels.optJSONObject(i) ?: continue
                val rid = r.optString("reelId").ifBlank { r.optString("id") }
                val rseq = r.optInt("reelSequence", r.optInt("sequence", -1))
                if (rid == reelId || rseq == seq) {
                    dbg("Found matching reel in re-fetch: id=$rid")
                    return extractFromReel(r, callback, subtitleCallback)
                }
            }
        } catch (e: Throwable) {
            dbg("Re-fetch error: ${e.message}")
        }
        return 0
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureAuth()
        dbg("loadLinks called")

        val epJson = try {
            JSONObject(data)
        } catch (_: Throwable) {
            dbg("Episode data is not JSON: ${data.take(200)}")
            return false
        }

        val showId = epJson.optString("showId")
        val reelId = epJson.optString("reelId")
        val seq = epJson.optInt("seq", 0)
        val reel = epJson.optJSONObject("reel") ?: JSONObject()
        dbg("Playing show=$showId reel=$reelId seq=$seq")

        val isLocked = reel.optBoolean("locked", false) ||
            reel.optJSONObject("lockData")?.optBoolean("locked", false) == true
        val lockType = reel.optJSONObject("lockData")?.optString("lockType")?.ifBlank { null }

        // Fast path: if we already know server blocks locked content, skip all retries
        // v21: temporarily disabled to collect diagnostic data on locked reels
        if (false && isLocked && premiumLocked) {
            // Still extract subtitles from cached reel
            val subUrl = reel.optString("subtitleUrl").ifBlank { null }
            if (subUrl != null && subUrl.startsWith("http")) {
                subtitleCallback.invoke(SubtitleFile("Hindi", subUrl))
            }
            val msg = when (lockType) {
                "subscription", "SUBSCRIPTION" -> "Episode $seq requires Dashreels Premium"
                "ad" -> "Episode $seq is ad-locked"
                else -> "Episode $seq is locked (premium)"
            }
            dbg("LOCKED (cached): $msg")
            DashreelsSettings.lastLinkReport = "LOCKED: episode $seq (show=$showId, type=$lockType)"
            DashreelsSettings.toast(msg)
            return false
        }

        // Step 1: Try cached reel data (works for free episodes)
        var found = extractFromReel(reel, callback, subtitleCallback)

        // Step 2: If nothing from cache, re-fetch show for fresh URLs
        if (found == 0) {
            found = reFetchReel(showId, reelId, seq, callback, subtitleCallback)
        }

        // Step 3: For locked episodes only — try trial endpoints ONCE per session
        if (found == 0 && isLocked && !trialAttempted) {
            dbg("Episode is locked (type=$lockType), trying trial access once...")
            tryTrialAccess()
            found = reFetchReel(showId, reelId, seq, callback, subtitleCallback)

            if (found == 0) {
                // Trial didn't help — mark as permanently locked for this session
                premiumLocked = true
                dbg("Server blocks locked content — skipping retries for remaining locked episodes")
            }
        }

        val report = if (found > 0) "OK: $found link(s) for show=$showId ep=$seq"
            else if (isLocked) "LOCKED: episode $seq is premium (show=$showId, type=$lockType)"
            else "FAILED: no streams found for show=$showId ep=$seq"
        dbg(report)
        DashreelsSettings.lastLinkReport = report

        if (found == 0) {
            val msg = when {
                lockType == "subscription" || lockType == "SUBSCRIPTION" ->
                    "Episode $seq requires Dashreels Premium"
                lockType == "ad" ->
                    "Episode $seq is ad-locked"
                isLocked ->
                    "Episode $seq is locked (premium)"
                else ->
                    "No streams found — check debug log"
            }
            DashreelsSettings.toast(msg)
        }
        return found > 0
    }
}
