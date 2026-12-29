package com.watchuu.omoiko

import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Omoiko (omoiko.com), anime with subs and dubs.
 *
 *  - rows: /api/v1/home, /api/v1/trending?range=, /api/v1/browse?sort=&genre=&format=&page=
 *  - search: /api/v1/browse?q=; details: /api/v1/anime/{title}; episode counts: /api/langs/{title}
 *  - video: /api/stream/{title}/{episode}/{sub|hard|dub}; `alt=1&at=N` asks for the source after number N
 *  - a title is known by a six-letter code, and an episode by a code made from title and number ([episodeCode])
 */
class OmoikoProvider : MainAPI() {
    override var mainUrl = "https://omoiko.com"
    override var name = "Omoiko"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "trending?range=day" to "Trending Today",
        "home#latest" to "Latest Episodes",
        "home#latestDub" to "Latest Dubs",
        "home#season" to "This Season",
        "browse?sort=POPULARITY_DESC" to "Most Popular",
        "home#top" to "Top Rated",
        "browse?format=MOVIE&sort=POPULARITY_DESC" to "Movies",
        "browse?genre=Action&sort=POPULARITY_DESC" to "Action",
        "browse?genre=Romance&sort=POPULARITY_DESC" to "Romance",
        "browse?genre=Comedy&sort=POPULARITY_DESC" to "Comedy",
        "browse?genre=Fantasy&sort=POPULARITY_DESC" to "Fantasy",
    )

    // ------------------------------------------------------------------ data

    private class CheckNeeded : Exception("Omoiko wants a human check: open this extension's settings and complete it")

    private suspend fun ask(path: String): JSONObject {
        val headers = HashMap<String, String>()
        headers["User-Agent"] = UA
        // a check completed in the extension's settings is remembered by this cookie
        CookieManager.getInstance().getCookie(mainUrl)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        val r = app.get("$mainUrl/api/$path", referer = "$mainUrl/", headers = headers, timeout = 30L)
        val o = runCatching { JSONObject(r.text) }.getOrNull()
        if (o?.optBoolean("human") == true) throw CheckNeeded()
        return o ?: throw ErrorLoadingException("Omoiko did not answer (${r.code})")
    }

    private fun JSONArray?.items(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key)
    private fun full(path: String): String? = when {
        path.isBlank() -> null
        path.startsWith("/") -> mainUrl + path
        else -> path
    }

    private fun titleOf(o: JSONObject): String {
        val t = o.optJSONObject("title") ?: return ""
        return listOf("english", "romaji", "native").map { t.text(it) }.firstOrNull { it.isNotBlank() }.orEmpty()
    }

    private fun kind(format: String) = when (format) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "SPECIAL" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun card(o: JSONObject): SearchResponse? {
        val title = titleOf(o).ifBlank { return null }
        val cover = o.optJSONObject("coverImage")
        return newAnimeSearchResponse(title, "$mainUrl/title/${o.text("id")}", kind(o.text("format"))) {
            posterUrl = full(cover?.text("extraLarge").orEmpty().ifBlank { cover?.text("large").orEmpty() })
            year = o.optInt("seasonYear").takeIf { it > 0 }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (path, part) = request.data.split('#').let { it[0] to it.getOrNull(1) }
        if (path != "browse" && !path.startsWith("browse") && page > 1) return newHomePageResponse(request.name, emptyList(), false)
        if (part != null) {
            val value = ask("v1/$path").opt(part)
            val list = when (value) {
                is JSONObject -> value.optJSONArray("media").items()
                is JSONArray -> value.items().map { it.optJSONObject("media") ?: it }
                else -> emptyList()
            }
            return newHomePageResponse(request.name, list.mapNotNull(::card).distinctBy { it.url }, false)
        }
        val o = ask("v1/$path" + if (path.startsWith("browse")) "&page=$page" else "")
        val more = o.optJSONObject("pageInfo")?.optBoolean("hasNextPage") == true
        return newHomePageResponse(request.name, o.optJSONArray("media").items().mapNotNull(::card), more)
    }

    override suspend fun search(query: String): List<SearchResponse> =
        ask("v1/browse?q=${URLEncoder.encode(query.trim(), "UTF-8")}&limit=40").optJSONArray("media").items().mapNotNull(::card)

    override suspend fun load(url: String): LoadResponse? {
        val code = Regex("/title/([0-9a-z]{6})").find(url)?.groupValues?.get(1) ?: return null
        val o = ask("v1/anime/$code")
        val counts = ask("langs/$code")
        val known = o.optJSONObject("az")?.optJSONObject("episodes")
        val movie = o.text("format") == "MOVIE"

        fun episodes(count: Int, lang: String) = (1..count).map { n ->
            val about = known?.optJSONObject("$n")
            val ep = newEpisode("$code|$n|$lang", fix = false)
            ep.episode = n
            ep.name = about?.optJSONObject("title")?.let { t -> t.text("en").ifBlank { t.text("x-jat") } }?.ifBlank { null }
            ep.posterUrl = full(about?.text("image").orEmpty())
            ep
        }

        val score = o.optInt("averageScore")
        val response = newAnimeLoadResponse(titleOf(o), url, kind(o.text("format"))) {
            val subs = maxOf(counts.optInt("sub"), counts.optInt("hard"))
            if (subs > 0) addEpisodes(DubStatus.Subbed, episodes(subs, "sub"))
            if (counts.optInt("dub") > 0) addEpisodes(DubStatus.Dubbed, episodes(counts.optInt("dub"), "dub"))
            japName = o.optJSONObject("title")?.text("native")?.ifBlank { null }
            engName = o.optJSONObject("title")?.text("english")?.ifBlank { null }
            showStatus = when (o.text("status")) {
                "RELEASING" -> ShowStatus.Ongoing
                "FINISHED" -> ShowStatus.Completed
                else -> null
            }
            posterUrl = full(o.optJSONObject("coverImage")?.text("extraLarge").orEmpty())
            backgroundPosterUrl = full(o.text("bannerImage"))
            year = o.optInt("seasonYear").takeIf { it > 0 }
            plot = o.text("description").replace(Regex("<[^>]+>"), "").ifBlank { null }
            tags = o.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.optString(it) } }
            duration = o.optInt("duration").takeIf { it > 0 }
            this.score = if (score > 0) Score.from100(score) else null
            val related = o.optJSONObject("relations")?.optJSONArray("edges").items().mapNotNull { it.optJSONObject("node") }
                .filter { it.text("type") != "MANGA" }
            val similar = o.optJSONObject("recommendations")?.optJSONArray("nodes").items()
                .mapNotNull { it.optJSONObject("mediaRecommendation") }
            recommendations = (related + similar).mapNotNull(::card).distinctBy { it.url }
        }
        Log.d(name, "load $code sub=${counts.optInt("sub")} dub=${counts.optInt("dub")} movie=$movie")
        return response
    }

    // ------------------------------------------------------------------ video

    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean = com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, 1080, ahead = !isCasting) { links(data, subtitleCallback, it) }

    private suspend fun links(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val parts = data.split('|')
        if (parts.size < 3) return false
        val code = parts[0]
        val episode = episodeCode(code, parts[1].toIntOrNull() ?: return false)
        val count = AtomicInteger(0)
        val subtitles = ConcurrentHashMap.newKeySet<String>()
        var problem: Exception? = null

        suspend fun stream(path: String): JSONObject = try {
            ask(path)
        } catch (e: CheckNeeded) {
            Log.d(name, "the site asks for its human check")
            val passed = HumanCheck.complete { runCatching { ask(path) }.isSuccess }
            Log.d(name, "human check completed: $passed")
            if (passed) ask(path) else throw e
        }

        /** The site's first source and one other; asking for all of them brings its human check on sooner. */
        suspend fun version(lang: String, label: String) {
            val steps = HashSet<Int>()
            var query = ""
            while (steps.size < 2) {
                val o = try {
                    stream("stream/$code/$episode/$lang$query")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem = e
                    Log.d(name, "$label: ${e.message}")
                    return
                }
                val url = full(o.text("url")) ?: return
                val step = o.optInt("step")
                if (!steps.add(step)) return
                callback(
                    newExtractorLink(name, "$name $label ${steps.size}", url, if (o.text("type") == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8) {
                        referer = "$mainUrl/"
                        quality = Qualities.P1080.value
                        headers = mapOf("User-Agent" to UA)
                    }
                )
                count.incrementAndGet()
                o.optJSONArray("subtitles").items().forEach { s ->
                    val label2 = s.text("label").ifBlank { "Unknown" }
                    // every source brings the same languages again
                    val file = full(s.text("file"))
                    if (file != null && subtitles.add(label2)) subtitleCallback(newSubtitleFile(label2, file))
                }
                if (!o.optBoolean("more")) return
                query = "?alt=1&at=$step"
            }
        }

        coroutineScope {
            if (parts[2] == "dub") launch { version("dub", "Dub") }
            else {
                launch { version("sub", "Sub") }
                launch { version("hard", "Hardsub") }
            }
        }
        Log.d(name, "loadLinks $data: ${count.get()} links, ${subtitles.size} subtitles")
        if (count.get() == 0) problem?.let { throw it }
        return count.get() > 0
    }

    companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

        private const val HALF = 32767
        private const val OFFSET = 60466176L
        private val TITLE = intArrayOf(14943, 7213, 27537, 11847)
        private val EPISODE = intArrayOf(23827, 3946, 19497, 29112)

        private fun mix(x: Int, k: Int): Int {
            var h = ((x xor k) + 40503) * 73244475
            h = h xor (h ushr 13)
            h *= 739982445
            h = h xor (h ushr 15)
            return h and HALF
        }

        /** The site's code for episode [number] of the title with [titleCode], as its ids.js makes it. */
        fun episodeCode(titleCode: String, number: Int): String {
            val v = (titleCode.toLong(36) - OFFSET).toInt()
            var l = (v ushr 15) and HALF
            var r = v and HALF
            for (i in TITLE.indices.reversed()) {
                val t = l
                l = r xor mix(l, TITLE[i])
                r = t
            }
            val id = (l shl 15) or r
            l = mix((id and HALF) xor (id ushr 15), 11134)
            r = number.coerceIn(1, HALF)
            for (k in EPISODE) {
                val t = r
                r = l xor mix(r, k)
                l = t
            }
            return (((l shl 15) or r).toLong() + OFFSET).toString(36)
        }
    }
}
