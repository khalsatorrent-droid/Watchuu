package com.watchuu.mydrama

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
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject

/**
 * My Drama (my-drama.com, app.dashdramas.com) - short dramas.
 *
 * The public Next.js site ships the whole catalogue in its RSC payload:
 *  - /all-series, /genres/{slug}, /collections/{slug}  -> series cards
 *  - /series/{slug}-{videoId} -> seriesData + the full "videos" array. Every episode,
 *    including the ones the app marks as paid (isFree=false, price=99), carries its
 *    videoUrl (HLS), per-language videoUrls and per-language "subs" WebVTT tracks.
 *  - /video/{videoId} -> JSON-LD VideoObject with contentUrl
 *  - /sitemap-series.xml -> every series URL (used for search)
 *
 * That means the extension plays every episode in full - the same unlocked state the
 * modded APK provides - with all subtitle languages, without an account.
 */
class MyDramaProvider : MainAPI() {
    companion object {
        private const val TAG = "MyDrama"
        const val SITE = "https://my-drama.com"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override var mainUrl = SITE
    override var name = "My Drama"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "all|" to "All Series",
        "genre|trending" to "Trending",
        "genre|revenge" to "Revenge",
        "genre|loveTriangle" to "Love Triangle",
        "genre|billionaire" to "Billionaire",
        "genre|werewolves" to "Werewolves",
        "genre|fantasy" to "Fantasy",
        "genre|mafia" to "Mafia",
        "genre|thriller" to "Thriller",
        "collection|best-romance" to "Best Romance",
        "collection|christmas" to "Christmas",
        "collection|hidden-gems" to "Hidden Gems",
    )

    private fun dbg(msg: String) {
        if (MyDramaSettings.debugLog) {
            Log.d(TAG, msg)
            MyDramaSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- http

    private fun webHeaders(): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    private suspend fun getHtml(path: String): String {
        val url = if (path.startsWith("http")) path else SITE + path
        val res = app.get(url, headers = webHeaders(), timeout = 60L)
        if (res.code !in 200..299) throw ErrorLoadingException("My Drama ${res.code}: $url")
        return res.text
    }

    // ---------------------------------------------------------------- RSC helpers

    /** Rebuilds the React Server Components flight text from self.__next_f.push chunks. */
    private fun rscText(html: String): String {
        val sb = StringBuilder()
        val re = Regex("""self\.__next_f\.push\(\[1,("(?:[^"\\]|\\.)*")\]\)""")
        for (m in re.findAll(html)) {
            try {
                sb.append(JSONObject("{\"s\":${m.groupValues[1]}}").getString("s"))
            } catch (_: Throwable) {
            }
        }
        return sb.toString()
    }

    /** Extracts a balanced JSON object/array that follows "key": in raw text. */
    private fun balancedAt(raw: String, from: Int): String? {
        var i = from
        while (i < raw.length && raw[i].isWhitespace()) i++
        if (i >= raw.length || (raw[i] != '{' && raw[i] != '[')) return null
        val open = raw[i]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inStr = false
        var esc = false
        for (j in i until raw.length) {
            val ch = raw[j]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
            } else {
                when (ch) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return raw.substring(i, j + 1)
                    }
                }
            }
        }
        return null
    }

    private fun extractJson(raw: String, key: String): String? {
        val marker = "\"$key\":"
        var idx = raw.indexOf(marker)
        while (idx >= 0) {
            balancedAt(raw, idx + marker.length)?.let { return it }
            idx = raw.indexOf(marker, idx + marker.length)
        }
        return null
    }

    private fun allJsonValues(raw: String, key: String): List<String> {
        val marker = "\"$key\":"
        val out = ArrayList<String>()
        var idx = raw.indexOf(marker)
        while (idx >= 0) {
            balancedAt(raw, idx + marker.length)?.let { out.add(it) }
            idx = raw.indexOf(marker, idx + marker.length)
        }
        return out
    }

    private fun bestSeriesData(rsc: String): JSONObject? {
        for (v in allJsonValues(rsc, "seriesData")) {
            try {
                val o = JSONObject(v)
                if (o.has("name")) return o
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun bestVideos(rsc: String): JSONArray {
        var best = JSONArray()
        for (v in allJsonValues(rsc, "videos")) {
            try {
                val a = JSONArray(v)
                if (a.length() > best.length()) best = a
            } catch (_: Throwable) {
            }
        }
        return best
    }

    private fun seriesItems(rsc: String): List<SearchResponse> {
        val out = LinkedHashMap<String, SearchResponse>()
        val marker = "\"seriesItem\":"
        var idx = rsc.indexOf(marker)
        while (idx >= 0) {
            val start = idx + marker.length
            val json = balancedAt(rsc, start)
            if (json != null) {
                try {
                    seriesSearch(JSONObject(json))?.let { out[it.url] = it }
                } catch (_: Throwable) {
                }
            }
            idx = rsc.indexOf(marker, start)
        }
        return out.values.toList()
    }

    private fun seriesSearch(o: JSONObject): SearchResponse? {
        val name = o.optString("name").trim().ifBlank { return null }
        val slug = o.optString("slug").trim()
        val videoId = o.optString("videoId").trim()
        val url = when {
            slug.isNotBlank() && videoId.isNotBlank() -> "$SITE/series/$slug-$videoId"
            slug.isNotBlank() -> "$SITE/series/$slug"
            else -> return null
        }
        return newTvSeriesSearchResponse(name, url, TvType.TvSeries) {
            this.posterUrl = o.optString("coverUrl").ifBlank { null }
            this.episodes = o.optInt("totalEpisodes", 0).takeIf { it > 0 }
        }
    }

    // ---------------------------------------------------------------- catalogue

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val kind = parts.getOrElse(0) { "all" }
        val slug = parts.getOrElse(1) { "" }
        var items = emptyList<SearchResponse>()
        var hasNext = false
        try {
            if (kind == "all") {
                val all = sitemapSeries()
                val from = (page - 1) * 20
                items = all.drop(from).take(20)
                hasNext = from + 20 < all.size
            } else {
                val path = if (kind == "genre") "/genres/$slug" else "/collections/$slug"
                items = seriesItems(rscText(getHtml(path)))
            }
        } catch (e: Throwable) {
            dbg("main page ${request.name} page $page failed: ${e.message}")
        }
        dbg("main page ${request.name} page $page -> ${items.size} (hasNext=$hasNext)")
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        val out = ArrayList<SearchResponse>()
        try {
            for (item in sitemapSeries()) {
                if (!item.name.lowercase().contains(q) && !item.url.lowercase().contains(q)) continue
                out.add(item)
                if (out.size >= 80) break
            }
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
        }
        dbg("search '$q' -> ${out.size}")
        return out
    }

    @Volatile
    private var sitemapCache: List<SearchResponse>? = null

    private suspend fun sitemapSeries(): List<SearchResponse> {
        sitemapCache?.let { return it }
        val xml = getHtml("/sitemap-series.xml")
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (m in Regex("<loc>([^<]+)</loc>").findAll(xml)) {
            val url = m.groupValues[1].trim()
            if (!url.contains("/series/") || !seen.add(url)) continue
            val slug = url.substringAfter("/series/").trim('/')
            out.add(newTvSeriesSearchResponse(titleFromSlug(slug), url, TvType.TvSeries))
        }
        sitemapCache = out
        dbg("sitemap -> ${out.size} series")
        return out
    }

    private fun titleFromSlug(slug: String): String {
        var s = slug
        s = s.replace(Regex("-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("-[A-Za-z0-9]{20}$"), "")
        return s.split("-", "_").filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? {
        return try {
            if (url.contains("/video/")) loadVideo(url) else loadSeries(url)
        } catch (e: Throwable) {
            dbg("load $url failed: ${e.message}")
            null
        }
    }

    private val rscCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun seriesRsc(url: String): String {
        rscCache[url]?.let { return it }
        val rsc = rscText(getHtml(url))
        if (rscCache.size > 24) rscCache.clear()
        rscCache[url] = rsc
        return rsc
    }

    private fun tagsOf(series: JSONObject): List<String> {
        val out = ArrayList<String>()
        val arr = series.optJSONArray("initialTags") ?: return out
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.optString("title")?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
        }
        return out
    }

    private fun actorsOf(series: JSONObject): List<ActorData> {
        val out = ArrayList<ActorData>()
        val arr = series.optJSONArray("castActors") ?: return out
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val n = a.optString("name").trim().ifBlank { continue }
            out.add(ActorData(Actor(n)))
        }
        return out
    }

    private suspend fun loadSeries(url: String): LoadResponse? {
        dbg("load series $url")
        val rsc = seriesRsc(url)
        val series = bestSeriesData(rsc) ?: run {
            dbg("no seriesData in $url")
            return null
        }
        val title = series.optString("name").trim().ifBlank { return null }
        val poster = series.optString("coverUrl").ifBlank { null }
        val plot = series.optString("description").ifBlank { null }
        val year = series.optString("releaseDate").take(4).toIntOrNull()
        val score = series.optString("rating").toDoubleOrNull()?.takeIf { it > 0 }?.let { Score.from10(it) }
        val tags = tagsOf(series)
        val actors = actorsOf(series)

        val episodes = ArrayList<Episode>()
        val videos = bestVideos(rsc)
        dbg("videos=${videos.length()}")
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val videoUrl = v.optString("videoUrl").trim()
            if (videoUrl.isBlank()) continue
            val subs = v.optJSONObject("subs") ?: JSONObject()
            val payload = JSONObject()
                .put("u", videoUrl)
                .put("t", v.optString("title"))
                .put("s", subs)
            val pos = v.optInt("position", i + 1)
            val ep = newEpisode(payload.toString(), fix = false)
            ep.name = v.optString("title").ifBlank { "Episode $pos" }
            ep.episode = pos
            ep.season = 1
            ep.posterUrl = v.optString("posterUrl").ifBlank { poster }
            ep.runTime = v.optDouble("duration", 0.0).toInt().takeIf { it > 0 }
            episodes.add(ep)
        }
        dbg("series '$title' episodes=${episodes.size}")

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.score = score
            this.actors = actors
        }
    }

    private suspend fun loadVideo(url: String): LoadResponse? {
        dbg("load video $url")
        val html = getHtml(url)
        val name = Regex("<meta[^>]+property=\"og:title\"[^>]+content=\"([^\"]+)\"")
            .find(html)?.groupValues?.get(1)
            ?: Regex("\"name\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: "My Drama Video"
        val plot = Regex("\"description\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(html)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")?.replace("\\n", "\n")
        val poster = Regex("\"thumbnailUrl\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        val contentUrl = Regex("\"contentUrl\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?: return null
        val subs = JSONObject()
        val rsc = rscText(html)
        val subsJson = extractJson(rsc, "subs")
        if (subsJson != null) {
            try {
                val o = JSONObject(subsJson)
                for (k in o.keys()) subs.put(k, o.optString(k))
            } catch (_: Throwable) {
            }
        }
        val payload = JSONObject().put("u", contentUrl).put("t", name).put("s", subs)
        return newMovieLoadResponse(name, url, TvType.Movie, payload.toString()) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    // ---------------------------------------------------------------- playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = try {
            JSONObject(data)
        } catch (_: Throwable) {
            return false
        }
        val stream = payload.optString("u")
        if (stream.isBlank()) return false
        val title = payload.optString("t").ifBlank { name }
        dbg("loadLinks '$title' $stream")

        callback.invoke(
            newExtractorLink(name, title, stream, ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
                this.referer = "$SITE/"
                this.headers = mapOf("Referer" to "$SITE/", "User-Agent" to BROWSER_UA)
            }
        )
        val subs = payload.optJSONObject("s") ?: JSONObject()
        for (lang in subs.keys()) {
            val u = subs.optString(lang)
            if (u.isBlank()) continue
            subtitleCallback.invoke(newSubtitleFile(lang, u))
        }
        return true
    }
}
