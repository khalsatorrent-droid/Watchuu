package com.watchuu.cinetv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * CineTV (com.dramarush.shortin / filmin) - movies, TV shows, anime and Korean/Thai dramas.
 *
 * This mirrors the official app's request pipeline recovered from the APK:
 *  - API host: bootstrapped from https://filmin.h3x2.com/error.png (the response body IS the
 *    current API base) and refreshed from sys_conf.api_url returned by /api/public/init.
 *  - Headers: app_id=filmin, package_name, version=30000, device_id, cur_time, guest token and
 *    sign = MD5(3DES_decrypt("MxASAkl/yHTGg+/Tw1R7u96nGqkWsOZ2") + deviceId + cur_time).toUpperCase().
 *    The 3DES key is "dsawdf634eebGFHITR5UT9kS", IV "32456738" (DESede/CBC/PKCS5Padding).
 *  - Responses are AES-128-CBC (key "0123456789123456", IV "2015030120123456"), base64 encoded and
 *    optionally gzip compressed.
 *  - /api/vod/info_new needs a second body signature that the app normally obtains from its local
 *    native p2p proxy (http://127.0.0.1:port/control?msg=verify&device_id=...&ts=...). It is
 *    sign = MD5("Zox882LYjEn4Rqpa" + deviceId + vodId + cur_time).toUpperCase().
 *  - Stream URLs are CloudFront paths that must be signed with wsTime = hex(expiry) and
 *    wsSecret = md5("00b5f05c40b4f1d91dbc9b3fd8a059ef" + path + wsTime) (lowercase MD5).
 *
 * Premium: the modded APK patches dd.l0.W() to return a far-future VIP expiry (2556098785612)
 * and dd.l0.z() to always return true (ad-free). Both the VIP paywall and the free-preview
 * duration cap (vod_duration_free) are client-side, so the extension bypasses them the same way:
 * it plays the full stream, ad-free, with every available audio track.
 */
class CineTvProvider : MainAPI() {
    companion object {
        private const val TAG = "CineTV"
        private const val USER_AGENT = "okhttp/4.11.0"

        private const val BOOTSTRAP_URL = "https://filmin.h3x2.com/error.png"
        private const val FALLBACK_HOST = "https://filmin.ajfysu.com"

        private const val APP_ID = "filmin"
        private const val PACKAGE_NAME = "com.dramarush.shortin"
        private const val VERSION_CODE = "30000"
        private const val CHANNEL_CODE = "filmin_sh_1000"

        // Header seed encrypted with DESede/CBC/PKCS5Padding in the app.
        private const val SEED_ENCRYPTED = "MxASAkl/yHTGg+/Tw1R7u96nGqkWsOZ2"
        private const val SEED_DES_KEY = "dsawdf634eebGFHITR5UT9kS"
        private const val SEED_DES_IV = "32456738"
        private const val SEED_FALLBACK = "47Q8tBqO4YqrMHf4"

        // Body sign salt for /api/vod/info_new (normally returned by the app's native p2p proxy).
        private const val P2P_SALT = "Zox882LYjEn4Rqpa"

        // AES response encryption.
        private const val AES_KEY = "0123456789123456"
        private const val AES_IV = "2015030120123456"

        // CloudFront URL signing secret.
        private const val WS_SECRET = "00b5f05c40b4f1d91dbc9b3fd8a059ef"
        private const val WS_EXPIRY_SECONDS = 6 * 3600L

        private const val PAGE_SIZE = 20
        private const val HOST_TTL_MS = 12 * 60 * 1000L

        // The modded app's hard-coded VIP state (dd.l0.W() and dd.l0.z()).
        const val MOD_VIP_EXPIRY_MS = 2556098785612L
        const val MOD_AD_FREE = true
    }

    override var mainUrl = FALLBACK_HOST
    override var name = "CineTV"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "topic:8226" to "Recommend",
        "topic:7959" to "New Today",
        "topic:7746" to "Hot Chart",
        "topic:7745" to "New List",
        "topic:7821" to "New Korean Drama",
        "topic:8041" to "New Thai Series",
        "topic:7896" to "JioHotstar",
        "topic:7833" to "Zee5",
        "topic:7835" to "Apple TV+",
        "topic:7733" to "Marvel",
        "topic:7729" to "DC",
        "topic:7781" to "Popular Cartoon",
        "topic:7810" to "Zombie Series",
        "topic:8049" to "Top 100 Movies",
        "topic:8046" to "Top 100 Series",
        "screen:movies:latest" to "Latest Movies",
        "screen:movies:today" to "Top Movies Today",
        "screen:series:latest" to "Latest TV Shows",
        "screen:series:today" to "Top TV Shows Today",
    )

    @Volatile
    private var host: String = FALLBACK_HOST

    @Volatile
    private var hostAt: Long = 0L

    @Volatile
    private var token: String = ""

    @Volatile
    private var salt: String = ""

    private val sessionMutex = Mutex()

    // ---------------------------------------------------------------- logging

    private fun dbg(msg: String) {
        if (CineTvSettings.debugLog) {
            Log.d(TAG, msg)
            CineTvSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- crypto

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun md5Upper(value: String): String = md5(value).uppercase()

    /** DESede-decrypts the request seed exactly like the app's bootstrap code. */
    private fun requestSalt(): String {
        val cached = salt
        if (cached.isNotEmpty()) return cached
        val clear = try {
            val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(SEED_DES_KEY.toByteArray(Charsets.UTF_8), "DESede"),
                IvParameterSpec(SEED_DES_IV.toByteArray(Charsets.UTF_8))
            )
            String(cipher.doFinal(Base64.decode(SEED_ENCRYPTED, Base64.DEFAULT)), Charsets.UTF_8)
        } catch (e: Throwable) {
            dbg("3DES seed decrypt failed: ${e.message}; using recovered plaintext")
            SEED_FALLBACK
        }
        salt = clear
        dbg("request sign seed (3DES) = $clear")
        return clear
    }

    /** AES-128-CBC decrypts a response body, handling gzip-compressed plaintext. */
    private fun decryptResponse(body: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(AES_IV.toByteArray(Charsets.UTF_8))
        )
        var bytes = cipher.doFinal(Base64.decode(body, Base64.DEFAULT))
        if (bytes.size > 2 && (bytes[0].toInt() and 0xff) == 0x1f && (bytes[1].toInt() and 0xff) == 0x8b) {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                bytes = input.readBytes()
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    // ---------------------------------------------------------------- transport

    /** Resolves the current API host the same way the app's splash screen does (error.png body). */
    private suspend fun resolveHost(): String {
        val now = System.currentTimeMillis()
        if (hostAt > 0L && now - hostAt < HOST_TTL_MS) return host
        try {
            val body = app.get(
                BOOTSTRAP_URL,
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*"),
                timeout = 15_000L
            ).text.trim()
            if (body.startsWith("http://") || body.startsWith("https://")) {
                val fresh = body.trimEnd('/')
                if (fresh != host) dbg("bootstrap host from error.png -> $fresh")
                host = fresh
            } else {
                dbg("bootstrap error.png returned unexpected body: ${body.take(100)}")
            }
        } catch (e: Throwable) {
            dbg("bootstrap error.png failed: ${e.message}; keeping $host")
        }
        hostAt = System.currentTimeMillis()
        return host
    }

    /** Obtains (and caches) a guest token from /api/public/init and follows sys_conf.api_url. */
    private suspend fun ensureToken(force: Boolean = false): String {
        if (!force && token.isNotBlank()) return token
        return sessionMutex.withLock {
            if (!force && token.isNotBlank()) return@withLock token
            try {
                val res = doPost(
                    "/api/public/init",
                    mapOf("invited_by" to "", "is_install" to "1"),
                    null,
                    if (force) "" else token
                )
                val result = res.optJSONObject("result")
                val fresh = jstr(result?.optJSONObject("user_info"), "token")
                if (fresh.isNotBlank()) token = fresh
                val conf = result?.optJSONObject("sys_conf")
                val api = jstr(conf, "api_url").ifBlank { jstr(conf, "api_url2") }
                if (api.startsWith("http")) {
                    val h = api.trimEnd('/')
                    if (h != host) {
                        dbg("sys_conf api_url -> $h")
                        host = h
                        hostAt = System.currentTimeMillis()
                    }
                }
                dbg("guest init -> code=${res.optInt("code", -1)} token=${if (fresh.isNotBlank()) "ok(${fresh.length} chars)" else "missing"}")
            } catch (e: Throwable) {
                dbg("guest init failed: ${e.message}")
            }
            token
        }
    }

    private suspend fun doPost(
        path: String,
        form: Map<String, String>,
        jsonBody: JSONObject?,
        tok: String
    ): JSONObject {
        val base = resolveHost()
        val device = CineTvSettings.deviceId
        val ts = System.currentTimeMillis().toString()

        val headers = LinkedHashMap<String, String>()
        headers["androidid"] = device
        headers["app_id"] = APP_ID
        headers["app_language"] = "en"
        headers["channel_code"] = CHANNEL_CODE
        headers["cur_time"] = ts
        headers["device_id"] = device
        headers["en_al"] = "0"
        headers["gaid"] = ""
        headers["is_display"] = "GMT+05:30"
        headers["is_language"] = "en"
        headers["is_vvv"] = "0"
        headers["mob_mfr"] = "Google"
        headers["mobmodel"] = "Pixel 7"
        headers["package_name"] = PACKAGE_NAME
        headers["sign"] = md5Upper(requestSalt() + device + ts)
        headers["sys_platform"] = "2"
        headers["sysrelease"] = "13"
        headers["token"] = tok
        headers["version"] = VERSION_CODE
        headers["User-Agent"] = USER_AGENT
        headers["Accept-Encoding"] = "identity"

        val requestBody: RequestBody
        if (jsonBody != null) {
            headers["Content-Type"] = "application/json"
            requestBody = jsonBody.toString().toRequestBody("application/json".toMediaType())
            dbg("POST $path json=$jsonBody")
        } else {
            headers["Content-Type"] = "application/x-www-form-urlencoded"
            val builder = FormBody.Builder()
            form.forEach { (k, v) -> builder.add(k, v) }
            requestBody = builder.build()
            dbg("POST $path form=$form")
        }

        val url = base + path
        val text = try {
            app.post(url, headers = headers, requestBody = requestBody, timeout = 30_000L).text.trim()
        } catch (e: Throwable) {
            dbg("POST $path failed: ${e.message}")
            throw ErrorLoadingException("CineTV: ${e.message ?: "request failed"}")
        }
        if (text.isEmpty()) {
            dbg("POST $path -> empty response")
            throw ErrorLoadingException("CineTV: empty response")
        }
        val json = try {
            if (text.startsWith("{")) JSONObject(text) else JSONObject(decryptResponse(text))
        } catch (e: Throwable) {
            dbg("POST $path -> decode failed: ${e.message} body=${text.take(80)}")
            throw ErrorLoadingException("CineTV: bad response (${e.message})")
        }
        dbg("POST $path -> code=${json.optInt("code", -1)} message=${jstr(json, "message")} (${text.length} chars)")
        return json
    }

    /** Authenticated API call; refreshes the guest token once if the server rejects it. */
    private suspend fun apiPost(
        path: String,
        form: Map<String, String> = emptyMap(),
        jsonBody: JSONObject? = null
    ): JSONObject {
        var tok = ensureToken()
        var res = doPost(path, form, jsonBody, tok)
        var code = res.optInt("code", 10000)
        if (code != 10000) {
            val message = jstr(res, "message")
            val tokenProblem = code == 40001 || code == 401 ||
                message.contains("token", ignoreCase = true) ||
                message.contains("login", ignoreCase = true)
            if (tokenProblem && tok.isNotBlank()) {
                dbg("api $path rejected token (code=$code $message); refreshing guest session")
                tok = ensureToken(force = true)
                res = doPost(path, form, jsonBody, tok)
                code = res.optInt("code", 10000)
            }
        }
        if (code != 10000) dbg("api $path failed code=$code message=${jstr(res, "message")}")
        return res
    }

    // ---------------------------------------------------------------- json helpers

    private fun jstr(o: JSONObject?, key: String): String {
        if (o == null || !o.has(key) || o.isNull(key)) return ""
        return o.opt(key)?.toString()?.trim().orEmpty()
    }

    private fun searchResponseFrom(o: JSONObject?): SearchResponse? {
        if (o == null) return null
        val id = o.optLong("id", 0L)
        if (id <= 0L) return null
        val title = jstr(o, "vod_name").ifBlank { jstr(o, "vod_en") }.ifBlank { return null }
        val poster = jstr(o, "vod_pic").ifBlank { null }
        val year = jstr(o, "vod_year").toIntOrNull()
        val typePid = o.optInt("type_pid", 1)
        val url = "$mainUrl/vod/$id"
        return if (typePid == 1) {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun parseVodList(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = ArrayList<SearchResponse>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val sr = searchResponseFrom(arr.optJSONObject(i)) ?: continue
            if (seen.add(sr.url)) out.add(sr)
        }
        return out
    }

    private fun tagsOf(info: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        jstr(info, "vod_tag")
            .split("/", ",", "，", "|")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { out.add(it) }
        jstr(info, "audio_language_tag")
            .split(",", "/")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { out.add(it) }
        return out.toList().take(16)
    }

    private fun durationMinutes(text: String): Int? {
        val parts = text.trim().split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 60 + parts[1] + if (parts[2] > 0) 1 else 0
            2 -> parts[0] + if (parts[1] > 0) 1 else 0
            else -> null
        }
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        var items: List<SearchResponse> = emptyList()
        var hasNext = false
        try {
            when {
                data.startsWith("topic:") -> {
                    val topicId = data.substringAfter("topic:").trim()
                    val json = apiPost(
                        "/api/topic/vod_list",
                        form = mapOf("topic_id" to topicId, "pn" to page.toString())
                    )
                    val arr = json.optJSONObject("result")?.optJSONArray("vod_list") ?: JSONArray()
                    items = parseVodList(arr)
                    hasNext = arr.length() >= PAGE_SIZE && items.isNotEmpty()
                }
                data.startsWith("screen:") -> {
                    val parts = data.split(":")
                    val typeId = if (parts.getOrNull(1) == "series") "2" else "1"
                    val sort = when (parts.getOrNull(2)) {
                        "latest" -> "Latest"
                        "today" -> "Top today"
                        "popular" -> "Popularity"
                        else -> ""
                    }
                    val json = apiPost(
                        "/api/search/screen",
                        form = mapOf(
                            "type_id" to typeId,
                            "type" to "",
                            "area" to "",
                            "year" to "",
                            "sort" to sort,
                            "pn" to page.toString()
                        )
                    )
                    val arr = json.optJSONArray("result") ?: JSONArray()
                    items = parseVodList(arr)
                    hasNext = arr.length() >= PAGE_SIZE && items.isNotEmpty()
                }
            }
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
            items = emptyList()
        }
        dbg("main page ${request.name} page $page -> ${items.size} items (hasNext=$hasNext)")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (page in 1..2) {
            try {
                val json = apiPost("/api/search/result", form = mapOf("kw" to q, "pn" to page.toString()))
                val arr = json.optJSONArray("result") ?: break
                parseVodList(arr).forEach { if (seen.add(it.url)) out.add(it) }
                if (arr.length() < PAGE_SIZE) break
            } catch (e: Throwable) {
                dbg("search '$q' page $page failed: ${e.message}")
                break
            }
        }
        dbg("search '$q' -> ${out.size} results")
        return out
    }

    // ---------------------------------------------------------------- details

    /** /api/vod/info_new - signed with the p2p salt, decrypts to the video + its collections. */
    private suspend fun fetchDetails(vodId: String, audioType: Int = 0): JSONObject {
        val ts = System.currentTimeMillis().toString()
        val sign = md5Upper(P2P_SALT + CineTvSettings.deviceId + vodId + ts)
        val res = apiPost(
            "/api/vod/info_new",
            form = mapOf(
                "sign" to sign,
                "vod_id" to vodId,
                "cur_time" to ts,
                "audio_type" to audioType.toString()
            )
        )
        val result = res.optJSONObject("result")
        if (res.optInt("code", -1) != 10000 || result == null) {
            throw ErrorLoadingException("CineTV: vod $vodId unavailable (${res.optInt("code", -1)} ${jstr(res, "message")})")
        }
        return result
    }

    private fun episodeUrl(ep: JSONObject): String =
        jstr(ep, "vod_url").ifBlank { jstr(ep, "down_url") }

    private fun findEpisode(info: JSONObject, collection: Int): JSONObject? {
        val eps = info.optJSONArray("vod_collection") ?: return null
        for (i in 0 until eps.length()) {
            val ep = eps.optJSONObject(i) ?: continue
            if (ep.optInt("collection", -1) == collection) return ep
        }
        return null
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val vodId = url.substringBefore("?").trimEnd('/').substringAfterLast("/").toLongOrNull() ?: return null
        dbg("load vod=$vodId url=$url")
        val info = try {
            fetchDetails(vodId.toString(), 0)
        } catch (e: Throwable) {
            dbg("load vod=$vodId failed: ${e.message}")
            throw ErrorLoadingException(e.message ?: "CineTV: video unavailable")
        }

        val title = jstr(info, "vod_name").ifBlank { jstr(info, "vod_en") }.ifBlank { return null }
        val typePid = info.optInt("type_pid", 1)
        val poster = jstr(info, "vod_pic").ifBlank { null }
        val year = jstr(info, "vod_year").toIntOrNull()
        val plot = jstr(info, "vod_blurb").ifBlank { null }
        val score = info.optDouble("vod_douban_score", 0.0)
            .takeIf { it > 0.0 && !it.isNaN() }
            ?.let { Score.from10(it.toString()) }
        val tags = tagsOf(info)
        val actors = jstr(info, "vod_actor")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(20)
            .map { ActorData(Actor(it)) }
        val collections = info.optJSONArray("vod_collection") ?: JSONArray()
        val isSeries = typePid == 2 || (typePid != 1 && collections.length() > 1)

        if (!isSeries) {
            val first = collections.optJSONObject(0)
            val collection = first?.optInt("collection", 1) ?: 1
            if (first == null || episodeUrl(first).isBlank()) {
                dbg("movie vod=$vodId has no playable collection (collections=${collections.length()})")
            }
            val playData = JSONObject().apply {
                put("v", vodId.toString())
                put("c", collection)
            }.toString()
            return newMovieLoadResponse(title, url, TvType.Movie, playData) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.score = score
                this.actors = actors
                this.duration = first?.let { durationMinutes(jstr(it, "duration")) }
            }
        }

        // Every series_info entry is a season backed by its own vod id.
        val seasons = ArrayList<Pair<Int, String>>()
        val seriesInfo = info.optJSONArray("series_info")
        if (seriesInfo != null && seriesInfo.length() > 0) {
            val rawSeasons = ArrayList<Pair<Int, String>>()
            val usedIds = HashSet<String>()
            for (i in 0 until seriesInfo.length()) {
                val s = seriesInfo.optJSONObject(i) ?: continue
                val sid = s.optLong("vod_id", 0L)
                if (sid <= 0L || !usedIds.add(sid.toString())) continue
                val label = jstr(s, "series")
                val num = Regex("\\d+").find(label)?.value?.toIntOrNull() ?: 0
                rawSeasons.add(num to sid.toString())
            }
            val numbers = rawSeasons.map { it.first }
            val useNumbers = numbers.isNotEmpty() && numbers.all { it > 0 } && numbers.size == numbers.toSet().size
            rawSeasons.forEachIndexed { idx, pair ->
                seasons.add((if (useNumbers) pair.first else idx + 1) to pair.second)
            }
        }
        if (seasons.isEmpty()) seasons.add(1 to vodId.toString())
        dbg("series vod=$vodId seasons=${seasons.size}")

        val episodes = ArrayList<Episode>()
        for (chunk in seasons.chunked(4)) {
            val fetched = coroutineScope {
                chunk.map { pair ->
                    async {
                        val (seasonNo, sid) = pair
                        val data = if (sid == vodId.toString()) info else try {
                            fetchDetails(sid, 0)
                        } catch (e: Throwable) {
                            dbg("season $sid failed: ${e.message}")
                            null
                        }
                        Triple(seasonNo, sid, data)
                    }
                }.awaitAll()
            }
            for ((seasonNo, sid, data) in fetched) {
                if (data == null) continue
                val eps = data.optJSONArray("vod_collection") ?: continue
                for (i in 0 until eps.length()) {
                    val ep = eps.optJSONObject(i) ?: continue
                    if (episodeUrl(ep).isBlank()) continue
                    val collection = ep.optInt("collection", i + 1)
                    val rawTitle = jstr(ep, "title")
                    val epVodId = jstr(ep, "vod_id").ifBlank { sid }
                    val epData = JSONObject().apply {
                        put("v", epVodId)
                        put("c", collection)
                    }.toString()
                    episodes.add(newEpisode(epData) {
                        this.name = if (rawTitle.isBlank() || rawTitle == collection.toString()) "Episode $collection" else rawTitle
                        this.season = seasonNo
                        this.episode = collection
                        this.posterUrl = poster
                        this.runTime = durationMinutes(jstr(ep, "duration"))
                    })
                }
            }
        }
        dbg("series vod=$vodId episodes=${episodes.size}")
        if (episodes.isEmpty()) throw ErrorLoadingException("CineTV: no playable episodes for vod $vodId")

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.score = score
            this.actors = actors
        }
    }

    // ---------------------------------------------------------------- playback

    /** Signs a CloudFront stream URL: wsTime = hex expiry, wsSecret = md5(secret + path + wsTime). */
    private fun signedPlayUrl(rawUrl: String): String {
        if (!rawUrl.startsWith("http")) return rawUrl
        return try {
            val path = URI(rawUrl).path ?: return rawUrl
            val wsTime = java.lang.Long.toHexString(System.currentTimeMillis() / 1000L + WS_EXPIRY_SECONDS)
            val wsSecret = md5(WS_SECRET + path + wsTime)
            val sep = if (rawUrl.contains("?")) "&" else "?"
            "$rawUrl${sep}wsSecret=$wsSecret&wsTime=$wsTime"
        } catch (e: Throwable) {
            dbg("url signing failed: ${e.message}")
            rawUrl
        }
    }

    private suspend fun emitVideo(linkName: String, url: String, callback: (ExtractorLink) -> Unit) {
        val hls = url.contains(".m3u8", ignoreCase = true)
        val referer = "$host/"
        callback.invoke(
            newExtractorLink(
                name,
                linkName,
                url,
                if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = referer
                this.headers = mapOf(
                    "Referer" to referer,
                    "User-Agent" to USER_AGENT,
                )
            }
        )
    }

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
        val obj = try {
            JSONObject(data)
        } catch (_: Throwable) {
            null
        }
        val vodId = obj?.let { jstr(it, "v") }.orEmpty()
        val collection = obj?.optInt("c", 1) ?: 1
        if (vodId.isBlank()) {
            dbg("loadLinks bad data: ${data.take(120)}")
            return false
        }
        dbg("loadLinks vod=$vodId collection=$collection")

        var emitted = 0
        val seen = HashSet<String>()
        val report = StringBuilder()

        suspend fun addTrack(audioType: Int, label: String) {
            val info = fetchDetails(vodId, audioType)
            val ep = findEpisode(info, collection)
            val raw = ep?.let { episodeUrl(it) }.orEmpty()
            if (raw.isBlank()) {
                dbg("vod=$vodId collection=$collection audio=$audioType: no url")
                return
            }
            val signed = signedPlayUrl(raw)
            if (seen.add(signed)) {
                emitVideo(label, signed, callback)
                emitted++
                report.append(label).append(" -> ").append(raw.take(100)).append("; ")
                dbg("emitted '$label' (audio=$audioType) $raw")
            }
        }

        try {
            val first = fetchDetails(vodId, 0)
            val ep = findEpisode(first, collection)
            val raw = ep?.let { episodeUrl(it) }.orEmpty()
            if (raw.isNotBlank()) {
                val signed = signedPlayUrl(raw)
                if (seen.add(signed)) {
                    emitVideo(name, signed, callback)
                    emitted++
                    report.append(name).append(" -> ").append(raw.take(100)).append("; ")
                    dbg("emitted default audio $raw")
                }
            } else {
                dbg("vod=$vodId collection=$collection: no url in default audio")
            }

            // Dubbed audio tracks come from the same endpoint with a different audio_type.
            val defaultAudio = first.optInt("audio_type", -1)
            val opts = first.optJSONArray("audio_type_option") ?: JSONArray()
            for (i in 0 until opts.length()) {
                val o = opts.optJSONObject(i) ?: continue
                val type = o.optInt("type", 0)
                if (type <= 0 || type == defaultAudio) continue
                val trackName = jstr(o, "type_name").ifBlank { "Audio $type" }
                try {
                    addTrack(type, "$name · $trackName")
                } catch (e: Throwable) {
                    dbg("audio track $type ($trackName) failed: ${e.message}")
                }
            }
        } catch (e: Throwable) {
            dbg("loadLinks vod=$vodId failed: ${e.message}")
        }

        CineTvSettings.lastLinkReport = if (emitted > 0) {
            "OK: vod=$vodId collection=$collection, $emitted link(s): $report"
        } else {
            "FAILED: no playable link for vod=$vodId collection=$collection"
        }
        if (emitted == 0) CineTvSettings.toast("CineTV: no playable stream returned for this video")
        dbg("loadLinks vod=$vodId collection=$collection -> emitted=$emitted")
        return emitted > 0
    }
}
