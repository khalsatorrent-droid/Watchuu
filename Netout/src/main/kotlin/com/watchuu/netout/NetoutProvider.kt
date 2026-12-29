package com.watchuu.netout

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * NetOut - netout.pages.dev
 *
 * The site is a TMDB front end (db.hls.lol is a TMDB proxy that needs no key) whose player,
 * vidout.pages.dev, looks a title up by its TMDB id in a public GitHub repo (Watchout2025/api):
 *
 *   hls/movie/<id>                 text: the master playlist URL (".../hls3/.../master.txt")
 *   hls/tv/<id>/S<season>.json     {"<episode>": "<master playlist URL>", ...}
 *   orion|bigbang|kisskh/...       the same layout, extra servers (404 when they lack the title)
 *   evdomain.txt                   the CDN host that every ".../hls3/..." link is served from; the
 *                                  player swaps it in, because the host stored in a link goes stale
 *
 * A link holding "#" is an embed page. Subtitles sit next to the stream on acek-cdn.com or
 * dramiyos-cdn.com (/vtt/<prefix>/<folder>/<file>_<lang>.vtt) and on subtitles.vidy.st by IMDb id.
 */
class NetoutProvider : MainAPI() {
    override var mainUrl = "https://netout.pages.dev"
    override var name = "NetOut"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdbBases = listOf("https://db.hls.lol/3", "https://db.wecollege.net/3")
    private val img = "https://image.tmdb.org/t/p/w500"
    private val raw = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main/"
    private val playerSite = "https://vidout.pages.dev/"

    override val mainPage = mainPageOf(
        "latest" to "Recently Updated",
        "/trending/all/week" to "Trending This Week",
        "/trending/movie/week" to "Trending Movies",
        "/trending/tv/week" to "Trending Series",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular Series",
        "/movie/top_rated" to "Top Rated Movies",
        "/tv/top_rated" to "Top Rated Series",
        "/discover/movie?with_original_language=hi&sort_by=popularity.desc" to "Hindi Movies",
        "/discover/tv?with_original_language=ko&sort_by=popularity.desc" to "Korean Series"
    )

    // ── TMDB ───────────────────────────────────────────────────────────────────

    private suspend fun tmdb(path: String): JSONObject? {
        val sep = if (path.contains('?')) "&" else "?"
        for (base in tmdbBases) {
            val j = runCatching {
                JSONObject(app.get("$base$path${sep}language=en-US", timeout = 30L).text)
            }.getOrNull()
            if (j != null) return j
        }
        return null
    }

    private fun cards(arr: JSONArray?, forced: String? = null): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = ArrayList<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", 0)
            if (id == 0) continue
            val type = forced ?: o.optString("media_type").ifBlank {
                if (o.has("first_air_date") || o.has("name")) "tv" else "movie"
            }
            if (type != "movie" && type != "tv") continue
            val title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { continue }
            val poster = o.optString("poster_path").ifBlank { null }?.let { img + it }
            val url = "$mainUrl/$type/$id"
            out.add(
                if (type == "tv") newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster }
                else newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }
            )
        }
        return out.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "latest") {
            // the site's "recently updated" feed: [{id, title, type, season, episode, backdrop}]
            if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
            val arr = runCatching { JSONArray(app.get("${raw}latest.json?t=${System.currentTimeMillis()}").text) }.getOrNull()
            val out = ArrayList<SearchResponse>()
            if (arr != null) for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { continue }
                val type = if (o.optString("type") == "tv") "tv" else "movie"
                val title = o.optString("title").ifBlank { continue }
                val label = if (type == "tv" && o.optInt("episode") > 0) "$title · S${o.optInt("season")}E${o.optInt("episode")}" else title
                val poster = o.optString("backdrop").ifBlank { null }
                val url = "$mainUrl/$type/$id"
                out.add(
                    if (type == "tv") newTvSeriesSearchResponse(label, url, TvType.TvSeries) { posterUrl = poster }
                    else newMovieSearchResponse(label, url, TvType.Movie) { posterUrl = poster }
                )
            }
            return newHomePageResponse(request.name, out.distinctBy { it.url }, false)
        }
        val sep = if (request.data.contains('?')) "&" else "?"
        val json = tmdb("${request.data}${sep}page=$page")
            ?: return newHomePageResponse(request.name, emptyList(), false)
        val forced = when {
            request.data.contains("/movie") -> "movie"
            request.data.contains("/tv") -> "tv"
            else -> null
        }
        return newHomePageResponse(
            request.name,
            cards(json.optJSONArray("results"), forced),
            page < json.optInt("total_pages", 1)
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        val out = ArrayList<SearchResponse>()
        for (page in 1..2) {
            val j = tmdb("/search/multi?query=$q&page=$page") ?: continue
            out.addAll(cards(j.optJSONArray("results")))
        }
        return out.distinctBy { it.url }
    }

    // ── Detail ─────────────────────────────────────────────────────────────────

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val m = Regex("""/(movie|tv)/(\d+)""").find(url) ?: return null
        val type = m.groupValues[1]
        val id = m.groupValues[2].toInt()
        val o = tmdb("/$type/$id?append_to_response=credits,recommendations,videos") ?: return null

        val title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { "TMDB $id" }
        val poster = o.optString("poster_path").ifBlank { null }?.let { img + it }
        val backdrop = o.optString("backdrop_path").ifBlank { null }?.let { "https://image.tmdb.org/t/p/w1280$it" }
        val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4).toIntOrNull()
        val plot = o.optString("overview").ifBlank { null }
        val tags = ArrayList<String>()
        o.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) g.optJSONObject(i)?.optString("name")?.ifBlank { null }?.let { tags.add(it) }
        }
        val actorList = ArrayList<ActorData>()
        o.optJSONObject("credits")?.optJSONArray("cast")?.let { c ->
            for (i in 0 until minOf(c.length(), 20)) {
                val a = c.optJSONObject(i) ?: continue
                val n = a.optString("name").ifBlank { continue }
                actorList.add(ActorData(Actor(n, a.optString("profile_path").ifBlank { null }?.let { img + it })))
            }
        }
        val recs = cards(o.optJSONObject("recommendations")?.optJSONArray("results"))
        val trailer = o.optJSONObject("videos")?.optJSONArray("results")?.let { v ->
            var key: String? = null
            for (i in 0 until v.length()) {
                val x = v.optJSONObject(i) ?: continue
                if (x.optString("site") == "YouTube" && x.optString("type") == "Trailer") { key = x.optString("key"); break }
            }
            key?.let { "https://www.youtube.com/watch?v=$it" }
        }
        val rating = o.optDouble("vote_average", 0.0).takeIf { it > 0 }
        val imdb = o.optString("imdb_id").ifBlank { null }

        if (type == "tv") {
            val seasons = o.optJSONArray("seasons")
            val numbers = ArrayList<Int>()
            if (seasons != null) for (i in 0 until seasons.length()) {
                val n = seasons.optJSONObject(i)?.optInt("season_number", 0) ?: 0
                if (n > 0) numbers.add(n)
            }
            val imdbTv = tmdb("/tv/$id/external_ids")?.optString("imdb_id")?.ifBlank { null }
            val lists = coroutineScope {
                numbers.map { n -> async { n to tmdb("/tv/$id/season/$n") } }.map { it.await() }
            }
            val episodes = ArrayList<Episode>()
            for ((n, sj) in lists) {
                val eps = sj?.optJSONArray("episodes") ?: continue
                for (j in 0 until eps.length()) {
                    val e = eps.optJSONObject(j) ?: continue
                    val num = e.optInt("episode_number", j + 1)
                    episodes.add(newEpisode("tv|$id|$n|$num|${imdbTv ?: ""}") {
                        name = e.optString("name").ifBlank { "Episode $num" }
                        season = n
                        episode = num
                        description = e.optString("overview").ifBlank { null }
                        posterUrl = e.optString("still_path").ifBlank { null }?.let { img + it } ?: poster
                        runTime = e.optInt("runtime", 0).takeIf { it > 0 }
                        addDate(e.optString("air_date").ifBlank { null })
                    })
                }
            }
            val isAnime = o.optString("original_language") == "ja" && tags.any { it.equals("Animation", true) }
            return newTvSeriesLoadResponse(title, url, if (isAnime) TvType.Anime else TvType.TvSeries, episodes) {
                this.posterUrl = poster
                addImdbId(imdbTv?.takeIf { it.startsWith("tt") })
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actorList
                this.recommendations = recs
                addTrailer(trailer)
                this.score = rating?.let { Score.from10(it.toString()) }
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, "movie|$id|0|0|${imdb ?: ""}") {
            this.posterUrl = poster
            addImdbId(imdb?.takeIf { it.startsWith("tt") })
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = actorList
            this.recommendations = recs
            this.duration = o.optInt("runtime", 0).takeIf { it > 0 }
            addTrailer(trailer)
            this.score = rating?.let { Score.from10(it.toString()) }
        }
    }

    // ── Streams ────────────────────────────────────────────────────────────────

    /** The CDN host every ".../hls3/..." link is served from today (evdomain.txt), or null. */
    private suspend fun evOrigin(): String? = runCatching {
        val u = URI(app.get("${raw}evdomain.txt?t=${System.currentTimeMillis()}", timeout = 10L).text.trim())
        if (u.scheme == "https" && !u.host.isNullOrBlank()) "https://${u.host}" else null
    }.getOrNull()

    private fun withEv(url: String, ev: String?): String {
        if (ev == null || !url.contains("/hls3/")) return url
        return runCatching {
            val u = URI(url)
            ev + url.substring("${u.scheme}://${u.rawAuthority}".length)
        }.getOrDefault(url)
    }

    private fun isDirect(url: String): Boolean =
        Regex("""\.(mp4|webm|mkv|m4v|mov)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url.substringBefore('#'))

    /** The stream URL one server holds for this title, or null. */
    private suspend fun serverUrl(dir: String, type: String, id: String, season: Int, episode: Int): String? {
        return runCatching {
            if (type == "movie") {
                val r = app.get("$raw$dir/movie/$id", timeout = 15L)
                r.text.trim().takeIf { r.isSuccessful && it.startsWith("http") }
            } else {
                val r = app.get("$raw$dir/tv/$id/S$season.json", timeout = 15L)
                if (!r.isSuccessful) null
                else JSONObject(r.text).optString(episode.toString()).trim().takeIf { it.startsWith("http") }
            }
        }.getOrNull()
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
        val p = data.split('|')
        val type = p.getOrNull(0).orEmpty().substringAfterLast('/') // Cloudstream puts mainUrl in front of episode data
        val id = p.getOrNull(1).orEmpty()
        val season = p.getOrNull(2)?.toIntOrNull() ?: 0
        val episode = p.getOrNull(3)?.toIntOrNull() ?: 0
        val imdb = p.getOrNull(4).orEmpty()
        if (type.isBlank() || id.isBlank()) return false

        // the default server lives under "hls", the extra ones under their own names
        val servers = listOf("hls" to "Server 1", "orion" to "Orion", "bigbang" to "Big Bang", "kisskh" to "KissKH")
        val (ev, found) = coroutineScope {
            val evJob = async { evOrigin() }
            val jobs = servers.map { (dir, label) -> async { Triple(dir, label, serverUrl(dir, type, id, season, episode)) } }
            evJob.await() to jobs.map { it.await() }
        }

        var any = false
        var subsDone = false
        for ((_, label, link) in found) {
            if (link == null) continue
            if (link.contains('#')) { // an embed page
                any = loadExtractor(link, playerSite, subtitleCallback, callback) || any
                continue
            }
            val play = withEv(link, ev)
            val kind = if (isDirect(play)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            callback.invoke(
                newExtractorLink(name, "$name · $label", play, kind) {
                    this.referer = mainUrl + "/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl)
                }
            )
            any = true
            if (!subsDone) { subsDone = true; urlsetSubtitles(link, subtitleCallback) }
        }
        if (any) externalSubtitles(type, id, season, episode, imdb, subtitleCallback)
        return any
    }

    // ── Subtitles ──────────────────────────────────────────────────────────────

    private val langs = linkedMapOf(
        "eng" to "English", "hin" to "Hindi", "spa" to "Spanish", "fre" to "French", "ger" to "German",
        "ita" to "Italian", "por" to "Portuguese", "rus" to "Russian", "zho" to "Chinese", "ara" to "Arabic",
        "kor" to "Korean", "jpn" to "Japanese", "tam" to "Tamil", "tel" to "Telugu", "kan" to "Kannada",
        "mal" to "Malayalam"
    )

    /** .vtt files that sit beside an /hls3/ stream: <srv>.<cdn>/vtt/<prefix>/<folder>/<file>_<lang>.vtt */
    private suspend fun urlsetSubtitles(stream: String, out: (SubtitleFile) -> Unit) {
        val path = runCatching { URI(stream).path }.getOrNull() ?: return
        val m = Regex("""/([^/]+)/hls3/([^/]+)/([^/]+)/([^/]+)_(?:,|[nhl]/)""").find(path) ?: return
        val (srv, prefix, folder, file) = m.destructured
        coroutineScope {
            langs.map { (code, label) ->
                async {
                    for (cdn in listOf("acek-cdn.com", "dramiyos-cdn.com")) {
                        val u = "https://${srv.lowercase()}.$cdn/vtt/$prefix/$folder/${file}_$code.vtt"
                        val ok = runCatching {
                            val r = app.get(u, timeout = 8L)
                            r.isSuccessful && r.text.contains("WEBVTT")
                        }.getOrDefault(false)
                        if (ok) { out(SubtitleFile(label, u)); break }
                    }
                }
            }.forEach { it.await() }
        }
    }

    /** subtitles.vidy.st/search?id=<imdb>[&season=&episode=] -> [{url, display, language}] */
    private suspend fun externalSubtitles(type: String, id: String, season: Int, episode: Int, imdbHint: String, out: (SubtitleFile) -> Unit) {
        val imdb = imdbHint.ifBlank {
            tmdb("/$type/$id/external_ids")?.optString("imdb_id").orEmpty()
        }
        if (imdb.isBlank()) return
        val q = if (type == "tv") "&season=$season&episode=$episode" else ""
        val arr = runCatching { JSONArray(app.get("https://subtitles.vidy.st/search?id=$imdb$q", timeout = 15L).text) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val u = o.optString("url").ifBlank { continue }
            val label = o.optString("display").ifBlank { o.optString("language") }.ifBlank { "Subtitle" }
            out(SubtitleFile(label + if (o.optBoolean("isHearingImpaired")) " [CC]" else "", u))
        }
    }
}
