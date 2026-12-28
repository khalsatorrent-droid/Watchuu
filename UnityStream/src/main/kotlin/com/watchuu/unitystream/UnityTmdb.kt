package com.watchuu.unitystream

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * TMDB is the catalogue and the source of truth for titles, years, IMDb ids and episode lists.
 *
 * A key is built in so the module works as soon as it is installed, the same way Atlantic does. A
 * key typed in settings replaces it: either the short v3 key or the long "API Read Access Token"
 * from themoviedb.org, which is sent as a bearer token. Responses are cached in memory for a few
 * minutes, so home rows, cards and details opened right after each other do not hit the API twice.
 */
object UnityTmdb {
    private const val BASE = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/w500"
    private const val BACKDROP = "https://image.tmdb.org/t/p/w780"
    private const val PROFILE = "https://image.tmdb.org/t/p/w185"

    private const val DEFAULT_KEY = "2f3cb5763db1117fcba3948632f8aad9"

    private const val CACHE_TTL_MS = 10 * 60_000L
    private const val CACHE_FAIL_TTL_MS = 45_000L
    private const val CACHE_MAX = 700

    private const val APPEND_MOVIE =
        "external_ids,alternative_titles,translations,credits,videos,recommendations,release_dates"
    private const val APPEND_TV =
        "external_ids,alternative_titles,translations,credits,aggregate_credits,videos,recommendations,content_ratings"

    private class Entry(val at: Long, val ttl: Long, val json: JSONObject?)

    private val cache = ConcurrentHashMap<String, Entry>()
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("unitystream", Context.MODE_PRIVATE)
    }

    /** what the user typed, empty when the built-in key is in use */
    val userKey: String
        get() = prefs?.getString("tmdb_key", "")?.trim().orEmpty()

    var apiKey: String
        get() = userKey.ifBlank { DEFAULT_KEY }
        set(v) {
            // pasting the built-in key back in is the same as not having a key of your own
            val key = v.trim().takeIf { it != DEFAULT_KEY }.orEmpty()
            prefs?.edit()?.putString("tmdb_key", key)?.apply()
            cache.clear()
        }

    val usingBuiltInKey: Boolean
        get() = userKey.isBlank()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private suspend fun get(path: String, params: Map<String, String>): JSONObject? {
        val key = apiKey
        if (key.isBlank()) return null
        val query = buildList<String> {
            params.forEach { (k, v) -> add("$k=${enc(v)}") }
            if (!key.startsWith("eyJ")) add("api_key=${enc(key)}")
        }.joinToString("&")
        val cacheKey = "$path?$query"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { e ->
            if (now - e.at < e.ttl) return e.json
            cache.remove(cacheKey, e)
        }

        val url = "$BASE$path" + if (query.isNotEmpty()) "?$query" else ""
        val headers = if (key.startsWith("eyJ")) {
            mapOf("Authorization" to "Bearer $key", "Accept" to "application/json")
        } else {
            mapOf("Accept" to "application/json")
        }
        val json = try {
            val r = app.get(url, headers = headers, timeout = 20L)
            if (r.code !in 200..299) null else runCatching { JSONObject(r.text) }.getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        if (cache.size > CACHE_MAX) cache.clear()
        cache[cacheKey] = Entry(now, if (json != null) CACHE_TTL_MS else CACHE_FAIL_TTL_MS, json)
        return json
    }

    private fun pageOf(page: Int) = mapOf("page" to page.coerceAtLeast(1).toString())

    fun poster(path: String?): String? = path?.trim()?.takeIf { it.isNotEmpty() }?.let { "$IMG$it" }

    fun backdrop(path: String?): String? = path?.trim()?.takeIf { it.isNotEmpty() }?.let { "$BACKDROP$it" }

    fun profile(path: String?): String? = path?.trim()?.takeIf { it.isNotEmpty() }?.let { "$PROFILE$it" }

    suspend fun trending(page: Int) = get("/trending/all/week", pageOf(page))
    suspend fun popularMovies(page: Int) = get("/movie/popular", pageOf(page))
    suspend fun popularTv(page: Int) = get("/tv/popular", pageOf(page))
    suspend fun topRatedMovies(page: Int) = get("/movie/top_rated", pageOf(page))
    suspend fun topRatedTv(page: Int) = get("/tv/top_rated", pageOf(page))
    suspend fun nowPlaying(page: Int) = get("/movie/now_playing", pageOf(page))
    suspend fun upcoming(page: Int) = get("/movie/upcoming", pageOf(page))

    suspend fun searchMulti(query: String, page: Int) =
        get("/search/multi", mapOf("query" to query, "page" to page.coerceAtLeast(1).toString(), "include_adult" to "false"))

    suspend fun movieDetails(tmdbId: String) =
        get("/movie/$tmdbId", mapOf("append_to_response" to APPEND_MOVIE, "language" to "en-US"))

    suspend fun tvDetails(tmdbId: String) =
        get("/tv/$tmdbId", mapOf("append_to_response" to APPEND_TV, "language" to "en-US"))

    suspend fun season(tmdbId: String, season: Int) =
        get("/tv/$tmdbId/season/$season", mapOf("language" to "en-US"))

    /** TMDB's own id for an IMDb id, split as movie / series results. */
    suspend fun findByImdb(imdbId: String) = get("/find/$imdbId", mapOf("external_source" to "imdb_id"))

    fun clearCache() {
        cache.clear()
    }
}
