package com.watchuu.musicbox.providers

import com.watchuu.musicbox.core.Album
import com.watchuu.musicbox.core.Artist
import com.watchuu.musicbox.core.Hit
import com.watchuu.musicbox.core.Links
import com.watchuu.musicbox.core.MusicProvider
import com.watchuu.musicbox.core.Scrape
import com.watchuu.musicbox.core.Scrape.clean
import com.watchuu.musicbox.core.Scrape.first
import com.watchuu.musicbox.core.Scrape.re
import com.watchuu.musicbox.core.Track

/**
 * Genie Music (catalogue only), ported from Mornye-Extension sources/genie-music/index.js (2.0.7)
 *  - search   www.genie.co.kr/search/searchMain?query=…   table.list-wrap rows
 *  - album    /detail/albumInfo?axnm=<id>   div.album-detail-infos + table.list-wrap
 *  - artist   /detail/artistInfo?xxnm=<id>, albums from /detail/artistAlbum?xxnm=<id>
 *  - charts   /chart/top200?ditc=D&rtm=Y&pg=1, /newest/song, /chart/genre?ditc=D&genrecode=…
 */
object Genie : MusicProvider {
    override val id = "genie"
    override val label = "Genie (Korea)"
    override val canCatalogue = true
    override val canStream = false

    private const val BASE = "https://www.genie.co.kr"

    private val TRACK_ID = listOf(
        re("""href=["'][^"']*songInfo[^"']*[?&]xgnm=(\d+)"""), re("""data-song-no\s*=\s*["'](\d+)["']"""),
        re("""songId\s*[=:]\s*["']?(\d+)"""), re("""xgnm\s*[=:]\s*["']?(\d+)"""),
    )
    private val TRACK_NAME = listOf(
        re("""<a[^>]*class=["'][^"']*\btitle\b[^"']*["'][^>]*>([\s\S]*?)</a>"""),
        re("""<a[^>]*href=["'][^"']*songInfo[^"']*["'][^>]*>([\s\S]*?)</a>"""),
    )
    private val ARTIST = listOf(
        re("""<a[^>]*class=["'][^"']*artist[^"']*["'][^>]*>([\s\S]*?)</a>"""),
        re("""<span[^>]*class=["'][^"']*(?:artist|artistName)[^"']*["'][^>]*>([\s\S]*?)</span>"""),
    )
    private val ALBUM_ID = listOf(
        re("""href=["'][^"']*albumInfo[^"']*[?&]axnm=(\d+)"""), re("""fnViewAlbumLayer\s*\(\s*["']?(\d+)"""),
        re("""fnGoMore\s*\(\s*["']albumInfo["']\s*,\s*["']?(\d+)"""), re("""data-album-no\s*=\s*["'](\d+)["']"""),
        re("""[?&](?:axnm|albumId|albumNo|albnm)=(\d+)"""),
    )
    private val ALBUM_NAME = listOf(
        re("""<a[^>]*class=["'][^"']*\balbumtitle\b[^"']*["'][^>]*>([\s\S]*?)</a>"""),
        re("""<a[^>]*class=["'][^"']*\balbum\b[^"']*["'][^>]*>([\s\S]*?)</a>"""),
    )
    private val ARTIST_ID = listOf(
        re("""fnViewArtist\s*\(\s*["']?(\d+)"""), re("""artistInfo[^"']*[?&]xxnm=(\d+)"""),
    )

    private fun normalizeCover(url: String): String {
        var u = Scrape.absolute(BASE, url).replace(Regex("""\?[^#]*$"""), "")
        if (u.contains("image.genie.co.kr")) u = u.replace(Regex("""/dims/.*$"""), "").replace(Regex("""_\d+x\d+(\.\w+)$"""), "_600x600$1")
        return u
    }

    private fun cover(html: String): String? {
        val urls = re("""(?:data-original|data-src|data-lazy-src|src)=["']([^"']+)["']""").findAll(html)
            .map { it.groupValues[1].replace("&amp;", "&").trim() }
            .filter { it.isNotBlank() && !it.startsWith("data:image") && !Regex("blank|transparent|noimage|default", RegexOption.IGNORE_CASE).containsMatchIn(it) }
            .toList()
        val pick = urls.firstOrNull { it.contains("image.genie.co.kr") } ?: urls.firstOrNull() ?: return null
        return normalizeCover(pick)
    }

    private fun durationMs(row: String): Long? =
        re("""(?:재생시간|재생 시간|txt_8\.png)[\s\S]{0,200}?(\d{1,2}:\d{2}(?::\d{2})?)""").find(row)?.groupValues?.get(1)
            ?.split(":")?.fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) }?.times(1000)

    private fun parseRows(html: String): List<Track> {
        val seen = HashSet<String>()
        return Scrape.ROW.findAll(html).mapNotNull { m ->
            val row = m.value
            val trackId = first(row, TRACK_ID).ifBlank { return@mapNotNull null }
            val title = first(row, TRACK_NAME).ifBlank { return@mapNotNull null }
            val artist = first(row, ARTIST).ifBlank { return@mapNotNull null }
            if (!seen.add(trackId)) return@mapNotNull null
            Track(
                provider = id, id = trackId, title = title, artists = Scrape.artists(artist.replace(" & ", ", ")),
                albumName = first(row, ALBUM_NAME).ifBlank { null }, albumId = first(row, ALBUM_ID).ifBlank { null },
                cover = cover(row), durationMs = durationMs(row), webUrl = "$BASE/detail/songInfo?xgnm=$trackId",
            )
        }.toList()
    }

    private fun listTable(html: String): String =
        re("""<table[^>]*class=["'][^"']*\blist-wrap\b[^"']*["'][^>]*>[\s\S]*?</table>""").find(html)?.value ?: ""

    private fun hit(t: Track) = Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t)

    override suspend fun search(query: String, limit: Int): List<Hit> =
        parseRows(listTable(Scrape.html("$BASE/search/searchMain?query=${Scrape.enc(query)}", BASE))).take(limit).map(::hit)

    override suspend fun homeTracks(query: String, limit: Int): List<Hit> {
        val path = when (query) {
            "top hits" -> "/chart/top200?ditc=D&rtm=Y&pg=1"
            "new releases" -> "/newest/song"
            "love songs" -> "/chart/genre?ditc=D&genrecode=M0100"
            "workout" -> "/chart/genre?ditc=D&genrecode=E0000"
            else -> return search(query, limit)
        }
        return runCatching { parseRows(Scrape.html(BASE + path, BASE)) }.getOrDefault(emptyList()).take(limit).map(::hit)
    }

    /** mainInfo(): the page section between the info block and the song list. */
    private fun mainInfo(html: String, className: String): String {
        val start = re("""<div[^>]*class=["'][^"']*\b$className\b""").find(html)?.range?.first ?: return ""
        var end = html.indexOf("<!-- E. info-zone", start)
        if (end < 0) end = html.indexOf("class=\"song-list\"", start)
        return html.substring(start, if (end < 0) minOf(html.length, start + 18000) else end)
    }

    private fun infoValue(html: String, image: Int): String =
        first(html, listOf(re("""txt_$image\.png[^>]*>[\s\S]{0,150}?<span[^>]*class=["']value["'][^>]*>([\s\S]*?)</span>""")))

    private fun detailName(html: String) = first(html, listOf(re("""<h2[^>]*class=["'][^"']*\bname\b[^"']*["'][^>]*>([\s\S]*?)</h2>""")))

    override suspend fun track(id: String): Track? {
        val main = mainInfo(Scrape.html("$BASE/detail/songInfo?xgnm=$id", BASE), "song-main-infos")
        val name = detailName(main).ifBlank { return null }
        return Track(this.id, id, name, Scrape.artists(infoValue(main, 5)), infoValue(main, 6).ifBlank { null },
            first(main, ALBUM_ID).ifBlank { null }, cover(main), durationMs(main), webUrl = "$BASE/detail/songInfo?xgnm=$id")
    }

    override suspend fun album(id: String): Album? {
        val html = Scrape.html("$BASE/detail/albumInfo?axnm=$id", BASE)
        val main = mainInfo(html, "album-detail-infos")
        val name = detailName(main).ifBlank { return null }
        val cover = cover(main)
        val date = infoValue(main, 12).replace(".", "-")
        val artists = Scrape.artists(infoValue(main, 5))
        val tracks = parseRows(listTable(html)).filter { it.albumId == null || it.albumId == id }
            .mapIndexed { i, t -> t.copy(albumId = id, albumName = name, cover = cover ?: t.cover, trackNumber = i + 1, year = date.take(4).toIntOrNull()) }
        return Album(this.id, id, name, artists, cover, date.take(4).toIntOrNull(), tracks.size, "album", tracks = tracks,
            webUrl = "$BASE/detail/albumInfo?axnm=$id")
    }

    override suspend fun artist(id: String): Artist? {
        val page = Scrape.html("$BASE/detail/artistInfo?xxnm=$id", BASE)
        val main = mainInfo(page, "artist-main-infos")
        val name = detailName(main).ifBlank { return null }
        val albumsHtml = runCatching { Scrape.html("$BASE/detail/artistAlbum?xxnm=$id", BASE) }.getOrDefault("")
        val albums = re("""<li[^>]*class=["'][^"']*\blist-album\b[^"']*["'][^>]*>[\s\S]*?</dl>""").findAll(albumsHtml).mapNotNull { m ->
            val row = m.value
            val albumId = first(row, ALBUM_ID).ifBlank { return@mapNotNull null }
            val title = first(row, listOf(re("""<dt[^>]*>[\s\S]*?<a[^>]*>([\s\S]*?)</a>"""))).ifBlank { return@mapNotNull null }
            Album(this.id, albumId, title, listOf(name), cover(row),
                first(row, listOf(re("""<dd[^>]*class=["']desc["'][^>]*>\s*(\d{4})"""))).toIntOrNull(),
                albumType = if (row.contains("싱글/EP")) "single" else "album")
        }.distinctBy { it.id }.toList()
        return Artist(this.id, id, name, cover(main), albums, parseRows(listTable(page)), "$BASE/detail/artistInfo?xxnm=$id")
    }
}
