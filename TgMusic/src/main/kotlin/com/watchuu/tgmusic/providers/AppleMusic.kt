package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Album
import com.watchuu.tgmusic.core.Artist
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Hit
import com.watchuu.tgmusic.core.Http
import com.watchuu.tgmusic.core.Links
import com.watchuu.tgmusic.core.MusicProvider
import com.watchuu.tgmusic.core.Track
import com.watchuu.tgmusic.core.objects
import com.watchuu.tgmusic.core.optIntOrNull
import com.watchuu.tgmusic.core.optLongOrNull
import com.watchuu.tgmusic.core.optStringOrNull
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Apple Music catalogue, read the way music.apple.com reads it (from the captured network log):
 *
 *  1. token    the web player's developer token, a JWT whose header names kid "WebPlayKid". It sits
 *              in the page (devToken=…) or in the main /assets/index~*.js bundle; it lasts months.
 *  2. catalog  GET amp-api.music.apple.com/v1/catalog/<storefront>/…
 *              Authorization: Bearer <token>, Origin https://music.apple.com  (no account needed)
 *              search?term=…&types=songs,albums,artists · albums/<id>?include=tracks
 *              songs/<id> · artists/<id>?include=albums&views=top-songs
 *  3. link     the song link the Telegram bot gets: https://music.apple.com/<sf>/song/<slug>/<id>
 *
 * The storefront is India ("in"), the one your log used. If amp-api cannot be reached the old
 * iTunes Search API is tried, so search never goes completely empty.
 */
object AppleMusic : MusicProvider {
    override val id = "apple"
    override val label = "Apple Music"
    override val canCatalogue = true
    override val canStream = false

    private const val WEB = "https://music.apple.com"
    private const val API = "https://amp-api.music.apple.com/v1/catalog/"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Mobile Safari/537.36"
    private val JWT_PREFIXES = listOf(
        "eyJ0eXAiOiJKV1QiLCJhbGciOiJFUzI1NiIsImtpZCI6IldlYlBsYXlLaWQifQ.",
        "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCIsImtpZCI6IldlYlBsYXlLaWQifQ.",
    )

    private fun storefront(): String =
        (Creds.get("apple.storefront", "in") ?: "in").trim().lowercase().takeIf { Regex("^[a-z]{2}$").matches(it) } ?: "in"

    override fun statusDetail(): String = if (token != null) "ready (web player token)" else "ready"

    // ------------------------------------------------------------------ token

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiry = 0L

    private fun extractJwt(text: String): String? {
        Regex("""devToken=([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)""").find(text)?.let { return it.groupValues[1] }
        for (prefix in JWT_PREFIXES) {
            val start = text.indexOf(prefix)
            if (start < 0) continue
            var end = start
            while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_' || text[end] == '-' || text[end] == '.')) end++
            val candidate = text.substring(start, end)
            if (candidate.split(".").let { p -> p.size == 3 && p.all { it.isNotEmpty() } }) return candidate
        }
        return null
    }

    private fun expiryOf(jwt: String): Long = runCatching {
        val payload = String(
            android.util.Base64.decode(jwt.split(".")[1], android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        )
        JSONObject(payload).optLong("exp", 0L) * 1000L - 300_000L
    }.getOrDefault(0L).takeIf { it > System.currentTimeMillis() } ?: (System.currentTimeMillis() + 12 * 3_600_000L)

    @Synchronized
    private fun ensureToken(force: Boolean = false): String {
        if (!force) {
            if (token == null) Creds.getJson("apple.token")?.let { saved ->
                val exp = saved.optLong("exp", 0L)
                if (exp > System.currentTimeMillis()) { token = saved.optStringOrNull("token"); tokenExpiry = exp }
            }
            token?.let { if (System.currentTimeMillis() < tokenExpiry) return it }
        }
        val page = Http.get("$WEB/${storefront()}/new", mapOf("User-Agent" to UA, "Accept" to "text/html"))
        if (!page.ok) throw java.io.IOException("music.apple.com answered HTTP ${page.code}")
        var jwt = extractJwt(page.body)
        if (jwt == null) {
            val bundles = Regex("""src="(/assets/index[^"]*\.js)"""").findAll(page.body).map { it.groupValues[1] }.toMutableList()
            if (bundles.isEmpty()) bundles += Regex("""src="(/assets/[^"]*\.js)"""").findAll(page.body).map { it.groupValues[1] }
            for (path in bundles.filterNot { it.contains("-legacy") }.take(6)) {
                val js = runCatching { Http.get(WEB + path, mapOf("User-Agent" to UA), 30000) }.getOrNull() ?: continue
                if (!js.ok) continue
                jwt = extractJwt(js.body)
                if (jwt != null) break
            }
        }
        val found = jwt ?: throw java.io.IOException("Apple Music web player token not found")
        token = found
        tokenExpiry = expiryOf(found)
        Creds.setJson("apple.token", JSONObject().put("token", found).put("exp", tokenExpiry))
        Diag.log("apple", "web player token ready")
        return found
    }

    private fun api(path: String): JSONObject {
        var refreshed = false
        while (true) {
            val jwt = ensureToken()
            val res = Http.get(
                API + storefront() + "/" + path,
                mapOf(
                    "Authorization" to "Bearer $jwt",
                    "Origin" to WEB,
                    "Referer" to "$WEB/",
                    "User-Agent" to UA,
                    "Accept" to "application/json",
                )
            )
            if (res.ok) return res.json() ?: throw java.io.IOException("Apple Music sent no JSON")
            if (res.code == 401 && !refreshed) {
                refreshed = true
                token = null
                ensureToken(force = true)
                continue
            }
            throw java.io.IOException("Apple Music HTTP ${res.code}")
        }
    }

    // ------------------------------------------------------------------ mapping

    private fun slug(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "song" }

    private fun artwork(a: JSONObject?, size: Int = 600): String? =
        a?.optJSONObject("artwork")?.optStringOrNull("url")
            ?.replace("{w}", "$size")?.replace("{h}", "$size")?.replace("{f}", "jpg")?.replace("{c}", "bb")

    private fun names(line: String?): List<String> = listOfNotNull(line?.takeIf { it.isNotBlank() })

    private fun songOf(song: JSONObject, album: Album? = null): Track? {
        val songId = song.optStringOrNull("id") ?: return null
        if (song.optString("type", "songs") != "songs") return null
        val a = song.optJSONObject("attributes") ?: return null
        val title = a.optStringOrNull("name") ?: return null
        val url = a.optStringOrNull("url")
        val cc = url?.let { Regex("""music\.apple\.com/([a-z]{2})/""").find(it)?.groupValues?.get(1) } ?: storefront()
        return Track(
            provider = id,
            id = songId,
            title = title,
            artists = names(a.optStringOrNull("artistName")),
            albumName = a.optStringOrNull("albumName") ?: album?.title,
            albumId = album?.id ?: url?.let { Regex("""/album/[^/]+/(\d+)""").find(it)?.groupValues?.get(1) },
            cover = artwork(a) ?: album?.cover,
            durationMs = a.optLongOrNull("durationInMillis")?.takeIf { it > 0 },
            isrc = a.optStringOrNull("isrc"),
            trackNumber = a.optIntOrNull("trackNumber"),
            discNumber = a.optIntOrNull("discNumber"),
            year = a.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull() ?: album?.year,
            explicit = a.optStringOrNull("contentRating") == "explicit",
            // the form Telegram music bots accept
            webUrl = "$WEB/$cc/song/${slug(title)}/$songId",
        )
    }

    private fun albumOf(item: JSONObject, withTracks: Boolean = false): Album? {
        val albumId = item.optStringOrNull("id") ?: return null
        val a = item.optJSONObject("attributes") ?: return null
        val base = Album(
            provider = id,
            id = albumId,
            title = a.optStringOrNull("name") ?: return null,
            artists = names(a.optStringOrNull("artistName")),
            cover = artwork(a),
            year = a.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull(),
            trackCount = a.optIntOrNull("trackCount"),
            albumType = if (a.optBoolean("isSingle", false)) "single" else "album",
            label = a.optStringOrNull("recordLabel"),
            webUrl = a.optStringOrNull("url"),
        )
        if (!withTracks) return base
        val songs = item.optJSONObject("relationships")?.optJSONObject("tracks")?.optJSONArray("data")?.objects().orEmpty()
        return base.copy(tracks = songs.mapNotNull { songOf(it, base) })
    }

    private fun artistOf(item: JSONObject): Artist? {
        val artistId = item.optStringOrNull("id") ?: return null
        val a = item.optJSONObject("attributes") ?: return null
        return Artist(id, artistId, a.optStringOrNull("name") ?: return null, artwork(a, 800), webUrl = a.optStringOrNull("url"))
    }

    // ------------------------------------------------------------------ catalogue

    override suspend fun search(query: String, limit: Int): List<Hit> {
        val results = try {
            api("search?term=${URLEncoder.encode(query, "UTF-8")}&types=songs,albums,artists&limit=${limit.coerceIn(1, 25)}")
                .optJSONObject("results") ?: JSONObject()
        } catch (e: Throwable) {
            Diag.log("apple", "catalogue search failed (${e.message}), trying iTunes Search")
            return ITunesSearch.search(query, limit)
        }
        val out = ArrayList<Hit>()
        results.optJSONObject("songs")?.optJSONArray("data")?.objects()?.mapNotNull { songOf(it) }?.forEach { t ->
            out.add(Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t))
        }
        results.optJSONObject("albums")?.optJSONArray("data")?.objects()?.take(10)?.mapNotNull { albumOf(it) }?.forEach { a ->
            out.add(Hit(Hit.Kind.ALBUM, a.title, a.artists.joinToString(", "), a.cover, Links.album(id, a.id), album = a))
        }
        results.optJSONObject("artists")?.optJSONArray("data")?.objects()?.take(5)?.mapNotNull { artistOf(it) }?.forEach { r ->
            out.add(Hit(Hit.Kind.ARTIST, r.name, "Artist", r.image, Links.artist(id, r.id), artist = r))
        }
        return out
    }

    override suspend fun track(id: String): Track? =
        runCatching { api("songs/$id").optJSONArray("data")?.optJSONObject(0)?.let { songOf(it) } }
            .onFailure { Diag.log("apple", "song $id failed: ${it.message}") }
            .getOrNull() ?: ITunesSearch.track(id)

    override suspend fun album(id: String): Album? {
        val item = runCatching { api("albums/$id?include=tracks,artists").optJSONArray("data")?.optJSONObject(0) }
            .onFailure { Diag.log("apple", "album $id failed: ${it.message}") }
            .getOrNull() ?: return ITunesSearch.album(id)
        return albumOf(item, withTracks = true)
    }

    override suspend fun artist(id: String): Artist? {
        val item = api("artists/$id?include=albums&views=top-songs").optJSONArray("data")?.optJSONObject(0) ?: return null
        val artist = artistOf(item) ?: return null
        val albums = item.optJSONObject("relationships")?.optJSONObject("albums")?.optJSONArray("data")?.objects().orEmpty()
            .mapNotNull { albumOf(it) }.sortedByDescending { it.year ?: 0 }
        val top = item.optJSONObject("views")?.optJSONObject("top-songs")?.optJSONArray("data")?.objects().orEmpty()
            .mapNotNull { songOf(it) }
        return artist.copy(albums = albums, topTracks = top)
    }
}
