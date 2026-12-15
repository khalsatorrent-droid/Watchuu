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
import com.watchuu.tgmusic.providers.PencariMovie
import com.watchuu.tgmusic.tg.TgSession
import com.watchuu.tgmusic.ui.SettingsScreen
import com.watchuu.tgmusic.core.Bot
import com.watchuu.tgmusic.mtproto.TelegramClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

@CloudstreamPlugin
class TgMusicPlugin : Plugin() {
    override fun load(context: Context) {
        Creds.init(context)
        Diag.log("plugin", "load, version 47")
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
        val bots = Bots.order()
        if (bots.isEmpty()) {
            Diag.log("links", "no bot added; open the extension settings")
            return false
        }

        val durationMs = obj.optLong("d", 0L)

        // 1. songs the bots already sent us before: no request, no waiting, no daily limit used
        val found = Channel<Pair<Bot, TelegramClient.FileInfo>?>(Channel.UNLIMITED)
        val looks = CoroutineScope(Dispatchers.IO + SupervisorJob())
        for (bot in bots) looks.launch {
            var hit: Pair<Bot, TelegramClient.FileInfo>? = null
            try {
                hit = TgSession.findInHistory(bot, title, artist, durationMs)?.let { bot to it }
            } catch (e: Throwable) {
                Diag.log("links", "${bot.handle} history: ${e.message}")
            } finally {
                found.trySend(hit)
            }
        }
        var old: Pair<Bot, TelegramClient.FileInfo>? = null
        for (i in 1..bots.size) {
            val item = found.receive() ?: continue
            if (old == null || TgSession.isLossless(item.second, durationMs) && !TgSession.isLossless(old.second, durationMs) ||
                TgSession.isLossless(item.second, durationMs) == TgSession.isLossless(old.second, durationMs) && item.second.size > old.second.size
            ) old = item
            if (TgSession.isLossless(item.second, durationMs)) break
        }
        looks.cancel()
        // a lossless file already in a chat plays at once; a lossy one is only the fallback while the bots are asked
        if (old != null && TgSession.isLossless(old.second, durationMs)) return deliver(old.first, old.second, durationMs, callback)

        // 2. no lossless file in the chats: ask every bot at once
        val stop = AtomicBoolean(false)
        val results = Channel<Pair<Bot, TelegramClient.FileInfo>?>(Channel.UNLIMITED)
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        // every bot is asked at once; each answers with its file or with nothing
        for (bot in bots) scope.launch {
            var answer: Pair<Bot, TelegramClient.FileInfo>? = null
            try {
                val link = try { LinkResolver.forMode(bot.mode, title, artist, url, durationMs) } catch (e: Throwable) { null }
                if (bot.mode != "search" && bot.mode != "own" && link == null) {
                    Diag.log("links", "${bot.handle}: no ${bot.mode} link found for $title")
                } else {
                    val message = Bots.message(bot, link, title, artist)
                    val then = if (bot.thenLink.isBlank()) "" else {
                        val l = try { LinkResolver.forMode(bot.thenLink, title, artist, url, durationMs) } catch (e: Throwable) { null }
                        if (l == null) Diag.log("links", "${bot.handle}: no ${bot.thenLink} link found for the second message")
                        l.orEmpty()
                    }
                    answer = bot to TgSession.fetchFile(bot, message, artist, title, durationMs, stop, then)
                }
            } catch (e: Throwable) {
                Diag.log("links", "${bot.handle} failed: ${e.message}")
            } finally {
                results.trySend(answer)
            }
        }

        // the first lossless file that really is this song wins; lossy ones are kept as the fallback
        var best: Pair<Bot, TelegramClient.FileInfo>? = old
        var settleAt = Long.MAX_VALUE
        var received = 0
        while (received < bots.size) {
            val item = if (settleAt == Long.MAX_VALUE) results.receive()
            else withTimeoutOrNull((settleAt - System.currentTimeMillis()).coerceAtLeast(0)) { results.receive() } ?: break
            received++
            if (item == null) continue
            if (TgSession.isLossless(item.second, durationMs)) { best = item; break }
            if (best == null || item.second.size > best.second.size || !TgSession.isLossless(best.second, durationMs)) best = item
            if (settleAt == Long.MAX_VALUE) settleAt = System.currentTimeMillis() + LOSSLESS_GRACE_MS
        }
        stop.set(true)
        scope.cancel()

        // no lossless file from any bot: try the PencariMovie server (when one is set up) before settling
        if (best == null || !TgSession.isLossless(best.second, durationMs)) {
            val hit = try { PencariMovie.find(title, artist, durationMs) } catch (e: Throwable) { Diag.log("links", "PencariMovie: ${e.message}"); null }
            if (hit != null) {
                Diag.log("links", "playing PencariMovie ${hit.second}")
                callback(newExtractorLink("PencariMovie", "PencariMovie · ${hit.second}", hit.first, ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.Unknown.value
                })
                return true
            }
        }
        val (bot, file) = best ?: return false
        return deliver(bot, file, durationMs, callback)
    }

    private suspend fun deliver(bot: Bot, file: TelegramClient.FileInfo, durationMs: Long, callback: (ExtractorLink) -> Unit): Boolean {
        val label = qualityLabel(file.mime, file.fileName)
        Diag.log("links", "playing ${bot.handle} $label ${file.size / 1024} KiB (lossless: ${TgSession.isLossless(file, durationMs)})")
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

    /** After a lossy file arrives, how long the other bots get to deliver a lossless one. */
    private val LOSSLESS_GRACE_MS = 15_000L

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
