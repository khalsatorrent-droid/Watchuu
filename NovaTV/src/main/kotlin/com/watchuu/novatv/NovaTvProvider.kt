package com.watchuu.novatv

import android.util.Log
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * NovaTV (com.okxnet.it) - movies, TV and anime aggregator.
 *
 * The app is a heavily obfuscated aggregator: TMDB metadata plus a few hundred
 * embed/stream providers (VidLink, VidSrc, Videasy, VixSrc, VSembed, Nontongo,
 * Aether, Loklok, file hosts and debrid services) and its own library backend
 * (api.thenos.org, protected by a JWT challenge).
 *
 * This extension ports the catalogue side (TMDB with the app's embedded key) and
 * the provider surface: every embed template found in the APK is offered as a
 * server, and Cloudstream's extractor system resolves the ones it knows. VixSrc
 * is resolved directly (API -> embed -> window.masterPlaylist).
 */
class NovaTvProvider : MainAPI() {
    companion object {
        private const val TAG = "NovaTV"
        const val SITE = "https://novatv.app"
        const val IMAGE = "https://image.tmdb.org/t/p"
        const val DEFAULT_TMDB_KEY = "c103703e120ae8cc73c9248622f3cd1e"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MAX_SEASONS = 30
    }

    override var mainUrl = SITE
    override var name = "NovaTV"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes =
        setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "trending|/trending/all/week|" to "Trending This Week",
        "movies|/movie/popular|" to "Popular Movies",
        "series|/tv/popular|" to "Popular TV Shows",
        "topmovies|/movie/top_rated|" to "Top Rated Movies",
        "toptv|/tv/top_rated|" to "Top Rated TV Shows",
        "nowplaying|/movie/now_playing|" to "Now Playing",
        "airing|/tv/airing_today|" to "Airing Today",
        "animetv|/discover/tv|&with_genres=16&with_original_language=ja" to "Anime Series",
        "animemovie|/discover/movie|&with_genres=16&with_original_language=ja" to "Anime Films",
    )

    private fun dbg(msg: String) {
        if (NovaTvSettings.debugLog) {
            Log.d(TAG, msg)
            NovaTvSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- TMDB

    private fun tmdbKey() = NovaTvSettings.tmdbKey.ifBlank { DEFAULT_TMDB_KEY }

    private suspend fun tmdb(path: String, query: String = ""): JSONObject {
        val url = "https://api.themoviedb.org/3$path?api_key=${tmdbKey()}&language=en-US$query"
        val res = app.get(url, headers = mapOf("Accept" to "application/json", "User-Agent" to UA), timeout = 40L)
        if (res.code !in 200..299) throw ErrorLoadingException("TMDB ${res.code}: $path")
        return JSONObject(res.text)
    }

    private fun img(path: String?, size: String = "w500"): String? =
        if (path.isNullOrBlank()) null else "$IMAGE/$size$path"

    private fun item(o: JSONObject): SearchResponse? {
        val id = o.optInt("id", 0).takeIf { it > 0 } ?: return null
        var type = o.optString("media_type")
        if (type != "movie" && type != "tv") {
            type = if (o.has("name") || o.has("first_air_date")) "tv" else "movie"
        }
        val title = o.optString("title").ifBlank { o.optString("name") }.trim().ifBlank { return null }
        val poster = img(o.optString("poster_path").ifBlank { null })
        val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4).toIntOrNull()
        val url = "$SITE/$type/$id"
        return if (type == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun items(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { item(it)?.let { e -> out[e.url] = e } }
        return out.values.toList()
    }

    private fun tagsOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val g = o.optJSONArray("genres") ?: return out
        for (i in 0 until g.length()) g.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let(out::add)
        return out
    }

    private fun actorsOf(o: JSONObject): List<ActorData> {
        val out = ArrayList<ActorData>()
        val cast = o.optJSONObject("credits")?.optJSONArray("cast") ?: return out
        for (i in 0 until minOf(cast.length(), 30)) {
            val c = cast.optJSONObject(i) ?: continue
            val n = c.optString("name").trim().ifBlank { continue }
            out.add(ActorData(Actor(n, img(c.optString("profile_path").ifBlank { null }, "w185"))))
        }
        return out
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val path = parts.getOrElse(1) { "/movie/popular" }
        val extra = parts.getOrElse(2) { "" }
        var list = emptyList<SearchResponse>()
        var hasNext = false
        try {
            val json = tmdb(path, "&page=$page$extra")
            list = items(json.optJSONArray("results"))
            hasNext = page < json.optInt("total_pages", 0)
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${list.size}")
        return newHomePageResponse(request.name, list, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            items(tmdb("/search/multi", "&query=${URLEncoder.encode(q, "UTF-8")}&page=1").optJSONArray("results"))
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------- details

    private fun idFromUrl(url: String): Pair<String, Int>? {
        val rest = url.substringAfter("$SITE/", url).substringBefore("?").trim('/')
        val type = rest.substringBefore("/")
        val id = rest.substringAfter("/", "").toIntOrNull() ?: return null
        return type to id
    }

    override suspend fun load(url: String): LoadResponse? {
        val (type, id) = idFromUrl(url) ?: return null
        dbg("load $type/$id")
        return if (type == "tv") loadTv(url, id) else loadMovie(url, id)
    }

    private suspend fun loadMovie(url: String, id: Int): LoadResponse? {
        val t = tmdb("/movie/$id", "&append_to_response=credits,recommendations")
        val title = t.optString("title").trim().ifBlank { return null }
        val recs = items(t.optJSONObject("recommendations")?.optJSONArray("results"))
        return newMovieLoadResponse(title, url, TvType.Movie, "movie|$id") {
            this.posterUrl = img(t.optString("poster_path").ifBlank { null })
            this.backgroundPosterUrl = img(t.optString("backdrop_path").ifBlank { null }, "w780")
            this.plot = t.optString("overview").ifBlank { null }
            this.tags = tagsOf(t)
            this.year = t.optString("release_date").take(4).toIntOrNull()
            this.score = t.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { Score.from10(it) }
            this.actors = actorsOf(t)
            this.duration = t.optInt("runtime", 0).takeIf { it > 0 }
            this.recommendations = if (recs.isEmpty()) null else recs
        }
    }

    private suspend fun loadTv(url: String, id: Int): LoadResponse? {
        val t = tmdb("/tv/$id", "&append_to_response=credits,recommendations")
        val title = t.optString("name").trim().ifBlank { return null }
        val recs = items(t.optJSONObject("recommendations")?.optJSONArray("results"))
        val seasons = ArrayList<Int>()
        val arr = t.optJSONArray("seasons")
        if (arr != null) for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i)?.optInt("season_number", -1) ?: -1
            if (n > 0) seasons.add(n)
        }
        if (seasons.isEmpty()) seasons.add(1)

        val episodes = ArrayList<Episode>()
        for (chunk in seasons.take(MAX_SEASONS).chunked(4)) {
            val fetched = coroutineScope {
                chunk.map { sn ->
                    async {
                        sn to try {
                            tmdb("/tv/$id/season/$sn")
                        } catch (e: Throwable) {
                            dbg("season $sn failed: ${e.message}")
                            null
                        }
                    }
                }.awaitAll()
            }
            for ((sn, seasonJson) in fetched) {
                if (seasonJson == null) continue
                val eps = seasonJson.optJSONArray("episodes") ?: continue
                for (i in 0 until eps.length()) {
                    val e = eps.optJSONObject(i) ?: continue
                    val no = e.optInt("episode_number", i + 1)
                    val ep = newEpisode("tv|$id|$sn|$no", fix = false)
                    ep.name = e.optString("name").trim().ifBlank { "Episode $no" }
                    ep.season = sn
                    ep.episode = no
                    ep.posterUrl = img(e.optString("still_path").ifBlank { null })
                    ep.description = e.optString("overview").ifBlank { null }
                    ep.runTime = (e.optInt("runtime", 0) * 60).takeIf { it > 0 }
                    ep.addDate(e.optString("air_date").ifBlank { null })
                    episodes.add(ep)
                }
            }
        }
        dbg("tv $id episodes=${episodes.size}")
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = img(t.optString("poster_path").ifBlank { null })
            this.backgroundPosterUrl = img(t.optString("backdrop_path").ifBlank { null }, "w780")
            this.plot = t.optString("overview").ifBlank { null }
            this.tags = tagsOf(t)
            this.year = t.optString("first_air_date").take(4).toIntOrNull()
            this.score = t.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { Score.from10(it) }
            this.actors = actorsOf(t)
            this.recommendations = if (recs.isEmpty()) null else recs
        }
    }

    // ---------------------------------------------------------------- providers

    /** Embed templates taken from the NovaTV APK (movie / tv). */
    private data class Src(val label: String, val movie: String, val tv: String? = null)

    private val sources = listOf(
        Src("VidLink", "https://vidlink.pro/movie/{id}", "https://vidlink.pro/tv/{id}/{s}/{e}"),
        Src("VidSrc", "https://vidsrc.to/embed/movie/{id}", "https://vidsrc.to/embed/tv/{id}/{s}/{e}"),
        Src("VidSrc.me", "https://vidsrc.me/embed/movie?tmdb={id}", "https://vidsrc.me/embed/tv?tmdb={id}&season={s}&episode={e}"),
        Src("VidSrc.cc", "https://vidsrc.cc/v2/embed/movie/{id}", "https://vidsrc.cc/v2/embed/tv/{id}/{s}/{e}"),
        Src("VidSrc.stream", "https://vidsrc.stream/embed/movie/{id}", "https://vidsrc.stream/embed/tv/{id}/{s}/{e}"),
        Src("VSembed", "https://vsembed.ru/embed/movie/{id}", "https://vsembed.ru/embed/tv/{id}/{s}/{e}"),
        Src("Nontongo", "https://www.nontongo.win/embed/movie/{id}", "https://www.nontongo.win/embed/tv/{id}/{s}/{e}"),
        Src("BlackVid", "https://blackvid.space/embed?tmdb={id}", "https://blackvid.space/embed?tmdb={id}&season={s}&episode={e}"),
        Src("Vimeus", "https://vimeus.com/e/film?tmdb={id}", "https://vimeus.com/e/serie?tmdb={id}"),
        Src("Aether", "https://aether.cx/media/tmdb-movie-{id}", "https://aether.cx/media/tmdb-tv-{id}-{s}-{e}"),
        Src("2Embed", "https://www.2embed.cc/embed/{id}", "https://www.2embed.cc/embedtv/{id}&s={s}&e={e}"),
        Src("MultiEmbed", "https://multiembed.mov/?video_id={id}&tmdb=1", "https://multiembed.mov/?video_id={id}&tmdb=1&s={s}&e={e}"),
        Src("Embed69", "https://embed69.org/f/{id}", "https://embed69.org/f/{id}"),
        Src("GmPlayer", "https://gmplayer.xyz/player/index.php?data={id}", null),
        Src("GDrivePlayer", "https://databasegdriveplayer.xyz/player.php?imdb={id}", null),
    )

    private fun vixHeaders(origin: String) = mapOf(
        "User-Agent" to UA,
        "Referer" to "$origin/",
        "Origin" to origin,
        "Accept" to "*/*",
    )

    /** VixSrc: /api/{movie|tv}/id -> {src} -> embed -> window.masterPlaylist. */
    private suspend fun vixSrc(
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            val api = if (season == null) "https://vixsrc.to/api/movie/$tmdbId?lang=en"
            else "https://vixsrc.to/api/tv/$tmdbId/$season/$episode?lang=en"
            val res = app.get(
                api,
                headers = vixHeaders("https://vixsrc.to") + ("X-Requested-With" to "XMLHttpRequest"),
                timeout = 30L,
            )
            val src = JSONObject(res.text).optString("src").trimStart('/').ifBlank { return false }
            val embed = "https://vixsrc.to/$src"
            val page = app.get(
                embed,
                headers = vixHeaders("https://vixsrc.to"),
                cookies = res.cookies,
                timeout = 30L,
            )
            val playlist = page.text.substringAfter("window.masterPlaylist", "")
            fun grab(k: String) = Regex("""['"]?$k['"]?\s*:\s*['"]([^'"]*)['"]""")
                .find(playlist)?.groupValues?.get(1)
            val token = grab("token") ?: return false
            val expires = grab("expires") ?: return false
            val master = grab("url") ?: return false
            val q = "token=${URLEncoder.encode(token, "UTF-8")}&expires=${URLEncoder.encode(expires, "UTF-8")}&lang=en"
            val stream = master + (if (master.contains("?")) "&" else "?") + q
            callback.invoke(
                newExtractorLink(name, "$name · VixSrc", stream, ExtractorLinkType.M3U8) {
                    this.quality = Qualities.P1080.value
                    this.referer = "https://vixsrc.to/"
                    this.headers = mapOf("Referer" to "https://vixsrc.to/", "Origin" to "https://vixsrc.to")
                }
            )
            true
        } catch (e: Throwable) {
            dbg("vixsrc failed: ${e.message}")
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split("|")
        val type = parts.getOrNull(0) ?: return false
        val id = parts.getOrNull(1)?.toIntOrNull() ?: return false
        val season = parts.getOrNull(2)?.toIntOrNull()
        val episode = parts.getOrNull(3)?.toIntOrNull()
        dbg("loadLinks $type/$id s=$season e=$episode")

        var emitted = 0
        if (vixSrc(id, season, episode, callback)) emitted++

        for (src in sources) {
            val template = if (type == "tv") src.tv ?: continue else src.movie
            val url = template
                .replace("{id}", id.toString())
                .replace("{s}", (season ?: 1).toString())
                .replace("{e}", (episode ?: 1).toString())
            try {
                if (loadExtractor(url, "$SITE/", subtitleCallback, callback)) {
                    emitted++
                    dbg("resolved ${src.label}")
                }
            } catch (e: Throwable) {
                dbg("${src.label} failed: ${e.message}")
            }
        }
        dbg("loadLinks emitted=$emitted")
        if (emitted == 0) throw ErrorLoadingException("NovaTV: no provider could resolve this title right now")
        return true
    }
}
