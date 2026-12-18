package com.watchuu.movies07prime

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.FormBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.security.MessageDigest

/**
 * Movies07Prime (movies07prime.com) - adult movies and web series.
 *
 * The Android app talks to a Laravel API at https://movies07prime.com/api/v1/:
 *   POST home {user_id}                    -> slider, popular/latest movies & series, home sections
 *   POST search {search_text,user_id,language,genre,category,year} + page
 *   POST movies_details {movie_id,user_id} -> metadata + video_url[_480/_720/_1080]
 *   POST show_details {show_id,user_id}    -> seasons
 *   POST episodes {season_id,user_id}      -> episodes + video_url[_480/_720/_1080]
 *
 * Every request body is `data=<Base64(JSON)>` where the JSON carries a random
 * salt and sign = MD5("viaviweb" + salt) in addition to the parameters.
 *
 * Access: every item has video_access Free/Paid. Free titles return direct MP4
 * URLs. Paid titles return empty URL fields to guests - the gate is enforced by
 * the server against a logged-in subscription, so it cannot be bypassed from a
 * player extension; this extension plays every free title and clearly reports
 * paid ones.
 */
class Movies07PrimeProvider : MainAPI() {
    companion object {
        private const val TAG = "Movies07Prime"
        const val SITE = "https://movies07prime.com"
        const val API = "$SITE/api/v1/"
        private const val UA = "okhttp/4.12.0"
    }

    override var mainUrl = SITE
    override var name = "Movies07Prime"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    override val mainPage = mainPageOf(
        "home|slider" to "Featured",
        "home|popular_movies" to "Popular Movies",
        "home|popular_series" to "Popular Series",
        "home|latest_movies" to "Latest Movies",
        "home|latest_series" to "Latest Series",
    )

    private fun dbg(msg: String) {
        if (Movies07PrimeSettings.debugLog) {
            Log.d(TAG, msg)
            Movies07PrimeSettings.appendLog(msg)
        }
    }

    // ---------------------------------------------------------------- http

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json",
        "Referer" to "$SITE/",
        "Origin" to SITE,
    )

    private fun md5(v: String): String =
        MessageDigest.getInstance("MD5").digest(v.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /** data = Base64(JSON with the app's salt/sign fields plus [extra]). */
    private fun dataOf(extra: JSONObject): String {
        val salt = (0 until 900).random().toString()
        val o = JSONObject()
        o.put("salt", salt)
        o.put("sign", md5("viaviweb$salt"))
        o.put("userSessionName", "")
        for (k in extra.keys()) o.put(k, extra.get(k))
        return Base64.encodeToString(o.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    private suspend fun api(path: String, extra: JSONObject, page: Int? = null): JSONObject {
        val builder = FormBody.Builder().add("data", dataOf(extra))
        if (page != null) builder.add("page", page.toString())
        val res = app.post(
            API + path,
            headers = headers(),
            requestBody = builder.build(),
            timeout = 40L,
        )
        if (res.code !in 200..299) throw ErrorLoadingException("Movies07Prime API ${res.code}: $path")
        return JSONObject(res.text)
    }

    // ---------------------------------------------------------------- parsing

    private fun entry(o: JSONObject): SearchResponse? {
        val id = o.optInt("video_id", 0)
            .takeIf { it > 0 }
            ?: o.optInt("slider_post_id", 0).takeIf { it > 0 }
            ?: o.optInt("movie_id", 0).takeIf { it > 0 }
            ?: o.optInt("show_id", 0).takeIf { it > 0 }
            ?: return null
        val type = o.optString("video_type").ifBlank { o.optString("slider_type") }
        val title = o.optString("video_title")
            .ifBlank { o.optString("slider_title") }
            .ifBlank { o.optString("movie_title") }
            .ifBlank { o.optString("show_title") }
            .trim()
        if (title.isBlank()) return null
        val image = o.optString("video_image")
            .ifBlank { o.optString("slider_image") }
            .ifBlank { o.optString("movie_poster") }
            .ifBlank { o.optString("show_poster") }
        val url = "$SITE/${if (type.equals("Shows", true)) "show" else "movie"}/$id"
        return newMovieSearchResponse(title, url, TvType.NSFW) {
            this.posterUrl = image.ifBlank { null }
            this.year = o.optString("release_year").take(4).toIntOrNull()
        }
    }

    private fun entries(arr: JSONArray?): List<SearchResponse> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { entry(it)?.let { e -> out[e.url] = e } }
        }
        return out.values.toList()
    }

    private fun appData(j: JSONObject): JSONObject = j.optJSONObject("VIDEO_STREAMING_APP") ?: j

    private fun minutes(text: String): Int? {
        val m = Regex("(\\d+)\\s*m").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return m
    }

    private fun seconds(text: String): Int? {
        val m = Regex("(\\d+)\\s*m").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val s = Regex("(\\d+)\\s*s").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = m * 60 + s
        return total.takeIf { it > 0 }
    }

    private fun clean(html: String): String? =
        html.takeIf { it.isNotBlank() }?.let { Jsoup.parse(it).text().trim().ifBlank { null } }

    // ---------------------------------------------------------------- home

    @Volatile
    private var homeCache: JSONObject? = null

    private suspend fun home(): JSONObject {
        homeCache?.let { return it }
        val d = appData(api("home", JSONObject().put("user_id", "")))
        homeCache = d
        return d
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = request.data.substringAfter("|")
        var items = emptyList<SearchResponse>()
        try {
            items = entries(home().optJSONArray(key))
        } catch (e: Throwable) {
            dbg("main page ${request.name} failed: ${e.message}")
        }
        dbg("main page ${request.name} -> ${items.size}")
        return newHomePageResponse(request.name, items, false)
    }

    // ---------------------------------------------------------------- search

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = LinkedHashMap<String, SearchResponse>()
        try {
            for (page in 1..2) {
                val extra = JSONObject()
                    .put("search_text", q)
                    .put("user_id", "")
                    .put("language", "")
                    .put("genre", "")
                    .put("category", "")
                    .put("year", "")
                val j = api("search", extra, page)
                val arr = j.optJSONArray("VIDEO_STREAMING_APP")
                val got = entries(arr)
                got.forEach { out[it.url] = it }
                if (got.isEmpty()) break
            }
        } catch (e: Throwable) {
            dbg("search '$q' failed: ${e.message}")
        }
        dbg("search '$q' -> ${out.size}")
        return out.values.toList()
    }

    // ---------------------------------------------------------------- details

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringBefore("?").trimEnd('/').substringAfterLast("/").toIntOrNull() ?: return null
        return if (url.contains("/show/")) loadShow(url, id) else loadMovie(url, id)
    }

    private suspend fun loadMovie(url: String, id: Int): LoadResponse? {
        val d = appData(api("movies_details", JSONObject().put("movie_id", id.toString()).put("user_id", "")))
        val title = d.optString("movie_title").trim().ifBlank { return null }
        val poster = d.optString("movie_image").ifBlank { null }
        val plot = clean(d.optString("description"))
        val tags = ArrayList<String>()
        val genres = d.optJSONArray("genre_list")
        if (genres != null) for (i in 0 until genres.length()) {
            genres.optJSONObject(i)?.optString("genre_name")?.takeIf { it.isNotBlank() }?.let(tags::add)
        }
        val actors = ArrayList<ActorData>()
        val cast = d.optJSONArray("actor_list")
        if (cast != null) for (i in 0 until cast.length()) {
            val a = cast.optJSONObject(i) ?: continue
            val n = a.optString("ad_name").trim().ifBlank { continue }
            actors.add(ActorData(Actor(n, a.optString("ad_image").ifBlank { null })))
        }
        val recs = entries(d.optJSONArray("related_movies"))
        val payload = JSONObject().put("kind", "movie").put("id", id)
        return newMovieLoadResponse(title, url, TvType.NSFW, payload.toString()) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.actors = actors
            this.recommendations = recs.ifEmpty { null }
            this.duration = minutes(d.optString("movie_duration"))
            this.year = Regex("(\\d{4})").find(d.optString("release_date"))?.value?.toIntOrNull()
        }
    }

    private suspend fun loadShow(url: String, id: Int): LoadResponse? {
        val d = appData(api("show_details", JSONObject().put("show_id", id.toString()).put("user_id", "")))
        val title = d.optString("show_name").trim().ifBlank { return null }
        val poster = d.optString("show_poster").ifBlank { null }
        val plot = clean(d.optString("show_info"))
        val tags = ArrayList<String>()
        val genres = d.optJSONArray("genre_list")
        if (genres != null) for (i in 0 until genres.length()) {
            genres.optJSONObject(i)?.optString("genre_name")?.takeIf { it.isNotBlank() }?.let(tags::add)
        }
        val episodes = ArrayList<Episode>()
        val seasons = d.optJSONArray("season_list") ?: JSONArray()
        for (si in 0 until minOf(seasons.length(), 30)) {
            val season = seasons.optJSONObject(si) ?: continue
            val sid = season.optInt("season_id", 0).takeIf { it > 0 } ?: continue
            val sname = season.optString("season_name")
            val eps = try {
                appData(api("episodes", JSONObject().put("season_id", sid.toString()).put("user_id", "")))
            } catch (e: Throwable) {
                dbg("season $sid failed: ${e.message}")
                continue
            }
            val arr = eps.optJSONArray("VIDEO_STREAMING_APP") ?: if (eps.has("episode_id")) JSONArray().put(eps) else JSONArray()
            for (ei in 0 until arr.length()) {
                val e = arr.optJSONObject(ei) ?: continue
                val epTitle = e.optString("episode_title").trim().ifBlank { "Episode ${ei + 1}" }
                val payload = JSONObject()
                    .put("kind", "episode")
                    .put("u", e.optString("video_url"))
                    .put("u480", e.optString("video_url_480"))
                    .put("u720", e.optString("video_url_720"))
                    .put("u1080", e.optString("video_url_1080"))
                    .put("t", epTitle)
                val sub = JSONObject()
                for (n in 1..3) {
                    val lang = e.optString("subtitle_language$n").trim()
                    val u = e.optString("subtitle_url$n").trim()
                    if (lang.isNotBlank() && u.isNotBlank()) sub.put(lang, u)
                }
                payload.put("s", sub)
                val ep = newEpisode(payload.toString(), fix = false)
                ep.name = "$sname · $epTitle"
                ep.season = si + 1
                ep.episode = Regex("(\\d+)").find(epTitle)?.value?.toIntOrNull() ?: (ei + 1)
                ep.posterUrl = e.optString("episode_image").ifBlank { poster }
                ep.description = clean(e.optString("description"))
                ep.runTime = seconds(e.optString("duration"))
                episodes.add(ep)
            }
        }
        dbg("show '$title' episodes=${episodes.size}")
        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
        }
    }

    // ---------------------------------------------------------------- playback

    private fun qualityOf(label: String): Int = when (label) {
        "480" -> Qualities.P480.value
        "720" -> Qualities.P720.value
        "1080" -> Qualities.P1080.value
        else -> Qualities.Unknown.value
    }

    private suspend fun emit(url: String, label: String, callback: (ExtractorLink) -> Unit) {
        if (url.isBlank() || !url.startsWith("http")) return
        callback.invoke(
            newExtractorLink(name, "$name $label", url, ExtractorLinkType.VIDEO) {
                this.quality = qualityOf(label)
                this.referer = "$SITE/"
                this.headers = mapOf("Referer" to "$SITE/", "User-Agent" to UA)
            }
        )
    }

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
        val kind = payload.optString("kind")
        var emitted = 0
        val seen = HashSet<String>()

        suspend fun play(u: String, u480: String, u720: String, u1080: String, label: String) {
            for ((url, tag) in listOf(u to label, u480 to "480p", u720 to "720p", u1080 to "1080p")) {
                if (url.isBlank() || !seen.add(url)) continue
                emit(url, tag, callback)
                emitted++
            }
        }

        if (kind == "movie") {
            val id = payload.optInt("id", 0)
            val d = appData(api("movies_details", JSONObject().put("movie_id", id.toString()).put("user_id", "")))
            play(d.optString("video_url"), d.optString("video_url_480"), d.optString("video_url_720"), d.optString("video_url_1080"), name)
            for (n in 1..3) {
                val lang = d.optString("subtitle_language$n").trim()
                val u = d.optString("subtitle_url$n").trim()
                if (lang.isNotBlank() && u.isNotBlank()) subtitleCallback.invoke(newSubtitleFile(lang, u))
            }
        } else {
            play(payload.optString("u"), payload.optString("u480"), payload.optString("u720"), payload.optString("u1080"), payload.optString("t", name))
            val subs = payload.optJSONObject("s") ?: JSONObject()
            for (lang in subs.keys()) {
                val u = subs.optString(lang)
                if (u.isNotBlank()) subtitleCallback.invoke(newSubtitleFile(lang, u))
            }
        }

        dbg("loadLinks '$kind' emitted=$emitted")
        if (emitted == 0) {
            throw ErrorLoadingException("Movies07Prime: this title is premium (Paid). The server only releases its stream to a subscribed account.")
        }
        return true
    }
}
