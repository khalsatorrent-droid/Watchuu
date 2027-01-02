package com.watchuu.bingr

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/**
 * bingr.st - TMDB/AniList catalogue with its own multi-server source API.
 *
 * The catalogue and details are plain JSON on api.bingr.st/api. Playback is served by bingr.st:
 * the watch page contains a short-lived token, /api/sources answers with a v1.* payload that is
 * encrypted with a key shipped in the site's JS, and every server id in its "servers" list can be
 * asked for separately with &provider=<id>. The media URLs are short-lived, so every server is
 * queried in parallel and its streams are handed over as soon as they arrive.
 */
class BingrProvider : MainAPI() {
    override var mainUrl = "https://bingr.st"
    override var name = "Bingr"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "trending/all" to "Trending",
        "trending/movie" to "Movies",
        "trending/tv" to "TV Shows",
        "anime/trending" to "Anime"
    )

    // ---- catalogue -------------------------------------------------------------------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = runCatching { fetchList(request.data, page) }.getOrDefault(emptyList())
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val out = LinkedHashMap<String, SearchResponse>()
        coroutineScope {
            val multi = async { getJsonOrNull("$API/search?q=$enc&type=multi&page=1") }
            val anime = async { getJsonOrNull("$API/anime/search?q=$enc&page=1") }
            addCards(multi.await(), out)
            addCards(anime.await(), out)
        }
        return out.values.toList()
    }

    private suspend fun fetchList(path: String, page: Int): List<SearchResponse> {
        val sep = if (path.contains('?')) "&" else "?"
        val root = getJsonOrNull("$API/$path${sep}page=$page") ?: return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        addCards(root, out)
        return out.values.toList()
    }

    private fun addCards(root: JSONObject?, out: MutableMap<String, SearchResponse>) {
        val results = root?.optJSONArray("results") ?: return
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val card = card(o) ?: continue
            out.putIfAbsent(card.url, card)
        }
    }

    private fun card(o: JSONObject): SearchResponse? {
        val type = o.optString("type").lowercase()
        val id = o.optString("id").ifBlank { o.optString("tmdb_id") }
        if (id.isBlank() || id == "null" || id == "0") return null
        val title = o.optString("title").ifBlank { o.optString("name") }
        if (title.isBlank()) return null
        val poster = o.optString("poster").takeIf { it.startsWith("http") }
        val year = o.optString("year").toIntOrNull()?.takeIf { it > 0 }
        return when (type) {
            "tv" -> newTvSeriesSearchResponse(title, fixUrl("/tv/$id"), TvType.TvSeries) {
                posterUrl = poster
                if (year != null) this.year = year
            }
            "anime" -> newAnimeSearchResponse(title, fixUrl("/anime/$id"), TvType.Anime) {
                posterUrl = poster
                if (year != null) this.year = year
            }
            else -> newMovieSearchResponse(title, fixUrl("/movie/$id"), TvType.Movie) {
                posterUrl = poster
                if (year != null) this.year = year
            }
        }
    }

    // ---- details ---------------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse? {
        val rest = url.removePrefix(mainUrl).trim('/').substringBefore('?')
        val parts = rest.split('/')
        val kind = parts.getOrNull(0)?.lowercase() ?: return null
        val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: return null

        return when (kind) {
            "movie" -> loadMovie(id, url)
            "tv" -> loadTv(id, url)
            "anime" -> loadAnime(id, url)
            else -> null
        }
    }

    private suspend fun loadMovie(id: String, url: String): LoadResponse? {
        val d = getJsonOrNull("$API/details/movie/$id?v=1") ?: return null
        val title = d.optString("title").ifBlank { "Movie" }
        val imdb = d.optString("imdb_id").takeIf { it.startsWith("tt") }
        val payload = payload("movie", id, null, null)
        return newMovieLoadResponse(title, url, TvType.Movie, payload) {
            posterUrl = d.optString("poster").takeIf { it.startsWith("http") }
            backgroundPosterUrl = d.optString("backdrop").takeIf { it.startsWith("http") }
            plot = d.optString("overview").ifBlank { null }
            year = d.optString("year").toIntOrNull()?.takeIf { it > 0 }
            tags = stringList(d.optJSONArray("genres"))
            this.duration = d.optInt("runtime", 0).takeIf { it > 0 }
            addImdbId(imdb)
        }
    }

    private suspend fun loadTv(id: String, url: String): LoadResponse? {
        val d = getJsonOrNull("$API/details/tv/$id?v=1") ?: return null
        val title = d.optString("title").ifBlank { d.optString("name") }.ifBlank { "TV Show" }
        val imdb = d.optString("imdb_id").takeIf { it.startsWith("tt") }
        val episodes = fetchTvEpisodes(id, d)
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = d.optString("poster").takeIf { it.startsWith("http") }
            backgroundPosterUrl = d.optString("backdrop").takeIf { it.startsWith("http") }
            plot = d.optString("overview").ifBlank { null }
            year = d.optString("year").toIntOrNull()?.takeIf { it > 0 }
            tags = stringList(d.optJSONArray("genres"))
            addImdbId(imdb)
        }
    }

    private suspend fun fetchTvEpisodes(id: String, detail: JSONObject): List<Episode> {
        val seasons = detail.optJSONArray("seasons")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .filter { it.optInt("episodes", 0) > 0 }
                .map { it.optInt("season", 0) }
                .distinct()
        } ?: emptyList()
        if (seasons.isEmpty()) return emptyList()

        val gate = Semaphore(8)
        val lists = coroutineScope {
            seasons.map { season ->
                async {
                    gate.withPermit {
                        var root: JSONObject? = null
                        var attempt = 0
                        while (root == null && attempt < 2) {
                            root = getJsonOrNull("$SITE/api/episodes?kind=tv&tmdb=$id&s=$season")
                            attempt++
                        }
                        season to root
                    }
                }
            }.awaitAll()
        }

        val out = ArrayList<Episode>()
        for ((season, root) in lists) {
            val eps = root?.optJSONArray("episodes") ?: continue
            for (i in 0 until eps.length()) {
                val ep = eps.optJSONObject(i) ?: continue
                val n = ep.optInt("n", 0)
                if (n <= 0) continue
                out.add(
                    newEpisode(payload("tv", id, season, n)) {
                        name = ep.optString("title").ifBlank { "Episode $n" }
                        this.season = season
                        episode = n
                        posterUrl = ep.optString("still").takeIf { it.startsWith("http") }
                        description = ep.optString("overview").ifBlank { null }
                    }
                )
            }
        }
        return out
    }

    private suspend fun loadAnime(id: String, url: String): LoadResponse? {
        val d = getJsonOrNull("$API/anime/$id") ?: return null
        val title = d.optString("title").ifBlank { "Anime" }
        val episodes = fetchAnimeEpisodes(id, d)
        val rating = d.optDouble("rating", 0.0)
        val imdb = d.optString("imdb_id").takeIf { it.startsWith("tt") }
        return newAnimeLoadResponse(title, url, TvType.Anime) {
            posterUrl = d.optString("poster").takeIf { it.startsWith("http") }
            backgroundPosterUrl = d.optString("backdrop").takeIf { it.startsWith("http") }
            plot = d.optString("overview").ifBlank { null }
            year = d.optString("year").toIntOrNull()?.takeIf { it > 0 }
            tags = stringList(d.optJSONArray("genres"))
            japName = d.optString("title_native").ifBlank { null }
            this.score = if (rating > 0) Score.from10(rating) else null
            this.duration = d.optInt("runtime", 0).takeIf { it > 0 }
            showStatus = when (d.optString("status").uppercase()) {
                "RELEASING" -> ShowStatus.Ongoing
                "FINISHED" -> ShowStatus.Completed
                else -> null
            }
            addImdbId(imdb)
            if (episodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private suspend fun fetchAnimeEpisodes(id: String, detail: JSONObject): List<Episode> {
        val seasons = detail.optJSONArray("seasons")
        val chunks = if (seasons != null && seasons.length() > 0) {
            (0 until seasons.length()).mapNotNull { seasons.optJSONObject(it) }
                .filter { it.optInt("episodes", 0) > 0 }
                .map { it.optInt("season", 0) }
                .filter { it > 0 }
                .distinct()
        } else {
            val total = detail.optInt("episodes", 0)
            if (total > 0) (1..((total + 99) / 100)).toList() else emptyList()
        }
        if (chunks.isEmpty()) return emptyList()

        val gate = Semaphore(6)
        val lists = coroutineScope {
            chunks.map { chunk ->
                async {
                    gate.withPermit {
                        chunk to getJsonOrNull("$SITE/api/episodes?kind=anime&anilist=$id&c=$chunk")
                    }
                }
            }.awaitAll()
        }

        val out = ArrayList<Episode>()
        for ((chunk, root) in lists) {
            val eps = root?.optJSONArray("episodes") ?: continue
            for (i in 0 until eps.length()) {
                val ep = eps.optJSONObject(i) ?: continue
                val n = ep.optInt("n", 0)
                if (n <= 0) continue
                out.add(
                    newEpisode(payload("anime", id, chunk, n)) {
                        name = ep.optString("title").ifBlank { "Episode $n" }
                        season = chunk
                        episode = n
                        posterUrl = ep.optString("still").takeIf { it.startsWith("http") }
                        description = ep.optString("overview").ifBlank { null }
                    }
                )
            }
        }
        return out
    }

    // ---- streams ---------------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, ahead = !isCasting, probe = false) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val type = o.optString("type", "movie").lowercase()
        val id = o.optString("id")
        if (id.isBlank()) return false
        val season = o.optInt("season", 1).coerceAtLeast(0)
        val episode = o.optInt("episode", 1).coerceAtLeast(1)

        val watchPath = when (type) {
            "tv" -> "/watch/tv/$id/$season/$episode"
            "anime" -> "/watch/anime/$id/$episode"
            else -> "/watch/movie/$id"
        }
        val token = fetchToken(watchPath) ?: run {
            Log.w(TAG, "no source token for $watchPath")
            return false
        }

        val query = when (type) {
            "tv" -> "kind=tv&t=$token&tmdb=$id&s=$season&e=$episode"
            "anime" -> "kind=anime&t=$token&anilist=$id&e=$episode&audio=sub"
            else -> "kind=movie&t=$token&tmdb=$id"
        }

        val first = fetchSources(query) ?: return false
        val sent = AtomicInteger(0)
        val subsSeen = ConcurrentHashMap.newKeySet<String>()

        val firstStreams = first.optJSONArray("streams")?.length() ?: 0
        val firstProvider = first.optJSONObject("provider")
        val defaultId = firstProvider?.optString("id").orEmpty()
        sent.addAndGet(emitPayload(first, firstProvider?.optString("label").orEmpty(), subtitleCallback, callback, subsSeen))

        val servers = first.optJSONArray("servers")
        if (servers != null) {
            coroutineScope {
                (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }.map { server ->
                    launch {
                        val sid = server.optString("id")
                        if (sid.isBlank()) return@launch
                        if (sid == defaultId && firstStreams > 0) return@launch
                        try {
                            val root = fetchSources("$query&provider=${URLEncoder.encode(sid, "UTF-8")}") ?: return@launch
                            sent.addAndGet(emitPayload(root, server.optString("label"), subtitleCallback, callback, subsSeen))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "server $sid: ${e.message}")
                        }
                    }
                }.joinAll()
            }
        }

        Log.d(TAG, "loadLinks $type/$id s$season e$episode -> ${sent.get()} link(s)")
        return sent.get() > 0
    }

    private suspend fun fetchToken(watchPath: String): String? {
        val html = app.get("$SITE$watchPath", headers = mapOf("Accept" to "text/html"), timeout = 30L).text
        return TOKEN_RE.find(html)?.groupValues?.getOrNull(1)
    }

    private suspend fun fetchSources(query: String): JSONObject? {
        val body = app.get(
            "$SITE/api/sources?$query",
            headers = mapOf("Accept" to "application/json, text/plain, */*", "Referer" to "$mainUrl/"),
            timeout = 35L
        ).text
        return runCatching { decodePayload(body) }.onFailure { Log.w(TAG, "bad source payload: ${it.message}") }.getOrNull()
    }

    private suspend fun emitPayload(
        root: JSONObject,
        fallbackLabel: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        subsSeen: MutableSet<String>
    ): Int {
        val streams = root.optJSONArray("streams") ?: return 0
        val providerLabel = root.optJSONObject("provider")?.optString("label").orEmpty()
        val server = providerLabel.ifBlank { fallbackLabel }.ifBlank { "Bingr" }
        val names = HashMap<String, Int>()
        var count = 0

        // The site's own media hosts go up and down per title, so check each stream before offering it.
        data class Ready(val stream: JSONObject, val url: String, val hls: Boolean, val noReferrer: Boolean)

        val candidates = (0 until streams.length()).mapNotNull { i ->
            val s = streams.optJSONObject(i) ?: return@mapNotNull null
            val url = cleanUrl(s.optString("url"))
            if (!url.startsWith("http")) return@mapNotNull null
            val type = s.optString("type").lowercase()
            if (type.isNotBlank() && type !in setOf("hls", "m3u8", "mp4", "video")) return@mapNotNull null
            val noReferrer = s.optBoolean("noReferrer", false)
            Ready(s, url, type == "hls" || type == "m3u8", noReferrer)
        }
        val ready = if (candidates.isEmpty()) emptyList() else coroutineScope {
            val gate = Semaphore(8)
            candidates.map { c ->
                async {
                    val ok = gate.withPermit { plays(c.url, c.hls, c.noReferrer) }
                    if (ok) c else null
                }
            }.awaitAll().filterNotNull()
        }

        for (c in ready) {
            val s = c.stream
            val url = c.url
            val linkType = if (c.hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            val qualityText = s.optString("quality")
            val language = s.optString("language").trim()
            val quality = getQualityFromName(qualityText)

            val baseName = buildString {
                append(server)
                if (language.isNotBlank() && !server.contains(language, true)) append(" · ").append(language)
                if (qualityText.isNotBlank() && !qualityText.equals("auto", true) &&
                    !server.contains(qualityText, true) && !language.equals(qualityText, true)
                ) append(" · ").append(qualityText)
            }
            val nth = (names[baseName] ?: 0) + 1
            names[baseName] = nth
            val linkName = if (nth == 1) baseName else "$baseName ($nth)"

            val noReferrer = c.noReferrer
            val headers = if (noReferrer) emptyMap() else linkedMapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "Accept" to "*/*",
                "User-Agent" to UA
            )

            callback(
                newExtractorLink(source = name, name = linkName, url = url, type = linkType) {
                    if (quality > 0) this.quality = quality
                    if (!noReferrer) {
                        referer = "$mainUrl/"
                        this.headers = headers
                    }
                }
            )
            count++

            val subs = s.optJSONArray("subtitles") ?: continue
            for (j in 0 until subs.length()) {
                val sub = subs.optJSONObject(j) ?: continue
                val subUrl = cleanUrl(sub.optString("url"))
                if (subUrl.isBlank()) continue
                val full = if (subUrl.startsWith("http")) subUrl else "$SITE$subUrl"
                if (!subsSeen.add(full)) continue
                val label = sub.optString("label").ifBlank {
                    sub.optString("lang").ifBlank { sub.optString("language").ifBlank { "English" } }
                }
                try {
                    subtitleCallback(newSubtitleFile(label, full))
                } catch (e: Exception) {
                    Log.w(TAG, "subtitle failed: ${e.message}")
                }
            }
        }
        return count
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** True when the stream really serves video: playlist + first segment for HLS, first bytes for MP4. */
    private suspend fun plays(url: String, hls: Boolean, noReferrer: Boolean): Boolean {
        val headers = if (noReferrer) mapOf("Accept" to "*/*", "User-Agent" to UA)
        else mapOf("Accept" to "*/*", "User-Agent" to UA, "Referer" to "$mainUrl/", "Origin" to mainUrl)
        return try {
            if (!hls) {
                val r = app.get(url, headers = headers + ("Range" to "bytes=0-1023"), timeout = 8L)
                r.code in 200..299
            } else {
                val master = app.get(url, headers = headers, timeout = 8L)
                if (master.code !in 200..299) return false
                val text = master.text.trimStart('\uFEFF', ' ', '\r', '\n')
                if (!text.startsWith("#EXTM3U")) return false
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                var media: String = url
                var mediaText = text
                if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                    val variant = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
                        .let { i -> lines.drop(i + 1).firstOrNull { !it.startsWith("#") } } ?: return false
                    media = java.net.URI(url).resolve(variant).toString()
                    val v = app.get(media, headers = headers, timeout = 8L)
                    if (v.code !in 200..299) return false
                    mediaText = v.text
                    if (!mediaText.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")) return false
                }
                val base = java.net.URI(media)
                val ml = mediaText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val firstPiece = ml.firstOrNull { !it.startsWith("#") }?.let { base.resolve(it).toString() }
                    ?: MAP_URI.find(ml.firstOrNull { it.startsWith("#EXT-X-MAP") }.orEmpty())?.groupValues?.getOrNull(1)
                        ?.let { base.resolve(it).toString() }
                    ?: return false
                val seg = app.get(firstPiece, headers = headers + ("Range" to "bytes=0-1023"), timeout = 8L)
                seg.code in 200..299
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "probe failed ${url.take(60)}: ${e.message}")
            false
        }
    }

    private suspend fun getJsonOrNull(url: String): JSONObject? = try {
        val body = app.get(
            url,
            headers = mapOf("Accept" to "application/json, text/plain, */*", "Referer" to "$mainUrl/"),
            timeout = 30L
        ).text
        JSONObject(body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "GET $url: ${e.message}")
        null
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i)
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    private fun cleanUrl(url: String): String =
        url.trim().replace("\\/", "/").replace("&amp;", "&")

    private fun payload(type: String, id: String, season: Int?, episode: Int?): String = JSONObject().apply {
        put("type", type)
        put("id", id)
        if (season != null) put("season", season)
        if (episode != null) put("episode", episode)
    }.toString()

    /** Decrypts the site's v1.* source payload (xorshift-style stream seeded from its first 12 bytes). */
    private fun decodePayload(text: String): JSONObject {
        val t = text.trim()
        if (t.startsWith("{")) return JSONObject(t)
        require(t.startsWith("v1.")) { "unexpected payload" }

        var s = t.substring(3).replace('-', '+').replace('_', '/')
        while (s.length % 4 != 0) s += "="
        val raw = Base64.decode(s, Base64.NO_WRAP)
        require(raw.size > 12) { "short payload" }

        val w = derive(raw.copyOfRange(0, 12))
        var n = w[0]
        var a = w[1]
        var l = w[2]
        var c = w[3]
        var key = 0
        val data = ByteArray(raw.size - 12)
        for (i in data.indices) {
            if ((i and 3) == 0) {
                val sum = n + a
                n = a xor (a ushr 9)
                a = l + (l shl 3)
                val l1 = (l shl 21) or (l ushr 11)
                c += 1
                val e = sum + c
                l = l1 + e
                key = e
            }
            data[i] = ((raw[12 + i].toInt() and 0xff) xor (key ushr ((i and 3) * 8))).toByte()
        }
        return JSONObject(String(data, Charsets.UTF_8))
    }

    private fun derive(seed: ByteArray): IntArray {
        val out = IntArray(4)
        for (i in 0 until 4) {
            var h = 0x811c9dc5L.toInt() xor (0x9e3779b9L.toInt() * i)
            for (ch in KEY) h = (h xor ch.code) * 0x1000193
            for (b in seed) h = (h xor (b.toInt() and 0xff)) * 0x1000193
            out[i] = h
        }
        return out
    }

    private companion object {
        const val SITE = "https://bingr.st"
        const val API = "https://api.bingr.st/api"
        const val TAG = "Bingr"
        const val KEY = "vY7#qL2!mZ9@wK4$"
        val TOKEN_RE = Regex("""\\?"token\\?":\\?"([A-Za-z0-9._\-]+)""")
        val MAP_URI = Regex("""URI="([^"]+)"""")
        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }
}
