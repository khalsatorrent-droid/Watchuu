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
import com.watchuu.tgmusic.core.BotRecord
import com.watchuu.tgmusic.core.Bots
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Hit
import com.watchuu.tgmusic.core.Links
import com.watchuu.tgmusic.core.NoLossless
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
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import org.json.JSONObject

@CloudstreamPlugin
class TgMusicPlugin : Plugin() {
    override fun load(context: Context) {
        Creds.init(context)
        Diag.log("plugin", "load, version 50")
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
        if (hitCache.size > 2000) hitCache.clear()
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

    /** Searches still running for a caller that has its answer already; what they find is kept for nobody. */
    private val searches = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * All catalogues side by side. Once one of them has songs the others get [CATALOGUE_GRACE_MS] more: a single slow
     * catalogue used to hold the whole search up, past the time the player waits for it.
     */
    private suspend fun searchAll(query: String, limit: Int): List<Hit> {
        val asked = Catalogues.enabled().filter { it.canCatalogue }.map { provider ->
            searches.async {
                try {
                    provider.search(query, limit)
                } catch (e: Throwable) {
                    Diag.log("search", "${provider.id} failed: ${e.message}")
                    lastSearchError = "${provider.label}: ${e.message}"
                    emptyList()
                }
            }
        }
        val waiting = asked.toMutableList()
        var until = Long.MAX_VALUE
        while (waiting.isNotEmpty()) {
            val left = if (until == Long.MAX_VALUE) 60_000L else until - System.currentTimeMillis()
            if (left <= 0) break
            val done = withTimeoutOrNull(left) { select<kotlinx.coroutines.Deferred<List<Hit>>> { waiting.forEach { d -> d.onAwait { d } } } } ?: break
            waiting.remove(done)
            if (until == Long.MAX_VALUE && done.await().any { it.kind == Hit.Kind.TRACK }) until = System.currentTimeMillis() + CATALOGUE_GRACE_MS
        }
        return asked.filter { it !in waiting }.flatMap { it.await() }
    }

    private val CATALOGUE_GRACE_MS = 2_000L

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
        // while the list is being looked at: connect to Telegram and read what the bots have sent (nothing is asked of them)
        TgSession.warmUp(Bots.order())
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
                // the search result already holds everything about the song
                val track = hitCache[url]?.track ?: runCatching { provider.track(parsed.id) }.getOrNull() ?: return null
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

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val stop = AtomicBoolean(false)
        try {
            val (bot, file) = findFile(scope, stop, bots, title, artist, url, durationMs, callback) ?: return false
            return if (file == null) true else deliver(bot!!, file, durationMs, callback)
        } finally {
            stop.set(true)
            scope.cancel()
        }
    }

    /** What one bot had to say: an old file from its chat, a new one, or nothing. [comes]: the file was tried, and Telegram (does not) send it. */
    private class Answer(val bot: Bot, val old: Boolean, val file: TelegramClient.FileInfo?, val comes: Boolean? = null)

    /**
     * The song's file: a lossless one from the chats at once, else every bot is asked, and the first lossless file that really
     * is this song wins. (null, null) when the song was found elsewhere and already handed over; null when there is none.
     */
    private suspend fun findFile(
        scope: CoroutineScope, stop: AtomicBoolean, bots: List<Bot>, title: String, artist: String, url: String?, durationMs: Long,
        callback: (ExtractorLink) -> Unit,
    ): Pair<Bot?, TelegramClient.FileInfo?>? {
        fun lossless(f: TelegramClient.FileInfo) = TgSession.isLossless(f, durationMs)
        val answers = Channel<Answer>(Channel.UNLIMITED)
        val found = ArrayList<Pair<Bot, TelegramClient.FileInfo>>()
        fun best() = found.maxWithOrNull(compareBy<Pair<Bot, TelegramClient.FileInfo>>({ lossless(it.second) }, { it.second.size }))
        fun keep(a: Answer) { a.file?.let { found += a.bot to it } }
        /** Whether Telegram really sends [f]; one that does not come is out. */
        suspend fun comes(f: TelegramClient.FileInfo): Boolean =
            kotlinx.coroutines.withContext(Dispatchers.IO) { FileServer.starts(f, STARTS_MS) }.also { ok -> if (!ok) found.removeAll { it.second.id == f.id } }
        // A file is tried before its link is handed out: a dead one played nothing, however often it was tapped. One at a time, so
        // no data is spent on songs nobody hears; the next one joins in when the first keeps us waiting
        var checks = 0
        var nextCheckAt = 0L
        fun check(a: Answer) {
            val now = System.currentTimeMillis()
            val at = maxOf(now, nextCheckAt)
            nextCheckAt = at + NEXT_CHECK_MS
            checks++
            scope.launch {
                kotlinx.coroutines.delay(at - now)
                answers.trySend(Answer(a.bot, a.old, a.file, FileServer.starts(a.file!!, STARTS_MS)))
            }
        }
        /** The best of what is here that really comes. */
        suspend fun settle(): Pair<Bot, TelegramClient.FileInfo>? { while (true) { val b = best() ?: return null; if (comes(b.second)) return b } }

        // 1. songs the bots already sent us before: no request to them, no waiting, no daily limit used
        fun lookThrough(bot: Bot) = scope.launch {
            var hit: TelegramClient.FileInfo? = null
            try { hit = TgSession.findInHistory(bot, title, artist, durationMs, stop) }
            catch (e: Throwable) { Diag.log("links", "${bot.handle} history: ${e.message}") }
            finally { answers.trySend(Answer(bot, true, hit)) }
        }
        bots.forEach { lookThrough(it) }
        var chatsLeft = bots.size
        val lookedAt = System.currentTimeMillis()
        /** The answer to a [check]: true = this is the one to play. */
        fun checked(a: Answer): Boolean {
            checks--
            if (a.comes == true) return true
            found.removeAll { it.second.id == a.file?.id }
            // the chat may hold the song a second time
            if (a.old) { chatsLeft++; lookThrough(a.bot) }
            return false
        }
        while (chatsLeft > 0 || checks > 0) {
            // only the very first reading of long chats takes longer than this; it goes on next to the bots
            val left = lookedAt + CHATS_FIRST_MS - System.currentTimeMillis()
            val a = withTimeoutOrNull(left.coerceAtLeast(1)) { answers.receive() } ?: break
            if (a.comes != null) { if (checked(a)) return a.bot to a.file; continue }
            chatsLeft--
            keep(a)
            if (a.file != null && lossless(a.file)) check(a)
        }
        // the bots were asked for this song not long ago and none had it lossless: what is here is the best there is
        val songKey = "${title.lowercase()}|${artist.lowercase()}"
        if (NoLossless.knows(songKey)) settle()?.let { return it.first to it.second }

        // 2. no lossless file in the chats: ask every bot at once. A link two bots need is looked up once
        val lookups = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<String?>>()
        fun linkFor(mode: String) = synchronized(lookups) {
            lookups.getOrPut(mode) {
                scope.async { try { LinkResolver.forMode(mode, title, artist, url, durationMs) } catch (e: Throwable) { null } }
            }
        }
        val askedAt = System.currentTimeMillis()
        for (bot in bots) scope.launch {
            var file: TelegramClient.FileInfo? = null
            try {
                val then = if (bot.thenLink.isBlank()) null else TgSession.Later().also { later ->
                    val lookup = linkFor(bot.thenLink)
                    scope.launch {
                        val l = lookup.await()
                        if (l == null) Diag.log("links", "${bot.handle}: no ${bot.thenLink} link found for the second message")
                        later.text = l.orEmpty()
                    }
                }
                val link = linkFor(bot.mode).await()
                if (bot.mode != "search" && bot.mode != "own" && link == null) {
                    Diag.log("links", "${bot.handle}: no ${bot.mode} link found for $title")
                } else {
                    file = TgSession.fetchFile(bot, Bots.message(bot, link, title, artist), artist, title, durationMs, stop, then)
                    BotRecord.note(bot, System.currentTimeMillis() - askedAt, lossless(file))
                }
            } catch (e: Throwable) {
                Diag.log("links", "${bot.handle} failed: ${e.message}")
            } finally {
                answers.trySend(Answer(bot, false, file))
            }
        }

        // the last resort (a PencariMovie server) is asked once it looks as if it will be needed, not after all the bots are done
        val lastResort = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { PencariMovie.find(title, artist, durationMs) } catch (e: Throwable) { Diag.log("links", "PencariMovie: ${e.message}"); null }
        }
        // the first lossless file that really is this song wins; lossy ones are kept as the fallback
        val working = bots.toMutableList()
        var firstAt = if (found.isNotEmpty()) askedAt else 0L
        while (working.isNotEmpty() || chatsLeft > 0 || checks > 0) {
            val now = System.currentTimeMillis()
            // something is here: the others get a while longer, but only those that ever bring a lossless file, for as long as they usually take
            val until = if (firstAt == 0L) Long.MAX_VALUE else {
                val hope = working.maxOfOrNull { BotRecord.worthWaiting(it, askedAt) } ?: 0L
                if (found.isEmpty()) Long.MAX_VALUE else minOf(firstAt + LOSSLESS_GRACE_MS + (if (firstAt == askedAt) OLD_LOSSY_EXTRA_MS else 0L), maxOf(hope, if (chatsLeft > 0) firstAt + LOSSLESS_GRACE_MS else 0L))
            }
            if (until <= now) break
            if (!lastResort.isActive && (firstAt != 0L || now - askedAt >= LAST_RESORT_MS)) lastResort.start()
            val wait = minOf(until - now, if (lastResort.isActive || lastResort.isCompleted) Long.MAX_VALUE else askedAt + LAST_RESORT_MS - now).coerceAtLeast(1)
            val a = withTimeoutOrNull(minOf(wait, 600_000L)) { answers.receive() } ?: continue
            if (a.comes != null) { if (checked(a)) return a.bot to a.file; continue }
            if (a.old) chatsLeft-- else working.remove(a.bot)
            if (a.file == null) continue
            keep(a)
            if (lossless(a.file)) { check(a); continue }
            if (firstAt == 0L) firstAt = System.currentTimeMillis()
        }
        val best = settle()
        if (best != null && working.isEmpty()) NoLossless.note(songKey)

        // no lossless file from any bot: the PencariMovie server (when one is set up) before settling
        val hit = if (best == null) lastResort.await() else withTimeoutOrNull(LAST_RESORT_WAIT_MS) { lastResort.await() }
        if (hit != null) {
            Diag.log("links", "playing PencariMovie ${hit.second}")
            callback(newExtractorLink("PencariMovie", "PencariMovie · ${hit.second}", hit.first, ExtractorLinkType.VIDEO) {
                this.quality = Qualities.Unknown.value
            })
            return null to null
        }
        return best?.let { it.first to it.second }
    }

    /** How long the chats are looked through before the bots are asked. */
    private val CHATS_FIRST_MS = 4_000L
    /** How long Telegram may take for a file's first bytes before the song is looked for elsewhere. */
    private val STARTS_MS = 9_000L
    private val NEXT_CHECK_MS = 1_500L
    private val LAST_RESORT_MS = 8_000L
    private val LAST_RESORT_WAIT_MS = 4_000L
    /** A lossy file from the chats is there from the start: the bots get their usual time on top. */
    private val OLD_LOSSY_EXTRA_MS = 10_000L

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
