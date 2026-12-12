package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Hit
import com.watchuu.tgmusic.core.Http
import com.watchuu.tgmusic.core.optStringOrNull
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the Spotify or Apple Music page of a song, for bots that only take those links.
 * A song found in another catalogue is looked up by title and artist and the first match is used.
 */
object LinkResolver {
    private val cache = ConcurrentHashMap<String, String>()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun slug(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "song" }

    private fun isSpotify(u: String?) = u != null && u.contains("open.spotify.com/track/")
    private fun isApple(u: String?) = u != null && u.contains("music.apple.com/") && u.contains("/song/")

    /** Spotify track link for the song, or null. */
    suspend fun spotify(title: String, artist: String, own: String?): String? {
        if (isSpotify(own)) return own
        val key = "sp|${title.lowercase()}|${artist.lowercase()}"
        cache[key]?.let { return it }
        val hits = runCatching { Spotify.search("$title $artist".trim(), 5) }
            .onFailure { Diag.log("link", "Spotify lookup failed: ${it.message}") }.getOrNull().orEmpty()
        val tracks = hits.filter { it.kind == Hit.Kind.TRACK }
        val best = tracks.firstOrNull { it.title.equals(title, true) } ?: tracks.firstOrNull()
        val url = best?.track?.webUrl ?: return null
        cache[key] = url
        return url
    }

    /** Apple Music song link for the song, or null. Uses Apple's public iTunes search. */
    fun apple(title: String, artist: String, own: String?): String? {
        if (isApple(own)) return own
        val key = "ap|${title.lowercase()}|${artist.lowercase()}"
        cache[key]?.let { return it }
        val res = Http.get("https://itunes.apple.com/search?media=music&entity=song&limit=5&country=au&term=${enc("$title $artist".trim())}")
        if (!res.ok) {
            Diag.log("link", "Apple lookup HTTP ${res.code}")
            return null
        }
        val results = res.json()?.optJSONArray("results") ?: return null
        var chosen: org.json.JSONObject? = null
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            if (o.optStringOrNull("trackId") == null && !o.has("trackId")) continue
            if (chosen == null) chosen = o
            if (o.optString("trackName").equals(title, true)) { chosen = o; break }
        }
        val o = chosen ?: return null
        val url = "https://music.apple.com/au/song/${slug(o.optString("trackName", title))}/${o.optLong("trackId")}"
        cache[key] = url
        return url
    }

    /** The text a bot in [mode] is given in place of {url}, or null when no link could be found. */
    suspend fun forMode(mode: String, title: String, artist: String, own: String?, durationMs: Long = 0L): String? = when (mode) {
        "tidal" -> when {
            own != null && (own.contains("tidal.com/") || isApple(own)) -> own
            else -> TidalMatch.find(title, artist, durationMs)
        }
        "spotify" -> spotify(title, artist, own)
        "apple" -> apple(title, artist, own)
        "either" -> when {
            isSpotify(own) || isApple(own) -> own
            else -> apple(title, artist, own) ?: spotify(title, artist, own)
        }
        "search" -> null
        else -> own
    }
}
