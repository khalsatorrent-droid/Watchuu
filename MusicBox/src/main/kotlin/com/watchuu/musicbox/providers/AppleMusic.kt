package com.watchuu.musicbox.providers

import com.watchuu.musicbox.core.Album
import com.watchuu.musicbox.core.Artist
import com.watchuu.musicbox.core.Creds
import com.watchuu.musicbox.core.Diag
import com.watchuu.musicbox.core.Hit
import com.watchuu.musicbox.core.Http
import com.watchuu.musicbox.core.Links
import com.watchuu.musicbox.core.MusicProvider
import com.watchuu.musicbox.core.Stream
import com.watchuu.musicbox.core.Track
import com.watchuu.musicbox.core.Zarz
import com.watchuu.musicbox.core.objects
import com.watchuu.musicbox.core.optIntOrNull
import com.watchuu.musicbox.core.optLongOrNull
import com.watchuu.musicbox.core.optStringOrNull
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Apple Music, ported from Mornye-Extension sources/apple-music/index.js (1.5.8)
 *  - token      the web player's own developer JWT (kid "WebPlayKid"), scraped from
 *               music.apple.com/us/browse or its /assets/index*.js bundle      (fetchToken)
 *  - catalogue  GET amp-api.music.apple.com/v1/catalog/<storefront>/...
 *               Authorization: Bearer <jwt>, Origin https://music.apple.com   (apiGet)
 *  - download   signed session apple-music@1.5.2:
 *               POST /tickets {provider "app", resource_hash sha256("apple:track:<song url>")}
 *               POST /dl/app/download {url, codec} + X-Zarz-Ticket
 *                 alac      -> answers at once: delivery "direct_stream", download_url
 *                 aac/atmos/ac3 -> answers with job_id; poll GET /dl/app/status/<job_id>
 *                              until status "completed" (queued / downloading meanwhile)
 *               SUPPORTER_REQUIRED on lossless -> retry as AAC 256            (resolveAppleDownload)
 *  - media      plain M4A (no key), so it plays straight from download_url.
 */
object AppleMusic : MusicProvider {
    override val id = "applemusic"
    override val label = "Apple Music"
    override val canCatalogue = true
    override val canStream = true

    const val APP_VERSION = "apple-music@1.5.2"
    private const val API = "https://amp-api.music.apple.com/v1/catalog/"
    private const val WEB = "https://music.apple.com"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"
    private val JWT_PREFIXES = listOf(
        "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCIsImtpZCI6IldlYlBsYXlLaWQifQ.",
        "eyJ0eXAiOiJKV1QiLCJhbGciOiJFUzI1NiIsImtpZCI6IldlYlBsYXlLaWQifQ.",
    )
    private val MEDIA_URL = Regex(
        """^https://(?:api\.zarz\.moe/v2/media/app/[A-Za-z0-9_-]{16,80}|media\.zarz\.moe/m/[a-f0-9]{48})\?token=[A-Za-z0-9_.-]+$"""
    )

    override fun statusDetail(): String {
        val session = Zarz.statusLine(APP_VERSION)
        return if (session == "not authorized") "catalogue ready · downloads need ZARZ authorization" else session
    }

    private fun storefront(): String {
        val sf = (Creds.get("applemusic.storefront", "us") ?: "us").trim().lowercase()
        return if (Regex("^[a-z]{2}$").matches(sf)) sf else "us"
    }

    // ------------------------------------------------------------------ developer token

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiry = 0L

    private fun loadCachedToken() {
        if (token != null) return
        val saved = Creds.getJson("applemusic.token") ?: return
        val t = saved.optStringOrNull("token") ?: return
        val exp = saved.optLong("exp", 0L)
        if (exp > System.currentTimeMillis()) {
            token = t
            tokenExpiry = exp
        }
    }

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
        val payload = jwt.split(".")[1]
        val json = JSONObject(
            String(android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP))
        )
        json.optLong("exp", 0L) * 1000L - 300_000L
    }.getOrDefault(0L).takeIf { it > System.currentTimeMillis() } ?: (System.currentTimeMillis() + 12 * 3_600_000L)

    /** fetchToken(): HTML first, then the main JS bundles. */
    @Synchronized
    private fun ensureToken(force: Boolean = false): String {
        if (!force) {
            loadCachedToken()
            token?.let { if (System.currentTimeMillis() < tokenExpiry) return it }
        }
        val page = Http.get("$WEB/us/browse", mapOf("User-Agent" to UA, "Accept" to "text/html"))
        if (!page.ok) throw IllegalStateException("music.apple.com answered HTTP ${page.code}")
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
        val found = jwt ?: throw IllegalStateException("Apple Music developer token not found on the web player")
        token = found
        tokenExpiry = expiryOf(found)
        Creds.setJson("applemusic.token", JSONObject().put("token", found).put("exp", tokenExpiry))
        Diag.log("applemusic", "developer token ready (${(tokenExpiry - System.currentTimeMillis()) / 60000} min)")
        return found
    }

    /** apiGet(): one catalogue request; a 401 refreshes the token once. */
    private fun api(path: String): JSONObject {
        var refreshed = false
        while (true) {
            val jwt = ensureToken(force = false)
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
            if (res.ok) return res.json() ?: throw IllegalStateException("Apple Music returned invalid JSON")
            if (res.code == 401 && !refreshed) {
                refreshed = true
                token = null
                tokenExpiry = 0
                ensureToken(force = true)
                continue
            }
            throw IllegalStateException("Apple Music HTTP ${res.code}")
        }
    }

    // ------------------------------------------------------------------ mapping

    private fun artwork(attrs: JSONObject?, size: Int = 1200): String? {
        val art = attrs?.optJSONObject("artwork") ?: return null
        val url = art.optStringOrNull("url") ?: return null
        return url.replace("{w}", size.toString()).replace("{h}", size.toString()).replace("{f}", "jpg")
    }

    private fun splitArtists(name: String?): List<String> =
        name?.split(Regex("""\s*(?:,|&)\s*"""))?.map { it.trim() }?.filter { it.isNotBlank() }?.ifEmpty { null }
            ?: listOfNotNull(name?.takeIf { it.isNotBlank() })

    private fun albumIdFromUrl(url: String?): String? =
        url?.let { Regex("""/album/[^/]+/(\d+)""").find(it)?.groupValues?.get(1) }

    private fun songOf(song: JSONObject, album: Album? = null): Track? {
        val songId = song.optStringOrNull("id") ?: return null
        val a = song.optJSONObject("attributes") ?: return null
        val title = a.optStringOrNull("name") ?: return null
        val albumRel = song.optJSONObject("relationships")?.optJSONObject("albums")?.optJSONArray("data")?.optJSONObject(0)
        return Track(
            provider = id,
            id = songId,
            title = title,
            artists = splitArtists(a.optStringOrNull("artistName")),
            albumName = a.optStringOrNull("albumName") ?: album?.title,
            albumId = albumRel?.optStringOrNull("id") ?: album?.id ?: albumIdFromUrl(a.optStringOrNull("url")),
            cover = artwork(a) ?: album?.cover,
            durationMs = a.optLongOrNull("durationInMillis"),
            isrc = a.optStringOrNull("isrc"),
            trackNumber = a.optIntOrNull("trackNumber"),
            discNumber = a.optIntOrNull("discNumber"),
            year = a.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull() ?: album?.year,
            explicit = a.optStringOrNull("contentRating") == "explicit",
            webUrl = a.optStringOrNull("url"),
        )
    }

    private fun albumOf(item: JSONObject, withTracks: Boolean = false): Album? {
        val albumId = item.optStringOrNull("id") ?: return null
        val a = item.optJSONObject("attributes") ?: return null
        val base = Album(
            provider = id,
            id = albumId,
            title = a.optStringOrNull("name") ?: return null,
            artists = splitArtists(a.optStringOrNull("artistName")),
            cover = artwork(a),
            year = a.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull(),
            trackCount = a.optIntOrNull("trackCount"),
            albumType = when {
                a.optBoolean("isSingle", false) -> "single"
                a.optBoolean("isCompilation", false) -> "compilation"
                else -> "album"
            },
            label = a.optStringOrNull("recordLabel"),
            webUrl = a.optStringOrNull("url"),
        )
        if (!withTracks) return base
        val songs = item.optJSONObject("relationships")?.optJSONObject("tracks")?.optJSONArray("data")?.objects().orEmpty()
        return base.copy(tracks = songs.filter { it.optString("type") == "songs" }.mapNotNull { songOf(it, base) })
    }

    private fun artistOf(item: JSONObject): Artist? {
        val artistId = item.optStringOrNull("id") ?: return null
        val a = item.optJSONObject("attributes") ?: return null
        return Artist(id = artistId, provider = id, name = a.optStringOrNull("name") ?: return null, image = artwork(a, 1000), webUrl = a.optStringOrNull("url"))
    }

    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8")

    // ------------------------------------------------------------------ catalogue

    override suspend fun search(query: String, limit: Int): List<Hit> {
        val data = api("search?term=${enc(query)}&types=songs,albums,artists&limit=${limit.coerceIn(1, 25)}")
        val results = data.optJSONObject("results") ?: return emptyList()
        val out = ArrayList<Hit>()
        results.optJSONObject("songs")?.optJSONArray("data")?.objects()?.forEach { s ->
            songOf(s)?.let { t -> out.add(Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t)) }
        }
        results.optJSONObject("albums")?.optJSONArray("data")?.objects()?.take(8)?.forEach { s ->
            albumOf(s)?.let { a -> out.add(Hit(Hit.Kind.ALBUM, a.title, a.artists.joinToString(", "), a.cover, Links.album(id, a.id), album = a)) }
        }
        results.optJSONObject("artists")?.optJSONArray("data")?.objects()?.take(5)?.forEach { s ->
            artistOf(s)?.let { r -> out.add(Hit(Hit.Kind.ARTIST, r.name, "Artist", r.image, Links.artist(id, r.id), artist = r)) }
        }
        return out
    }

    /** Home rows: songs only, one request. */
    override suspend fun homeTracks(query: String, limit: Int): List<Hit> {
        val data = api("search?term=${enc(query)}&types=songs&limit=${limit.coerceIn(1, 25)}")
        return data.optJSONObject("results")?.optJSONObject("songs")?.optJSONArray("data")?.objects().orEmpty()
            .mapNotNull { songOf(it) }
            .map { t -> Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t) }
    }

    override suspend fun track(id: String): Track? {
        val data = api("songs/$id?include=albums")
        return data.optJSONArray("data")?.optJSONObject(0)?.let { songOf(it) }
    }

    override suspend fun album(id: String): Album? {
        val data = api("albums/$id?include=tracks,artists")
        val item = data.optJSONArray("data")?.optJSONObject(0) ?: return null
        var album = albumOf(item, withTracks = true) ?: return null
        // collectRelationshipItems(): albums over 300 songs page through tracks.next
        var next = item.optJSONObject("relationships")?.optJSONObject("tracks")?.optStringOrNull("next")
        val extra = ArrayList(album.tracks)
        var pages = 0
        while (next != null && pages++ < 10) {
            val path = next.removePrefix("/v1/catalog/${storefront()}/")
            val page = runCatching { api(path) }.getOrNull() ?: break
            page.optJSONArray("data")?.objects()?.filter { it.optString("type") == "songs" }?.mapNotNull { songOf(it, album) }?.let { extra.addAll(it) }
            next = page.optStringOrNull("next")
        }
        album = album.copy(tracks = extra)
        return album
    }

    override suspend fun artist(id: String): Artist? {
        val data = api("artists/$id?include=albums&limit[albums]=100&views=top-songs")
        val item = data.optJSONArray("data")?.optJSONObject(0) ?: return null
        val artist = artistOf(item) ?: return null
        val albums = item.optJSONObject("relationships")?.optJSONObject("albums")?.optJSONArray("data")?.objects().orEmpty()
            .mapNotNull { albumOf(it) }
            .sortedByDescending { it.year ?: 0 }
        val top = item.optJSONObject("views")?.optJSONObject("top-songs")?.optJSONArray("data")?.objects().orEmpty()
            .mapNotNull { songOf(it) }
        return artist.copy(albums = albums, topTracks = top)
    }

    // ------------------------------------------------------------------ download

    private class Quality(val id: String, val codec: String, val lossless: Boolean, val label: String)

    /** appleDownloadQuality() */
    private fun qualityOf(value: String?): Quality = when ((value ?: "").trim().uppercase()) {
        "DOLBY_ATMOS", "ATMOS", "DOLBY", "EAC3" -> Quality("DOLBY_ATMOS", "atmos", false, "Dolby Atmos (E-AC-3)")
        "DOLBY_DIGITAL", "AC3", "AC-3" -> Quality("DOLBY_DIGITAL", "ac3", false, "Dolby Digital (AC-3)")
        "AAC_256", "AAC", "HIGH", "LOSSY" -> Quality("AAC_256", "aac", false, "AAC 256kbps")
        else -> Quality("ALAC_LOSSLESS", "alac", true, "ALAC Lossless")
    }

    private fun signedJson(method: String, path: String, body: JSONObject? = null, extra: Map<String, String> = emptyMap()): JSONObject =
        Zarz.signedJson(APP_VERSION, method, path, body, extra)

    private fun songUrl(trackId: String) = "$WEB/${storefront()}/song/$trackId"

    /** appleDownloadDescriptor(): ticket, then the download call, then job polling for lossy codecs. */
    private suspend fun descriptor(trackId: String, quality: Quality): JSONObject {
        val url = songUrl(trackId)
        val ticketBody = JSONObject()
            .put("capability", "download_ticket")
            .put("provider", "app")
            .put("resource_hash", Zarz.sha256Hex("apple:track:${url.lowercase()}"))
        val ticket = signedJson("POST", Zarz.TICKETS, ticketBody).let {
            it.optStringOrNull("ticket_id") ?: it.optStringOrNull("ticket")
        } ?: throw IllegalStateException("Apple Music download authorization failed")
        val result = signedJson(
            "POST", "/dl/app/download",
            JSONObject().put("url", url).put("codec", quality.codec),
            mapOf("X-Zarz-Ticket" to ticket)
        )
        if (quality.lossless) {
            val media = result.optStringOrNull("download_url")
            if (result.optString("codec") != "alac" || result.optString("delivery") != "direct_stream" || media == null || !MEDIA_URL.matches(media)) {
                throw IllegalStateException("Apple Music lossless did not return an ALAC stream: ${result.toString().take(160)}")
            }
            return result
        }
        val jobId = result.optStringOrNull("job_id")
            ?: result.takeIf { MEDIA_URL.matches(it.optString("download_url")) }?.let { return it }
            ?: throw IllegalStateException("Apple Music did not create a download job")
        // waitForAppleJob(): poll_after_ms hints, 750 ms floor, 15 s ceiling; CloudStream waits ~90 s at most.
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < 90_000L) {
            val status = try {
                signedJson("GET", "/dl/app/status/${URLEncoder.encode(jobId, "UTF-8")}")
            } catch (e: Zarz.SignedError) {
                if (!e.retryable) throw e
                delay(e.retryAfterMs.coerceIn(750L, 15_000L))
                continue
            }
            when (status.optString("status")) {
                "completed" -> {
                    if (!MEDIA_URL.matches(status.optString("download_url"))) throw IllegalStateException("Apple Music returned an invalid media address")
                    return status
                }
                "failed" -> throw IllegalStateException(status.optStringOrNull("error") ?: "Apple Music download could not be completed")
                "queued", "downloading" -> {}
                else -> throw IllegalStateException("Apple Music returned an invalid job status")
            }
            delay(status.optLong("poll_after_ms", 750L).coerceIn(750L, 15_000L))
        }
        throw IllegalStateException("Apple Music is still preparing this song, try again in a minute")
    }

    override suspend fun streams(track: Track, quality: String): List<Stream> {
        val trackId = track.id.removePrefix("apple-music:").takeIf { it.all(Char::isDigit) } ?: return emptyList()
        var wanted = qualityOf(Creds.get("applemusic.quality", "ALAC_LOSSLESS"))
        val result = try {
            descriptor(trackId, wanted)
        } catch (e: Throwable) {
            // resolveAppleDownload(): lossless refused as supporter-only (or not exact ALAC) -> AAC 256
            if (!wanted.lossless || e is Zarz.VerificationRequired) throw e
            Diag.log("applemusic", "lossless unavailable (${e.message?.take(120)}), asking for AAC 256")
            wanted = qualityOf("AAC_256")
            descriptor(trackId, wanted)
        }
        val url = result.optStringOrNull("download_url") ?: return emptyList()
        val codec = (result.optStringOrNull("codec") ?: wanted.codec).lowercase()
        val label = when (codec) {
            "alac" -> buildString {
                append("ALAC Lossless")
                val depth = result.optIntOrNull("bit_depth") ?: 0
                val rate = result.optIntOrNull("sample_rate") ?: 0
                if (depth > 0) append(" ${depth}-bit")
                if (rate > 0) append(" · ${if (rate % 1000 == 0) "${rate / 1000}" else "%.1f".format(rate / 1000.0)}kHz")
            }
            "atmos", "eac3" -> "Dolby Atmos (E-AC-3)"
            "ac3" -> "Dolby Digital (AC-3) 640kbps"
            else -> "AAC 256kbps"
        }
        Diag.log("applemusic", "stream ready: $label")
        return listOf(Stream(url, label, "audio/mp4", headers = mapOf("User-Agent" to "Mornye/5.3.0"), provider = id))
    }
}
