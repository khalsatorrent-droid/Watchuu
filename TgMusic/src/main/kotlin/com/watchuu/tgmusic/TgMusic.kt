package com.watchuu.tgmusic

import android.content.Context
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.watchuu.tgmusic.core.Bots
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Hit
import com.watchuu.tgmusic.core.Links
import com.watchuu.tgmusic.core.Track
import com.watchuu.tgmusic.core.jsonOrNull
import com.watchuu.tgmusic.providers.Catalogues
import com.watchuu.tgmusic.providers.LinkResolver
import com.watchuu.tgmusic.tg.FileServer
import com.watchuu.tgmusic.tg.TgSession
import com.watchuu.tgmusic.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

@CloudstreamPlugin
class TgMusicPlugin : Plugin() {
    override fun load(context: Context) {
        Creds.init(context)
        Diag.log("plugin", "load, version 19")
        registerMainAPI(TgMusicProvider())
        openSettings = { ctx -> SettingsScreen.open(ctx) }
    }
}

/**
 * Songs are searched in the catalogues you switched on. Playing one sends the song's link to your
 * Telegram bot and plays the audio file the bot sends back.
 */
class TgMusicProvider : MainAPI() {
    override var name = "Telegram Music"
    override var mainUrl = "https://telegram.org"
    override val supportedTypes = setOf(TvType.Music, TvType.Others)
    override val hasQuickSearch = true
    override val hasMainPage = true

    private val hitCache = java.util.concurrent.ConcurrentHashMap<String, Hit>()

    private fun searchResponseFor(hit: Hit): SearchResponse {
        hitCache[hit.url] = hit
        return newMovieSearchResponse(hit.title, hit.url, TvType.Music, false) {
            posterUrl = hit.cover
        }
    }

    override val mainPage = mainPageOf(
        "top hits" to "Top hits",
        "new releases" to "New releases",
        "love songs" to "Love songs",
        "workout" to "Workout",
    )

    @Volatile private var lastSearchError: String? = null

    private suspend fun searchAll(query: String, limit: Int): List<Hit> = coroutineScope {
        Catalogues.enabled().filter { it.canCatalogue }.map { provider ->
            async(Dispatchers.IO) {
                try {
                    provider.search(query, limit)
                } catch (e: Throwable) {
                    Diag.log("search", "${provider.id} failed: ${e.message}")
                    lastSearchError = "${provider.label}: ${e.message}"
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val out = ArrayList<SearchResponse>()
        if (page <= 1) {
            val seen = HashSet<String>()
            for (hit in searchAll(request.data, 12)) {
                if (hit.kind == Hit.Kind.ARTIST) continue
                if (seen.add("${hit.kind}|${hit.title.lowercase()}|${hit.subtitle?.lowercase()}")) out.add(searchResponseFor(hit))
            }
        }
        return newHomePageResponse(HomePageList(request.name, out, false), hasNext = false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val seen = HashSet<String>()
        val out = ArrayList<SearchResponse>()
        lastSearchError = null
        for (hit in searchAll(query, 20)) {
            if (seen.add("${hit.kind}|${hit.title.lowercase()}|${hit.subtitle?.lowercase()}")) out.add(searchResponseFor(hit))
        }
        if (out.isEmpty()) {
            val why = lastSearchError ?: return null
            // Say why instead of showing an empty page.
            return listOf(newMovieSearchResponse("Search failed: $why", "tgmusic://error/track/0", TvType.Music, false))
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse? = try {
        loadInner(url).also { if (it == null) Diag.log("load", "nothing found for $url") }
    } catch (e: Throwable) {
        Diag.log("load", "$url failed: ${e.javaClass.simpleName}: ${e.message}")
        throw e
    }

    private suspend fun loadInner(rawUrl: String): LoadResponse? {
        // CloudStream puts mainUrl in front of links that are not http(s): "https://telegram.org/tgmusic://…"
        val url = Links.clean(rawUrl)
        val parsed = Links.parse(url) ?: return null
        if (parsed.provider == "error") {
            return newTvSeriesLoadResponse("Search failed", url, TvType.Music, emptyList()) {
                this.plot = "The catalogue could not be reached. Check your internet connection, then open the extension settings > Log."
            }
        }
        val provider = Catalogues.byId(parsed.provider) ?: return null
        return when (parsed.kind) {
            "track" -> {
                val track = runCatching { provider.track(parsed.id) }.getOrNull() ?: hitCache[url]?.track ?: return null
                val episode = newEpisode(episodeData(track), {
                    this.name = track.title
                    this.posterUrl = track.cover
                    this.episode = 1
                    this.runTime = track.durationMs?.let { ((it + 30_000L) / 60_000L).toInt().coerceAtLeast(1) }
                }, false)
                newTvSeriesLoadResponse(track.title, url, TvType.Music, listOf(episode)) {
                    this.posterUrl = track.cover
                    this.plot = buildString {
                        append(track.artistLine)
                        track.albumName?.let { append(" — $it") }
                        track.year?.let { append(" ($it)") }
                        append("\nMetadata: Apple Music catalogue. Audio: your Telegram bot.")
                    }
                    this.year = track.year
                }
            }
            "album" -> {
                val album = runCatching { provider.album(parsed.id) }.getOrNull() ?: hitCache[url]?.album ?: return null
                val episodes = album.tracks.mapIndexed { index, track ->
                    newEpisode(episodeData(track), {
                        this.name = "${index + 1}. ${track.title}"
                        this.posterUrl = track.cover ?: album.cover
                        this.episode = index + 1
                        this.runTime = track.durationMs?.let { ((it + 30_000L) / 60_000L).toInt().coerceAtLeast(1) }
                    }, false)
                }
                newTvSeriesLoadResponse(album.title, url, TvType.Music, episodes) {
                    this.posterUrl = album.cover
                    this.plot = album.artists.joinToString(", ")
                    this.year = album.year
                }
            }
            "artist" -> {
                val artist = runCatching { provider.artist(parsed.id) }.getOrNull() ?: hitCache[url]?.artist ?: return null
                val episodes = artist.topTracks.mapIndexed { index, track ->
                    newEpisode(episodeData(track), {
                        this.name = track.title
                        this.posterUrl = track.cover ?: artist.image
                        this.episode = index + 1
                        this.runTime = track.durationMs?.let { ((it + 30_000L) / 60_000L).toInt().coerceAtLeast(1) }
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
            else -> null
        }
    }

    private fun episodeData(track: Track): String = JSONObject()
        .put("p", track.provider)
        .put("i", track.id)
        .put("t", track.title)
        .put("a", track.artistLine)
        .put("d", track.durationMs ?: 0L)
        .put("u", track.webUrl ?: "")
        .toString()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val obj = jsonOrNull(data) ?: return false
        val title = obj.optString("t")
        val artist = obj.optString("a")
        val url = obj.optString("u").ifBlank { null }

        if (!TgSession.isLoggedIn()) {
            Diag.log("links", "not signed in to Telegram; open the extension settings")
            return false
        }
        val bots = Bots.order().let { if (Bots.fallbackToOthers()) it else it.take(1) }
        if (bots.isEmpty()) {
            Diag.log("links", "no bot added; open the extension settings")
            return false
        }

        for (bot in bots) {
            val link = try {
                withContext(Dispatchers.IO) { LinkResolver.forMode(bot.mode, title, artist, url, obj.optLong("d", 0L)) }
            } catch (e: Throwable) { null }
            if (bot.mode != "search" && bot.mode != "own" && link == null) {
                Diag.log("links", "${bot.handle}: no ${bot.mode} link found for $title")
                continue
            }
            val message = Bots.message(bot, link, title, artist)
            val file = try {
                withContext(Dispatchers.IO) { TgSession.fetchFile(bot, message, artist) }
            } catch (e: Throwable) {
                Diag.log("links", "${bot.handle} failed: ${e.message}")
                continue
            }
            val label = qualityLabel(file.mime, file.fileName)
            callback(
                newExtractorLink(
                    "Telegram · ${bot.handle}",
                    "${bot.handle} · $label",
                    FileServer.urlFor(file),
                    ExtractorLinkType.VIDEO
                ) {
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }
        return false
    }

    private fun qualityLabel(mime: String?, fileName: String?): String {
        val ext = (fileName ?: "").substringAfterLast('.', "").uppercase()
        if (ext.isNotBlank()) return ext
        return when ((mime ?: "").lowercase()) {
            "audio/flac", "audio/x-flac" -> "FLAC"
            "audio/mpeg" -> "MP3"
            "audio/mp4", "audio/x-m4a" -> "M4A"
            else -> "audio"
        }
    }
}
