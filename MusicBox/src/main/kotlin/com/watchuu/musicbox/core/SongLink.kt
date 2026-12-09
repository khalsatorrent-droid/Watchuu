package com.watchuu.musicbox.core

import org.json.JSONObject
import java.net.URLEncoder

/**
 * Finds the same recording on other services through song.link (Odesli), the way Mornye's Amazon
 * source resolves an ASIN (resolveAmazonURL: Deezer ISRC lookup -> song.link page -> amazonMusic link).
 *
 * Searching is not reliable for this: Amazon refuses catalogue searches from some regions every
 * time ("Service error" dialog), so a TIDAL or Spotify song never found its Amazon copy.
 */
object SongLink {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"

    /** MusicBox provider id -> song.link platform key. */
    private val PLATFORM = mapOf(
        "amazon" to "amazonMusic",
        "tidal" to "tidal",
        "deezer" to "deezer",
        "applemusic" to "appleMusic",
    )

    private val cache = object : LinkedHashMap<String, Map<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 200
    }

    fun supports(providerId: String) = providerId in PLATFORM

    /** A link song.link understands for this track, or null. */
    private fun sourceUrl(track: Track): String? {
        val id = track.id
        return when (track.provider) {
            "spotify" -> "https://open.spotify.com/track/$id"
            "tidal" -> "https://tidal.com/browse/track/$id"
            "deezer" -> "https://www.deezer.com/track/$id"
            "applemusic" -> "https://music.apple.com/us/song/$id"
            "amazon" -> "https://music.amazon.com/tracks/$id"
            "ytmusic" -> "https://music.youtube.com/watch?v=$id"
            else -> null
        } ?: track.isrc?.let { deezerByIsrc(it) }
    }

    /** api.deezer.com/track/isrc:<ISRC> -> a Deezer link (Mornye does the same first). */
    private fun deezerByIsrc(isrc: String): String? = runCatching {
        val res = Http.get("https://api.deezer.com/track/isrc:${URLEncoder.encode(isrc.trim(), "UTF-8")}", mapOf("User-Agent" to UA), 10000)
        val id = res.json()?.optLong("id", 0L) ?: 0L
        if (id > 0) "https://www.deezer.com/track/$id" else null
    }.getOrNull()

    /** platform -> url, from the Odesli API, else from the song.link page's __NEXT_DATA__. */
    private fun links(source: String): Map<String, String> {
        synchronized(cache) { cache[source] }?.let { return it }
        val out = HashMap<String, String>()
        runCatching {
            val res = Http.get(
                "https://api.song.link/v1-alpha.1/links?url=${URLEncoder.encode(source, "UTF-8")}&userCountry=US",
                mapOf("User-Agent" to UA, "Accept" to "application/json"), 15000
            )
            val by = res.takeIf { it.ok }?.json()?.optJSONObject("linksByPlatform")
            by?.keys()?.forEach { k -> by.optJSONObject(k)?.optString("url")?.takeIf { it.isNotBlank() }?.let { out[k] = it } }
            if (!res.ok) Diag.log("songlink", "api HTTP ${res.code}")
        }
        if (out.isEmpty()) runCatching {
            val res = Http.get("https://song.link/${URLEncoder.encode(source, "UTF-8")}", mapOf("User-Agent" to UA, "Accept" to "text/html"), 15000)
            val json = Regex("""<script[^>]*id=["']__NEXT_DATA__["'][^>]*>([\s\S]*?)</script>""").find(res.body)?.groupValues?.get(1)
            val sections = json?.let { JSONObject(it) }?.optJSONObject("props")?.optJSONObject("pageProps")
                ?.optJSONObject("pageData")?.optJSONArray("sections")
            if (sections != null) for (i in 0 until sections.length()) {
                val ls = sections.optJSONObject(i)?.optJSONArray("links") ?: continue
                for (j in 0 until ls.length()) {
                    val l = ls.optJSONObject(j) ?: continue
                    if (l.optBoolean("show", true) && l.optString("url").isNotBlank() && l.optString("platform").isNotBlank()) {
                        out[l.optString("platform")] = l.optString("url")
                    }
                }
            }
        }
        if (out.isNotEmpty()) synchronized(cache) { cache[source] = out }
        return out
    }

    private fun idFor(providerId: String, url: String): String? = when (providerId) {
        "amazon" -> Regex("""[?&]trackAsin=([A-Z0-9]{10})""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            ?: Regex("""/tracks?/([A-Z0-9]{10})""").find(url)?.groupValues?.get(1)
        "tidal", "deezer" -> Regex("""/track/(\d+)""").find(url)?.groupValues?.get(1)
        "applemusic" -> Regex("""[?&]i=(\d+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/song/(?:[^/?]+/)?(\d+)""").find(url)?.groupValues?.get(1)
        else -> null
    }

    /** The same song on [providerId], carrying the wanted song's details, or null. */
    fun find(providerId: String, wanted: Track): Track? {
        val platform = PLATFORM[providerId] ?: return null
        val source = sourceUrl(wanted) ?: return null
        val url = links(source)[platform]
        if (url == null) {
            Diag.log("songlink", "no $platform link for \"${wanted.title}\"")
            return null
        }
        val id = idFor(providerId, url) ?: return null
        Diag.log("songlink", "$providerId: \"${wanted.title}\" is $id")
        return wanted.copy(provider = providerId, id = id)
    }
}
