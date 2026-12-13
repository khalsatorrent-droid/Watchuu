package com.watchuu.aura

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

private const val GATEWAY = "https://aura-music-gateway.pages.dev"
private const val BOT = "@Auramusic_dcb_bot"
private val SOURCES = listOf("saavn", "youtube", "spotify", "apple", "tidal", "qobuz", "deezer")
private val SOURCE_NAMES = mapOf(
    "saavn" to "JioSaavn", "youtube" to "YouTube", "spotify" to "Spotify", "apple" to "Apple Music",
    "tidal" to "Tidal", "qobuz" to "Qobuz", "deezer" to "Deezer",
)

/** The key and the chosen sources live on the phone only; nothing is built into the extension. */
object Settings {
    private var prefs: SharedPreferences? = null
    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
    }
    var key: String
        get() = prefs?.getString("key", "")?.trim() ?: ""
        set(v) { prefs?.edit()?.putString("key", v.trim())?.apply() }
    var sources: List<String>
        get() = (prefs?.getString("sources", null) ?: "saavn,spotify").split(",").filter { it in SOURCES }.ifEmpty { listOf("saavn", "spotify") }
        set(v) { prefs?.edit()?.putString("sources", v.joinToString(","))?.apply() }
}

@CloudstreamPlugin
class AuraPlugin : Plugin() {
    override fun load(context: Context) {
        Settings.init(context)
        registerMainAPI(AuraProvider())
        openSettings = { ctx -> showSettings(ctx) }
    }

    private fun showSettings(context: Context) {
        val shown = if (Settings.key.isBlank()) "not set" else "set (" + Settings.key.take(10) + "…)"
        AlertDialog.Builder(context).setTitle("Aura Music")
            .setItems(arrayOf("API key: $shown", "Sources: " + Settings.sources.joinToString { SOURCE_NAMES[it] ?: it }, "Test the key")) { _, which ->
                when (which) {
                    0 -> askKey(context)
                    1 -> pickSources(context)
                    else -> testKey(context)
                }
            }
            .setPositiveButton("Close", null).show()
    }

    private fun askKey(context: Context) {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0) }
        box.addView(TextView(context).apply { text = "Get your own key from $BOT on Telegram and paste it here." })
        val input = EditText(context).apply {
            setText(Settings.key)
            hint = "aura_live_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        box.addView(input)
        AlertDialog.Builder(context).setTitle("API key").setView(box)
            .setPositiveButton("Save") { _, _ ->
                Settings.key = input.text.toString()
                Toast.makeText(context, "Key saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear") { _, _ -> Settings.key = "" }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pickSources(context: Context) {
        val on = BooleanArray(SOURCES.size) { SOURCES[it] in Settings.sources }
        AlertDialog.Builder(context).setTitle("Search these sources")
            .setMultiChoiceItems(SOURCES.map { SOURCE_NAMES[it] ?: it }.toTypedArray(), on) { _, i, checked -> on[i] = checked }
            .setPositiveButton("Save") { _, _ -> Settings.sources = SOURCES.filterIndexed { i, _ -> on[i] } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun testKey(context: Context) {
        Toast.makeText(context, "Testing…", Toast.LENGTH_SHORT).show()
        Thread {
            val msg = try {
                val songs = kotlinx.coroutines.runBlocking { Gateway.search("test", "saavn") }
                val sp = kotlinx.coroutines.runBlocking { runCatching { Gateway.search("test", "spotify").size }.getOrElse { "failed: ${it.message}" } }
                "Key works: ${songs.size} JioSaavn results, Spotify: $sp"
            } catch (e: Throwable) {
                e.message ?: "failed"
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }
}

class Song(
    val source: String, val id: String, val title: String, val artist: String, val album: String?,
    val image: String?, val durationSec: Int, val streams: Map<String, String>,
) {
    /** Stream links are long and signed; they stay out of card and episode links and are kept in [Gateway.streamCache]. */
    fun toJson(withStreams: Boolean = false): JSONObject = JSONObject().put("s", source).put("i", id).put("t", title).put("a", artist)
        .put("al", album ?: "").put("im", image ?: "").put("d", durationSec)
        .apply { if (withStreams) put("st", JSONObject(streams)) }

    companion object {
        fun fromJson(o: JSONObject): Song {
            val st = HashMap<String, String>()
            o.optJSONObject("st")?.let { j -> j.keys().forEach { k -> st[k] = j.optString(k) } }
            return Song(o.optString("s"), o.optString("i"), o.optString("t"), o.optString("a"),
                o.optString("al").ifBlank { null }, o.optString("im").ifBlank { null }, o.optInt("d"), st)
        }
    }
}

class GatewayError(message: String) : Exception(message)

object Gateway {
    val streamCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    suspend fun search(query: String, source: String): List<Song> {
        val key = Settings.key
        if (key.isBlank()) throw GatewayError("No key yet: open the extension settings and paste the key from $BOT")
        val url = "$GATEWAY/api/search?q=${URLEncoder.encode(query, "UTF-8")}&source=$source&key=${URLEncoder.encode(key, "UTF-8")}"
        val res = app.get(url, timeout = 30L)
        if (res.code == 401 || res.code == 403) throw GatewayError("The gateway rejected the key. Get a fresh one from $BOT")
        if (res.code == 429) throw GatewayError("Key limit reached. Try again later or check $BOT")
        if (res.code !in 200..299) throw GatewayError("Gateway answered HTTP ${res.code}")
        return parse(res.text, source)
    }

    // the field names are read loosely: the gateway may name them in several ways
    private fun parse(text: String, source: String): List<Song> {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val arr = findList(root) ?: return emptyList()
        val out = ArrayList<Song>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = text(o, "title", "name", "song") ?: continue
            val id = text(o, "id", "songId", "track_id", "trackId", "pid") ?: "$title|${i}"
            out.add(Song(
                source = o.optString("source").ifBlank { source }, id = id, title = title,
                artist = names(o.opt("artists") ?: o.opt("artist") ?: o.opt("primaryArtists") ?: o.opt("singers") ?: o.opt("singer")),
                album = names(o.opt("album")).ifBlank { null },
                image = image(o.opt("image") ?: o.opt("cover") ?: o.opt("thumbnail") ?: o.opt("artwork") ?: o.opt("img") ?: o.opt("albumArt") ?: o.opt("poster")),
                durationSec = duration(o.opt("duration") ?: o.opt("duration_ms") ?: o.opt("durationMs")),
                streams = streams(o.opt("streams") ?: o.opt("stream") ?: o.opt("urls")),
            ))
        }
        return out
    }

    private fun findList(v: Any?, depth: Int = 0): JSONArray? {
        if (v is JSONArray) return v
        if (v !is JSONObject || depth > 3) return null
        for (k in listOf("data", "results", "songs", "tracks", "items", "result", "hits")) {
            findList(v.opt(k), depth + 1)?.let { return it }
        }
        return null
    }

    private fun text(o: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> o.opt(k)?.takeIf { it !is JSONObject && it !is JSONArray && it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotEmpty() } }

    private fun names(v: Any?): String = when (v) {
        is String -> v.trim()
        is JSONArray -> (0 until v.length()).map { names(v.opt(it)) }.filter { it.isNotBlank() }.joinToString(", ")
        is JSONObject -> text(v, "name", "title") ?: names(v.opt("all") ?: v.opt("primary"))
        else -> ""
    }

    private fun image(v: Any?): String? = when (v) {
        is String -> v.takeIf { it.startsWith("http") }
        is JSONArray -> if (v.length() == 0) null else image(v.opt(v.length() - 1))
        is JSONObject -> image(v.opt("url") ?: v.opt("link") ?: v.opt("large") ?: v.opt("high"))
        else -> null
    }

    private fun duration(v: Any?): Int {
        val n = (v as? Number)?.toDouble() ?: (v as? String)?.toDoubleOrNull() ?: return 0
        return if (n > 10_000) (n / 1000).toInt() else n.toInt()
    }

    private fun streams(v: Any?): Map<String, String> {
        val o = v as? JSONObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        o.keys().forEach { k ->
            val value = o.opt(k)
            val link = when (value) {
                is String -> value
                is JSONObject -> value.optString("url").ifBlank { value.optString("link") }
                else -> ""
            }
            if (link.startsWith("http")) out[k] = link
        }
        return out
    }
}

class AuraProvider : MainAPI() {
    override var name = "Aura Music"
    override var mainUrl = GATEWAY
    override val supportedTypes = setOf(TvType.Music, TvType.Others)
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true

    // quick suggestions
    override val mainPage = mainPageOf(
        "spotify: top hits" to "Spotify · Top hits",
        "spotify: new releases" to "Spotify · New releases",
        "spotify: love songs" to "Spotify · Love songs",
        "spotify: workout" to "Spotify · Workout",
        "top hits" to "Top hits",
        "new releases" to "New releases",
        "love songs" to "Love songs",
        "workout" to "Workout",
        "lofi" to "Lofi",
        "party" to "Party",
    )

    private fun enc(song: Song): String {
        if (song.streams.isNotEmpty()) Gateway.streamCache[song.source + "|" + song.id] = song.streams
        return encode(song)
    }

    private fun encode(song: Song) = "aura://s/" + android.util.Base64.encodeToString(
        song.toJson().toString().toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)

    private fun dec(url: String): Song? = runCatching {
        Song.fromJson(JSONObject(String(android.util.Base64.decode(url.substringAfter("aura://s/"), android.util.Base64.URL_SAFE))))
    }.getOrNull()

    /** "Title - Artist": the CNCVerse bridge matches songs by name, so the artist is part of it. */
    private fun withArtist(title: String, artist: String): String {
        val names = artist.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString(", ")
        return if (names.isEmpty() || title.contains(names, true)) title else "$title - $names"
    }

    private fun card(song: Song, tagSource: Boolean): SearchResponse {
        val shown = withArtist(song.title, song.artist) + if (tagSource) " · ${SOURCE_NAMES[song.source] ?: song.source}" else ""
        return newMovieSearchResponse(shown, enc(song), TvType.Music, false) { posterUrl = song.image }
    }

    private fun setupCard(message: String) =
        newMovieSearchResponse(message, "aura://setup/" + URLEncoder.encode(message, "UTF-8"), TvType.Music, false)

    /** "tidal: song name" searches only that source. */
    private fun split(query: String): Pair<List<String>, String> {
        val m = Regex("^(${SOURCES.joinToString("|")})\\s*[:/]\\s*(.+)$", RegexOption.IGNORE_CASE).find(query.trim())
        return if (m != null) listOf(m.groupValues[1].lowercase()) to m.groupValues[2] else Settings.sources to query.trim()
    }

    private suspend fun searchSources(query: String): List<SearchResponse> {
        val (sources, q) = split(query)
        if (q.isBlank()) return emptyList()
        var failure: String? = null
        val lists = coroutineScope {
            sources.map { s -> async { try { Gateway.search(q, s) } catch (e: Throwable) { failure = e.message; emptyList() } } }.awaitAll()
        }
        // interleave the sources so the first page mixes them
        val merged = ArrayList<Song>()
        val longest = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until longest) for (l in lists) l.getOrNull(i)?.let { merged.add(it) }
        val seen = HashSet<String>()
        val cards = merged.filter { seen.add("${it.source}|${it.id}") }.map { card(it, sources.size > 1) }
        return if (cards.isEmpty() && failure != null) listOf(setupCard(failure!!)) else cards
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // an empty or failing home page makes the app show an error screen with no search icon,
        // so a row always carries at least one card
        val items = if (page <= 1) {
            try {
                searchSources(request.data).ifEmpty { listOf(setupCard("Nothing found for ${request.name}. Use search, or check the key in the extension settings.")) }
            } catch (e: Throwable) {
                listOf(setupCard(e.message ?: "Could not load ${request.name}"))
            }
        } else emptyList()
        return newHomePageResponse(HomePageList(request.name, items, false), hasNext = false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? = searchSources(query).ifEmpty { null }

    override suspend fun load(url: String): LoadResponse? {
        // CloudStream puts mainUrl in front of links that are not http(s): "https://…/aura://s/…"
        if (url.contains("aura://setup/")) {
            val message = java.net.URLDecoder.decode(url.substringAfter("aura://setup/"), "UTF-8")
            return newTvSeriesLoadResponse("Aura Music setup", url, TvType.Music, emptyList()) { plot = message }
        }
        val song = dec(url) ?: return null
        val shown = withArtist(song.title, song.artist)
        val episode = newEpisode(song.toJson().toString(), {
            this.name = shown
            this.posterUrl = song.image
            this.episode = 1
            this.runTime = (song.durationSec / 60).coerceAtLeast(1)
        }, false)
        return newTvSeriesLoadResponse(shown, url, TvType.Music, listOf(episode)) {
            posterUrl = song.image
            plot = buildString {
                append(song.artist)
                song.album?.let { append(" — $it") }
                append("\n${SOURCE_NAMES[song.source] ?: song.source}")
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var song = Song.fromJson(JSONObject(data))
        if (song.streams.isEmpty()) {
            Gateway.streamCache[song.source + "|" + song.id]?.let { song = Song(song.source, song.id, song.title, song.artist, song.album, song.image, song.durationSec, it) }
        }
        if (song.streams.isEmpty()) {
            // not in the cache (the app was restarted): look the song up again for its stream links
            val again = runCatching { Gateway.search("${song.title} ${song.artist}".trim(), song.source) }.getOrDefault(emptyList())
            (again.firstOrNull { it.id == song.id } ?: again.firstOrNull { it.title.equals(song.title, true) })?.let { song = it }
        }
        if (song.streams.isEmpty()) return false
        val key = Settings.key
        // 320 kbps first, then FLAC, then anything else the gateway offers
        val order = listOf("320kbps", "flac") + song.streams.keys.filter { it != "320kbps" && it != "flac" }
        var any = false
        for (q in order) {
            var link = song.streams[q] ?: continue
            if (!link.contains("key=") && key.isNotBlank()) link += (if (link.contains("?")) "&" else "?") + "key=" + URLEncoder.encode(key, "UTF-8")
            val bitrate = q.filter { it.isDigit() }.toIntOrNull()
            callback(
                newExtractorLink("Aura", "${SOURCE_NAMES[song.source] ?: song.source} · ${if (q.equals("flac", true)) "FLAC" else q}", link, ExtractorLinkType.VIDEO) {
                    this.quality = if (q.equals("flac", true)) 2160 else bitrate ?: Qualities.Unknown.value
                }
            )
            any = true
        }
        return any
    }
}
