package com.watchuu.fantastic

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Fantastic – music.1412520.xyz
 *
 * An Apple Music catalogue proxy backed by a wrapper-lite server.
 *
 * API map (all GET, proxied through the Fantastic host):
 *   /amp/v1/catalog/{sf}/search             term types limit l platform  -> search results
 *   /amp/v1/catalog/{sf}/songs/{id}          extend=extendedAssetUrls    -> song + stream urls
 *   /amp/v1/catalog/{sf}/albums/{id}         include=tracks              -> album with tracks
 *   /amp/v1/catalog/{sf}/charts              types genre limit           -> chart songs
 *   /parse/song/{id}                                                     -> {data:{masterUrl}}
 *
 * Stream strategy (priority order):
 *   1. Master HLS m3u8 → ExoPlayer handles natively (ALAC/AAC variants, may need device DRM)
 *   2. Preview URL → DRM-free AAC direct link (always works, song preview)
 */
object FantasticApi {

    const val BASE_URL = "https://music.1412520.xyz"
    private const val API = "$BASE_URL/amp/v1/catalog"
    private const val SF = "us"
    private const val L = "en-US"
    private const val TAG = "FantasticApi"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun JSONArray?.objs(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

    // ─── parsing helpers ───────────────────────────────────────────────

    fun parseSong(o: JSONObject): FantasticSong? {
        val id = o.optString("id").ifBlank { return null }
        val a = o.optJSONObject("attributes") ?: return null
        return FantasticSong(
            id = id,
            name = a.optString("name").ifBlank { null },
            artistName = a.optString("artistName").ifBlank { null },
            albumName = a.optString("albumName").ifBlank { null },
            durationMs = a.optLong("durationInMillis", 0L).takeIf { it > 0 },
            artworkTemplate = a.optJSONObject("artwork")?.optString("url")?.ifBlank { null }
        )
    }

    fun artworkUrl(template: String?, size: Int = 600): String? {
        if (template == null) return null
        return template.replace("{w}", size.toString()).replace("{h}", size.toString())
    }

    // ─── catalogue ─────────────────────────────────────────────────────

    suspend fun search(query: String): List<FantasticSong> {
        val url = "$API/$SF/search?term=${enc(query)}&types=songs,albums&limit=21&l=$L&platform=web"
        return try {
            val root = JSONObject(app.get(url).text)
            val out = mutableListOf<FantasticSong>()
            root.optJSONObject("results")
                ?.optJSONObject("songs")
                ?.optJSONArray("data").objs()
                .forEach { parseSong(it)?.let { s -> out.add(s) } }
            root.optJSONObject("results")
                ?.optJSONObject("albums")
                ?.optJSONArray("data").objs()
                .forEach { o ->
                    val aId = o.optString("id").ifBlank { return@forEach }
                    val a = o.optJSONObject("attributes") ?: return@forEach
                    out.add(
                        FantasticSong(
                            id = "album:$aId",
                            name = a.optString("name").ifBlank { null },
                            artistName = a.optString("artistName").ifBlank { null },
                            albumName = a.optString("name").ifBlank { null },
                            artworkTemplate = a.optJSONObject("artwork")?.optString("url")?.ifBlank { null },
                            isAlbum = true
                        )
                    )
                }
            out
        } catch (e: Throwable) {
            Log.d(TAG, "search: ${e.message}")
            emptyList()
        }
    }

    suspend fun charts(genreId: String? = null): List<FantasticSong>? {
        val url = buildString {
            append("$API/$SF/charts?types=songs&limit=50&l=$L")
            if (genreId != null) append("&genre=$genreId")
        }
        return try {
            val root = JSONObject(app.get(url).text)
            root.optJSONObject("results")
                ?.optJSONArray("songs")?.optJSONObject(0)
                ?.optJSONArray("data").objs()
                .mapNotNull { parseSong(it) }
        } catch (e: Throwable) {
            Log.d(TAG, "charts: ${e.message}")
            null
        }
    }

    // ─── detail ────────────────────────────────────────────────────────

    suspend fun songDetail(songId: String): FantasticSong? {
        val url = "$API/$SF/songs/$songId?include=albums,artists&fields[artists]=name,url,artwork&extend=extendedAssetUrls&l=$L"
        return try {
            val root = JSONObject(app.get(url).text)
            root.optJSONArray("data").objs().firstOrNull()?.let { parseSong(it) }
        } catch (e: Throwable) {
            Log.d(TAG, "songDetail: ${e.message}")
            null
        }
    }

    data class AlbumData(
        val name: String,
        val artistName: String?,
        val artworkTemplate: String?,
        val year: Int?,
        val tracks: List<FantasticSong>
    )

    suspend fun albumDetail(albumId: String): AlbumData? {
        val url = "$API/$SF/albums/$albumId?include=tracks&l=$L"
        return try {
            val root = JSONObject(app.get(url).text)
            val album = root.optJSONArray("data").objs().firstOrNull() ?: return null
            val a = album.optJSONObject("attributes") ?: return null
            val tracks = album.optJSONObject("relationships")
                ?.optJSONObject("tracks")
                ?.optJSONArray("data").objs()
                .mapNotNull { parseSong(it) }
            AlbumData(
                name = a.optString("name", "Album"),
                artistName = a.optString("artistName").ifBlank { null },
                artworkTemplate = a.optJSONObject("artwork")?.optString("url")?.ifBlank { null },
                year = a.optString("releaseDate").take(4).toIntOrNull(),
                tracks = tracks
            )
        } catch (e: Throwable) {
            Log.d(TAG, "albumDetail: ${e.message}")
            null
        }
    }

    // ─── streams ───────────────────────────────────────────────────────

    /**
     * Master HLS m3u8 URL for the song – contains ALAC, AAC 256, Atmos variants.
     * ExoPlayer selects the best variant it can play based on device capabilities.
     */
    suspend fun hlsStream(songId: String): String? {
        return try {
            val parseResp = app.get("$BASE_URL/parse/song/$songId").text
            JSONObject(parseResp).optJSONObject("data")
                ?.optString("masterUrl")?.ifBlank { null }
        } catch (e: Throwable) {
            Log.d(TAG, "hlsStream: ${e.message}")
            null
        }
    }

    /**
     * Preview URL – DRM-free AAC direct link.  Always works, Apple serves it publicly.
     */
    suspend fun previewStream(songId: String): String? {
        val url = "$API/$SF/songs/$songId?l=$L"
        return try {
            val attrs = JSONObject(app.get(url).text)
                .optJSONArray("data").objs().firstOrNull()
                ?.optJSONObject("attributes") ?: return null
            val previews = attrs.optJSONArray("previews")
            previews?.objs()?.firstOrNull()
                ?.optString("url")?.ifBlank { null }
        } catch (e: Throwable) {
            Log.d(TAG, "previewStream: ${e.message}")
            null
        }
    }
}
