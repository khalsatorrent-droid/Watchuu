package com.watchuu.jhoomo

import android.app.AlertDialog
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
import com.watchuu.jhoomo.core.Creds
import com.watchuu.jhoomo.core.Diag
import com.watchuu.jhoomo.core.Hit
import com.watchuu.jhoomo.core.Links
import com.watchuu.jhoomo.core.Track
import com.watchuu.jhoomo.core.jsonOrNull
import com.watchuu.jhoomo.providers.JioSaavn
import org.json.JSONObject

@CloudstreamPlugin
class JhoomoPlugin : Plugin() {
    override fun load(context: Context) {
        Creds.init(context)
        registerMainAPI(JhoomoProvider())
        openSettings = { ctx -> showSettings(ctx) }
    }

    private fun showSettings(context: Context) {
        val qualities = listOf("320 kbps" to "AAC_320", "160 kbps" to "AAC_160", "96 kbps" to "AAC_96", "48 kbps" to "AAC_48")
        val languages = listOf("english", "hindi", "punjabi", "tamil", "telugu", "bengali", "marathi", "gujarati", "kannada", "malayalam", "bhojpuri", "haryanvi")
        AlertDialog.Builder(context).setTitle("Jhoomo")
            .setItems(arrayOf("Quality: ${qualityLabel()}", "Language: ${Creds.get("jiosaavn.lang", "english")}")) { _, which ->
                if (which == 0) {
                    AlertDialog.Builder(context).setTitle("Quality")
                        .setItems(qualities.map { it.first }.toTypedArray()) { _, i -> Creds.set("jhoomo.quality", qualities[i].second) }
                        .show()
                } else {
                    AlertDialog.Builder(context).setTitle("Language for the home rows and search")
                        .setItems(languages.toTypedArray()) { _, i -> Creds.set("jiosaavn.lang", languages[i]) }
                        .show()
                }
            }
            .setPositiveButton("Close", null).show()
    }

    private fun qualityLabel(): String = when (Creds.get("jhoomo.quality") ?: "AAC_320") {
        "AAC_160" -> "160 kbps"; "AAC_96" -> "96 kbps"; "AAC_48" -> "48 kbps"; else -> "320 kbps"
    }
}

class JhoomoProvider : MainAPI() {
    override var name = "Jhoomo"
    override var mainUrl = "https://www.jiosaavn.com"
    override val supportedTypes = setOf(TvType.Music, TvType.Others)
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true

    private val saavn = JioSaavn
    private val hitCache = java.util.concurrent.ConcurrentHashMap<String, Hit>()

    /**
     * "Title - Artist". The CNCVerse bridge matches songs by name, so the artist has to be part of
     * the name it sees, or two songs with the same title cannot be told apart.
     */
    private fun withArtist(title: String, artists: String?): String {
        val names = artists?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.take(3)?.joinToString(", ")
        return if (names.isNullOrEmpty() || names == "Unknown artist" || title.contains(names, ignoreCase = true)) title else "$title - $names"
    }

    private fun card(hit: Hit): SearchResponse {
        if (hitCache.size > 2_000) hitCache.clear()
        hitCache[hit.url] = hit
        val shown = if (hit.kind == Hit.Kind.TRACK) withArtist(hit.title, hit.subtitle) else hit.title
        return newMovieSearchResponse(shown, hit.url, TvType.Music, false) { posterUrl = hit.cover }
    }

    override val mainPage = mainPageOf(
        "top hits" to "Top hits",
        "new releases" to "New releases",
        "love songs" to "Love songs",
        "workout" to "Workout",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val out = ArrayList<SearchResponse>()
        if (page <= 1) {
            val seen = HashSet<String>()
            val hits = try { saavn.search(request.data, 20) } catch (e: Throwable) { Diag.log("home", e.message ?: "failed"); emptyList() }
            for (hit in hits) {
                if (hit.kind == Hit.Kind.ARTIST) continue
                if (seen.add("${hit.kind}|${hit.title.lowercase()}|${hit.subtitle?.lowercase()}")) out.add(card(hit))
            }
        }
        return newHomePageResponse(HomePageList(request.name, out, false), hasNext = false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val hits = try { saavn.search(query, 25) } catch (e: Throwable) { Diag.log("search", e.message ?: "failed"); return null }
        val seen = HashSet<String>()
        return hits.filter { seen.add("${it.kind}|${it.title.lowercase()}|${it.subtitle?.lowercase()}") }.map { card(it) }.ifEmpty { null }
    }

    override suspend fun load(url: String): LoadResponse? {
        val parsed = Links.parse(url) ?: return null
        return when (parsed.kind) {
            "track" -> {
                // the search result already holds everything about the song
                val track = hitCache[url]?.track ?: runCatching { saavn.track(parsed.id) }.getOrNull() ?: return null
                val episode = newEpisode(episodeData(track), {
                    this.name = withArtist(track.title, track.artistLine)
                    this.posterUrl = track.cover
                    this.episode = 1
                    this.runTime = ((track.durationMs ?: 0L) / 1000L).toInt()
                }, false)
                newTvSeriesLoadResponse(withArtist(track.title, track.artistLine), url, TvType.Music, listOf(episode)) {
                    this.posterUrl = track.cover
                    this.plot = buildString { append(track.artistLine); track.albumName?.let { append(" — $it") } }
                    this.year = track.year
                }
            }
            "album" -> {
                val album = runCatching { saavn.album(parsed.id) }.getOrNull() ?: hitCache[url]?.album ?: return null
                val episodes = album.tracks.mapIndexed { i, track ->
                    newEpisode(episodeData(track), {
                        this.name = "${i + 1}. ${withArtist(track.title, track.artistLine)}"
                        this.posterUrl = track.cover ?: album.cover
                        this.episode = i + 1
                        this.runTime = ((track.durationMs ?: 0L) / 1000L).toInt()
                    }, false)
                }
                newTvSeriesLoadResponse(album.title, url, TvType.Music, episodes) {
                    this.posterUrl = album.cover
                    this.plot = album.artists.joinToString(", ")
                    this.year = album.year
                }
            }
            "artist" -> {
                val artist = runCatching { saavn.artist(parsed.id) }.getOrNull() ?: hitCache[url]?.artist ?: return null
                val episodes = artist.topTracks.mapIndexed { i, track ->
                    newEpisode(episodeData(track), {
                        this.name = withArtist(track.title, track.artistLine)
                        this.posterUrl = track.cover ?: artist.image
                        this.episode = i + 1
                        this.runTime = ((track.durationMs ?: 0L) / 1000L).toInt()
                    }, false)
                }
                newTvSeriesLoadResponse(artist.name, url, TvType.Music, episodes) {
                    this.posterUrl = artist.image
                    this.plot = "Artist"
                    this.recommendations = artist.albums.map { album ->
                        newMovieSearchResponse(album.title, Links.album(saavn.id, album.id), TvType.Music, false) { this.posterUrl = album.cover }
                    }
                }
            }
            else -> null
        }
    }

    private fun episodeData(track: Track): String = JSONObject().put("i", track.id).put("t", track.title).put("a", track.artistLine).toString()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val obj = jsonOrNull(data) ?: return false
        val id = obj.optString("i")
        if (id.isBlank()) return false
        val track = Track(provider = saavn.id, id = id, title = obj.optString("t", id))
        val wanted = Creds.get("jhoomo.quality") ?: "AAC_320"
        val streams = try { saavn.streams(track, wanted) } catch (e: Throwable) { Diag.log("links", e.message ?: "failed"); emptyList() }
        for (s in streams) {
            callback(
                newExtractorLink("Jhoomo", "JioSaavn · ${s.quality}", s.url, ExtractorLinkType.VIDEO) {
                    this.quality = s.quality.filter { it.isDigit() }.toIntOrNull() ?: Qualities.Unknown.value
                    this.headers = s.headers
                    this.referer = s.headers["Referer"] ?: ""
                }
            )
        }
        return streams.isNotEmpty()
    }
}
