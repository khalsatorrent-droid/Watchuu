package com.watchuu.musicbox

import android.content.Context
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.watchuu.musicbox.core.Creds
import com.watchuu.musicbox.core.Diag
import com.watchuu.musicbox.core.Hit
import com.watchuu.musicbox.core.Links
import com.watchuu.musicbox.core.Stream
import com.watchuu.musicbox.core.Track
import com.watchuu.musicbox.providers.Providers
import com.watchuu.musicbox.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

@CloudstreamPlugin
class MusicBoxPlugin : Plugin() {
    override fun load(context: Context) {
        Creds.init(context)
        com.watchuu.musicbox.core.LocalStream.spoolDir = context.cacheDir
        com.watchuu.musicbox.core.LocalStream.log = { Diag.log("stream", it) }
        Diag.log("plugin", "load, version 85")
        registerMainAPI(MusicBoxProvider())
        openSettings = { ctx -> SettingsScreen.show(ctx) }
    }
}

/**
 * CloudStream surface. Catalogue work is delegated to the provider ports; every URL this
 * class emits is a musicbox:// deep link that carries the provider id and the item id.
 */
class MusicBoxProvider : MainAPI() {
    override var name = "MusicBox"
    override var mainUrl = "https://musicbox.local"
    override val supportedTypes = setOf(TvType.Music, TvType.Others)
    override val hasQuickSearch = true
    override val hasMainPage = true
    override val hasDownloadSupport = true

    private fun catalogueId(): String = Providers.catalogueId()

    private fun quality(): String = Creds.get("musicbox.quality") ?: "AAC_320"

    /**
     * What each search card was built from. Opening a card used to ask the provider for the item
     * again, and when that second lookup failed (Amazon's catalogue page, a rate limited session) the
     * app showed "Error loading" for a song it had just listed. The search result already carries the
     * track or album, so it is the fallback.
     */
    private val hitCache get() = HitCodec.cache

    private fun searchResponseFor(hit: Hit): SearchResponse {
        hitCache[Links.base(hit.url)] = hit
        return buildSearchResponse(hit)
    }

    /**
     * Card names are "Title - Artist", the shape music front ends split on: CNCVerse Bridge takes the
     * text after the last " - " as the artist and, without one, used "MusicBox" as the artist, so
     * its same-track check (exact title and a shared artist) rejected every MusicBox song.
     */
    private fun cardName(hit: Hit): String {
        val artists = when (hit.kind) {
            Hit.Kind.TRACK -> hit.track?.artists
            Hit.Kind.ALBUM -> hit.album?.artists
            Hit.Kind.ARTIST -> null
        }.orEmpty().map { it.replace(" - ", " ").trim() }.filter { it.isNotBlank() }
        return if (artists.isEmpty()) hit.title else "${hit.title} - ${artists.joinToString(", ")}"
    }

    private fun buildSearchResponse(hit: Hit): SearchResponse = newMovieSearchResponse(
        cardName(hit),
        HitCodec.cardUrl(hit),
        TvType.Music,
        false
    ) {
        posterUrl = hit.cover
        this.year = null
    }

    // A provider without a main page is left out of the app's provider picker, so MusicBox has a small
    // home: a few rows made by searching the chosen catalogue.
    override val mainPage = mainPageOf(
        "top hits" to "Top hits",
        "new releases" to "New releases",
        "love songs" to "Love songs",
        "workout" to "Workout",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val hits = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        if (page <= 1) {
            for (provider in Providers.catalogue(catalogueId())) {
                if (!provider.canCatalogue) continue
                val found = try {
                    HomeRows.get(provider, request.data)
                } catch (e: Throwable) {
                    Diag.log("home", "${provider.id} failed: ${e.message}")
                    continue
                }
                for (hit in found) {
                    if (hit.kind == Hit.Kind.TRACK || hit.kind == Hit.Kind.ALBUM) {
                        if (seen.add("${hit.kind}|${hit.title.lowercase()}|${hit.subtitle?.lowercase()}")) hits.add(searchResponseFor(hit))
                    }
                }
                if (hits.size >= 20) break
            }
        }
        return newHomePageResponse(HomePageList(request.name, hits, false), hasNext = false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val results = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (provider in Providers.catalogue(catalogueId())) {
            if (!provider.canCatalogue) continue
            val hits = try {
                provider.search(query, 20)
            } catch (e: Throwable) {
                Diag.log("search", "${provider.id} failed: ${e.message}")
                continue
            }
            for (hit in hits) {
                val key = "${hit.kind}|${hit.title.lowercase()}|${hit.subtitle?.lowercase()}"
                if (seen.add(key)) results.add(searchResponseFor(hit))
            }
        }
        return results
    }

    override suspend fun load(rawUrl: String): LoadResponse? {
        // CloudStream hands load() the link after fixUrl(), i.e. "https://musicbox.local/musicbox://…".
        val url = Links.canonical(rawUrl)
        Diag.log("load", "url=${Links.base(url)}")
        val parsed = Links.parse(url)
        if (parsed == null) {
            Diag.log("load", "parse failed for: $url")
            return null
        }
        val provider = Providers.byId(parsed.provider)
        if (provider == null) {
            Diag.log("load", "unknown provider: ${parsed.provider}")
            return null
        }
        Diag.log("load", "${parsed.provider}/${parsed.kind}/${parsed.id}")
        // What the card was built from: carried in the link, else the in-memory cache.
        val cached = HitCodec.decode(url) ?: hitCache[Links.base(url)]
        return when (parsed.kind) {
            "track" -> {
                // The card already holds everything a one-song page needs, so a provider lookup is
                // only made when the card carries nothing (an old bookmark). That lookup is what
                // failed on Amazon and what spends a rate limited session elsewhere.
                val track = cached?.track
                    ?: runCatching { provider.track(parsed.id) }
                        .onFailure { Diag.log("load", "track fetch failed: ${it.message}") }
                        .getOrNull()
                    ?: run {
                        Diag.log("load", "track not found, hitCache ${if (cached == null) "miss" else "hit(kind=${cached.kind})"}")
                        return null
                    }
                val episode = newEpisode(episodeData(track), {
                    this.name = track.title
                    this.posterUrl = track.cover
                    this.episode = 1
                    this.runTime = minutes(track.durationMs)
                }, false)
                newTvSeriesLoadResponse(track.title, url, TvType.Music, listOf(episode)) {
                    this.posterUrl = track.cover
                    this.plot = buildString {
                        append(track.artistLine)
                        track.albumName?.let { append(" — $it") }
                    }
                    this.year = track.year
                    this.tags = listOfNotNull(track.albumName, track.isrc)
                    addActors(track.artists)
                }
            }
            "album" -> {
                val fetched = runCatching { provider.album(parsed.id) }
                if (fetched.isFailure) Diag.log("load", "album fetch failed: ${fetched.exceptionOrNull()?.message}")
                val album = fetched.getOrNull()?.takeIf { it.tracks.isNotEmpty() || cached?.album == null }
                    ?: cached?.album
                    ?: run {
                        Diag.log("load", "album not found, hitCache ${if (cached == null) "miss" else "hit(kind=${cached.kind})"}")
                        return null
                    }
                val episodes = album.tracks.mapIndexed { index, track ->
                    newEpisode(episodeData(track), {
                        this.name = track.title
                        this.posterUrl = track.cover ?: album.cover
                        this.episode = index + 1
                        this.runTime = minutes(track.durationMs)
                    }, false)
                }
                if (episodes.isEmpty()) {
                    Diag.log("load", "album has no tracks, trying single-track fallback")
                    // Some providers return album metadata without tracks list; build a minimal
                    // episode list from the cached hit's track when available.
                    val fallbackTrack = cached?.track
                    val fallbackEpisodes = if (fallbackTrack != null) {
                        listOf(newEpisode(episodeData(fallbackTrack), {
                            this.name = fallbackTrack.title
                            this.posterUrl = fallbackTrack.cover ?: album.cover
                            this.episode = 1
                            this.runTime = minutes(fallbackTrack.durationMs)
                        }, false))
                    } else emptyList()
                    newTvSeriesLoadResponse(album.title, url, TvType.Music, fallbackEpisodes) {
                        this.posterUrl = album.cover
                        this.plot = album.artists.joinToString(", ")
                        this.year = album.year
                        this.tags = listOfNotNull(album.albumType, album.label)
                        addActors(album.artists)
                    }
                } else {
                    newTvSeriesLoadResponse(album.title, url, TvType.Music, episodes) {
                        this.posterUrl = album.cover
                        this.plot = album.artists.joinToString(", ")
                        this.year = album.year
                        this.tags = listOfNotNull(album.albumType, album.label)
                        addActors(album.artists)
                    }
                }
            }
            "artist" -> {
                val fetched = runCatching { provider.artist(parsed.id) }
                if (fetched.isFailure) Diag.log("load", "artist fetch failed: ${fetched.exceptionOrNull()?.message}")
                val artist = fetched.getOrNull()
                    ?: cached?.artist
                    ?: run {
                        Diag.log("load", "artist not found, hitCache ${if (cached == null) "miss" else "hit(kind=${cached.kind})"}")
                        return null
                    }
                val episodes = artist.topTracks.mapIndexed { index, track ->
                    newEpisode(episodeData(track), {
                        this.name = track.title
                        this.posterUrl = track.cover ?: artist.image
                        this.episode = index + 1
                        this.runTime = minutes(track.durationMs)
                    }, false)
                }
                newTvSeriesLoadResponse(artist.name, url, TvType.Music, episodes) {
                    this.posterUrl = artist.image
                    this.plot = "Artist"
                    this.recommendations = artist.albums.map { album ->
                        newMovieSearchResponse(album.title, Links.album(provider.id, album.id), TvType.Music, false) {
                            this.posterUrl = album.cover
                        }
                    }
                }
            }
            else -> {
                Diag.log("load", "unknown kind: ${parsed.kind}")
                null
            }
        }
    }

    /**
     * Episode data carries what playback needs: provider, id, title and artist. Keeping the
     * identity here means loadLinks never has to ask a provider for metadata again, which
     * matters because a signed session is rate limited.
     */
    private fun episodeData(track: Track): String = org.json.JSONObject()
        .put("p", track.provider)
        .put("i", track.id)
        .put("t", track.title)
        .put("a", track.artistLine)
        .put("isrc", track.isrc)
        .put("d", track.durationMs)
        .toString()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val track = parseEpisodeData(data) ?: return false
        var emitted = 0
        val handing = kotlinx.coroutines.sync.Mutex()
        val order = Providers.streamOrder(track.provider)
        Diag.log("links", "\"${track.title}\" from ${track.provider}; trying ${order.joinToString(", ") { it.id }.ifEmpty { "nothing (no source enabled)" }}")

        /** Every link one source has for this song; nothing when it has none or fails. */
        suspend fun streamsOf(provider: com.watchuu.musicbox.core.MusicProvider): List<Stream> {
            suspend fun attemptInner(): List<Stream> =
                if (provider.id == track.provider) {
                    provider.streams(track, quality())
                } else {
                    // Cross-source match: the free providers are searched by name, and a
                    // signed source is only asked when the user selected it.
                    val match = TrackMatcher.find(provider, track)
                    if (match == null) {
                        Diag.log("links", "${provider.id}: no matching song found")
                        emptyList()
                    } else {
                        provider.streams(match, quality())
                    }
                }

            suspend fun attempt(): List<Stream> {
                com.watchuu.musicbox.core.SilentVerify.enter()
                try {
                    return attemptInner()
                } finally {
                    com.watchuu.musicbox.core.SilentVerify.exit()
                }
            }
            val streams: List<Stream> = try {
                attempt()
            } catch (e: com.watchuu.musicbox.core.Zarz.VerificationRequired) {
                // The hidden-WebView attempt inside Zarz already failed, so the page really needs
                // the user. Show the verification once (throttled), then retry this provider.
                Diag.log("links", "${provider.label} needs verification - background check failed, asking")
                val grant = com.watchuu.musicbox.core.SilentVerify.askUser(e.authUrl)
                val minted = if (grant != null && e.appVersion.isNotBlank()) {
                    runCatching { com.watchuu.musicbox.core.Zarz.exchange(e.appVersion, grant) }
                        .onFailure { Diag.log("links", "${provider.id} exchange failed: ${it.message}") }
                        .getOrNull()
                } else null
                if (minted != null) {
                    try {
                        attempt()
                    } catch (t: Throwable) {
                        Diag.log("links", "${provider.id} streams failed after verification: ${t.message}")
                        emptyList()
                    }
                } else {
                    Diag.log("links", "${provider.label} not verified - open MusicBox settings and authorize it")
                    emptyList()
                }
            } catch (e: Throwable) {
                Diag.log("links", "${provider.id} streams failed: ${e.message}")
                emptyList()
            }
            if (streams.isEmpty()) Diag.log("links", "${provider.id}: no playable stream")
            return streams
        }

        suspend fun hand(provider: com.watchuu.musicbox.core.MusicProvider, streams: List<Stream>) {
            for (stream in streams) {
                callback(
                    newExtractorLink(
                        "MusicBox · ${provider.label}",
                        "${provider.label} · ${stream.quality}",
                        stream.url,
                        when {
                            stream.hls -> ExtractorLinkType.M3U8
                            stream.dash -> ExtractorLinkType.DASH
                            else -> ExtractorLinkType.VIDEO
                        }
                    ) {
                        this.quality = qualityToInt(stream.quality)
                        this.headers = stream.headers
                        this.referer = stream.headers["Referer"] ?: ""
                    }
                )
                emitted++
            }
        }

        // The chosen download source and the song's own source are both always asked, so the
        // lossless link and a backup show up together; they are asked at the same time.
        val both = listOfNotNull(Providers.downloadSourceId(), track.provider).distinct()
        val (first, rest) = order.partition { it.id in both }
        coroutineScope {
            first.map { p -> launch(Dispatchers.IO) { val s = streamsOf(p); handing.withLock { hand(p, s) } } }.joinAll()
        }
        // Past those the first that has the song is enough. They look at the same time too, but the
        // order still decides: a later one only counts when all before it have nothing.
        if (emitted == 0 && rest.isNotEmpty()) {
            // (not children of this call: a request on its way cannot be stopped and would be waited for)
            val looking = rest.map { p -> p to background.async { streamsOf(p) } }
            for ((p, found) in looking) {
                hand(p, found.await())
                if (emitted > 0) break
            }
            looking.forEach { it.second.cancel() }
        }
        return emitted > 0
    }

    private val background = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    /** Accepts the JSON payload above and the older "track|provider|id" form. */
    private fun parseEpisodeData(data: String): Track? {
        if (data.trimStart().startsWith("{")) {
            val obj = com.watchuu.musicbox.core.jsonOrNull(data) ?: return null
            val providerId = obj.optString("p", "")
            val trackId = obj.optString("i", "")
            if (providerId.isBlank() || trackId.isBlank()) return null
            val artists = obj.optString("a", "")
            return Track(
                provider = providerId,
                id = trackId,
                title = obj.optString("t", trackId),
                artists = if (artists.isBlank() || artists == "Unknown artist") emptyList() else artists.split(",").map { it.trim() },
                isrc = obj.optString("isrc", "").takeIf { it.isNotBlank() && it != "null" },
                durationMs = obj.optLong("d", 0L).takeIf { it > 0 },
            )
        }
        val parts = data.split("|")
        if (parts.size < 3) return null
        return Track(provider = parts[1], id = parts.drop(2).joinToString("|"), title = parts.drop(2).joinToString("|"))
    }

    /**
     * CloudStream ranks links by this number. Taking every digit of the label made
     * "LOSSLESS · 16bit · 44kHz" into 1644, so the scale is mapped by kind of audio instead.
     */
    /** CloudStream's Episode.runTime is in minutes; seconds made a 6 minute song read "6h 2m". */
    private fun minutes(durationMs: Long?): Int? =
        durationMs?.takeIf { it > 0 }?.let { ((it + 30_000L) / 60_000L).toInt().coerceAtLeast(1) }

    private fun qualityToInt(quality: String): Int {
        // Quality numbers follow the scale CNCVerse Bridge reads: 2000+ hi-res, 1000-1999 lossless
        // (1411 = CD), below that the bitrate in kbps. v74 gave a 320kbps MP3 1080, which counted as lossless.
        val q = quality.uppercase()
        val kHz = Regex("""(\d{2,3}(?:\.\d)?)\s*KHZ""").find(q)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val kbps = Regex("""(\d{2,4})\s*K(?:BPS|B/S)?\b""").findAll(q).mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in 32..1999 }
        val lossless = q.contains("FLAC") || q.contains("LOSSLESS") || q.contains("ALAC") || q.contains("16-BIT") || q.contains("16BIT")
        return when {
            q.contains("HI-RES") || q.contains("HI_RES") || q.contains("24-BIT") || q.contains("24BIT") || (lossless && kHz > 48) -> 2160
            lossless -> 1411
            q.contains("ATMOS") || q.contains("EAC3") || q.contains("E-AC-3") -> 768
            kbps != null -> kbps
            else -> Qualities.Unknown.value
        }
    }

}

/**
 * Packs what a card was built from into its link (see [Links.withMeta]) and reads it back in load().
 * Only the fields a details page and playback need are kept, so links stay short.
 */
internal object HitCodec {
    val cache = java.util.concurrent.ConcurrentHashMap<String, Hit>()

    fun cardUrl(hit: Hit): String =
        runCatching { Links.withMeta(hit.url, encode(hit).toString()) }.getOrDefault(hit.url)

    private fun strings(list: List<String>) = org.json.JSONArray().apply { list.forEach { put(it) } }

    private fun stringList(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotBlank() } }
    }

    private fun org.json.JSONObject.str(key: String): String? =
        if (has(key) && !isNull(key)) optString(key, "").takeIf { it.isNotBlank() } else null

    private fun encode(hit: Hit): org.json.JSONObject {
        val o = org.json.JSONObject()
            .put("k", hit.kind.name)
            .put("t", hit.title)
            .put("s", hit.subtitle)
            .put("c", hit.cover)
        hit.track?.let { t ->
            o.put("tr", org.json.JSONObject()
                .put("p", t.provider).put("i", t.id).put("t", t.title)
                .put("a", strings(t.artists))
                .put("al", t.albumName).put("ai", t.albumId)
                .put("c", t.cover).put("d", t.durationMs)
                .put("y", t.year).put("isrc", t.isrc))
        }
        hit.album?.let { a ->
            o.put("ab", org.json.JSONObject()
                .put("p", a.provider).put("i", a.id).put("t", a.title)
                .put("a", strings(a.artists))
                .put("c", a.cover).put("y", a.year))
        }
        hit.artist?.let { a ->
            o.put("ar", org.json.JSONObject()
                .put("p", a.provider).put("i", a.id).put("n", a.name).put("c", a.image))
        }
        return o
    }

    fun decode(url: String): Hit? {
        val text = Links.meta(url) ?: return null
        val o = com.watchuu.musicbox.core.jsonOrNull(text) ?: return null
        return runCatching {
            val track = o.optJSONObject("tr")?.let { t ->
                Track(
                    provider = t.optString("p"),
                    id = t.optString("i"),
                    title = t.optString("t"),
                    artists = stringList(t.optJSONArray("a")),
                    albumName = t.str("al"),
                    albumId = t.str("ai"),
                    cover = t.str("c"),
                    durationMs = t.str("d")?.toLongOrNull(),
                    year = t.str("y")?.toIntOrNull(),
                    isrc = t.str("isrc"),
                )
            }?.takeIf { it.provider.isNotBlank() && it.id.isNotBlank() }
            val album = o.optJSONObject("ab")?.let { a ->
                com.watchuu.musicbox.core.Album(
                    provider = a.optString("p"),
                    id = a.optString("i"),
                    title = a.optString("t"),
                    artists = stringList(a.optJSONArray("a")),
                    cover = a.str("c"),
                    year = a.str("y")?.toIntOrNull(),
                )
            }
            val artist = o.optJSONObject("ar")?.let { a ->
                com.watchuu.musicbox.core.Artist(
                    provider = a.optString("p"),
                    id = a.optString("i"),
                    name = a.optString("n"),
                    image = a.str("c"),
                )
            }
            Hit(
                kind = Hit.Kind.valueOf(o.optString("k", "TRACK")),
                title = o.optString("t"),
                subtitle = o.str("s"),
                cover = o.str("c"),
                url = Links.base(url),
                track = track,
                album = album,
                artist = artist,
            )
        }.onFailure { Diag.log("load", "card data unreadable: ${it.message}") }.getOrNull()
    }
}

/**
 * Finds the same recording on another provider. The old code took the first search result for
 * "<full title> <every artist>", which for a catalogue title such as
 * `Gehra Hua (From "Dhurandhar")` with three artists often found nothing or a different song.
 */
internal object TrackMatcher {
    private val bracketed = Regex("""\s*[(\[][^)\]]*[)\]]""")
    private val featTail = Regex("""\s+(feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
    private val dashTail = Regex("""\s+-\s+.*$""")
    private val nonWord = Regex("""[^\p{L}\p{N}]+""")

    fun cleanTitle(title: String): String =
        title.replace(bracketed, "").replace(featTail, "").replace(dashTail, "").trim().ifBlank { title.trim() }

    private fun key(text: String): String = text.lowercase().replace(nonWord, "")

    private fun leadArtists(artists: List<String>): List<String> =
        artists.flatMap { it.split(Regex("""\s*(,|&| and | x | feat\.? | ft\.? )\s*""", RegexOption.IGNORE_CASE)) }
            .map { it.trim() }.filter { it.isNotBlank() }

    private fun score(wanted: Track, wantedTitle: String, wantedArtists: Set<String>, cand: Track): Int {
        if (!wanted.isrc.isNullOrBlank() && wanted.isrc.equals(cand.isrc, true)) return 1000
        val title = key(cleanTitle(cand.title))
        var s = when {
            title.isEmpty() || wantedTitle.isEmpty() -> 0
            title == wantedTitle -> 100
            title.contains(wantedTitle) || wantedTitle.contains(title) -> 60
            else -> return 0
        }
        val candArtists = leadArtists(cand.artists).map { key(it) }.toSet()
        if (wantedArtists.isNotEmpty() && candArtists.isNotEmpty()) {
            s += if (wantedArtists.any { it in candArtists }) 50 else -40
        }
        val a = wanted.durationMs ?: 0L
        val b = cand.durationMs ?: 0L
        if (a > 0 && b > 0) s += if (kotlin.math.abs(a - b) <= 5000) 20 else if (kotlin.math.abs(a - b) > 30000) -30 else 0
        return s
    }

    suspend fun find(provider: com.watchuu.musicbox.core.MusicProvider, wanted: Track): Track? {
        // song.link first: an exact link to the same recording, no catalogue search needed
        // (Amazon refuses searches from some regions outright).
        if (com.watchuu.musicbox.core.SongLink.supports(provider.id)) {
            val linked = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.watchuu.musicbox.core.SongLink.find(provider.id, wanted) }.getOrNull()
            }
            if (linked != null) return linked
        }
        val title = cleanTitle(wanted.title)
        val wantedTitle = key(title)
        val artists = leadArtists(wanted.artists)
        val wantedArtists = artists.map { key(it) }.toSet()
        val queries = LinkedHashSet<String>()
        artists.firstOrNull()?.let { queries.add("$title $it") }
        queries.add(title)
        var best: Track? = null
        var bestScore = 0
        for (q in queries) {
            val hits = runCatching { provider.search(q, 10) }
                .onFailure { Diag.log("links", "${provider.id} search failed: ${it.message}") }
                .getOrDefault(emptyList())
            for (hit in hits) {
                val cand = hit.track ?: continue
                if (hit.kind != Hit.Kind.TRACK) continue
                val sc = score(wanted, wantedTitle, wantedArtists, cand)
                if (sc > bestScore) { best = cand; bestScore = sc }
            }
            if (bestScore >= 150) break
        }
        if (best != null && bestScore >= 60) {
            Diag.log("links", "${provider.id}: matched \"${best.title}\" by ${best.artistLine} (score $bestScore)")
            return best
        }
        return null
    }
}

/**
 * Home rows are searches on the catalogue. The app asks for all of them at once, and with a
 * session catalogue (Qobuz) that was a dozen signed calls in one second: the gateway answered
 * "Rate limit exceeded" and the allowance needed for playback was gone. Rows now go one at a
 * time, ask for songs only, and are reused for half an hour.
 */
internal object HomeRows {
    private const val TTL_MS = 30 * 60 * 1000L
    private val lock = kotlinx.coroutines.sync.Mutex()
    private val cache = HashMap<String, Pair<Long, List<Hit>>>()

    suspend fun get(provider: com.watchuu.musicbox.core.MusicProvider, query: String): List<Hit> = lock.withLock {
        val key = "${provider.id}|$query"
        cache[key]?.let { (at, hits) -> if (System.currentTimeMillis() - at < TTL_MS) return@withLock hits }
        val hits = provider.homeTracks(query, 20)
        if (hits.isNotEmpty()) cache[key] = System.currentTimeMillis() to hits
        hits
    }
}
