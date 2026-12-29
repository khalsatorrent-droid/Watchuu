package com.watchuu.movienerds

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/**
 * movienerds.site — built from the captures of 2026-10-31 (11:24 and 16:22).
 *
 * The site is a TMDB front end: its own pages render from api.themoviedb.org, so the catalogue,
 * artwork and search come straight from TMDB and nothing is scraped.
 *
 * Playback is its own JSON API:
 *
 *   GET https://api.movienerds.online/api/stream
 *       ?tmdbId=155&type=movie&lang=en&originalLanguage=en
 *       [&season=1&episode=1]                      for tv
 *       [&bypassCache=1&title=..&year=..&imdbId=..] when the cache is empty
 *   headers: x-client-app: movienerds
 *            x-app-key:   mn_sec_2026_stream_auth
 *            Origin:      https://movienerds.site
 *            Accept:      application/json
 *
 * The plain call returns a saved list that often misses servers; bypassCache=1 with the title makes
 * the site search again and finds the rest, so both are asked and their servers are joined.
 *
 * Two things about the urls, both visible in the captures:
 *
 *  - everything is rewritten to the site's proxy: master -> proxy.m3u8, variant -> proxy.m3u8,
 *    segment -> proxy.ts. The Referer/Origin/User-Agent in each source's "headers" belong to the
 *    upstream CDN the server pulls from, NOT to the proxy. What the browser sends the proxy is
 *    just UA + Origin: https://movienerds.site + Accept, with no referer.
 *  - audio=hi on those urls gives the same video as audio=en. Other languages are sources of their
 *    own in the answer, so no copies are made here.
 */
class MovieNerdsProvider : MainAPI() {
    override var mainUrl = "https://movienerds.site"
    override var name = "MovieNerds"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "movie/popular" to "Movies",
        "tv/popular" to "TV Shows",
        "trending/all/day" to "Trending",
        "discover/movie?with_genres=16" to "Animation",
        "movie/upcoming" to "Upcoming"
    )

    // ── Catalogue (TMDB) ───────────────────────────────────────────────────────

    private fun tmdbUrl(path: String, page: Int): String {
        val sep = if (path.contains('?')) "&" else "?"
        return "https://api.themoviedb.org/3/$path${sep}api_key=$TMDB_KEY&language=en-US&page=$page"
    }

    private fun posterUrl(path: String?): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = runCatching { fetchList(tmdbUrl(request.data, page), request.data) }
            .getOrDefault(emptyList())
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isBlank()) return emptyList()
        val url = "https://api.themoviedb.org/3/search/multi?api_key=$TMDB_KEY&language=en-US&page=1&query=$q"
        return runCatching { fetchList(url, "") }.getOrDefault(emptyList())
    }

    private suspend fun fetchList(url: String, path: String): List<SearchResponse> {
        val body = app.get(url, timeout = 25L).text
        val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
        val out = ArrayList<SearchResponse>(results.length())

        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val media = o.optString("media_type").ifBlank {
                if (path.startsWith("tv")) "tv" else "movie"
            }
            if (media == "person") continue

            val id = o.optInt("id", 0)
            if (id == 0) continue

            if (media == "tv") {
                val title = o.optString("name").ifBlank { o.optString("original_name") }
                if (title.isBlank()) continue
                out.add(
                    newTvSeriesSearchResponse(title, fixUrl("/tv/$id"), TvType.TvSeries) {
                        this.posterUrl = posterUrl(o.optString("poster_path"))
                    }
                )
            } else {
                val title = o.optString("title").ifBlank { o.optString("original_title") }
                if (title.isBlank()) continue
                out.add(
                    newMovieSearchResponse(title, fixUrl("/movie/$id"), TvType.Movie) {
                        this.posterUrl = posterUrl(o.optString("poster_path"))
                    }
                )
            }
        }
        return out
    }

    // ── Detail ─────────────────────────────────────────────────────────────────

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val type = if (url.contains("/tv/")) "tv" else "movie"
        val id = url.substringAfterLast('/').substringBefore('?').filter { it.isDigit() }
        if (id.isBlank()) return null

        val body = app.get(
            "https://api.themoviedb.org/3/$type/$id?api_key=$TMDB_KEY&language=en-US" +
                "&append_to_response=credits,external_ids",
            timeout = 25L
        ).text
        val o = JSONObject(body)

        val title = o.optString("title").ifBlank { o.optString("name") }
            .ifBlank { o.optString("original_title") }.ifBlank { "Unknown" }
        val originalLanguage = o.optString("original_language").ifBlank { "en" }
        val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4)
        val imdbId = o.optJSONObject("external_ids")?.optString("imdb_id").orEmpty()
            .ifBlank { o.optString("imdb_id") }
        val poster = posterUrl(o.optString("poster_path"))
        val plot = o.optString("overview").ifBlank { null }

        val tags = ArrayList<String>()
        o.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) {
                g.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
            }
        }
        o.optJSONObject("credits")?.optJSONArray("cast")?.let { cast ->
            for (i in 0 until minOf(cast.length(), 6)) {
                cast.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
            }
        }

        if (type == "movie") {
            return newMovieLoadResponse(
                title, url, TvType.Movie,
                payload(type, id, originalLanguage, title, year, imdbId, null, null)
            ) {
                this.posterUrl = poster
                addImdbId(imdbId?.takeIf { it.startsWith("tt") })
                this.plot = plot
                this.year = year.toIntOrNull()
                this.tags = tags
            }
        }

        val episodes = ArrayList<Episode>()
        val seasons = o.optJSONArray("seasons")
        if (seasons != null) {
            val numbers = (0 until seasons.length()).mapNotNull { seasons.optJSONObject(it) }
                .filter { it.optInt("episode_count", 0) > 0 }
                .map { it.optInt("season_number", 0) }
                .filter { it > 0 }
            // all at once: one after another a long show took several seconds to open
            val gate = Semaphore(8)
            val lists = coroutineScope {
                numbers.map { number ->
                    async {
                        gate.withPermit {
                            try {
                                number to JSONObject(
                                    app.get(
                                        "https://api.themoviedb.org/3/tv/$id/season/$number?api_key=$TMDB_KEY&language=en-US",
                                        timeout = 25L
                                    ).text
                                ).optJSONArray("episodes")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "season $number: $e")
                                number to null
                            }
                        }
                    }
                }.awaitAll()
            }
            for ((number, list) in lists) {
                if (list == null) continue

                for (e in 0 until list.length()) {
                    val ep = list.optJSONObject(e) ?: continue
                    val epNumber = ep.optInt("episode_number", 0)
                    if (epNumber <= 0) continue
                    episodes.add(
                        newEpisode(
                            payload(
                                type, id, originalLanguage, title, year, imdbId, number, epNumber
                            )
                        ) {
                            this.name = ep.optString("name").ifBlank { "Episode $epNumber" }
                            this.season = number
                            this.episode = epNumber
                            this.posterUrl = posterUrl(ep.optString("still_path"))
                            this.description = ep.optString("overview").ifBlank { null }
                        }
                    )
                }
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            addImdbId(imdbId?.takeIf { it.startsWith("tt") })
            this.plot = plot
            this.year = year.toIntOrNull()
            this.tags = tags
        }
    }

    // ── Streams ────────────────────────────────────────────────────────────────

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
        val type = o.optString("type", "movie")
        val id = o.optString("id")
        if (id.isBlank()) return false
        val originalLanguage = o.optString("ol", "en").ifBlank { "en" }
        val title = o.optString("title")
        val year = o.optString("year")
        val imdbId = o.optString("imdb")
        val season = o.optInt("season", 1)
        val episode = o.optInt("episode", 1)

        val headers = mapOf(
            "Accept" to "application/json",
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/",
            "x-client-app" to "movienerds",
            "x-app-key" to STREAM_KEY
        )

        fun query(extra: String = ""): String = buildList {
            add("tmdbId=$id")
            add("type=$type")
            add("lang=en")
            add("originalLanguage=$originalLanguage")
            if (type == "tv") {
                add("season=$season")
                add("episode=$episode")
            }
            if (extra.isNotBlank()) add(extra)
        }.joinToString("&")

        // What the site itself retries with once a title is known but not yet cached.
        val bypass = buildString {
            append("bypassCache=1")
            if (title.isNotBlank()) append("&title=").append(URLEncoder.encode(title, "UTF-8"))
            if (year.isNotBlank()) append("&year=").append(year)
            if (imdbId.isNotBlank()) append("&imdbId=").append(imdbId)
        }

        val claimed = ConcurrentHashMap.newKeySet<String>()
        val subsSeen = ConcurrentHashMap.newKeySet<String>()
        val sent = AtomicInteger(0)

        suspend fun answer(q: String): Unit = coroutineScope {
            val root = try {
                JSONObject(app.get("$API/api/stream?$q", headers = headers, timeout = 45L).text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "no answer: $e")
                return@coroutineScope
            }

            root.optJSONArray("subtitles")?.let { subs ->
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    val subUrl = sub.optString("url")
                    if (subUrl.isBlank() || !subsSeen.add(subUrl)) continue
                    subtitleCallback.invoke(
                        newSubtitleFile(
                            sub.optString("label").ifBlank { sub.optString("language").ifBlank { "Subtitle" } },
                            if (subUrl.startsWith("http")) subUrl else "$API$subUrl"
                        )
                    )
                }
            }

            val found = ArrayList<JSONObject>()
            root.optJSONArray("sources")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { found.add(it) }
            }
            if (found.isEmpty()) root.optJSONObject("activeSource")?.let { found.add(it) }

            // Links carry fresh tokens in every answer, so a server is recognised by what it offers.
            val counts = HashMap<String, Int>()
            found.map { s ->
                val base = listOf(serverOf(s), s.optString("quality"), s.optString("language"), upstreamHost(s)).joinToString("|")
                val nth = (counts[base] ?: 0) + 1
                counts[base] = nth
                "$base|$nth" to s
            }.map { (key, s) ->
                launch {
                    if (!claimed.add(key)) return@launch
                    val n = try {
                        offer(s, callback)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "$key: $e")
                        0
                    }
                    // a dead saved link may still be alive in the fresh answer
                    if (n == 0) claimed.remove(key)
                    Log.d(TAG, "$key -> $n links")
                    sent.addAndGet(n)
                }
            }.joinAll()
        }

        // The saved answer comes at once but often misses servers; the fresh search has them.
        // The player starts when this ends, so it ends a few seconds after the first server that works.
        coroutineScope {
            val work = launch {
                launch { answer(query()) }
                launch { answer(query(bypass)) }
            }
            val clock = launch {
                while (sent.get() == 0) delay(200)
                delay(6_000)
                work.cancel()
            }
            work.join()
            clock.cancel()
        }
        if (sent.get() == 0) answer(query("fast=1"))
        return sent.get() > 0
    }

    private fun serverOf(s: JSONObject): String =
        s.optString("providerName").ifBlank { s.optString("name") }.ifBlank { name }

    /** The proxy address holds the real one in base64. */
    private fun upstreamHost(s: JSONObject): String {
        val url = cleanUrl(s.optString("url").ifBlank { s.optString("rawUrl") })
        val b64 = Regex("[?&]b64=([^&]+)").find(url)?.groupValues?.get(1)
            ?: return url.substringAfter("//").substringBefore("/")
        return runCatching {
            val plain = java.net.URLDecoder.decode(b64, "UTF-8").replace(' ', '-').replace('+', '-').replace('/', '_')
            String(Base64.decode(plain, Base64.URL_SAFE)).substringAfter("//").substringBefore("/")
        }.getOrDefault("")
    }

    private class Opened(val text: String?, val base: HttpUrl?, val refused: Boolean)

    private suspend fun open(url: String, headers: Map<String, String>): Opened = try {
        val raw = app.get(url, headers = headers, timeout = 15L).okhttpResponse
        try {
            val video = raw.header("Content-Type").orEmpty().startsWith("video/", true)
            val text = if (raw.isSuccessful && !video) {
                withContext(Dispatchers.IO) { raw.peekBody(2_000_000L).string() }
            } else null
            Opened(text?.takeIf { it.trimStart().startsWith("#EXTM3U") }, raw.request.url, raw.code in 400..499)
        } finally {
            raw.close()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Opened(null, null, false)
    }

    /** Offers every quality of one server; returns how many links that gave. */
    private suspend fun offer(s: JSONObject, callback: (ExtractorLink) -> Unit): Int {
        var url = cleanUrl(s.optString("url").ifBlank { s.optString("rawUrl") })
        if (!url.startsWith("http")) return 0
        val rawUrl = cleanUrl(s.optString("rawUrl"))
        val upstream = HashMap<String, String>()
        s.optJSONObject("headers")?.let { h ->
            for (key in h.keys()) h.optString(key).takeIf { it.isNotBlank() }?.let { upstream[key] = it }
        }
        val site = mapOf("User-Agent" to UA, "Origin" to mainUrl, "Accept" to "*/*", "Referer" to "$mainUrl/")
        var send: Map<String, String> = if (url.contains("/api/stream/proxy")) site else upstream

        var opened = open(url, send)
        if (opened.text == null && rawUrl.startsWith("http") && rawUrl != url) {
            // the site's proxy fails: the real address may still work
            val direct = open(rawUrl, upstream)
            if (direct.text != null) {
                url = rawUrl
                send = upstream
                opened = direct
            }
        }
        if (opened.text == null && opened.refused) return 0

        val language = s.optString("language").lowercase()
        val label = serverOf(s) + if (language.isBlank()) "" else " (${languageName(language)})"
        val stated = getQualityFromName(Regex("\\d{3,4}p").find(s.optString("quality"))?.value)

        suspend fun emit(target: String, q: Int) {
            // The site sends 4K slower than it plays. The player starts the highest quality by itself,
            // so 4K carries its size in the name and is there to be picked by hand.
            val heavy = q > Qualities.P1080.value
            val size = if (!heavy) "" else if (q >= Qualities.P2160.value) " 4K" else " ${q}p"
            callback.invoke(
                newExtractorLink(source = name, name = label + size, url = target, type = ExtractorLinkType.M3U8) {
                    this.quality = if (heavy) Qualities.Unknown.value else q
                    this.referer = send.entries.firstOrNull { it.key.equals("referer", true) }?.value ?: "$mainUrl/"
                    this.headers = send
                }
            )
        }

        val text = opened.text.orEmpty()
        val variants = LinkedHashMap<Int, String>()
        // with separate audio a single quality would be silent, so that link stays whole
        val separateAudio = text.lines().any { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("URI=") }
        if (!separateAudio) {
            Regex("#EXT-X-STREAM-INF:([^\\r\\n]*)[\\r\\n]+([^#\\s]\\S*)").findAll(text).forEach { m ->
                val size = Regex("RESOLUTION=(\\d+)x(\\d+)").find(m.groupValues[1]) ?: return@forEach
                val q = com.watchuu.common.WatchuuLinks.qualityClass(size.groupValues[1].toInt(), size.groupValues[2].toInt())
                opened.base?.resolve(m.groupValues[2])?.let { if (q !in variants) variants[q] = it.toString() }
            }
        }
        if (variants.isEmpty()) {
            emit(url, stated)
            return 1
        }
        variants.forEach { (q, target) -> emit(target, q) }
        return variants.size
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Urls from the API occasionally arrive html-escaped; a stray &amp; breaks every request. */
    private fun cleanUrl(url: String): String =
        url.trim().replace("&amp;", "&").replace("\\/", "/")

    private fun languageName(code: String): String =
        java.util.Locale(code).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { code }

    private fun payload(
        type: String,
        id: String,
        originalLanguage: String,
        title: String,
        year: String,
        imdbId: String,
        season: Int?,
        episode: Int?
    ): String = JSONObject().apply {
        put("type", type)
        put("id", id)
        put("ol", originalLanguage)
        put("title", title)
        put("year", year)
        put("imdb", imdbId)
        if (season != null) {
            put("season", season)
            put("episode", episode ?: 1)
        }
    }.toString()

    private companion object {
        /**
         * The site's own TMDB key, embedded in its public web client - the whole catalogue is
         * built from these calls. Not a secret of yours, but worth knowing it is third party:
         * if TMDB ever rotates it, catalogue and search stop while playback still works.
         */
        const val TMDB_KEY = "43dcff37851866de14d8acdce668a509"

        /** Sent by the site on every stream request; the API rejects calls without it. */
        const val STREAM_KEY = "mn_sec_2026_stream_auth"

        const val API = "https://api.movienerds.online"

        /** What the site's own player sends the proxy. */
        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.8078.47 Mobile Safari/537.36"

        const val TAG = "MovieNerds"
    }
}
