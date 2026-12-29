package com.watchuu.histream

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/** What is being played; travels from the details page to loadLinks as JSON. */
class Wanted(
    val tv: Boolean, val id: Int, val season: Int, val episode: Int,
    val title: String, val year: String, val anime: Boolean,
) {
    val type get() = if (tv) "tv" else "movie"

    fun json(): String = JSONObject().put("type", type).put("id", id).put("season", season).put("episode", episode)
        .put("title", title).put("year", year).put("anime", anime).toString()

    companion object {
        fun of(data: String): Wanted? = try {
            val o = JSONObject(data)
            Wanted(
                o.getString("type") == "tv", o.getInt("id"), o.optInt("season", 1), o.optInt("episode", 1),
                o.optString("title"), o.optString("year"), o.optBoolean("anime"),
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** Rows, search and details from the TMDB data the site shows; each site says where it gets that data. */
abstract class Catalog : MainAPI() {
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    abstract suspend fun row(data: String, page: Int): JSONObject
    abstract suspend fun find(query: String, page: Int): JSONObject
    abstract suspend fun details(tv: Boolean, id: Int): JSONObject
    abstract suspend fun season(id: Int, number: Int): JSONObject

    /** the site's own address of a title, and back */
    abstract fun address(tv: Boolean, id: Int, title: String): String
    abstract fun identify(url: String): Pair<Boolean, Int>?

    protected fun JSONArray?.items(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    protected fun JSONObject.words(vararg names: String): String =
        names.firstNotNullOfOrNull { n -> if (isNull(n)) null else optString(n).takeIf { it.isNotBlank() } }.orEmpty()

    private fun picture(path: String, size: String) = if (path.isBlank()) null else "https://image.tmdb.org/t/p/$size$path"

    private fun card(o: JSONObject, tvRow: Boolean?): SearchResponse? {
        val kind = o.words("media_type")
        if (kind == "person") return null
        val tv = if (kind.isNotEmpty()) kind == "tv" else tvRow ?: o.has("first_air_date")
        val id = o.optInt("id").takeIf { it > 0 } ?: return null
        val title = o.words("title", "name", "original_title", "original_name").ifBlank { return null }
        val poster = picture(o.words("poster_path"), "w500") ?: return null
        val url = address(tv, id, title)
        val released = o.words("release_date", "first_air_date").take(4).toIntOrNull()
        return if (tv) newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
            posterUrl = poster
            year = released
        } else newMovieSearchResponse(title, url, TvType.Movie) {
            posterUrl = poster
            year = released
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val o = row(request.data, page)
        val tv = when {
            request.data.contains("tv") -> true
            request.data.contains("movie") || request.data.contains("now_playing") -> false
            else -> null
        }
        val list = o.optJSONArray("results").items().mapNotNull { card(it, tv) }
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty() && page < o.optInt("total_pages", 1))
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val text = query.trim().ifEmpty { return@coroutineScope emptyList() }
        val first = find(text, 1)
        val more = (2..minOf(first.optInt("total_pages", 1), 3)).map { p ->
            async { runCatching { find(text, p) }.getOrNull() }
        }.awaitAll()
        (listOf(first) + more.filterNotNull()).flatMap { it.optJSONArray("results").items() }
            .mapNotNull { card(it, null) }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val (tv, id) = identify(url) ?: return null
        val o = details(tv, id)
        val title = o.words("title", "name", "original_title", "original_name").ifBlank { return null }
        val released = o.words("release_date", "first_air_date").take(4)
        val genres = o.optJSONArray("genres").items()
        val anime = o.words("original_language") == "ja" && genres.any { it.optInt("id") == 16 }
        val about = o.words("overview")
        val rating = o.optDouble("vote_average", 0.0)
        val trailer = o.optJSONObject("videos")?.optJSONArray("results").items()
            .filter { it.words("site") == "YouTube" }.let { v -> v.firstOrNull { it.words("type") == "Trailer" } ?: v.firstOrNull() }
        val people = o.optJSONObject("credits")?.optJSONArray("cast").items().take(15).map {
            ActorData(Actor(it.words("name"), picture(it.words("profile_path"), "w185")), roleString = it.words("character"))
        }
        val similar = listOf("recommendations", "similar").firstNotNullOfOrNull { k ->
            o.optJSONObject(k)?.optJSONArray("results").items().mapNotNull { card(it, tv) }.takeIf { it.isNotEmpty() }
        }

        val response: LoadResponse = if (!tv) {
            newMovieLoadResponse(
                title, url, if (anime) TvType.AnimeMovie else TvType.Movie,
                Wanted(false, id, 1, 1, title, released, anime).json(),
            ) { duration = o.optInt("runtime").takeIf { it > 0 } }
        } else {
            val seasons = o.optJSONArray("seasons").items().filter { it.optInt("season_number") > 0 && it.optInt("episode_count") > 0 }
            val episodes = coroutineScope {
                seasons.map { s ->
                    async {
                        val number = s.optInt("season_number")
                        val listed = runCatching { season(id, number).optJSONArray("episodes").items() }.getOrDefault(emptyList())
                        listed.ifEmpty { (1..s.optInt("episode_count")).map { JSONObject().put("episode_number", it) } }.map { e ->
                            val ep = newEpisode(Wanted(true, id, number, e.optInt("episode_number"), title, released, anime).json(), fix = false)
                            ep.name = e.words("name").ifBlank { null }
                            ep.season = number
                            ep.episode = e.optInt("episode_number")
                            ep.description = e.words("overview").ifBlank { null }
                            ep.posterUrl = picture(e.words("still_path"), "w300")
                            ep.runTime = e.optInt("runtime").takeIf { it > 0 }
                            ep.addDate(e.words("air_date").ifBlank { null })
                            ep
                        }
                    }
                }.awaitAll().flatten()
            }
            newTvSeriesLoadResponse(title, url, if (anime) TvType.Anime else TvType.TvSeries, episodes) {
                showStatus = when (o.words("status")) {
                    "Returning Series", "In Production" -> ShowStatus.Ongoing
                    "Ended", "Canceled" -> ShowStatus.Completed
                    else -> null
                }
            }
        }
        response.posterUrl = picture(o.words("poster_path"), "w500")
        response.backgroundPosterUrl = picture(o.words("backdrop_path"), "original")
        response.year = released.toIntOrNull()
        response.plot = about.ifBlank { null }
        response.tags = genres.map { it.words("name") }.filter { it.isNotEmpty() }
        response.score = if (rating > 0) Score.from10(rating) else null
        response.actors = people.ifEmpty { null }
        response.recommendations = similar
        trailer?.words("key")?.takeIf { it.isNotEmpty() }?.let { response.addTrailer("https://www.youtube.com/watch?v=$it") }
        return com.watchuu.common.WatchuuMeta.enrich(response)
    }
}
