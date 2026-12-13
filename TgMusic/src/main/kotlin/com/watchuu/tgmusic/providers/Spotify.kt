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
import com.watchuu.tgmusic.core.optStringOrNull
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Spotify (catalogue only), ported from Mornye-Extension sources/spotify-web/index.js (1.10.6)
 *  - session   GET open.spotify.com -> appServerConfig (base64 JSON) clientVersion; sp_t cookie
 *  - access    GET open.spotify.com/api/token?reason=init&productType=web-player&totp=…&totpVer=61
 *              TOTP: secret bytes XOR ((i % 33) + 9), joined as decimal digits, HMAC-SHA1, 30 s step
 *  - client    POST clienttoken.spotify.com/v1/clienttoken -> granted_token.token
 *  - queries   POST api-partner.spotify.com/pathfinder/v2/query with persisted query hashes
 *              searchDesktop, getAlbum, queryArtistOverview, queryArtistDiscographyAll
 * Spotify has no downloadable audio, so playback always comes from the chosen download source
 * (matched by title, artist and duration).
 */
object Spotify : MusicProvider {
    override val id = "spotify"
    override val label = "Spotify"
    override val canCatalogue = true
    override val canStream = false

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"
    private const val TOTP_VERSION = 61
    private val TOTP_SECRET = intArrayOf(
        44, 55, 47, 42, 70, 40, 34, 114, 76, 74, 50, 111, 120, 97, 75, 76, 94, 102,
        43, 69, 49, 120, 118, 80, 64, 78,
    )
    private const val H_SEARCH = "fcad5a3e0d5af727fb76966f06971c19cfa2275e6ff7671196753e008611873c"
    private const val H_ALBUM = "b9bfabef66ed756e5e13f68a942deb60bd4125ec1f1be8cc42769dc0259b4b10"
    private const val H_TRACK_OVERVIEW = "446130b4a0aa6522a686aafccddb0ae849165b5e0436fd802f96e0243617b5d8"
    private const val H_DISCOGRAPHY = "5e07d323febb57b4a56a42abbf781490e58764aa45feb6e3dc0591564fc56599"

    private var clientVersion: String? = null
    private var accessToken: String? = null
    private var accessExpiry = 0L
    private var clientId: String? = null
    private var clientToken: String? = null
    private var clientTokenExpiry = 0L

    private fun deviceId(): String =
        Creds.get("spotify.deviceId") ?: buildString { repeat(32) { append("0123456789abcdef".random()) } }
            .also { Creds.set("spotify.deviceId", it) }

    // ------------------------------------------------------------------ auth

    private fun totp(): String {
        val joined = TOTP_SECRET.mapIndexed { i, b -> b xor ((i % 33) + 9) }.joinToString("")
        val key = joined.toByteArray(Charsets.US_ASCII)
        val counter = System.currentTimeMillis() / 1000 / 30
        val msg = ByteArray(8) { i -> (counter ushr (8 * (7 - i))).toByte() }
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }.doFinal(msg)
        val offset = mac[mac.size - 1].toInt() and 0x0f
        val code = ((mac[offset].toInt() and 0x7f) shl 24) or ((mac[offset + 1].toInt() and 0xff) shl 16) or
            ((mac[offset + 2].toInt() and 0xff) shl 8) or (mac[offset + 3].toInt() and 0xff)
        return (code % 1_000_000).toString().padStart(6, '0')
    }

    /** getSessionInfo() */
    private fun sessionInfo() {
        val res = Http.get("https://open.spotify.com", mapOf("User-Agent" to UA))
        if (!res.ok) throw IllegalStateException("open.spotify.com answered HTTP ${res.code}")
        val cfg = Regex("""<script id="appServerConfig" type="text/plain">([^<]+)</script>""").find(res.body)?.groupValues?.get(1)
        clientVersion = cfg?.let {
            runCatching { JSONObject(String(android.util.Base64.decode(it, android.util.Base64.DEFAULT))).optStringOrNull("clientVersion") }.getOrNull()
        } ?: throw IllegalStateException("Spotify page did not include a client version")
    }

    /** getAccessToken() */
    private fun fetchAccessToken() {
        val code = totp()
        val res = Http.get(
            "https://open.spotify.com/api/token?reason=init&productType=web-player&totp=$code&totpVer=$TOTP_VERSION&totpServer=$code",
            mapOf("User-Agent" to UA, "Accept" to "application/json")
        )
        val j = res.json()
        if (!res.ok || j?.optStringOrNull("accessToken") == null) throw IllegalStateException("Spotify token HTTP ${res.code}")
        accessToken = j.optString("accessToken")
        clientId = j.optStringOrNull("clientId")
        var exp = j.optLong("accessTokenExpirationTimestampMs", 0L)
        if (exp in 1 until 100_000_000_000L) exp *= 1000
        accessExpiry = if (exp > 0) exp else System.currentTimeMillis() + 30 * 60_000L
    }

    /** getClientToken() */
    private fun fetchClientToken() {
        val payload = JSONObject().put(
            "client_data", JSONObject()
                .put("client_version", clientVersion)
                .put("client_id", clientId)
                .put(
                    "js_sdk_data", JSONObject()
                        .put("device_brand", "unknown").put("device_model", "unknown")
                        .put("os", "windows").put("os_version", "NT 10.0")
                        .put("device_id", deviceId()).put("device_type", "computer")
                )
        )
        val res = Http.postJson(
            "https://clienttoken.spotify.com/v1/clienttoken", payload.toString(),
            mapOf("Accept" to "application/json", "User-Agent" to UA)
        )
        val j = res.json()
        val granted = j?.optJSONObject("granted_token")
        if (!res.ok || j?.optString("response_type") != "RESPONSE_GRANTED_TOKEN_RESPONSE" || granted?.optStringOrNull("token") == null) {
            throw IllegalStateException("Spotify client token HTTP ${res.code}")
        }
        clientToken = granted.optString("token")
        clientTokenExpiry = System.currentTimeMillis() + granted.optLong("expires_after_seconds", 1800L) * 1000L
    }

    @Synchronized
    private fun ensureAuth(force: Boolean = false) {
        val now = System.currentTimeMillis() + 60_000L
        if (force) { accessToken = null; clientToken = null }
        if (clientVersion == null) sessionInfo()
        if (accessToken == null || now >= accessExpiry) fetchAccessToken()
        if (clientToken == null || now >= clientTokenExpiry) fetchClientToken()
    }

    private fun query(operation: String, hash: String, variables: JSONObject): JSONObject {
        val payload = JSONObject()
            .put("variables", variables)
            .put("operationName", operation)
            .put("extensions", JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", hash)))
            .toString()
        for (attempt in 0..1) {
            ensureAuth(force = attempt > 0)
            val res = Http.postJson(
                "https://api-partner.spotify.com/pathfinder/v2/query", payload,
                mapOf(
                    "Authorization" to "Bearer $accessToken",
                    "Client-Token" to (clientToken ?: ""),
                    "Spotify-App-Version" to (clientVersion ?: ""),
                    "Accept" to "application/json",
                    "User-Agent" to UA,
                )
            )
            if (res.ok) return res.json() ?: throw IllegalStateException("Spotify returned invalid JSON")
            if (res.code != 401) throw IllegalStateException("Spotify $operation HTTP ${res.code}")
            Diag.log("spotify", "token rejected, renewing")
        }
        throw IllegalStateException("Spotify $operation unauthorized")
    }

    // ------------------------------------------------------------------ mapping

    private fun idOf(o: JSONObject?): String? =
        o?.optStringOrNull("id") ?: o?.optStringOrNull("uri")?.substringAfterLast(':')

    private fun artistNames(o: JSONObject?): List<String> =
        o?.optJSONObject("artists")?.optJSONArray("items")?.objects().orEmpty().mapNotNull { a ->
            val d = a.optJSONObject("data") ?: a
            d.optJSONObject("profile")?.optStringOrNull("name") ?: d.optStringOrNull("name")
        }.distinct()

    private fun bestImage(value: Any?): String? {
        val obj = value as? JSONObject
        var sources: JSONArray? = (value as? JSONArray) ?: obj?.optJSONArray("sources")
        if ((sources == null || sources.length() == 0) && obj?.optJSONArray("items") != null) {
            sources = obj.optJSONArray("items")?.optJSONObject(0)?.optJSONArray("sources")
        }
        val best = sources?.objects()?.filter { it.optStringOrNull("url") != null }
            ?.maxByOrNull { it.optInt("width", 0) * it.optInt("height", 0) } ?: return null
        return best.optString("url")
            .replace("ab67616d00001e02", "ab67616d000082c1")
            .replace("ab67616d0000b273", "ab67616d000082c1")
    }

    private fun year(date: JSONObject?): Int? =
        (date?.optStringOrNull("isoString") ?: date?.optStringOrNull("year"))?.take(4)?.toIntOrNull()

    private fun trackOf(t: JSONObject?, album: Album? = null): Track? {
        t ?: return null
        val trackId = idOf(t) ?: return null
        val name = t.optStringOrNull("name") ?: return null
        val alb = t.optJSONObject("albumOfTrack")
        val duration = t.optJSONObject("duration")?.optLong("totalMilliseconds", 0L)
            ?: t.optJSONObject("trackDuration")?.optLong("totalMilliseconds", 0L)
        return Track(
            provider = id,
            id = trackId,
            title = name,
            artists = artistNames(t),
            albumName = alb?.optStringOrNull("name") ?: album?.title,
            albumId = idOf(alb) ?: album?.id,
            cover = bestImage(alb?.opt("coverArt")) ?: album?.cover,
            durationMs = duration?.takeIf { it > 0 },
            trackNumber = t.optInt("trackNumber", 0).takeIf { it > 0 },
            discNumber = t.optInt("discNumber", 0).takeIf { it > 0 },
            year = year(alb?.optJSONObject("date")) ?: album?.year,
            explicit = t.optJSONObject("contentRating")?.optString("label") == "EXPLICIT",
            webUrl = "https://open.spotify.com/track/$trackId",
        )
    }

    private fun albumOf(a: JSONObject?): Album? {
        a ?: return null
        val albumId = idOf(a) ?: return null
        return Album(
            provider = id,
            id = albumId,
            title = a.optStringOrNull("name") ?: return null,
            artists = artistNames(a),
            cover = bestImage(a.opt("coverArt")),
            year = year(a.optJSONObject("date")),
            trackCount = a.optJSONObject("tracks")?.optInt("totalCount", 0)?.takeIf { it > 0 },
            albumType = (a.optStringOrNull("albumType") ?: a.optStringOrNull("type"))?.lowercase(),
            label = a.optStringOrNull("label"),
            webUrl = "https://open.spotify.com/album/$albumId",
        )
    }

    private fun itemData(item: JSONObject): JSONObject? =
        item.optJSONObject("item")?.optJSONObject("data") ?: item.optJSONObject("track") ?: item.optJSONObject("data") ?: item

    // ------------------------------------------------------------------ catalogue

    private fun searchRaw(query: String, limit: Int): JSONObject {
        val vars = JSONObject()
            .put("searchTerm", query).put("offset", 0).put("limit", limit)
            .put("numberOfTopResults", 5).put("includeAudiobooks", false)
            .put("includeArtistHasConcertsField", false).put("includePreReleases", true).put("includeAuthors", false)
        return query("searchDesktop", H_SEARCH, vars).optJSONObject("data")?.optJSONObject("searchV2") ?: JSONObject()
    }

    private fun trackItems(s: JSONObject): List<JSONObject> =
        (s.optJSONObject("tracksV2")?.optJSONArray("items") ?: s.optJSONObject("tracks")?.optJSONArray("items"))?.objects().orEmpty()

    /**
     * A track opened from a saved link (Continue Watching, after a restart): read its public page's
     * og: tags, "Artist · Album · Song · Year", instead of calling the signed app API.
     */
    override suspend fun track(id: String): Track? {
        val res = Http.get("https://open.spotify.com/track/$id", mapOf("User-Agent" to Http.userAgent, "Accept-Language" to "en"))
        if (!res.ok) {
            Diag.log("spotify", "track page HTTP ${res.code}")
            return null
        }
        fun meta(key: String): String? =
            Regex("""<meta[^>]+(?:property|name)="$key"[^>]+content="([^"]*)"""").find(res.body)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.replace("&#39;", "'")?.replace("&quot;", "\"")?.trim()?.takeIf { it.isNotEmpty() }
        val title = meta("og:title") ?: return null
        val parts = (meta("og:description") ?: "").split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        val artist = parts.firstOrNull().orEmpty()
        val album = parts.getOrNull(1)?.takeIf { !it.equals("Song", true) }
        return Track(
            provider = this.id,
            id = id,
            title = title,
            artists = artist.split(",").map { it.trim() }.filter { it.isNotEmpty() },
            albumName = album,
            cover = meta("og:image"),
            durationMs = meta("music:duration")?.toLongOrNull()?.times(1000),
            year = parts.lastOrNull()?.toIntOrNull(),
            webUrl = "https://open.spotify.com/track/$id",
        )
    }

    override suspend fun search(query: String, limit: Int): List<Hit> {
        val s = searchRaw(query, limit.coerceIn(1, 30))
        val out = ArrayList<Hit>()
        trackItems(s).mapNotNull { trackOf(itemData(it)) }.forEach { t ->
            out.add(Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t))
        }
        ((s.optJSONObject("albumsV2") ?: s.optJSONObject("albums"))?.optJSONArray("items")?.objects().orEmpty())
            .take(8).mapNotNull { albumOf(itemData(it)) }.forEach { a ->
                out.add(Hit(Hit.Kind.ALBUM, a.title, a.artists.joinToString(", "), a.cover, Links.album(id, a.id), album = a))
            }
        (s.optJSONObject("artists")?.optJSONArray("items")?.objects().orEmpty()).take(5).forEach { item ->
            val d = itemData(item) ?: return@forEach
            val artistId = idOf(d) ?: return@forEach
            val name = d.optJSONObject("profile")?.optStringOrNull("name") ?: return@forEach
            val image = bestImage(d.optJSONObject("visuals")?.opt("avatarImage"))
            out.add(Hit(Hit.Kind.ARTIST, name, "Artist", image, Links.artist(id, artistId), artist = Artist(id, artistId, name, image)))
        }
        return out
    }

    suspend fun homeTracks(query: String, limit: Int): List<Hit> =
        trackItems(searchRaw(query, limit.coerceIn(1, 30))).mapNotNull { trackOf(itemData(it)) }
            .map { t -> Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t) }

    override suspend fun album(id: String): Album? {
        val vars = JSONObject().put("uri", "spotify:album:$id").put("locale", "").put("offset", 0).put("limit", 1000)
        val data = query("getAlbum", H_ALBUM, vars).optJSONObject("data")?.optJSONObject("albumUnion") ?: return null
        val album = albumOf(data.put("id", id)) ?: return null
        val tracks = data.optJSONObject("tracksV2")?.optJSONArray("items")?.objects().orEmpty()
            .mapNotNull { trackOf(it.optJSONObject("track"), album) }
            .mapIndexed { i, t -> t.copy(trackNumber = t.trackNumber ?: (i + 1), albumId = id) }
        return album.copy(tracks = tracks, trackCount = tracks.size)
    }

    override suspend fun artist(id: String): Artist? {
        val overview = query("queryArtistOverview", H_TRACK_OVERVIEW, JSONObject().put("uri", "spotify:artist:$id").put("locale", ""))
            .optJSONObject("data")?.optJSONObject("artistUnion") ?: return null
        val name = overview.optJSONObject("profile")?.optStringOrNull("name") ?: return null
        val image = bestImage(overview.optJSONObject("visuals")?.opt("avatarImage"))
        val top = overview.optJSONObject("discography")?.optJSONObject("topTracks")?.optJSONArray("items")?.objects().orEmpty()
            .mapNotNull { trackOf(it.optJSONObject("track")) }
        val albums = ArrayList<Album>()
        var offset = 0
        while (offset < 300) {
            val page = runCatching {
                query(
                    "queryArtistDiscographyAll", H_DISCOGRAPHY,
                    JSONObject().put("uri", "spotify:artist:$id").put("offset", offset).put("limit", 50).put("order", "DATE_DESC")
                ).optJSONObject("data")?.optJSONObject("artistUnion")?.optJSONObject("discography")?.optJSONObject("all")
            }.getOrNull() ?: break
            val items = page.optJSONArray("items")?.objects().orEmpty()
            if (items.isEmpty()) break
            items.mapNotNull { it.optJSONObject("releases")?.optJSONArray("items")?.optJSONObject(0) }
                .mapNotNull { albumOf(it) }
                .forEach { albums.add(if (it.artists.isEmpty()) it.copy(artists = listOf(name)) else it) }
            offset += 50
            if (offset >= page.optInt("totalCount", 0) || items.size < 50) break
        }
        return Artist(id = id, provider = this.id, name = name, image = image, albums = albums, topTracks = top,
            webUrl = "https://open.spotify.com/artist/$id")
    }
}
