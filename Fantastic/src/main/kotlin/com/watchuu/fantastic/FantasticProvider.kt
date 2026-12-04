package com.watchuu.fantastic

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Fantastic – lossless music (ALAC 24-bit / 44.1 kHz) from music.1412520.xyz.
 *
 * Card urls:
 *   /song/<id>?t=<title>&a=<artist>&al=<album>&art=<cover>&d=<millis>
 *   /album/<id>/<title>/<artist>/<cover>
 */
class FantasticProvider : MainAPI() {

    override var mainUrl = FantasticApi.BASE_URL
    override var name = "Fantastic"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Music, TvType.Others)

    companion object {
        private const val TAG = "Fantastic"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    private fun param(url: String, key: String): String? =
        Regex("[?&]$key=([^&]*)").find(url)?.groupValues?.get(1)?.let { dec(it) }

    // ─── home ──────────────────────────────────────────────────────────

    override val mainPage = mainPageOf(
        "charts:" to "Top Songs",
        "genre:14" to "Pop",
        "genre:18" to "Hip-Hop/Rap",
        "genre:17" to "Dance",
        "genre:7" to "Electronic",
        "genre:20" to "Alternative",
        "genre:21" to "Rock",
        "genre:15" to "R&B/Soul",
        "genre:51" to "K-Pop",
        "genre:6" to "Country",
        "genre:11" to "Jazz",
        "genre:5" to "Classical",
        "genre:29" to "Latin",
        "genre:24" to "Reggae"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val data = request.data
        val genreId = if (data.startsWith("genre:")) data.substringAfter("genre:") else null
        val songs = FantasticApi.charts(genreId) ?: emptyList()
        val items = songs.mapNotNull { songCard(it) }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    // ─── search ────────────────────────────────────────────────────────

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return FantasticApi.search(query).mapNotNull { s ->
            if (s.isAlbum) albumSearchCard(s) else songCard(s)
        }
    }

    private fun songCard(s: FantasticSong): SearchResponse? {
        val id = s.id ?: return null
        val title = s.name ?: return null
        val artist = s.artistName.orEmpty()
        val art = FantasticApi.artworkUrl(s.artworkTemplate).orEmpty()
        val dur = s.durationMs ?: 0L
        val url = "$mainUrl/song/$id?t=${enc(title)}&a=${enc(artist)}&al=${enc(s.albumName.orEmpty())}&art=${enc(art)}&d=$dur"
        return newMovieSearchResponse(
            if (artist.isNotBlank()) "$title - $artist" else title,
            url,
            TvType.Music
        ) {
            this.posterUrl = FantasticApi.artworkUrl(s.artworkTemplate)
        }
    }

    private fun albumSearchCard(s: FantasticSong): SearchResponse? {
        val rawId = s.id?.removePrefix("album:") ?: return null
        val title = s.name ?: return null
        val artist = s.artistName.orEmpty()
        val art = FantasticApi.artworkUrl(s.artworkTemplate).orEmpty()
        return newTvSeriesSearchResponse(
            if (artist.isNotBlank()) "$title - $artist" else title,
            "$mainUrl/album/$rawId/${enc(title)}/${enc(artist)}/${enc(art)}",
            TvType.Music
        ) {
            this.posterUrl = FantasticApi.artworkUrl(s.artworkTemplate)
        }
    }

    // ─── load ──────────────────────────────────────────────────────────

    override suspend fun load(url: String): LoadResponse? {
        Regex("/album/(\\w+)").find(url)?.groupValues?.get(1)?.let { return loadAlbum(it, url) }
        Regex("/song/(\\d+)").find(url)?.groupValues?.get(1)?.let { return loadTrack(it, url) }
        return null
    }

    private suspend fun loadTrack(songId: String, url: String): LoadResponse {
        val title = param(url, "t") ?: "Track"
        val artist = param(url, "a").orEmpty()
        val album = param(url, "al").orEmpty()
        val art = param(url, "art")?.takeIf { it.startsWith("http") }
        val dur = param(url, "d")?.toLongOrNull() ?: 0L
        val durMin = (dur / 60000).toInt()

        return newMovieLoadResponse(
            if (artist.isNotBlank()) "$title - $artist" else title,
            url,
            TvType.Music,
            url // data for loadLinks
        ) {
            this.posterUrl = art
            this.plot = listOfNotNull(
                artist.ifBlank { null }?.let { "Artist: $it" },
                album.ifBlank { null }?.let { "Album: $it" },
                if (dur > 0) {
                    val m = dur / 60000; val s = (dur % 60000) / 1000
                    "Duration: $m:${s.toString().padStart(2, '0')}"
                } else null,
                "Lossless ALAC 24-bit/44.1 kHz"
            ).joinToString("\n")
            this.duration = durMin
        }
    }

    private suspend fun loadAlbum(albumId: String, url: String): LoadResponse? {
        val album = FantasticApi.albumDetail(albumId) ?: return null
        val art = FantasticApi.artworkUrl(album.artworkTemplate)

        var n = 0
        val eps = album.tracks.mapNotNull { track ->
            val tId = track.id ?: return@mapNotNull null
            val tName = track.name ?: "Track ${n + 1}"
            val tArtist = track.artistName.orEmpty()
            val tArt = FantasticApi.artworkUrl(track.artworkTemplate) ?: art
            val tDur = track.durationMs ?: 0L
            // build track url so loadLinks can extract the song id
            val trackUrl = "$mainUrl/song/$tId?t=${enc(tName)}&a=${enc(tArtist)}&art=${enc(tArt.orEmpty())}&d=$tDur"
            newEpisode(trackUrl) {
                this.name = if (tArtist.isNotBlank()) "$tName - $tArtist" else tName
                this.season = 1
                this.episode = ++n
                this.posterUrl = tArt
                this.runTime = (tDur / 60000).toInt()
            }
        }
        if (eps.isEmpty()) return null

        return newTvSeriesLoadResponse(
            buildString {
                append(album.name)
                album.artistName?.let { append(" - $it") }
            },
            "$mainUrl/album/$albumId",
            TvType.Music,
            eps
        ) {
            this.posterUrl = art
            this.plot = listOfNotNull(
                album.artistName,
                "${eps.size} tracks",
                "Lossless ALAC 24-bit/44.1 kHz"
            ).joinToString(" · ")
            this.year = album.year
        }
    }

    // ─── playback ──────────────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val songId = Regex("/song/(\\d+)").find(data)?.groupValues?.get(1)
            ?: Regex("(\\d{5,})").findAll(data).lastOrNull()?.groupValues?.get(1)
            ?: return false

        var emitted = false

        // 1. ALAC lossless via rewritten HLS
        try {
            FantasticApi.alacStream(songId)?.let { url ->
                callback.invoke(
                    newExtractorLink(name, "ALAC Lossless (24-bit)", url, ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    }
                )
                emitted = true
            }
        } catch (e: Throwable) {
            Log.d(TAG, "alac: ${e.message}")
        }

        // 2. AAC 256 kbps via rewritten HLS
        try {
            FantasticApi.aacStream(songId)?.let { url ->
                callback.invoke(
                    newExtractorLink(name, "AAC 256 kbps", url, ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    }
                )
                emitted = true
            }
        } catch (e: Throwable) {
            Log.d(TAG, "aac: ${e.message}")
        }

        // 3. Direct AAC (no DRM) as final fallback
        try {
            FantasticApi.directStream(songId)?.let { url ->
                callback.invoke(
                    newExtractorLink(name, "AAC Direct", url, ExtractorLinkType.VIDEO) {
                        this.referer = "$mainUrl/"
                        this.quality = Qualities.Unknown.value
                    }
                )
                emitted = true
            }
        } catch (e: Throwable) {
            Log.d(TAG, "direct: ${e.message}")
        }

        return emitted
    }
}
