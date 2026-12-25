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
    @Volatile private var appHost: String = ""  // discovered from bottom-tab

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

    /**
     * Bootstrap: calls bottom-tab (the ONLY endpoint confirmed working).
     * Extracts bearer token from X-User header AND parses the response
     * to discover the host value and available tabs.
     */
    private suspend fun ensureToken(force: Boolean = false): String {
        if (!force && token.isNotEmpty() && System.currentTimeMillis() - tokenAt < 3_600_000L) return token

        // We try multiple host values — moviebox.ph worked for bottom-tab before
        val hostCandidates = listOf("moviebox.ph", "moviebox.ng", "")
        for (hostVal in hostCandidates) {
            val q = if (hostVal.isNotEmpty()) listOf("host" to hostVal) else emptyList()
            log("Bootstrapping token via bottom-tab with host=${hostVal.ifEmpty { "(none)" }}…")
            val r = try {
                request(mainUrl, "$BFF/subject-api/bottom-tab", query = q,
                    accept = JSON_TYPE, auth = "")
            } catch (e: Exception) {
                log("ERROR bottom-tab with host=$hostVal: ${e.message}")
                continue
            }

            if (r.code != 200) {
                log("bottom-tab host=$hostVal returned ${r.code}")
                continue
            }

            // Extract token
            val xUser = r.headers["X-User"] ?: r.headers["x-user"]
            log("X-User header: ${xUser?.take(200)}")
            if (!xUser.isNullOrBlank()) {
                val t = try { JSONObject(xUser).optString("token", "") } catch (_: Exception) { "" }
                if (t.isNotEmpty()) {
                    token = t
                    tokenAt = System.currentTimeMillis()
                    if (hostVal.isNotEmpty()) appHost = hostVal
                    log("Token acquired with host=$hostVal: ${t.take(20)}…")
                }
            }

            // Parse bottom-tab response to understand the tab structure
            try {
                val body = JSONObject(r.text)
                val data = body.optJSONObject("data")
                log("bottom-tab data keys: ${data?.keys()?.asSequence()?.toList()}")

                // Look for host info in the response
                val respHost = data?.optString("host")?.takeIf { it.isNotBlank() }
                if (respHost != null) {
                    appHost = respHost
                    log("Discovered host from bottom-tab: $appHost")
                }

                // Log all tabs for debugging
                val tabs = data?.optJSONArray("bottomTabs")
                    ?: data?.optJSONArray("tabs")
                    ?: data?.optJSONArray("list")
                    ?: data?.optJSONArray("items")
                if (tabs != null) {
                    log("bottom-tab has ${tabs.length()} tabs")
                    for (i in 0 until tabs.length()) {
                        val tab = tabs.optJSONObject(i) ?: continue
                        log("  Tab $i: ${tab.toString().take(300)}")
                    }
                } else {
                    // Maybe the data itself is at top level
                    log("bottom-tab response (no tabs array): ${data?.toString()?.take(500)}")
                }
            } catch (e: Exception) {
                log("ERROR parsing bottom-tab body: ${e.message}")
            }

            if (token.isNotEmpty()) return token
        }

        log("ERROR: Failed to acquire token from any host candidate")
        return ""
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
        val id = o.optString("subjectId").takeIf { it.isNotBlank() && it != "null" }
            ?: o.optString("id").takeIf { it.isNotBlank() && it != "null" }
            ?: return null
        val cover = o.optJSONObject("cover")?.optString("url")?.takeIf { it.startsWith("http") }
            ?: o.optString("coverUrl")?.takeIf { it.startsWith("http") }
            ?: o.optString("poster")?.takeIf { it.startsWith("http") }
        val title = o.optString("title").trim()
            .ifBlank { o.optString("name").trim() }
            .ifBlank { "Untitled" }
        val subjectType = o.optInt("subjectType", o.optInt("type", 1))
        val year = o.optString("releaseDate").take(4).toIntOrNull()
            ?: o.optString("year").toIntOrNull()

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

    /**
     * Deep recursive extraction — subjects may be nested several levels deep
     * in the API response with varying key names.
     */
    private fun parseSubjects(d: JSONObject?): List<SearchResponse> {
        if (d == null) {
            log("parseSubjects: data is NULL")
            return emptyList()
        }
        log("parseSubjects: keys=${d.keys().asSequence().toList()}")
        val out = mutableListOf<SearchResponse>()

        // First try directly on d
        subjectOf(d)?.let { out.add(it) }

        // Then try common array keys
        val arrayKeys = listOf("items", "subjectList", "list", "results", "data", "subjects",
            "movies", "tvShows", "recommendList", "hotList", "genres", "rows", "sections",
            "genreTopList", "contentList", "operateRows")

        for (key in arrayKeys) {
            val arr = d.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue

                // Try this object directly as a subject
                subjectOf(o)?.let { out.add(it) }

                // Look for nested subject arrays inside each item
                for (innerKey in listOf("subjects", "subjectList", "items", "list",
                    "contentList", "recommendList")) {
                    o.optJSONArray(innerKey)?.let { innerArr ->
                        for (j in 0 until innerArr.length()) {
                            val inner = innerArr.optJSONObject(j) ?: continue
                            subjectOf(inner)?.let { out.add(it) }
                            // One more level deep for grouped results
                            inner.optJSONObject("subject")?.let { subjectOf(it) }?.let { out.add(it) }
                        }
                    }
                }

                // Sometimes subject is a nested object
                o.optJSONObject("subject")?.let { subjectOf(it) }?.let { out.add(it) }
                o.optJSONObject("subjectInfo")?.let { subjectOf(it) }?.let { out.add(it) }
            }
        }

        log("parseSubjects: found ${out.size} subjects")
        return out.distinctBy { it.url }
    }

    // ================================================================ host parameter helpers

    /** Build query params, optionally including host if we have one */
    private fun withHost(vararg pairs: Pair<String, String>): List<Pair<String, String>> {
        val q = pairs.toMutableList()
        if (appHost.isNotEmpty()) q.add("host" to appHost)
        return q
    }

    // ================================================================ main page

    override val mainPage = mainPageOf(
        "genre-top" to "Popular",
        "genre-top-movie" to "Movies",
        "genre-top-tv" to "TV Shows",
        "tab-operating" to "Featured",
        "filter-movie" to "All Movies",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when (request.data) {
            "genre-top" -> fetchGenreTop(null, page)
            "genre-top-movie" -> fetchGenreTop("MOVIE", page)
            "genre-top-tv" -> fetchGenreTop("TVSHOW", page)
            "tab-operating" -> fetchTabOperating(page)
            "filter-movie" -> fetchFilterItems("MOVIE", page)
            else -> emptyList()
        }
        log("mainPage[${request.data}] page=$page → ${items.size} items")
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 10
        )
    }

    /**
     * genre-top: found in APK as the endpoint that populates home top-tab content.
     * Tries both wefeed-mobile-bff and wefeed-fm-bff prefixes.
     */
    private suspend fun fetchGenreTop(category: String?, page: Int): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val q = mutableListOf<Pair<String, String>>()
        q.add("page" to page.toString())
        q.add("pageSize" to "20")
        if (category != null) q.add("category" to category)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        // Try multiple BFF prefixes — the APK references both
        val bffPrefixes = listOf(BFF, "/wefeed-fm-bff")
        for (bff in bffPrefixes) {
            val path = "$bff/subject-api/genre-top"
            log("Trying genre-top at $path")
            val r = authed { request(mainUrl, path, query = q) }
            val d = data(r)
            if (d != null) {
                results.addAll(parseSubjects(d))
                if (results.isNotEmpty()) {
                    log("genre-top SUCCESS at $path: ${results.size} items")
                    return results
                }
            }
        }

        // Fallback: try trending/v2 without host param, then with discovered host
        log("genre-top failed, trying trending/v2")
        for (hostVal in listOfNotNull(null, appHost.takeIf { it.isNotEmpty() }, "moviebox.ph")) {
            val tq = mutableListOf<Pair<String, String>>(
                "page" to page.toString(),
                "pageSize" to "20"
            )
            if (hostVal != null) tq.add("host" to hostVal)
            val path = "$BFF/subject-api/trending/v2"
            log("Trying $path host=${hostVal ?: "(none)"}")
            val r = authed { request(mainUrl, path, query = tq) }
            if (r != null && r.code == 200) {
                val d = data(r)
                if (d != null) {
                    results.addAll(parseSubjects(d))
                    if (results.isNotEmpty()) {
                        log("trending/v2 SUCCESS with host=$hostVal: ${results.size} items")
                        return results
                    }
                }
            }
        }

        // Last resort: try list endpoint
        if (category != null) {
            log("trending failed, trying list endpoint")
            for (hostVal in listOfNotNull(null, appHost.takeIf { it.isNotEmpty() })) {
                val lq = mutableListOf<Pair<String, String>>(
                    "category" to category,
                    "page" to page.toString(),
                    "pageSize" to "20"
                )
                if (hostVal != null) lq.add("host" to hostVal)
                val path = "$BFF/subject-api/list"
                log("Trying $path host=${hostVal ?: "(none)"}")
                val r = authed { request(mainUrl, path, query = lq) }
                if (r != null && r.code == 200) {
                    val d = data(r)
                    if (d != null) {
                        results.addAll(parseSubjects(d))
                        if (results.isNotEmpty()) return results
                    }
                }
            }
        }

        return results
    }

    /**
     * tab-operating: found in APK — returns curated homepage rows.
     */
    private suspend fun fetchTabOperating(page: Int): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val q = mutableListOf<Pair<String, String>>(
            "page" to page.toString(),
            "pageSize" to "20"
        )
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        // Try tab-operating endpoint
        log("Trying tab-operating")
        val r = authed { request(mainUrl, "$BFF/tab-operating", query = q) }
        val d = data(r)
        if (d != null) {
            results.addAll(parseSubjects(d))
            if (results.isNotEmpty()) return results
        }

        // Try tab-operating-page
        log("Trying tab-operating-page")
        val r2 = authed { request(mainUrl, "$BFF/tab-operating-page", query = q) }
        val d2 = data(r2)
        if (d2 != null) {
            results.addAll(parseSubjects(d2))
            if (results.isNotEmpty()) return results
        }

        // Try ugc/operating/tab-operating
        log("Trying ugc/operating/tab-operating")
        val r3 = authed { request(mainUrl, "$BFF/ugc/operating/tab-operating", query = q) }
        val d3 = data(r3)
        if (d3 != null) {
            results.addAll(parseSubjects(d3))
        }

        return results
    }

    /**
     * filter-items: found in APK — returns filterable category listings.
     */
    private suspend fun fetchFilterItems(category: String, page: Int): List<SearchResponse> {
        val q = mutableListOf<Pair<String, String>>(
            "category" to category,
            "page" to page.toString(),
            "pageSize" to "20"
        )
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        log("Trying filter-items for $category")
        val r = authed { request(mainUrl, "$BFF/subject-api/filter-items", query = q) }
        val d = data(r)
        return if (d != null) parseSubjects(d) else emptyList()
    }

    // ================================================================ search

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        // Try POST with JSON body first (from APK — search/v2 is POST)
        val body = JSONObject()
            .put("page", 1)
            .put("perPage", 30)
            .put("keyword", query)
        if (appHost.isNotEmpty()) body.put("host", appHost)

        val r = authed {
            request(mainUrl, "$BFF/subject-api/search/v2",
                accept = JSON_TYPE, contentType = "application/json; charset=utf-8",
                body = body.toString())
        }
        val results = parseSubjects(data(r))
        if (results.isNotEmpty()) return results

        // Fallback: GET search with query param
        log("search/v2 POST failed, trying GET search")
        val q = mutableListOf<Pair<String, String>>(
            "keyword" to query,
            "page" to "1",
            "pageSize" to "30"
        )
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        val r2 = authed {
            request(mainUrl, "$BFF/subject-api/search", query = q)
        }
        return parseSubjects(data(r2))
    }

    // ================================================================ load (details)

    override suspend fun load(url: String): LoadResponse {
        val linkData = parseJson<LinkData>(url)
        val q = mutableListOf<Pair<String, String>>("subjectId" to linkData.id)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        val r = authed {
            request(mainUrl, "$BFF/subject-api/get", query = q)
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
        val q = mutableListOf<Pair<String, String>>("subjectId" to subjectId)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        val r = authed {
            request(mainUrl, "$BFF/subject-api/season-info/v2", query = q)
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
                request(mainUrl, "$BFF/subject-api/resource/v2", query = q)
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

        val q = mutableListOf(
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
        val q = mutableListOf<Pair<String, String>>("subjectId" to epData.subjectId)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        try {
            val r = authed {
                request(mainUrl, "$BFF/subject-api/get-stream-captions", query = q)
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
                request(mainUrl, "$BFF/subject-api/get-ext-captions", query = q)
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
