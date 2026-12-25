package com.watchuu.moviebox

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.watchuu.moviebox.MovieBoxSettings
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    @Volatile private var appHost: String = ""

    // Mutex prevents concurrent token bootstraps (fixes race condition / coroutine cancellation)
    private val tokenMutex = Mutex()

    // Cache tab-operating response so all mainPage categories share one API call
    @Volatile private var cachedSections: List<HomepageSection>? = null
    @Volatile private var cacheTime: Long = 0L
    private val cacheMutex = Mutex()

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

    // ================================================================ token bootstrap (synchronized)

    private suspend fun ensureToken(force: Boolean = false): String {
        tokenMutex.withLock {
            if (!force && token.isNotEmpty() && System.currentTimeMillis() - tokenAt < 3_600_000L)
                return token

            val hostCandidates = listOf("moviebox.ph", "moviebox.ng", "")
            for (hostVal in hostCandidates) {
                val q = if (hostVal.isNotEmpty()) listOf("host" to hostVal) else emptyList()
                log("Bootstrapping token via bottom-tab host=${hostVal.ifEmpty { "(none)" }}…")
                val r = try {
                    request(mainUrl, "$BFF/subject-api/bottom-tab", query = q,
                        accept = JSON_TYPE, auth = "")
                } catch (e: Exception) {
                    log("ERROR bottom-tab host=$hostVal: ${e.message}")
                    continue
                }

                if (r.code != 200) {
                    log("bottom-tab host=$hostVal → ${r.code}")
                    continue
                }

                val xUser = r.headers["X-User"] ?: r.headers["x-user"]
                if (!xUser.isNullOrBlank()) {
                    val t = try { JSONObject(xUser).optString("token", "") } catch (_: Exception) { "" }
                    if (t.isNotEmpty()) {
                        token = t
                        tokenAt = System.currentTimeMillis()
                        if (hostVal.isNotEmpty()) appHost = hostVal
                        log("Token acquired host=$hostVal: ${t.take(20)}…")
                    }
                }

                try {
                    val body = JSONObject(r.text)
                    val data = body.optJSONObject("data")
                    data?.optString("host")?.takeIf { it.isNotBlank() }?.let {
                        appHost = it
                        log("Discovered host: $appHost")
                    }
                } catch (_: Exception) {}

                if (token.isNotEmpty()) return token
            }

            log("ERROR: Failed to acquire token")
            return ""
        }
    }

    private suspend fun authed(block: suspend () -> Resp): Resp? {
        try { ensureToken() } catch (e: Exception) { log("ERROR ensureToken: ${e.message}") }
        var r = try { block() } catch (e: Exception) {
            log("ERROR authed: ${e.message}")
            return null
        }
        if (r.code == 401) {
            log("Got 401 → refresh token")
            try { ensureToken(force = true) } catch (e: Exception) { log("ERROR refresh: ${e.message}") }
            r = try { block() } catch (e: Exception) {
                log("ERROR retry: ${e.message}")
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
            log("ERROR: JSON parse: ${e.message} — ${r.text.take(300)}")
            return null
        }
        if (o.optInt("code", -1) != 0) {
            log("ERROR: API code=${o.optInt("code")} msg=${o.optString("msg")}")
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

    /** Deep recursive extraction of subjects from any JSON structure */
    private fun extractSubjects(d: JSONObject?): List<SearchResponse> {
        if (d == null) return emptyList()
        val out = mutableListOf<SearchResponse>()

        subjectOf(d)?.let { out.add(it) }

        val keys = listOf("items", "subjectList", "list", "results", "data", "subjects",
            "movies", "tvShows", "recommendList", "hotList", "genres", "rows", "sections",
            "genreTopList", "contentList", "operateRows", "searchResults")

        for (key in keys) {
            val arr = d.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                subjectOf(o)?.let { out.add(it) }
                for (inner in listOf("subjects", "subjectList", "items", "list", "contentList")) {
                    o.optJSONArray(inner)?.let { ia ->
                        for (j in 0 until ia.length()) {
                            val ij = ia.optJSONObject(j) ?: continue
                            subjectOf(ij)?.let { out.add(it) }
                            ij.optJSONObject("subject")?.let { subjectOf(it) }?.let { out.add(it) }
                        }
                    }
                }
                o.optJSONObject("subject")?.let { subjectOf(it) }?.let { out.add(it) }
                o.optJSONObject("subjectInfo")?.let { subjectOf(it) }?.let { out.add(it) }
            }
        }
        return out.distinctBy { it.url }
    }

    // ================================================================ homepage content

    private data class HomepageSection(val title: String, val items: List<SearchResponse>)

    /**
     * Fetch tab-operating (the ONLY content endpoint that works) and split
     * its items array into labelled sections + Movies / TV Shows filters.
     * Result is cached 5 min so all mainPage categories share one API call.
     */
    private suspend fun getHomepageSections(): List<HomepageSection> {
        cacheMutex.withLock {
            val cached = cachedSections
            if (cached != null && System.currentTimeMillis() - cacheTime < 300_000L) return cached

            log("Fetching tab-operating for homepage…")
            val r = authed {
                val q = if (appHost.isNotEmpty()) listOf("host" to appHost) else emptyList()
                request(mainUrl, "$BFF/tab-operating", query = q)
            }
            val d = data(r)
            if (d == null) {
                log("tab-operating returned null data")
                return emptyList()
            }

            val sections = mutableListOf<HomepageSection>()
            val allSubjects = mutableListOf<SearchResponse>()

            val items = d.optJSONArray("items")
            log("tab-operating items count: ${items?.length() ?: 0}")

            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val type = item.optString("type")
                    val sectionTitle = item.optString("title").trim()
                    val sectionItems = mutableListOf<SearchResponse>()

                    // Extract from subjects / subjectList / list arrays
                    for (k in listOf("subjects", "subjectList", "list")) {
                        item.optJSONArray(k)?.let { arr ->
                            for (j in 0 until arr.length()) {
                                val s = arr.optJSONObject(j) ?: continue
                                subjectOf(s)?.let { sectionItems.add(it) }
                                s.optJSONObject("subject")?.let { subjectOf(it) }?.let { sectionItems.add(it) }
                            }
                        }
                    }

                    // BANNER type: subjects inside banner object
                    if (type == "BANNER") {
                        item.optJSONObject("banner")?.let { banner ->
                            for (k in listOf("list", "banners", "items")) {
                                banner.optJSONArray(k)?.let { arr ->
                                    for (j in 0 until arr.length()) {
                                        val b = arr.optJSONObject(j) ?: continue
                                        subjectOf(b)?.let { sectionItems.add(it) }
                                        b.optJSONObject("subject")?.let { subjectOf(it) }?.let { sectionItems.add(it) }
                                    }
                                }
                            }
                        }
                    }

                    // Groups with nested subjects
                    item.optJSONArray("groups")?.let { groups ->
                        for (g in 0 until groups.length()) {
                            val group = groups.optJSONObject(g) ?: continue
                            for (k in listOf("subjects", "subjectList", "list", "items")) {
                                group.optJSONArray(k)?.let { arr ->
                                    for (j in 0 until arr.length()) {
                                        val s = arr.optJSONObject(j) ?: continue
                                        subjectOf(s)?.let { sectionItems.add(it) }
                                    }
                                }
                            }
                        }
                    }

                    val unique = sectionItems.distinctBy { it.url }
                    if (unique.isNotEmpty()) {
                        val name = sectionTitle.ifBlank {
                            if (type == "BANNER") "Featured" else "Section ${sections.size + 1}"
                        }
                        sections.add(HomepageSection(name, unique))
                        allSubjects.addAll(unique)
                    }
                }
            }

            // Also check top-level data keys
            for (k in listOf("subjects", "subjectList", "list", "recommendList", "hotList")) {
                d.optJSONArray(k)?.let { arr ->
                    val extra = mutableListOf<SearchResponse>()
                    for (i in 0 until arr.length()) {
                        val s = arr.optJSONObject(i) ?: continue
                        subjectOf(s)?.let { extra.add(it) }
                    }
                    val fresh = extra.distinctBy { it.url }
                        .filter { sub -> allSubjects.none { it.url == sub.url } }
                    if (fresh.isNotEmpty()) {
                        sections.add(HomepageSection("More", fresh))
                        allSubjects.addAll(fresh)
                    }
                }
            }

            // Build Movies / TV Shows filtered views
            val allUnique = allSubjects.distinctBy { it.url }
            val movies = allUnique.filter { it.type == TvType.Movie }
            val tvShows = allUnique.filter { it.type == TvType.TvSeries }

            val final = mutableListOf<HomepageSection>()
            final.addAll(sections)
            if (movies.size >= 2) final.add(HomepageSection("Movies", movies))
            if (tvShows.size >= 2) final.add(HomepageSection("TV Shows", tvShows))

            log("Homepage: ${final.size} sections, ${allUnique.size} unique subjects")
            cachedSections = final
            cacheTime = System.currentTimeMillis()
            return final
        }
    }

    // ================================================================ main page

    override val mainPage = mainPageOf(
        "featured" to "Featured",
        "movies" to "Movies",
        "tvshows" to "TV Shows",
        "all" to "All",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(HomePageList(request.name, emptyList()), false)

        val sections = getHomepageSections()

        val items = when (request.data) {
            "movies" -> sections.find { it.title == "Movies" }?.items ?: emptyList()
            "tvshows" -> sections.find { it.title == "TV Shows" }?.items ?: emptyList()
            "all" -> sections.flatMap { it.items }.distinctBy { it.url }
            else -> {
                // "featured" → original sections minus the filtered ones
                sections.filter { it.title != "Movies" && it.title != "TV Shows" }
                    .flatMap { it.items }.distinctBy { it.url }
            }
        }

        log("mainPage[${request.name}] → ${items.size} items")
        return newHomePageResponse(HomePageList(request.name, items), false)
    }

    // ================================================================ search

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()

        // ---- Approach 1: POST search/v2 (primary) ----
        log("Search '$query': POST search/v2")
        val body = JSONObject().put("page", 1).put("perPage", 30).put("keyword", query)
        if (appHost.isNotEmpty()) body.put("host", appHost)
        run {
            val r = authed {
                request(mainUrl, "$BFF/subject-api/search/v2",
                    accept = JSON_TYPE, contentType = "application/json; charset=utf-8",
                    body = body.toString())
            }
            val res = extractSubjects(data(r))
            if (res.isNotEmpty()) { log("Search: search/v2 → ${res.size}"); return res }
        }

        // ---- Approach 2: GET search ----
        log("Search '$query': GET search")
        run {
            val q = mutableListOf("keyword" to query, "page" to "1", "pageSize" to "30")
            if (appHost.isNotEmpty()) q.add("host" to appHost)
            val r = authed { request(mainUrl, "$BFF/subject-api/search", query = q) }
            val res = extractSubjects(data(r))
            if (res.isNotEmpty()) { log("Search: GET search → ${res.size}"); return res }
        }

        // ---- Approach 3: POST search/v2 without host ----
        log("Search '$query': POST search/v2 (no host)")
        run {
            val b = JSONObject().put("page", 1).put("perPage", 30).put("keyword", query)
            val r = authed {
                request(mainUrl, "$BFF/subject-api/search/v2",
                    accept = JSON_TYPE, contentType = "application/json; charset=utf-8",
                    body = b.toString())
            }
            val res = extractSubjects(data(r))
            if (res.isNotEmpty()) { log("Search: v2 no-host → ${res.size}"); return res }
        }

        // ---- Approach 4: wefeed-fm-bff prefix ----
        log("Search '$query': fm-bff search/v2")
        run {
            val r = authed {
                request(mainUrl, "/wefeed-fm-bff/subject-api/search/v2",
                    accept = JSON_TYPE, contentType = "application/json; charset=utf-8",
                    body = body.toString())
            }
            val res = extractSubjects(data(r))
            if (res.isNotEmpty()) { log("Search: fm-bff → ${res.size}"); return res }
        }

        // ---- Approach 5: search/v3 ----
        log("Search '$query': search/v3")
        run {
            val r = authed {
                request(mainUrl, "$BFF/subject-api/search/v3",
                    accept = JSON_TYPE, contentType = "application/json; charset=utf-8",
                    body = body.toString())
            }
            val res = extractSubjects(data(r))
            if (res.isNotEmpty()) { log("Search: v3 → ${res.size}"); return res }
        }

        // ---- Approach 6: local filter from cached homepage ----
        log("Search '$query': local filter fallback")
        val lq = query.lowercase()
        val filtered = getHomepageSections()
            .flatMap { it.items }.distinctBy { it.url }
            .filter { it.name.lowercase().contains(lq) }
        log("Search: local → ${filtered.size}")
        return filtered
    }

    // ================================================================ load (details)

    override suspend fun load(url: String): LoadResponse {
        val linkData = parseJson<LinkData>(url)
        val q = mutableListOf<Pair<String, String>>("subjectId" to linkData.id)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        val r = authed { request(mainUrl, "$BFF/subject-api/get", query = q) }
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
                actors.add(ActorData(Actor(n, img?.takeIf { it.startsWith("http") }),
                    roleString = role.takeIf { it.isNotBlank() }))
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

        // Step 1: season-info/v2
        val r = authed { request(mainUrl, "$BFF/subject-api/season-info/v2", query = q) }
        val d = data(r)
        val seasons = d?.optJSONArray("seasons") ?: d?.optJSONArray("list") ?: d?.optJSONArray("items")

        log("fetchEpisodes($subjectId): seasons=${seasons?.length() ?: 0} keys=${d?.keys()?.asSequence()?.toList()}")

        if (seasons != null) {
            for (s in 0 until seasons.length()) {
                val sObj = seasons.optJSONObject(s) ?: continue
                val sNum = sObj.optInt("se", sObj.optInt("seasonNumber", sObj.optInt("season", s + 1)))
                val maxEp = sObj.optInt("maxEp", 0)

                // Try nested episode arrays
                val epArr = sObj.optJSONArray("episodes")
                    ?: sObj.optJSONArray("list")
                    ?: sObj.optJSONArray("items")
                    ?: sObj.optJSONArray("episodeList")

                if (epArr != null && epArr.length() > 0) {
                    for (e in 0 until epArr.length()) {
                        val eObj = epArr.optJSONObject(e) ?: continue
                        val eNum = eObj.optInt("ep", eObj.optInt("episodeNumber",
                            eObj.optInt("episode", eObj.optInt("index", e + 1))))
                        val eTitle = eObj.optString("name").ifBlank { eObj.optString("title") }
                        val thumb = eObj.optJSONObject("cover")?.optString("url")

                        episodes.add(newEpisode(EpisodeData(subjectId, sNum, eNum).toJson()) {
                            this.name = eTitle.ifBlank { "Episode $eNum" }
                            this.season = sNum
                            this.episode = eNum
                            this.posterUrl = thumb?.takeIf { it.startsWith("http") }
                        })
                    }
                } else if (maxEp > 0) {
                    // season-info gave maxEp but no episode list → generate entries
                    log("Generating $maxEp episodes for S$sNum from maxEp")
                    for (ep in 1..maxEp) {
                        episodes.add(newEpisode(EpisodeData(subjectId, sNum, ep).toJson()) {
                            this.name = "Episode $ep"
                            this.season = sNum
                            this.episode = ep
                        })
                    }
                }
            }
        }

        // Fallback: resource/v2
        if (episodes.isEmpty()) {
            log("No season-info episodes, trying resource/v2")
            val rr = authed { request(mainUrl, "$BFF/subject-api/resource/v2", query = q) }
            val rd = data(rr)
            (rd?.optJSONArray("list") ?: rd?.optJSONArray("resources") ?: rd?.optJSONArray("items"))?.let { arr ->
                for (i in 0 until arr.length()) {
                    val res = arr.optJSONObject(i) ?: continue
                    val eNum = res.optInt("ep", res.optInt("episode", res.optInt("index", i + 1)))
                    val season = res.optInt("se", res.optInt("season", 1))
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
                        query = listOf(
                            "subjectId" to epData.subjectId,
                            "se" to epData.se.toString(),
                            "ep" to epData.ep.toString()))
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

        loadSubtitles(epData, subtitleCallback)
        log("loadLinks(${epData.subjectId} S${epData.se}E${epData.ep}) found=$found")
        return found
    }

    private suspend fun loadSubtitles(epData: EpisodeData, callback: (SubtitleFile) -> Unit) {
        val q = mutableListOf<Pair<String, String>>("subjectId" to epData.subjectId)
        if (appHost.isNotEmpty()) q.add("host" to appHost)

        try {
            val r = authed { request(mainUrl, "$BFF/subject-api/get-stream-captions", query = q) }
            val d = data(r)
            for (c in d?.optJSONArray("extCaptions").objs() + d?.optJSONArray("captions").objs() + d?.optJSONArray("list").objs()) {
                val url = c.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = c.optString("lanName").ifBlank { c.optString("language").ifBlank { c.optString("lan").ifBlank { "Unknown" } } }
                callback(SubtitleFile(lang, url))
            }
        } catch (e: Exception) { log("ERROR stream-captions: ${e.message}") }

        try {
            val r = authed { request(mainUrl, "$BFF/subject-api/get-ext-captions", query = q) }
            val d = data(r)
            for (c in d?.optJSONArray("list").objs() + d?.optJSONArray("captions").objs()) {
                val url = c.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = c.optString("lanName").ifBlank { c.optString("language").ifBlank { "Unknown" } }
                callback(SubtitleFile("$lang (Ext)", url))
            }
        } catch (e: Exception) { log("ERROR ext-captions: ${e.message}") }
    }
}
