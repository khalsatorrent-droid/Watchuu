package com.watchuu.common

import android.util.Log
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.LoadResponse.Companion.getAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

/**
 * Links a title to IMDb (movies, series, dramas — via Stremio's free Cinemeta catalogue) or to
 * AniList/MAL (anime), then fills in whatever the site left empty: plot, genres, cast, rating,
 * background, logo, trailer and generic episode names/thumbnails. Nothing the site provided is
 * overwritten, and a title is only linked on an exact name match (plus year when known), so a
 * wrong match is far less likely than no match.
 *
 * The ids turn on CloudStream's tracking/sync (AniList, MAL, Simkl) and let [WatchuuLinks] add
 * English subtitles from OpenSubtitles.
 */
internal object MetaImpl {
    private const val TAG = "WatchuuMeta"
    private const val CINEMETA = "https://v3-cinemeta.strem.io"
    private const val OPENSUBS = "https://opensubtitles-v3.strem.io"

    private val subKeys = ConcurrentHashMap<String, SubKey>()
    private val lookupCache = ConcurrentHashMap<String, String>() // key -> id ("" = no match)

    private val ANIME = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
    private val VIDEO = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Cartoon, TvType.Documentary)

    /** Never throws and never takes longer than ~7 s; returns [resp] (enriched in place). */
    suspend fun enrich(resp: LoadResponse): LoadResponse {
        try {
            withTimeoutOrNull(7_000L) {
                when (resp.type) {
                    in ANIME -> anime(resp)
                    in VIDEO -> video(resp)
                    else -> Unit
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "enrich '${resp.name}' failed: ${e.message}")
        }
        try {
            registerSubtitles(resp)
        } catch (_: Throwable) {
        }
        return resp
    }

    // ------------------------------------------------------------------ titles

    private val BRACKETS = Regex("\\[[^\\]]*\\]|\\([^)]*\\)|\\{[^}]*\\}")
    private val YEAR = Regex("(?<!\\d)(19[3-9]\\d|20[0-4]\\d)(?!\\d)")
    private val NOISE = Regex(
        "(?i)(?<![a-z0-9])(" +
            "(hindi|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|english|korean|japanese|chinese)\\s+(dubbed|dub)|" +
            "dual[ -]?audio|multi[ -]?audio|org(inal)? audio|esubs?|hdrip|hd-?rip|web-?rip|web-?dl|webdl|bluray|blu-ray|brrip|" +
            "dvdrip|dvdscr|hdtc|hdts|pre-?dvd|camrip|hdcam|full movie|watch online|online free|free download|download|" +
            "uncut|unrated|complete series|all episodes|\\d{3,4}p|4k|x26[45]|hevc|10bit|" +
            "season\\s*\\d+|s\\d{1,2}(\\s*e\\d{1,3})?|episode\\s*\\d+" +
            ")(?![a-z0-9])"
    )

    // A year counts as the release year only when it is bracketed ("Title (2019)") or set off by a
    // separator at the end ("Title - 2019"); "Blade Runner 2049" keeps its number.
    private val YEAR_TAG = Regex("[(\\[](19[3-9]\\d|20[0-4]\\d)[)\\]]|\\s[-|–—]\\s*(19[3-9]\\d|20[0-4]\\d)\\s*$")

    private fun cleanTitle(raw: String): Pair<String, Int?> {
        val tag = YEAR_TAG.findAll(raw).lastOrNull()
        val year = tag?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        var t = raw.replace(YEAR_TAG, " ").replace(BRACKETS, " ").replace(NOISE, " ")
        t = t.replace(Regex("\\s{2,}"), " ").trim(' ', '-', '|', ':', '–', '—', '.', ',')
        t = t.replace(Regex("(?i)\\s+complete$"), "").trim()
        return t to year
    }

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("&", "and")
            .replace(Regex("[^a-z0-9]+"), "")

    private fun firstYear(s: String?): Int? = s?.let { YEAR.find(it)?.value?.toIntOrNull() }

    // ------------------------------------------------------------------ IMDb via Cinemeta

    private suspend fun video(resp: LoadResponse) {
        val isMovie = resp is MovieLoadResponse || resp.type == TvType.Movie
        val kind = if (isMovie) "movie" else "series"
        val imdb = resp.getImdbId()?.takeIf { it.startsWith("tt") } ?: run {
            val (title, titleYear) = cleanTitle(resp.name)
            if (title.length < 2) return
            val year = resp.year ?: titleYear
            // Dramas share many generic names; only link them when the year confirms it.
            if (year == null && resp.type == TvType.AsianDrama) return
            findImdb(kind, title, year)?.also { resp.addImdbId(it) }
        } ?: return

        val meta = getJson("$CINEMETA/meta/$kind/$imdb.json")?.optJSONObject("meta") ?: return
        fillVideoMeta(resp, meta)
    }

    private suspend fun findImdb(kind: String, title: String, year: Int?): String? {
        val key = "$kind|${norm(title)}|$year"
        lookupCache[key]?.let { return it.ifBlank { null } }
        val q = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        val metas = getJson("$CINEMETA/catalog/$kind/top/search=$q.json")?.optJSONArray("metas")
        val target = norm(title)
        val exact = ArrayList<JSONObject>()
        if (metas != null) for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            if (!m.optString("id").startsWith("tt")) continue
            if (norm(m.optString("name")) == target) exact += m
        }
        val pick = if (year != null) {
            exact.firstOrNull { m ->
                val info = m.optString("releaseInfo")
                val start = firstYear(info) ?: return@firstOrNull false
                if (kind == "movie") kotlin.math.abs(start - year) <= 1
                else {
                    val end = YEAR.findAll(info).drop(1).firstOrNull()?.value?.toIntOrNull()
                        ?: Calendar.getInstance().get(Calendar.YEAR)
                    year in (start - 1)..(end + 1)
                }
            }
        } else {
            exact.singleOrNull()
        }
        val id = pick?.optString("id")
        lookupCache[key] = id ?: ""
        Log.d(TAG, "imdb '$title' ($year) -> ${id ?: "no confident match"} from ${exact.size} exact names")
        return id
    }

    private suspend fun fillVideoMeta(resp: LoadResponse, meta: JSONObject) {
        if (resp.plot.isNullOrBlank()) meta.optString("description").ifBlank { null }?.let { resp.plot = it }
        if (resp.tags.isNullOrEmpty()) meta.optJSONArray("genres").strings().ifEmpty { null }?.let { resp.tags = it }
        if (resp.actors.isNullOrEmpty()) {
            meta.optJSONArray("cast").strings().take(15).ifEmpty { null }
                ?.let { names -> resp.actors = names.map { ActorData(Actor(it)) } }
        }
        if (resp.score == null) meta.optString("imdbRating").toDoubleOrNull()?.let { resp.score = Score.from10(it) }
        if (resp.posterUrl.isNullOrBlank()) meta.optString("poster").ifBlank { null }?.let { resp.posterUrl = it }
        if (resp.backgroundPosterUrl.isNullOrBlank()) meta.optString("background").ifBlank { null }?.let { resp.backgroundPosterUrl = it }
        if (resp.logoUrl.isNullOrBlank()) meta.optString("logo").ifBlank { null }?.let { resp.logoUrl = it }
        if (resp.year == null) firstYear(meta.optString("releaseInfo").ifBlank { meta.optString("year") })?.let { resp.year = it }
        if (resp.duration == null) Regex("(\\d+)\\s*min").find(meta.optString("runtime"))?.groupValues?.get(1)?.toIntOrNull()?.let { resp.duration = it }
        if (resp.trailers.isEmpty()) {
            val yt = meta.optJSONArray("trailers")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("source")?.ifBlank { null } }.firstOrNull()
            }
            if (yt != null) resp.addTrailer("https://www.youtube.com/watch?v=$yt")
        }

        val videos = meta.optJSONArray("videos") ?: return
        val bySe = HashMap<Pair<Int, Int>, JSONObject>()
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val s = v.optInt("season", -1)
            val e = v.optInt("episode", v.optInt("number", -1))
            if (s >= 0 && e > 0) bySe[s to e] = v
        }
        episodesOf(resp).forEach { ep ->
            val v = bySe[(ep.season ?: 1) to (ep.episode ?: return@forEach)] ?: return@forEach
            fillEpisode(
                ep,
                v.optString("name").ifBlank { v.optString("title") },
                v.optString("overview").ifBlank { v.optString("description") },
                v.optString("thumbnail"),
                v.optString("released").take(10),
                null,
            )
        }
    }

    // ------------------------------------------------------------------ AniList / MAL

    private val ANILIST_QUERY = """
        query (${'$'}s: String) { Page(perPage: 8) { media(search: ${'$'}s, type: ANIME) {
          id idMal format seasonYear startDate { year } synonyms
          title { romaji english native } description(asHtml: false) genres averageScore bannerImage
        } } }
    """.trimIndent()

    private suspend fun anime(resp: LoadResponse) {
        var anilist = resp.getAniListId()?.toIntOrNull()
        if (anilist == null) {
            val (title, titleYear) = cleanTitle(resp.name)
            if (title.length < 2) return
            val media = findAniList(title, resp.year ?: titleYear, resp.type == TvType.AnimeMovie) ?: return
            anilist = media.optInt("id").takeIf { it > 0 } ?: return
            resp.addAniListId(anilist)
            if (resp.getMalId() == null) media.optInt("idMal").takeIf { it > 0 }?.let { resp.addMalId(it) }
            if (resp.plot.isNullOrBlank()) media.optString("description").ifBlank { null }
                ?.let { resp.plot = it.replace(Regex("<[^>]+>"), "").trim() }
            if (resp.tags.isNullOrEmpty()) media.optJSONArray("genres").strings().ifEmpty { null }?.let { resp.tags = it }
            if (resp.score == null) media.optInt("averageScore").takeIf { it > 0 }?.let { resp.score = Score.from100(it) }
            if (resp.backgroundPosterUrl.isNullOrBlank()) media.optString("bannerImage").ifBlank { null }?.let { resp.backgroundPosterUrl = it }
        }

        // An anime movie has no episodes; ani.zip is still fetched for the IMDb mapping, which
        // tracking and the English subtitles rely on.
        val eps = episodesOf(resp)
        if (resp.type == TvType.AnimeMovie) {
            if (resp.getImdbId() == null) {
                val zip = getJson("https://api.ani.zip/mappings?anilist_id=$anilist") ?: return
                zip.optJSONObject("mappings")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }?.let { resp.addImdbId(it) }
            }
            return
        }
        // Episode titles, synopses and thumbnails from ani.zip (only for single-season listings,
        // because an AniList entry is one season).
        if (eps.isEmpty() || eps.mapNotNull { it.season }.distinct().size > 1) return
        val zip = getJson("https://api.ani.zip/mappings?anilist_id=$anilist") ?: return
        val list = zip.optJSONObject("episodes") ?: return
        eps.forEach { ep ->
            val e = list.optJSONObject((ep.episode ?: return@forEach).toString()) ?: return@forEach
            val title = e.optJSONObject("title")
            fillEpisode(
                ep,
                title?.optString("en")?.ifBlank { null } ?: title?.optString("x-jat").orEmpty(),
                e.optString("overview").ifBlank { e.optString("summary") },
                e.optString("image"),
                e.optString("airDate").ifBlank { e.optString("airdate") }.take(10),
                e.optInt("runtime").takeIf { it > 0 } ?: e.optInt("length").takeIf { it > 0 },
            )
        }
    }

    private suspend fun findAniList(title: String, year: Int?, movie: Boolean): JSONObject? {
        val key = "anilist|${norm(title)}|$year|$movie"
        lookupCache[key]?.let { cached -> return if (cached.isBlank()) null else JSONObject(cached) }
        val body = JSONObject().put("query", ANILIST_QUERY).put("variables", JSONObject().put("s", title)).toString()
        val res = try {
            app.post(
                "https://graphql.anilist.co",
                headers = mapOf("Accept" to "application/json"),
                requestBody = body.toRequestBody("application/json".toMediaType()),
                timeout = 5L,
            )
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            null
        }
        val media = res?.text?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media")
        val target = norm(title)
        val exact = ArrayList<JSONObject>()
        if (media != null) for (i in 0 until media.length()) {
            val m = media.optJSONObject(i) ?: continue
            val t = m.optJSONObject("title")
            val names = listOfNotNull(t?.optString("english"), t?.optString("romaji")) + m.optJSONArray("synonyms").strings()
            if (names.any { it.isNotBlank() && norm(it) == target }) exact += m
        }
        val typed = exact.filter { (it.optString("format") == "MOVIE") == movie }.ifEmpty { exact }
        val pick = if (year != null) {
            typed.firstOrNull { m ->
                val y = m.optInt("seasonYear").takeIf { it > 0 } ?: m.optJSONObject("startDate")?.optInt("year")
                y != null && y > 0 && kotlin.math.abs(y - year) <= 1
            }
        } else typed.singleOrNull()
        lookupCache[key] = pick?.toString() ?: ""
        Log.d(TAG, "anilist '$title' ($year) -> ${pick?.optInt("id") ?: "no confident match"}")
        return pick
    }

    // ------------------------------------------------------------------ episodes

    private val GENERIC_EPISODE = Regex("(?i)^\\s*(episode|ep\\.?|e)\\s*0*\\d+\\s*$")

    private fun episodesOf(resp: LoadResponse): List<Episode> = when (resp) {
        is TvSeriesLoadResponse -> resp.episodes
        is AnimeLoadResponse -> resp.episodes.values.flatten()
        else -> emptyList()
    }

    private fun fillEpisode(ep: Episode, name: String?, overview: String?, thumb: String?, date: String?, runtime: Int?) {
        if (!name.isNullOrBlank() && (ep.name.isNullOrBlank() || GENERIC_EPISODE.matches(ep.name!!))) ep.name = name.trim()
        if (ep.description.isNullOrBlank() && !overview.isNullOrBlank()) ep.description = overview.trim()
        if (ep.posterUrl.isNullOrBlank() && !thumb.isNullOrBlank()) ep.posterUrl = thumb
        if (ep.date == null && !date.isNullOrBlank() && date.length == 10) runCatching { ep.addDate(date) }
        if (ep.runTime == null && runtime != null) ep.runTime = runtime
    }

    // ------------------------------------------------------------------ subtitles

    private fun registerSubtitles(resp: LoadResponse) {
        val imdb = resp.getImdbId()?.takeIf { it.startsWith("tt") } ?: return
        if (resp.type in ANIME && resp.type != TvType.AnimeMovie) return // anime seasons don't map to IMDb seasons
        if (subKeys.size > 4000) subKeys.clear()
        when (resp) {
            is MovieLoadResponse -> subKeys[resp.dataUrl] = SubKey(imdb, null, null)
            is TvSeriesLoadResponse -> resp.episodes.forEach { ep ->
                subKeys[ep.data] = SubKey(imdb, ep.season ?: 1, ep.episode ?: return@forEach)
            }
            else -> Unit
        }
    }

    fun subtitleKey(data: String): SubKey? = subKeys[data]

    suspend fun loadSubtitles(key: SubKey, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val path = if (key.season == null) "movie/${key.imdb}" else "series/${key.imdb}:${key.season}:${key.episode}"
            val subs = withTimeoutOrNull(6_000L) { getJson("$OPENSUBS/subtitles/$path.json") }
                ?.optJSONArray("subtitles") ?: return
            var sent = 0
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val lang = s.optString("lang").lowercase()
                if (lang != "eng" && lang != "en") continue
                val url = s.optString("url").ifBlank { continue }
                subtitleCallback(newSubtitleFile("English", url))
                if (++sent >= 5) break
            }
            Log.d(TAG, "subtitles $path -> $sent")
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "subtitles failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ util

    private suspend fun getJson(url: String): JSONObject? = try {
        val res = app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 5L)
        if (res.isSuccessful) JSONObject(res.text) else null
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        null
    }

    private fun JSONArray?.strings(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it).trim().ifBlank { null } }
    }
}

data class SubKey(val imdb: String, val season: Int?, val episode: Int?)

/**
 * What the extensions call. Metadata and subtitles are extras: whatever goes wrong in [MetaImpl]
 * (including failing to load at all) the title page and the links must still work, so every
 * failure ends here.
 */
object WatchuuMeta {
    suspend fun enrich(resp: LoadResponse): LoadResponse {
        try {
            MetaImpl.enrich(resp)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w("WatchuuMeta", "metadata skipped: $e")
        }
        return resp
    }

    fun subtitleKey(data: String): SubKey? = try {
        MetaImpl.subtitleKey(data)
    } catch (e: Throwable) {
        Log.w("WatchuuMeta", "subtitles skipped: $e")
        null
    }

    suspend fun loadSubtitles(key: SubKey, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            MetaImpl.loadSubtitles(key, subtitleCallback)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w("WatchuuMeta", "subtitles failed: $e")
        }
    }
}
