package com.watchuu.fantastic

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Fantastic – music.1412520.xyz
 *
 * An Apple Music catalogue proxy backed by a wrapper-lite server for DRM decryption.
 *
 * API map (all GET, proxied through the Fantastic host):
 *   /amp/v1/catalog/{sf}/search             term types limit l platform  -> search results
 *   /amp/v1/catalog/{sf}/songs/{id}          extend=extendedAssetUrls    -> song + stream urls
 *   /amp/v1/catalog/{sf}/albums/{id}         include=tracks              -> album with tracks
 *   /amp/v1/catalog/{sf}/charts              types genre limit           -> chart songs
 *   /parse/song/{id}                                                     -> {data:{masterUrl}}
 *   /key?adamId={id}&uri={skd_uri}                                       -> raw decryption key
 *
 * Stream strategy:
 *   1. /parse/song → master m3u8
 *   2. pick ALAC (or AAC) variant from the master
 *   3. fetch variant m3u8, rewrite its SAMPLE-AES KEY tags to AES-128 pointing at /key
 *   4. hand the rewritten m3u8 to ExoPlayer as a data: URI → ExoPlayer decrypts natively
 *
 *   Fallback: extendedAssetUrls.lightweightPlus gives a direct AAC with no DRM at all.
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
     * ALAC lossless: parse → master m3u8 → pick ALAC variant → rewrite keys → data: URI.
     */
    suspend fun alacStream(songId: String): String? = rewrittenStream(songId, "alac")

    /**
     * AAC 256 kbps via HLS: same flow, AAC variant.
     */
    suspend fun aacStream(songId: String): String? = rewrittenStream(songId, "mp4a")

    /**
     * Direct AAC – no DRM at all – from extendedAssetUrls.
     */
    suspend fun directStream(songId: String): String? {
        val url = "$API/$SF/songs/$songId?extend=extendedAssetUrls&l=$L"
        return try {
            val a = JSONObject(app.get(url).text)
                .optJSONArray("data").objs().firstOrNull()
                ?.optJSONObject("attributes")
                ?.optJSONObject("extendedAssetUrls") ?: return null
            a.optString("lightweightPlus").ifBlank { null }
                ?: a.optString("lightweight").ifBlank { null }
        } catch (e: Throwable) {
            Log.d(TAG, "directStream: ${e.message}")
            null
        }
    }

    // ─── m3u8 rewriting ────────────────────────────────────────────────

    private suspend fun rewrittenStream(songId: String, codecTag: String): String? {
        try {
            // 1. master url
            val parseResp = app.get("$BASE_URL/parse/song/$songId").text
            val masterUrl = JSONObject(parseResp).optJSONObject("data")
                ?.optString("masterUrl")?.ifBlank { null } ?: return null

            // 2. find variant file name that contains the codec tag
            val masterText = app.get(masterUrl).text
            val masterLines = masterText.lines()
            var variantFile: String? = null
            for (i in masterLines.indices) {
                if (masterLines[i].startsWith("#EXT-X-STREAM-INF") &&
                    masterLines[i].contains(codecTag, ignoreCase = true)
                ) {
                    for (j in (i + 1) until masterLines.size) {
                        val next = masterLines[j].trim()
                        if (next.isNotEmpty() && !next.startsWith("#")) {
                            variantFile = next; break
                        }
                    }
                    break
                }
            }
            if (variantFile == null) return null
            val base = masterUrl.substringBeforeLast("/") + "/"

            // 3. fetch variant and rewrite
            val variantText = app.get(base + variantFile).text
            val rewritten = rewriteKeys(variantText, songId)
            val resolved = resolveUrls(rewritten, base)

            // 4. data: URI for ExoPlayer
            return "data:application/vnd.apple.mpegurl;charset=utf-8,${enc(resolved)}"
        } catch (e: Throwable) {
            Log.d(TAG, "rewrittenStream($codecTag): ${e.message}")
            return null
        }
    }

    /**
     * Turn every SAMPLE-AES KEY tag into an AES-128 tag whose URI hits the wrapper's /key endpoint.
     * The dummy init key (skd://…/P000000000/…) is dropped entirely.
     */
    private fun rewriteKeys(m3u8: String, songId: String): String =
        m3u8.lines().joinToString("\n") { line ->
            if (!line.startsWith("#EXT-X-KEY:")) return@joinToString line
            val uri = Regex("""URI="(skd://[^"]+)"""").find(line)?.groupValues?.get(1)
                ?: return@joinToString line
            if (uri.contains("P000000000")) "" // skip dummy key
            else "#EXT-X-KEY:METHOD=AES-128,URI=\"$BASE_URL/key?adamId=$songId&uri=${enc(uri)}\""
        }.replace(Regex("\n{2,}"), "\n")

    /** Make relative segment and map URIs absolute. */
    private fun resolveUrls(m3u8: String, base: String): String =
        m3u8.lines().joinToString("\n") { line ->
            when {
                line.startsWith("#EXT-X-MAP:") ->
                    line.replace(Regex("""URI="([^"]+)"""")) {
                        val u = it.groupValues[1]
                        if (u.startsWith("http")) it.value else "URI=\"$base$u\""
                    }
                line.isNotEmpty() && !line.startsWith("#") && !line.startsWith("http") ->
                    "$base$line"
                else -> line
            }
        }
}
