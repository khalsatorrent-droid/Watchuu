package com.watchuu.musicbox.providers

import com.watchuu.musicbox.core.Album
import com.watchuu.musicbox.core.Artist
import com.watchuu.musicbox.core.Hit
import com.watchuu.musicbox.core.Http
import com.watchuu.musicbox.core.Links
import com.watchuu.musicbox.core.MusicProvider
import com.watchuu.musicbox.core.Scrape
import com.watchuu.musicbox.core.Scrape.clean
import com.watchuu.musicbox.core.Scrape.first
import com.watchuu.musicbox.core.Scrape.re
import com.watchuu.musicbox.core.Track
import org.json.JSONObject

/**
 * Bugs Music (catalogue only), ported from Mornye-Extension sources/bugs-music/index.js (2.0.7)
 *  - search   music.bugs.co.kr/search/track?q=…            (table rows)
 *  - album    /album/<id>  table.trackList.byAlbum, ld+json MusicAlbum, durations from /player/track/<id>
 *  - artist   /artist/<id> figure.albumInfo cards + popular rows
 *  - charts   /chart/track/realtime/total, /newest/track/kpop, /genre/chart/…/total/day
 */
object Bugs : MusicProvider {
    override val id = "bugs"
    override val label = "Bugs (Korea)"
    override val canCatalogue = true
    override val canStream = false

    private const val BASE = "https://music.bugs.co.kr"

    private val TRACK_ID = listOf(
        re("""href=["'][^"']*/track/(\d+)[^"']*["']"""), re("""data-track-id\s*=\s*["'](\d+)["']"""),
        re("""data-trackid\s*=\s*["'](\d+)["']"""), re("""trackId\s*=\s*["']?(\d+)"""),
    )
    private val TRACK_NAME = listOf(
        re("""<p[^>]*class=["'][^"']*\btitle\b[^"']*["'][^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>"""),
        re("""<a[^>]*class=["'][^"']*\btitle\b[^"']*["'][^>]*>([\s\S]*?)</a>"""),
        re("""class=["'][^"']*trackTitle[^"']*["'][^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>"""),
    )
    private val ARTIST_CELL = re("""<p[^>]*class=["'][^"']*\bartist\b[^"']*["'][^>]*>([\s\S]*?)</p>""")
    private val ALBUM_ID = listOf(re("""href=["'][^"']*/album/(\d+)[^"']*["']"""), re("""data-album-id\s*=\s*["'](\d+)["']"""), re("""albumId\s*=\s*["']?(\d+)"""))
    private val ALBUM_NAME = listOf(
        re("""<a[^>]*class=["'][^"']*\balbum\b[^"']*["'][^>]*>([\s\S]*?)</a>"""),
        re("""class=["'][^"']*\balbumName\b[^"']*["'][^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>"""),
    )
    private val COVER = listOf(
        re("""<a[^>]*class=["'][^"']*thumbnail[^"']*["'][^>]*>[\s\S]*?<img[^>]*src=["']([^"']+)["']"""),
        re("""<img[^>]*data-original=["']([^"']+)["']"""), re("""<img[^>]*src=["']([^"']+)["']"""),
    )

    private fun links(html: String, kind: String): List<String> =
        re("""<a[^>]*href=["'][^"']*/$kind/\d+[^"']*["'][^>]*>([\s\S]*?)</a>""").findAll(html)
            .map { clean(it.groupValues[1]) }.filter { it.isNotBlank() }.distinct().toList()

    /** multiArtistNames(): rows link the first artist only; the popup handler lists the rest. */
    private fun rowArtists(row: String): List<String> {
        val cell = ARTIST_CELL.find(row)?.groupValues?.get(1) ?: return emptyList()
        val popup = re("""openMultiArtistSearchResultPopLayer\(\s*this\s*,\s*'((?:[^'\\]|\\.)*)'""").find(cell)?.groupValues?.get(1)
        if (popup != null) {
            val names = popup.split(Regex("""\\+n""")).map { clean(it.substringBefore("||").replace(Regex("""\\(.)"""), "$1")) }
                .filter { it.isNotBlank() }.distinct()
            if (names.size > 1) return names
        }
        return links(cell, "artist")
    }

    private fun cover(html: String): String? {
        for (p in COVER) {
            val raw = p.find(html)?.groupValues?.get(1)?.replace("&amp;", "&")?.split(",")?.first()?.trim()?.split(" ")?.first() ?: continue
            if (raw.isBlank() || raw.startsWith("data:image") || raw.contains("blank.gif") || raw.contains("transparent")) continue
            return normalizeCover(raw)
        }
        return null
    }

    private fun normalizeCover(url: String): String =
        Scrape.absolute(BASE, url).replace(Regex("""\?[^#]*$"""), "")
            .replace(Regex("""/album/images/(?:50|60|100|130|148|170|200|500)/"""), "/album/images/1000/")

    private fun parseRows(html: String): List<Track> {
        val seen = HashSet<String>()
        return Scrape.ROW.findAll(html).mapNotNull { m ->
            val row = m.value
            val trackId = first(row, TRACK_ID).ifBlank { return@mapNotNull null }
            val title = first(row, TRACK_NAME).ifBlank { return@mapNotNull null }
            if (!seen.add(trackId)) return@mapNotNull null
            val ms = first(row, listOf(re("""data-duration-ms\s*=\s*["'](\d+)["']"""))).toLongOrNull()
                ?: first(row, listOf(re("""data-duration\s*=\s*["'](\d+)["']"""))).toLongOrNull()?.times(1000)
            Track(
                provider = id,
                id = trackId,
                title = title,
                artists = rowArtists(row),
                albumName = first(row, ALBUM_NAME).ifBlank { null },
                albumId = first(row, ALBUM_ID).ifBlank { null },
                cover = cover(row),
                durationMs = ms,
                trackNumber = first(row, listOf(re("""<p[^>]*class=["'][^"']*\btrackIndex\b[^"']*["'][^>]*>[\s\S]*?<em[^>]*>(\d+)</em>"""))).toIntOrNull(),
                explicit = re("""adult_yn=["']Y["']""").containsMatchIn(row),
                webUrl = "$BASE/track/$trackId",
            )
        }.toList()
    }

    private fun hit(t: Track) = Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t)

    override suspend fun search(query: String, limit: Int): List<Hit> =
        parseRows(Scrape.html("$BASE/search/track?q=${Scrape.enc(query)}", BASE)).take(limit).map(::hit)

    /** The home rows read the charts the Mornye home feed shows. */
    override suspend fun homeTracks(query: String, limit: Int): List<Hit> {
        val paths = when (query) {
            "top hits" -> listOf("/chart/track/realtime/total", "/chart/track/day/total")
            "new releases" -> listOf("/newest/track/kpop", "/newest/track")
            "love songs" -> listOf("/genre/chart/kpop/ballad/total/day")
            "workout" -> listOf("/genre/chart/kpop/dance/total/day")
            else -> return search(query, limit)
        }
        for (path in paths) {
            val rows = runCatching { parseRows(Scrape.html(BASE + path, BASE)) }.getOrDefault(emptyList())
            if (rows.isNotEmpty()) return rows.take(limit).map(::hit)
        }
        return emptyList()
    }

    /** playerDuration(): album rows carry no running time; the web player's JSON does. */
    private fun playerDuration(trackId: String): Long? = runCatching {
        val res = Http.get("$BASE/player/track/$trackId", mapOf("User-Agent" to "Mozilla/5.0", "Accept" to "application/json"), 8000)
        val t = JSONObject(res.body).optJSONObject("track")
        if (t?.optString("track_id") == trackId) Scrape.clockMs(t.optString("len")) else null
    }.getOrNull()

    private fun infoCell(html: String, label: String): String =
        re("""<th[^>]*>\s*$label\s*</th>\s*<td[^>]*>([\s\S]*?)</td>""").find(html)?.groupValues?.get(1) ?: ""

    override suspend fun album(id: String): Album? {
        val html = Scrape.html("$BASE/album/$id", BASE)
        val name = Scrape.meta(html, "og:title").replace(Regex("""\s*-\s*벅스\s*$"""), "").ifBlank {
            first(html, listOf(re("""<header[^>]*class=["'][^"']*\bpgTitle\b[^"']*["'][^>]*>[\s\S]*?<h1[^>]*>([\s\S]*?)</h1>""")))
        }.ifBlank { return null }
        val artists = links(infoCell(html, "아티스트"), "artist")
        val cover = Scrape.meta(html, "og:image").ifBlank { null }?.let(::normalizeCover)
        val date = clean(infoCell(html, "발매일")).replace(".", "-")
        val type = clean(infoCell(html, "유형"))
        val table = re("""<table[^>]*class=["'][^"']*\btrackList\b[^"']*["'][^>]*>[\s\S]*?</table>""").find(html)?.value ?: ""
        val base = Album(
            provider = this.id, id = id, title = name, artists = artists, cover = cover, year = date.take(4).toIntOrNull(),
            albumType = when { type.contains("싱글") -> "single"; type.contains("EP") -> "ep"; else -> "album" },
            webUrl = "$BASE/album/$id",
        )
        val started = System.currentTimeMillis()
        val tracks = parseRows(table).mapIndexed { i, t ->
            val ms = t.durationMs ?: if (i < 50 && System.currentTimeMillis() - started < 10_000) playerDuration(t.id) else null
            t.copy(albumId = id, albumName = name, cover = t.cover ?: cover, trackNumber = t.trackNumber ?: (i + 1),
                discNumber = 1, durationMs = ms, year = base.year)
        }
        return base.copy(tracks = tracks, trackCount = tracks.size)
    }

    override suspend fun artist(id: String): Artist? {
        val html = Scrape.html("$BASE/artist/$id", BASE)
        val name = Scrape.meta(html, "og:title").replace(Regex("""\s*-\s*벅스\s*$"""), "").ifBlank { return null }
        val albums = re("""<figure[^>]*class=["'][^"']*\balbumInfo\b[^"']*["'][^>]*>[\s\S]*?</figure>""").findAll(html).mapNotNull { m ->
            val fig = m.value
            val albumId = first(fig, ALBUM_ID).ifBlank { return@mapNotNull null }
            val title = first(fig, listOf(re("""<div[^>]*class=["'][^"']*\balbumTitle\b[^"']*["'][^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>"""))).ifBlank { return@mapNotNull null }
            Album(this.id, albumId, title, links(fig, "artist").ifEmpty { listOf(name) }, cover(fig),
                year = first(fig, listOf(re("""<time[^>]*>([\s\S]*?)</time>"""))).take(4).toIntOrNull())
        }.distinctBy { it.id }.toList()
        val image = Scrape.meta(html, "og:image").ifBlank { null }?.let { Scrape.absolute(BASE, it) }
        return Artist(this.id, id, name, image, albums = albums, topTracks = parseRows(html), webUrl = "$BASE/artist/$id")
    }
}
