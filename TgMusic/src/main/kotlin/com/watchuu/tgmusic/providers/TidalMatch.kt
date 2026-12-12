package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Http
import com.watchuu.tgmusic.core.jsonOrNull
import com.watchuu.tgmusic.core.objects
import com.watchuu.tgmusic.core.optLongOrNull
import com.watchuu.tgmusic.core.optStringOrNull
import com.watchuu.tgmusic.tg.TgSession
import java.net.URLEncoder

/**
 * Finds the TIDAL track that is the same song as one from another catalogue, for bots that only take
 * Apple or TIDAL links. Search uses TIDAL's signed-out web session (as MusicBox does). A result is accepted
 * only when title, artist (30%+ of the words) and, when known, length (within 5 s) all agree.
 */
object TidalMatch {
    private const val AUTH_URL = "https://auth.tidal.com/v1/oauth2/token"
    private const val API = "https://tidal.com/v1"
    private const val CLIENT_ID = "txNoH4kkV41MfH25"
    private const val CLIENT_KEY = "dQjy0MinCEvxi1O4UmxvxWnDjt4cgHBPw8ll6nYBk98="

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private val lock = Any()
    private var token: String? = null
    private var expiry = 0L

    private fun webToken(renew: Boolean): String? = synchronized(lock) {
        if (!renew && token != null && System.currentTimeMillis() < expiry) return token
        val res = Http.postForm(
            AUTH_URL, "client_id=${enc(CLIENT_ID)}&client_secret=${enc(CLIENT_KEY)}&grant_type=client_credentials",
            mapOf("Accept" to "application/json")
        )
        if (!res.ok) {
            Diag.log("tidal", "web token refused: HTTP ${res.code}")
            return null
        }
        val body = jsonOrNull(res.body) ?: return null
        token = body.optStringOrNull("access_token")
        expiry = System.currentTimeMillis() + ((body.optLongOrNull("expires_in") ?: 3600L) - 60).coerceAtLeast(60) * 1000
        token
    }

    private fun search(query: String): List<org.json.JSONObject> {
        val url = "$API/search/tracks?query=${enc(query)}&limit=10&offset=0&countryCode=US&locale=en_US&deviceType=BROWSER"
        for (attempt in 0..1) {
            val t = webToken(attempt > 0) ?: return emptyList()
            val res = Http.get(url, mapOf("Accept" to "application/json", "Authorization" to "Bearer $t"))
            if (res.code == 401 && attempt == 0) continue
            if (!res.ok) {
                Diag.log("tidal", "search HTTP ${res.code}")
                return emptyList()
            }
            return res.json()?.optJSONArray("items")?.objects().orEmpty()
        }
        return emptyList()
    }

    private val STOP = setOf("feat", "ft", "featuring", "from", "the", "original", "version", "remastered", "remaster")

    private fun words(s: String): Set<String> =
        s.lowercase().replace(Regex("[(\\[][^)\\]]*[)\\]]"), " ").split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() && it !in STOP }.toSet()

    private fun titleSimilarity(a: String, b: String): Double {
        val x = words(a)
        val y = words(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        return x.intersect(y).size.toDouble() / maxOf(x.size, y.size)
    }

    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** TIDAL track link for the song, or null when nothing matches well enough. */
    fun find(title: String, artist: String, durationMs: Long): String? {
        val key = "${title.lowercase()}|${artist.lowercase()}"
        cache[key]?.let { return it }
        var best: Pair<Double, String>? = null
        val firstArtist = artist.split(",").first().trim()
        for (query in listOf("$title $firstArtist", "$title $artist").distinct()) {
            for (item in search(query.trim())) {
                val id = item.optStringOrNull("id") ?: continue
                val name = item.optStringOrNull("title") ?: continue
                val version = item.optStringOrNull("version")
                val artists = item.optJSONArray("artists")?.objects()?.mapNotNull { it.optStringOrNull("name") }.orEmpty()
                val ts = titleSimilarity(title, if (version.isNullOrBlank()) name else "$name $version")
                val tsBare = titleSimilarity(title, name)
                val t = maxOf(ts, tsBare)
                val a = TgSession.artistMatch(artist, artists.joinToString(" "))
                if (t < 0.5 || a < 0.3) continue
                val secs = item.optLongOrNull("duration") ?: 0L
                var score = t * 2 + a
                if (durationMs > 0 && secs > 0) {
                    val diff = Math.abs(secs - durationMs / 1000)
                    if (diff > 5) continue
                    score += 1.0
                }
                if (best == null || score > best!!.first) best = score to id
            }
            if (best != null) break
        }
        val url = best?.let { "https://tidal.com/browse/track/${it.second}" } ?: return null
        cache[key] = url
        return url
    }
}
