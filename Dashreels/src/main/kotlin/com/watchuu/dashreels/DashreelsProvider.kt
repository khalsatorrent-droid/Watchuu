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
 * Auth: Firebase anonymous sign-in → idToken used as Bearer.
 * Catalogue: /explore returns a flat JSON array of shows.
 * Video: BytePlus VOD — the API returns fetchedVideoModel with stream URLs.
 *
 * The "loophole": the API returns video data for ALL episodes including
 * locked ones. The lock is enforced client-side only. This extension
 * ignores the locked flag and parses stream URLs from fetchedVideoModel.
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
     * Full auth flow matching the actual app:
     * 1. Firebase anonymous sign-in → get idToken + uid
     * 2. POST /user/create with idToken to register and get app token
     * 3. POST /user/generate-token as fallback
     * 4. If both fail, use Firebase idToken directly as Bearer
     */
    private suspend fun authenticate() {
        if (bearerToken != null) return
        if (deviceId == null) deviceId = UUID.randomUUID().toString()
        dbg("Auth: starting Firebase anonymous sign-in")

        // Step 1: Firebase anonymous sign-in
        val fbBody = """{"returnSecureToken":true}"""
        val fbUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$firebaseApiKey"
        val fbResp = app.post(fbUrl,
            requestBody = fbBody.toRequestBody("application/json".toMediaType()),
            headers = mapOf("Content-Type" to "application/json")).text
        val fbJson = JSONObject(fbResp)
        val idToken = fbJson.optString("idToken")
        val refreshToken = fbJson.optString("refreshToken")
        val uid = fbJson.optString("localId")
        dbg("Auth: Firebase uid=$uid idToken=${idToken.take(20)}...")

        if (idToken.isBlank()) {
            dbg("Auth: Firebase returned no idToken: $fbResp")
            throw ErrorLoadingException("Dashreels: Firebase auth failed")
        }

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
            // Try to extract app token from response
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

    /** Build the explore POST body to fetch all published shows */
    private fun exploreBody(count: Int = 1000): String {
        return """{"genreList":[],"types":[],"metadataList":[],"creators":[],"categories":[],"states":["PUBLISHED"],"sortByEditorScore":true,"sortByEditorScoreDesc":true,"sortByCreatedAt":false,"editorScoreGreaterThan":-10000,"count":$count,"offset":0}"""
    }

    // ---------------------------------------------------------------- catalogue

    override val mainPage = mainPageOf(
        "explore" to "Explore",
    )

    /**
     * Parse a show from the API's JSON format.
     * Fields: id, name, description, thumbnailUrl, genres[], tropes[], tags[],
     * metadata[{type, value}] (THUMBNAIL_4X5, LANGUAGE, SHOW_RUNTIME, etc.)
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

        // Thumbnail: try thumbnailUrl first, then metadata THUMBNAIL_4X5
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
        // Try as flat JSON array first
        try {
            val arr = JSONArray(resp)
            dbg("Parsed ${arr.length()} shows from JSON array")
            for (i in 0 until arr.length()) {
                val show = arr.optJSONObject(i) ?: continue
                parseShowFromJson(show)?.let { items.add(it) }
            }
            return items
        } catch (_: Throwable) {}
        // Try as JSON object with nested data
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

        // 1. Search with wildcard to get all shows (web search endpoint)
        try {
            val searchBody = JSONObject().apply {
                put("showClassifiers", """{"count":50,"offset":0}""")
                put("query", "*")
                put("page", 0)
                put("pageSize", 50)
            }.toString()
            val resp = apiPost("/reels/api/v2/shows/search", searchBody)
            val shows = parseShowsFromResponse(resp)
            dbg("Search '*' returned ${shows.size} shows")
            all.addAll(shows)
        } catch (e: Throwable) {
            dbg("Search '*' failed: ${e.message}")
        }

        // 2. GET explore (supplementary)
        try {
            val resp = apiGet("/reels/api/v2/shows/explore")
            val existingIds = all.map { it.url.substringAfterLast("/show/") }.toHashSet()
            val shows = parseShowsFromResponse(resp).filter { existingIds.add(it.url.substringAfterLast("/show/")) }
            dbg("Explore returned ${shows.size} new shows")
            all.addAll(shows)
        } catch (e: Throwable) {
            dbg("Explore failed: ${e.message}")
        }

        // 2. Web home endpoint — returns {"tabs":[{"sections":[{"shows":[...]}]}]}
        try {
            val homeResp = apiGet("/reels/api/v2/home?loadAllTabs=true&invalidateCache=false")
            val homeJson = JSONObject(homeResp)
            val existingIds = all.map { it.url.substringAfterLast("/show/") }.toHashSet()
            var totalFound = 0
            var added = 0

            // Try top-level "shows" first (old format)
            homeJson.optJSONArray("shows")?.let { homeShows ->
                for (i in 0 until homeShows.length()) {
                    val show = homeShows.optJSONObject(i) ?: continue
                    totalFound++
                    val id = show.optString("id").ifBlank { continue }
                    if (id !in existingIds) {
                        parseShowFromJson(show)?.let { all.add(it); added++ }
                        existingIds.add(id)
                    }
                }
            }

            // Parse tabs → sections → shows (current format)
            val tabs = homeJson.optJSONArray("tabs")
            if (tabs != null) {
                for (t in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(t) ?: continue
                    val sections = tab.optJSONArray("sections") ?: continue
                    for (s in 0 until sections.length()) {
                        val sec = sections.optJSONObject(s) ?: continue
                        val shows = sec.optJSONArray("shows") ?: continue
                        for (i in 0 until shows.length()) {
                            val show = shows.optJSONObject(i) ?: continue
                            totalFound++
                            val id = show.optString("id").ifBlank { continue }
                            if (id !in existingIds) {
                                parseShowFromJson(show)?.let { all.add(it); added++ }
                                existingIds.add(id)
                            }
                        }
                    }
                }
            }

            dbg("Web home returned $totalFound shows ($added new)")
        } catch (e: Throwable) {
            dbg("Web home failed: ${e.message}")
        }

        // 3. Fallback: HOME_PAGE_V2 (mobile layout) — get entityIds for any remaining
        try {
            val homeResp = apiGet("/reels/api/v1/layout/HOME_PAGE_V2")
            val homeJson = JSONObject(homeResp)
            val sections = homeJson.optJSONArray("layoutSubSections")
            if (sections != null) {
                val existingIds = all.map { it.url.substringAfterLast("/show/") }.toHashSet()
                val missingIds = mutableListOf<String>()
                for (i in 0 until sections.length()) {
                    val sec = sections.optJSONObject(i) ?: continue
                    val ids = sec.optJSONArray("entityIds") ?: continue
                    for (j in 0 until ids.length()) {
                        val id = ids.optString(j).ifBlank { null } ?: continue
                        if (id !in existingIds) {
                            missingIds.add(id)
                            existingIds.add(id)
                        }
                    }
                }
                dbg("HOME_PAGE_V2: found ${missingIds.size} show IDs not in explore")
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

        // Deduplicate by url
        val seen = HashSet<String>()
        return all.filter { seen.add(it.url) }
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

        // 1. Server-side search (web API)
        try {
            val searchBody = JSONObject().apply {
                put("showClassifiers", """{"count":50,"offset":0}""")
                put("query", query.ifBlank { "*" })
                put("page", 0)
                put("pageSize", 50)
            }.toString()
            val resp = apiPost("/reels/api/v2/shows/search", searchBody)
            val results = parseShowsFromResponse(resp)
            dbg("Server search for '$query' returned ${results.size} shows")
            for (r in results) { if (seen.add(r.url)) merged.add(r) }
        } catch (e: Throwable) {
            dbg("Server search failed: ${e.message}")
        }

        // 2. Also search the full home catalogue (has all languages)
        try {
            val homeResp = apiGet("/reels/api/v2/home?loadAllTabs=true&invalidateCache=false")
            val homeJson = JSONObject(homeResp)
            var homeMatches = 0
            var totalScanned = 0

            fun scanShow(show: JSONObject) {
                totalScanned++
                val name = show.optString("name").ifBlank { return }
                if (name.lowercase().contains(lq)) {
                    parseShowFromJson(show)?.let {
                        if (seen.add(it.url)) { merged.add(it); homeMatches++ }
                    }
                }
            }

            // Top-level shows (old format)
            homeJson.optJSONArray("shows")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { scanShow(it) }
                }
            }
            // tabs → sections → shows (current format)
            homeJson.optJSONArray("tabs")?.let { tabs ->
                for (t in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(t) ?: continue
                    val sections = tab.optJSONArray("sections") ?: continue
                    for (s in 0 until sections.length()) {
                        val sec = sections.optJSONObject(s) ?: continue
                        val shows = sec.optJSONArray("shows") ?: continue
                        for (i in 0 until shows.length()) {
                            shows.optJSONObject(i)?.let { scanShow(it) }
                        }
                    }
                }
            }
            dbg("Home catalogue added $homeMatches new matches for '$query' (from $totalScanned shows)")
        } catch (e: Throwable) {
            dbg("Home catalogue search failed: ${e.message}")
        }

        // 3. Also check explore + HOME_PAGE_V2 for any remaining
        try {
            val items = fetchAllShows()
            for (item in items) {
                if (item.name.lowercase().contains(lq) && seen.add(item.url)) {
                    merged.add(item)
                }
            }
        } catch (_: Throwable) {}

        dbg("Total search results for '$query': ${merged.size}")
        return merged.ifEmpty {
            // If nothing matched, return everything from catalogue
            fetchAllShows()
        }
    }

    // ---------------------------------------------------------------- show details

    private val showMetaCache = HashMap<String, JSONObject>()

    /** Show-level metadata (name, description, poster, genres...) from the explore catalogue. */
    private suspend fun showMeta(showId: String): JSONObject? {
        showMetaCache[showId]?.let { return it }
        if (showMetaCache.isEmpty()) {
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

        // The response could be a single JSON object or wrapped
        val json = try { JSONObject(resp) } catch (_: Throwable) {
            dbg("Show response is not a JSON object, trying array")
            // Maybe it's an array of reels directly
            try {
                val arr = JSONArray(resp)
                dbg("Show response is array of ${arr.length()} items")
                // Build a minimal response
                return buildLoadResponseFromReelArray(arr, showId, url)
            } catch (_: Throwable) {
                throw ErrorLoadingException("Dashreels: could not parse show response")
            }
        }

        dbg("Show response top-level keys: ${json.keys().asSequence().toList()}")

        // Find the show metadata — could be at different nesting levels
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

        // Find poster from multiple sources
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

        // Parse episodes/reels — try every possible location
        val episodes = mutableListOf<Episode>()
        val reels = findReelsArray(json)

        if (reels != null) {
            dbg("Found ${reels.length()} reels")
            for (i in 0 until reels.length()) {
                val reel = reels.optJSONObject(i) ?: continue
                addEpisodeFromReel(reel, showId, poster, i, episodes)
            }
        } else {
            dbg("No reels array found in show response, logging all keys recursively")
            logJsonStructure(json, "root", 0)
        }

        // If no reels found, try the /shows/next endpoint
        if (episodes.isEmpty()) {
            dbg("No reels in show response, trying /shows/next/$showId")
            try {
                val nextResp = apiGet("/reels/api/v1/shows/next/$showId")
                val nextReels = findReelsInResponse(nextResp)
                if (nextReels != null) {
                    dbg("Found ${nextReels.length()} reels from next endpoint")
                    for (i in 0 until nextReels.length()) {
                        val reel = nextReels.optJSONObject(i) ?: continue
                        addEpisodeFromReel(reel, showId, poster, i, episodes)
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
        showData.optJSONArray("tropes")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).ifBlank { null }?.let { tags.add(it) }
            }
        }
        // Language from metadata
        showData.optJSONArray("metadata")?.let { md ->
            for (i in 0 until md.length()) {
                val m = md.optJSONObject(i) ?: continue
                if (m.optString("type") == "LANGUAGE") {
                    m.optString("value").ifBlank { null }?.let { tags.add(it) }
                }
            }
        }
        tagsOf(meta).forEach { if (it !in tags) tags.add(it) }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.ifEmpty { null }
            this.year = yearOf(meta)
        }
    }

    /** Search for a reels/episodes JSON array anywhere in the response object */
    private fun findReelsArray(json: JSONObject): JSONArray? {
        // Direct keys
        for (key in listOf("reels", "episodes", "data", "items")) {
            json.optJSONArray(key)?.let { arr ->
                if (arr.length() > 0 && arr.optJSONObject(0) != null) {
                    // Check it looks like reels (has reelId, id, sequence, etc.)
                    val first = arr.optJSONObject(0)!!
                    if (first.has("reelId") || first.has("reelSequence") ||
                        first.has("videoId") || first.has("fetchedVideoModel") ||
                        first.has("locked") || first.has("lockData")) {
                        return arr
                    }
                }
            }
        }
        // Nested in data object
        json.optJSONObject("data")?.let { data ->
            for (key in listOf("reels", "episodes", "items")) {
                data.optJSONArray(key)?.let { return it }
            }
            // data.show.reels
            data.optJSONObject("show")?.let { show ->
                for (key in listOf("reels", "episodes")) {
                    show.optJSONArray(key)?.let { return it }
                }
            }
        }
        // show.reels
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
            try {
                findReelsArray(JSONObject(resp))
            } catch (_: Throwable) { null }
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
        val thumb = reel.optString("thumbnail").ifBlank {
            reel.optString("thumbnailUrl").ifBlank { fallbackPoster }
        }

        // Store the entire reel JSON as episode data for playback
        val epData = JSONObject().apply {
            put("showId", showId)
            put("reelId", reelId)
            put("seq", seq)
            put("reel", reel)
        }.toString()

        dbg("Reel $seq: id=$reelId locked=$locked " +
            "keys=${reel.keys().asSequence().toList().joinToString(",")}")

        episodes.add(newEpisode(epData) {
            this.name = "Episode $seq" + if (locked) " 🔓" else ""
            this.season = 1
            this.episode = seq
            this.posterUrl = thumb
        })
    }

    /** Log JSON structure recursively for debugging unknown responses */
    private fun logJsonStructure(obj: JSONObject, prefix: String, depth: Int) {
        if (depth > 3) return
        obj.keys().forEach { key ->
            val v = obj.opt(key)
            when (v) {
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
     * Tries multiple known field paths for the CDN URLs.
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
            dbg("fetchedVideoModel is not valid JSON, trying as nested string")
            // Sometimes it's double-encoded
            try {
                JSONObject(modelJson.replace("\\\"", "\"").replace("\\\\", "\\"))
            } catch (_: Throwable) {
                dbg("fetchedVideoModel parse failed completely")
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

                // All known URL field names
                for (key in listOf("MainUrl", "MainPlayUrl", "mainUrl", "mainPlayUrl",
                    "BackupUrl", "BackupPlayUrl", "backupUrl", "backupPlayUrl",
                    "playUrl", "url", "FileUrl", "fileUrl")) {
                    val url = item.optString(key).ifBlank { null }
                    if (url != null && url.startsWith("http")) {
                        val tag = if (key.contains("Backup", true)) "$label (backup)" else label
                        emitUrl(url, tag, quality)
                    }
                }

                // URLs in a nested array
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

        // Try every known nesting path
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
            if (arr != null && arr.length() > 0) {
                processVideoList(arr, "VOD")
            }
        }

        // Direct URL at top level
        for (key in listOf("playUrl", "url", "videoUrl", "streamUrl", "MainUrl", "mainUrl",
            "MainPlayUrl", "FileUrl")) {
            val url = model.optString(key).ifBlank { null }
            if (url != null && url.startsWith("http")) {
                emitUrl(url, "Direct")
            }
        }

        // If still nothing found, log the full structure
        if (count == 0) {
            dbg("No streams found in VideoModel, full structure:")
            logJsonStructure(model, "VM", 0)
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
            dbg("Episode data is not JSON: ${data.take(200)}")
            return false
        }

        val showId = epJson.optString("showId")
        val reelId = epJson.optString("reelId")
        val seq = epJson.optInt("seq", 0)
        val reel = epJson.optJSONObject("reel") ?: JSONObject()
        dbg("Playing show=$showId reel=$reelId seq=$seq")
        dbg("Reel keys: ${reel.keys().asSequence().toList()}")

        // Subtitles
        val subUrl = reel.optString("subtitleUrl").ifBlank { null }
        if (subUrl != null && subUrl.startsWith("http")) {
            val ext = subUrl.substringAfterLast(".").substringBefore("?").lowercase()
            val lang = "Hindi"
            subtitleCallback.invoke(SubtitleFile(lang, subUrl))
            dbg("Added subtitle: $lang -> $subUrl")
        }

        var found = 0

        // 1. Try fetchedVideoModel from the cached reel data
        val fetchedModel = reel.optString("fetchedVideoModel").ifBlank { null }
            ?: reel.optJSONObject("fetchedVideoModel")?.toString()
        if (fetchedModel != null) {
            dbg("Found fetchedVideoModel in cached reel data (${fetchedModel.length} chars)")
            found += extractStreamsFromVideoModel(fetchedModel, callback)
        }

        // 2. Try videoId + playAuth (BytePlus VOD)
        if (found == 0) {
            val videoId = reel.optString("videoId").ifBlank { null }
            val playAuth = reel.optString("playAuth").ifBlank { null }
            if (videoId != null) {
                dbg("Found videoId=$videoId playAuth=${playAuth?.take(30)}...")
                if (playAuth != null && (playAuth.startsWith("{") || playAuth.startsWith("ey"))) {
                    val decoded = if (playAuth.startsWith("ey")) {
                        try {
                            String(android.util.Base64.decode(playAuth,
                                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
                        } catch (_: Throwable) { playAuth }
                    } else playAuth
                    found += extractStreamsFromVideoModel(decoded, callback)
                }
            }
        }

        // 3. Try videoLinksMap (quality-keyed map like {"480p":"url","360p":"url"})
        if (found == 0) {
            val linksMap = reel.optJSONObject("videoLinksMap")
            if (linksMap != null) {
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

        // 4. Try direct URL fields on the reel itself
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

        // 5. Re-fetch the show to get fresh reel data
        if (found == 0 && showId.isNotBlank()) {
            dbg("Re-fetching show $showId for fresh stream URLs")
            try {
                val resp = apiGet("/reels/api/v1/reels/show/$showId")
                val reels = findReelsInResponse(resp)
                if (reels != null) {
                    for (i in 0 until reels.length()) {
                        val r = reels.optJSONObject(i) ?: continue
                        val rid = r.optString("reelId").ifBlank { r.optString("id") }
                        val rseq = r.optInt("reelSequence",
                            r.optInt("sequence", -1))
                        if (rid == reelId || rseq == seq) {
                            dbg("Found matching reel in re-fetch: id=$rid")
                            r.keys().forEach { key ->
                                dbg("  Reel.$key = ${r.opt(key)?.toString()?.take(200)}")
                            }

                            val fm = r.optString("fetchedVideoModel").ifBlank { null }
                                ?: r.optJSONObject("fetchedVideoModel")?.toString()
                            if (fm != null) found += extractStreamsFromVideoModel(fm, callback)

                            // Try videoLinksMap
                            if (found == 0) {
                                val lm = r.optJSONObject("videoLinksMap")
                                if (lm != null) {
                                    lm.keys().forEach { qk ->
                                        val u = lm.optString(qk).ifBlank { null }
                                        if (u != null && u.startsWith("http")) {
                                            val qi = qk.replace("p", "").toIntOrNull()
                                                ?: Qualities.Unknown.value
                                            callback.invoke(
                                                newExtractorLink("Dashreels", "Dashreels - $qk", u,
                                                    if (u.contains(".m3u8")) ExtractorLinkType.M3U8
                                                    else ExtractorLinkType.VIDEO) {
                                                    this.quality = qi
                                                    this.referer = ""
                                                }
                                            )
                                            found++
                                        }
                                    }
                                }
                            }

                            if (found == 0) {
                                for (key in listOf("videoUrl", "url", "playUrl", "streamUrl")) {
                                    val url = r.optString(key).ifBlank { null }
                                    if (url != null && url.startsWith("http")) {
                                        callback.invoke(
                                            newExtractorLink("Dashreels", "Dashreels - Direct", url,
                                                if (url.contains(".m3u8")) ExtractorLinkType.M3U8
                                                else ExtractorLinkType.VIDEO) {
                                                this.quality = Qualities.Unknown.value
                                                this.referer = ""
                                            }
                                        )
                                        found++
                                    }
                                }
                            }

                            if (found == 0) {
                                val vid = r.optString("videoId").ifBlank { null }
                                val pa = r.optString("playAuth").ifBlank { null }
                                if (vid != null && pa != null && (pa.startsWith("{") || pa.startsWith("ey"))) {
                                    val decoded = if (pa.startsWith("ey")) {
                                        try {
                                            String(android.util.Base64.decode(pa,
                                                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
                                        } catch (_: Throwable) { pa }
                                    } else pa
                                    found += extractStreamsFromVideoModel(decoded, callback)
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

        val isLocked = reel.optBoolean("locked", false) ||
            reel.optJSONObject("lockData")?.optBoolean("locked", false) == true

        val report = if (found > 0) "OK: $found link(s) for show=$showId ep=$seq"
            else if (isLocked) "FAILED: episode $seq is locked/premium (show=$showId)"
            else "FAILED: no streams found for show=$showId ep=$seq"
        dbg(report)
        DashreelsSettings.lastLinkReport = report

        if (found == 0) {
            val msg = if (isLocked) "Dashreels: episode $seq is locked (premium)"
                else "Dashreels: no streams found — check debug log"
            DashreelsSettings.toast(msg)
        }
        return found > 0
    }
}
