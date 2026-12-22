package com.watchuu.movienerds

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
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
 * It answers in stages: the plain call returns "isFull": true with every provider (6 sources in
 * the first capture), while &fast=1 returns "isFull": false with only the quick ones (3). So the
 * full call is made first and the fast one is only a fallback.
 *
 * Two things about the urls, both visible in the captures:
 *
 *  - everything is rewritten to the site's proxy: master -> proxy.m3u8, variant -> proxy.m3u8,
 *    segment -> proxy.ts. The Referer/Origin/User-Agent in each source's "headers" belong to the
 *    upstream CDN the server pulls from, NOT to the proxy. What the browser sends the proxy is
 *    just UA + Origin: https://movienerds.site + Accept, with no referer.
 *  - audio is a query parameter on that same proxy url. The site's own player switches track by
 *    rewriting it - the 16:22 capture shows audio=en, audio=English, audio=english and audio=hi
 *    against otherwise identical urls. So each source can be offered per audio track by rewriting
 *    that parameter rather than re-resolving anything.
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
        var fetched = 0
        if (seasons != null) {
            for (i in 0 until seasons.length()) {
                val season = seasons.optJSONObject(i) ?: continue
                val number = season.optInt("season_number", 0)
                if (season.optInt("episode_count", 0) <= 0 || number <= 0) continue
                if (fetched >= 10) break

                val seasonBody = runCatching {
                    app.get(
                        "https://api.themoviedb.org/3/tv/$id/season/$number?api_key=$TMDB_KEY&language=en-US",
                        timeout = 25L
                    ).text
                }.getOrNull() ?: continue
                fetched++

                val list = runCatching {
                    JSONObject(seasonBody).optJSONArray("episodes")
                }.getOrNull() ?: continue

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
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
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

        val sources = LinkedHashMap<String, JSONObject>()
        val subtitles = ArrayList<JSONObject>()

        suspend fun collect(q: String): Boolean {
            val body = runCatching {
                app.get("$API/api/stream?$q", headers = headers, timeout = 45L).text
            }.getOrNull() ?: return false
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return false

            root.optJSONArray("sources")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val u = cleanUrl(s.optString("url").ifBlank { s.optString("rawUrl") })
                    if (u.startsWith("http") && !sources.containsKey(u)) sources[u] = s
                }
            }
            root.optJSONObject("activeSource")?.let { s ->
                val u = cleanUrl(s.optString("url").ifBlank { s.optString("rawUrl") })
                if (u.startsWith("http") && !sources.containsKey(u)) sources[u] = s
            }
            root.optJSONArray("subtitles")?.let { subs ->
                for (i in 0 until subs.length()) subs.optJSONObject(i)?.let { subtitles.add(it) }
            }
            return root.optBoolean("isFull", false)
        }

        // Full set first; then the cache-bypass retry the site uses; fast only as a last resort.
        var complete = collect(query())
        if (!complete || sources.size < 2) {
            collect(query(bypass))
        }
        if (sources.isEmpty()) {
            collect(query("fast=1"))
        }
        if (sources.isEmpty()) return false

        sources.values.forEach { s ->
            val url = cleanUrl(s.optString("url").ifBlank { s.optString("rawUrl") })
            if (!url.startsWith("http")) return@forEach

            val directUrl = cleanUrl(s.optString("rawUrl"))
            val provider = s.optString("providerName").ifBlank { s.optString("name") }
            val label = s.optString("displayName").ifBlank { s.optString("name") }
            val quality = s.optString("quality")
            val language = s.optString("language")

            val upstreamHeaders = HashMap<String, String>()
            s.optJSONObject("headers")?.let { h ->
                for (key in h.keys()) {
                    val value = h.optString(key)
                    if (key.isNotBlank() && value.isNotBlank()) upstreamHeaders[key] = value
                }
            }

            val proxied = url.contains("/api/stream/proxy")

            suspend fun emit(target: String, audioTag: String, suffix: String) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = buildString {
                            append(provider.ifBlank { name })
                            if (label.isNotBlank() && !label.startsWith(provider)) {
                                append(" - ").append(label)
                            }
                            if (quality.isNotBlank()) append(" [").append(quality).append("]")
                            if (audioTag.isNotBlank()) append(" (").append(audioTag).append(")")
                            if (suffix.isNotBlank()) append(suffix)
                        },
                        url = target,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = getQualityFromName(quality)
                        if (proxied) {
                            this.referer = "$mainUrl/"
                            this.headers = mapOf(
                                "User-Agent" to UA,
                                "Origin" to mainUrl,
                                "Accept" to "*/*"
                            )
                        } else {
                            this.referer = upstreamHeaders["Referer"] ?: "$mainUrl/"
                            this.headers = upstreamHeaders
                        }
                    }
                )
            }

            // The source as the API handed it over, in its own audio.
            emit(url, language, "")

            // Audio is a parameter on the same proxy url - the site's player switches track by
            // rewriting it, so offer the tracks it demonstrably serves (en and hi both appear in
            // the 16:22 capture) without resolving anything again.
            if (proxied) {
                val baseAudio = audioOf(url)
                for (code in AUDIO_TRACKS) {
                    if (baseAudio != null && baseAudio.equals(code, true)) continue
                    emit(withAudio(url, code), audioName(code), "")
                }
            }

            // If the proxy is what fails, rawUrl is the real CDN url with the headers that CDN wants.
            if (proxied && directUrl.startsWith("http") && directUrl != url) {
                emit(directUrl, language, " - direct")
            }
        }

        subtitles.distinctBy { it.optString("url") }.forEach { sub ->
            val subUrl = sub.optString("url")
            if (subUrl.isBlank()) return@forEach
            val absolute = if (subUrl.startsWith("http")) subUrl else "$API$subUrl"
            subtitleCallback.invoke(
                newSubtitleFile(
                    sub.optString("label").ifBlank { sub.optString("language").ifBlank { "Subtitle" } },
                    absolute
                )
            )
        }

        return true
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Urls from the API occasionally arrive html-escaped; a stray &amp; breaks every request. */
    private fun cleanUrl(url: String): String =
        url.trim().replace("&amp;", "&").replace("\\/", "/")

    private fun audioOf(url: String): String? =
        Regex("[?&]audio=([^&]*)").find(url)?.groupValues?.get(1)?.let {
            runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }

    private fun withAudio(url: String, code: String): String =
        if (url.contains("audio=")) {
            url.replace(Regex("([?&]audio=)[^&]*")) { m -> m.groupValues[1] + code }
        } else {
            "$url${if (url.contains('?')) "&" else "?"}audio=$code"
        }

    private fun audioName(code: String): String = when (code) {
        "en" -> "English"
        "hi" -> "Hindi"
        "ta" -> "Tamil"
        "te" -> "Telugu"
        else -> code
    }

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

        /** Tracks the proxy is seen serving in the captures. */
        val AUDIO_TRACKS = listOf("en", "hi")
    }
}
