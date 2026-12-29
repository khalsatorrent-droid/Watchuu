package com.watchuu.movieboxweb

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * MovieBox (moviebox.ac) - movies, TV shows, anime and short dramas.
 *
 * Lists, search and details come from the site's JSON API with the anonymous token it gives
 * every visitor. Streams are only handed out to the title's own web page, so that page is
 * opened in a hidden WebView, which asks for the stream and passes the answer back.
 */
class MovieBoxWebProvider : MainAPI() {
    override var mainUrl = "https://moviebox.ac"
    override var name = "MovieBox Web"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes =
        setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama)

    private val api = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val json = "application/json".toMediaType()
    private val tokenTag = Regex("\"token\":\"([^\"]+)\"")

    @Volatile
    private var token: String? = null

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "1|Hottest|" to "Popular Movies",
        "2|Hottest|" to "Popular TV Shows",
        "1|Latest|" to "New Movies",
        "2|Latest|" to "New TV Shows",
        "1006|ForYou|" to "Anime",
        "1|Hottest|Action" to "Action",
        "1|Hottest|Comedy" to "Comedy",
        "1|Hottest|Horror" to "Horror",
        "1|Hottest|Romance" to "Romance",
    )

    // ---------------------------------------------------------------- API

    private suspend fun visitorToken(): String {
        token?.let { return it }
        val user = app.get(
            "$api/home-v2?host=moviebox.ac",
            referer = "$mainUrl/",
            headers = mapOf("Origin" to mainUrl),
            timeout = 25L,
        ).headers["x-user"].orEmpty()
        return tokenTag.find(user)?.groupValues?.get(1)?.also { token = it }
            ?: throw ErrorLoadingException("MovieBox did not answer. Your internet provider may block it.")
    }

    private suspend fun call(path: String, body: JSONObject? = null): JSONObject {
        val headers = mapOf("Origin" to mainUrl, "Authorization" to "Bearer ${visitorToken()}")
        val text = if (body == null) {
            app.get("$api/$path", referer = "$mainUrl/", headers = headers, timeout = 25L).text
        } else {
            app.post(
                "$api/$path",
                referer = "$mainUrl/",
                headers = headers,
                requestBody = body.toString().toRequestBody(json),
                timeout = 25L,
            ).text
        }
        val answer = JSONObject(text)
        return answer.optJSONObject("data") ?: run {
            token = null
            throw ErrorLoadingException(answer.optString("message").ifBlank { "No data" })
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

    // ---------------------------------------------------------------- catalogue

    private fun items(data: JSONObject): List<SearchResponse> =
        (data.optJSONArray("items") ?: data.optJSONArray("subjectList")).objects()
            .mapNotNull { toCard(it) }.distinctBy { it.url }

    private fun toCard(o: JSONObject): SearchResponse? {
        val title = o.str("title") ?: return null
        val path = o.str("detailPath") ?: return null
        val id = o.str("subjectId") ?: return null
        val url = "$mainUrl/play/$path?id=$id"
        val poster = o.optJSONObject("cover")?.str("url")
        val year = o.str("releaseDate")?.take(4)?.toIntOrNull()
        return when (o.optInt("subjectType")) {
            1 -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
            2, 7 -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            else -> null // Music, games and other non-video entries.
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = if (request.data == "trending") {
            call("subject/trending?page=${page - 1}&perPage=24")
        } else {
            val (channel, sort, genre) = request.data.split('|')
            val body = JSONObject().put("channelId", channel.toInt()).put("page", page)
                .put("perPage", 24).put("sort", sort)
            if (genre.isNotEmpty()) body.put("genre", genre)
            call("subject/filter", body)
        }
        val more = data.optJSONObject("pager")?.optBoolean("hasMore") ?: false
        return newHomePageResponse(request.name, items(data), hasNext = more)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        return items(
            call(
                "subject/search",
                JSONObject().put("keyword", term).put("page", 1).put("perPage", 30).put("subjectType", 0),
            )
        )
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val path = url.substringBefore('?').substringAfterLast('/')
        val data = call("detail?detailPath=$path")
        val o = data.optJSONObject("subject") ?: return null
        val id = o.str("subjectId") ?: return null
        val title = o.str("title") ?: return null
        val poster = o.optJSONObject("cover")?.str("url")
        val plot = o.str("description")
        val year = o.str("releaseDate")?.take(4)?.toIntOrNull()
        val tags = o.str("genre")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        val rating = o.str("imdbRatingValue")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        val seasons = data.optJSONObject("resource")?.optJSONArray("seasons").objects()

        if (o.optInt("subjectType") == 1) {
            return newMovieLoadResponse(title, url, TvType.Movie, "$path|$id|0|0") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.duration = (o.optInt("duration") / 60).takeIf { it > 0 }
            }
        }

        val episodes = seasons.flatMap { s ->
            val number = s.optInt("se", 1)
            // "allEp" lists the uploaded episodes when some are missing.
            val list = s.str("allEp")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
                ?.takeIf { it.isNotEmpty() } ?: (1..s.optInt("maxEp")).toList()
            list.map { e ->
                newEpisode("$path|$id|$number|$e") {
                    this.season = number
                    this.episode = e
                }
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = Score.from10(rating)
        }
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { cb ->
            loadLinksRaw(data, subtitleCallback, cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split('|')
        if (parts.size < 4) return false
        val (rawPath, id, season, episode) = parts
        // Cloudstream puts mainUrl in front of episode data; the site wants only the page name.
        val path = rawPath.substringAfterLast('/')

        val answer = WebViewResolver(
            interceptUrl = Regex(DONE),
            useOkhttp = false,
            script = pageScript(path, id, season, episode),
            timeout = 45_000L,
        ).resolveUsingWebView("$mainUrl/play/$path?id=$id&page_from=home&type=/movie/detail", "$mainUrl/")
            .first?.url?.queryParameter("d") ?: return false

        val o = JSONObject(answer)
        var found = false
        o.optJSONArray("s").objects().forEach { s ->
            val link = s.str("u") ?: return@forEach
            found = true
            callback(
                newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                    this.referer = "$mainUrl/"
                    this.quality = s.str("r")?.toIntOrNull() ?: Qualities.Unknown.value
                }
            )
        }
        o.optJSONArray("d").objects().forEach { s ->
            val link = s.str("u") ?: return@forEach
            val key = s.str("k")
            val sign = s.str("c")
            found = true
            callback(
                newExtractorLink(name, "$name (DASH, H.265)", link, ExtractorLinkType.DASH) {
                    this.referer = "$mainUrl/"
                    this.quality = s.str("r")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
                        ?.maxOrNull() ?: Qualities.Unknown.value
                    if (key != null && sign != null) this.headers = mapOf(key to sign)
                }
            )
        }
        o.optJSONArray("t").objects().forEach { t ->
            val link = t.str("u") ?: return@forEach
            subtitleCallback(newSubtitleFile(t.str("l") ?: "Unknown", link))
        }
        return found
    }

    /**
     * Runs in the title's page: asks for the stream, then its subtitles, and requests an
     * address that WebViewResolver catches, carrying the result. The visitor cookie may not be
     * set yet on the first try, so an empty answer or the short placeholder clip is retried.
     */
    private fun pageScript(path: String, id: String, season: String, episode: String): String {
        val play = "/wefeed-h5api-bff/subject/play?subjectId=$id&se=$season&ep=$episode" +
            "&detailPath=$path&streamSignType=1"
        val captions = "$api/subject/caption?subjectId=$id&detailPath=$path"
        return """
            (function(){
              if (window.__wt || location.host !== 'moviebox.ac' || location.pathname.indexOf('/play/') !== 0) return;
              window.__wt = 1;
              var tries = 0;
              function real(x){ return x.url && x.url.indexOf('/other/') < 0; }
              function done(s, d, t){
                var out = {
                  s: s.map(function(x){ return {u: x.url, r: x.resolutions}; }),
                  d: d.map(function(x){ return {u: x.url, r: x.resolutions, k: x.signHeaderKey, c: x.signCookie}; }),
                  t: t.map(function(x){ return {u: x.url, l: x.lanName}; })
                };
                fetch('$DONE?d=' + encodeURIComponent(JSON.stringify(out)));
              }
              function again(){ if (++tries < 12) setTimeout(ask, 1500); else done([], [], []); }
              function ask(){
                fetch('$play').then(function(r){ return r.json(); }).then(function(j){
                  var v = j.data || {}, s = (v.streams || []).filter(real), d = (v.dash || []).filter(real);
                  if (!s.length && !d.length) return again();
                  var f = s[0] || d[0];
                  fetch('$captions&format=' + f.format + '&id=' + f.id)
                    .then(function(r){ return r.json(); })
                    .then(function(c){ done(s, d, (c.data && c.data.captions) || []); })
                    .catch(function(){ done(s, d, []); });
                }).catch(again);
              }
              ask();
            })();
        """.trimIndent()
    }

    companion object {
        private const val DONE = "/watchuu-done"
    }
}
