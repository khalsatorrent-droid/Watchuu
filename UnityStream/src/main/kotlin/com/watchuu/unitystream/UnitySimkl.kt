package com.watchuu.unitystream

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Simkl, through the account the user connected in CloudStream (Settings > Accounts).
 *
 * Series need nothing here: the player reports each episode to Simkl at 80 % by the ids on the load
 * response. Movies are sent by the app as "episode 0", which never marks them, so a movie started
 * from Unity Stream is followed by its saved position and reported once it passes the same 80 %.
 */
object UnitySimkl {
    private const val TAG = "UnityStream"
    private const val API = "https://api.simkl.com"
    private const val WATCHED_PERCENT = 80
    private const val POLL_MS = 15_000L
    // the app sends its own (empty) movie update at 80 %; ours has to arrive after it
    private const val SETTLE_MS = 20_000L
    private const val FOLLOW_MS = 6 * 3600_000L
    private const val MAX_FOLLOWED = 6

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val followed = LinkedHashMap<String, Job>()

    /** Request headers of the connected account, null when Simkl is not connected. */
    private fun headers(): Map<String, String>? = try {
        SyncRepo(AccountManager.simklApi).authData()?.token?.let { SimklApi.getHeaders(it) }
    } catch (_: Throwable) {
        // an app version with another account system
        null
    }

    fun userName(): String? = try {
        SyncRepo(AccountManager.simklApi).authUser()?.let { it.name ?: "account ${it.id}" }
    } catch (_: Throwable) {
        null
    }

    val connected: Boolean get() = headers() != null

    /**
     * Simkl's own id of a series that has no IMDb id. TMDB numbers movies and series separately, so
     * the bare TMDB number could update an unrelated movie on the user's list.
     */
    suspend fun seriesId(tmdbId: String): Int? {
        val h = headers() ?: return null
        return try {
            val r = app.get(
                "$API/search/id",
                params = mapOf("client_id" to h["simkl-api-key"].orEmpty(), "tmdb" to tmdbId, "type" to "tv"),
                timeout = 10L,
            )
            val o = JSONArray(r.text).optJSONObject(0) ?: return null
            if (o.optString("type") == "movie") return null
            o.optJSONObject("ids")?.optInt("simkl", 0)?.takeIf { it > 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "Simkl id lookup failed: ${e.message}")
            null
        }
    }

    /** Follow a movie the user is about to play; [positionId] is the app's id for its saved position. */
    fun followMovie(data: PlayData, positionId: Int) {
        if (data.isSeries || (data.imdbId == null && data.tmdbId.isBlank()) || !connected) return
        val key = data.imdbId ?: data.tmdbId
        synchronized(followed) {
            followed.entries.removeAll { !it.value.isActive }
            if (followed.containsKey(key)) return
            while (followed.size >= MAX_FOLLOWED) followed.remove(followed.keys.first())?.cancel()
            val before = position(positionId)
            followed[key] = scope.launch { follow(data, key, positionId, before) }
        }
    }

    private fun position(id: Int): Pair<Long, Long>? = try {
        DataStoreHelper.getViewPos(id)?.let { it.position to it.duration }
    } catch (_: Throwable) {
        null
    }

    private suspend fun follow(data: PlayData, key: String, positionId: Int, before: Pair<Long, Long>?) {
        val until = System.currentTimeMillis() + FOLLOW_MS
        var failures = 0
        while (System.currentTimeMillis() < until) {
            delay(POLL_MS)
            val now = position(positionId) ?: continue
            // an old position from an earlier viewing does not count
            if (now == before || now.second <= 0L) continue
            if (now.first * 100L / now.second < WATCHED_PERCENT) continue
            if (!UnityPrefs.appSyncEnabled || UnityPrefs.recentlyMarked(key)) return
            delay(SETTLE_MS)
            if (markWatched(data)) {
                UnityPrefs.setMarked(key)
                return
            }
            if (++failures >= 5) return
        }
    }

    private suspend fun markWatched(data: PlayData): Boolean {
        val h = headers() ?: return false
        return try {
            val ids = JSONObject()
            data.imdbId?.let { ids.put("imdb", it) }
            if (data.tmdbId.isNotBlank()) ids.put("tmdb", data.tmdbId)
            val movie = JSONObject().put("title", data.title).put("ids", ids)
            data.year?.let { movie.put("year", it) }
            val body = JSONObject().put("movies", JSONArray().put(movie)).toString()
            val r = app.post(
                "$API/sync/history",
                headers = h,
                requestBody = body.toRequestBody("application/json".toMediaType()),
                timeout = 20L,
            )
            val missing = runCatching { JSONObject(r.text).optJSONObject("not_found")?.optJSONArray("movies")?.length() ?: 0 }.getOrDefault(0)
            Log.d(TAG, "Simkl: '${data.title}' watched -> ${r.code}" + if (missing > 0) " (not known to Simkl)" else "")
            if (r.isSuccessful) runCatching { AccountManager.simklApi.requireLibraryRefresh = true }
            r.isSuccessful
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "Simkl update failed: ${e.message}")
            false
        }
    }
}