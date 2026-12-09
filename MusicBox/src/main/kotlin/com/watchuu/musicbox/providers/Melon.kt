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
import com.watchuu.musicbox.core.objects
import org.json.JSONObject

/**
 * Melon (catalogue only), ported from Mornye-Extension sources/melon-music/index.js (2.0.7)
 *  - search   www.melon.com/search/song/index.htm?q=…  (rows have no artwork; the mobile web
 *             list m.app.melon.com/search/mobile4web/searchsong_list.htm supplies album images)
 *  - album    /album/detail.htm?albumId=<id>  div.service_list_song rows; running times and
 *             disc numbers from m2.melon.com/m6/v1/album/song/list.json
 *  - artist   /artist/timeline.htm, /artist/song.htm?orderBy=POPULAR_SONG_LIST, /artist/album.htm
 *  - charts   /chart/index.htm (TOP 100), /new/index.htm, /genre/song_list.htm?gnrCode=…
 */
object Melon : MusicProvider {
    override val id = "melon"
    override val label = "Melon (Korea)"
    override val canCatalogue = true
    override val canStream = false

    private const val BASE = "https://www.melon.com"
    private const val MOBILE_API = "https://m2.melon.com/m6/v1"
    private const val MOBILE_WEB = "https://m.app.melon.com"
    private const val MOBILE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"

    private val TRACK_ID = listOf(re("""data-song-no\s*=\s*["'](\d+)["']"""), re("""goSongDetail\(\s*["']?(\d+)"""), re("""playSong\(\s*["']?\d+["']?\s*,\s*["']?(\d+)"""))
    private val TRACK_NAME = listOf(
        re("""<a\b[^>]*href=["'][^>]*playSong\([^>]*>([\s\S]*?)</a>"""),
        re("""<div\b[^>]*class=["'][^"']*\bwrap_song_info\b[^"']*["'][^>]*>[\s\S]*?<span\b[^>]*class=["']disabled["'][^>]*>([\s\S]*?)</span>"""),
    )
    private val ALBUM_ID = listOf(
        re("""data-album-id\s*=\s*["'](\d+)["']"""), re("""albumId=(\d+)"""), re("""goAlbumDetail\((?:\s*["']?)(\d+)"""),
    )
    private val ARTIST_LINK = re("""<a\b[^>]*href=["'][^>]*(?:goArtistDetail\(\s*["']?|/artist/(?:detail|timeline)\.htm\?artistId=)(\d+)[^>]*>([\s\S]*?)</a>""")
    private val ALBUM_LINK = re("""<a\b[^>]*href=["'][^>]*(?:goAlbumDetail\(|/album/detail\.htm\?albumId=)[^>]*>([\s\S]*?)</a>""")
    private val COVER = listOf(
        re("""<a[^>]*class=["'][^"']*thumbnail[^"']*["'][^>]*>[\s\S]*?<img[^>]*src=["']([^"']+)["']"""),
        re("""<img[^>]*data-original=["']([^"']+)["']"""), re("""<img[^>]*src=["']([^"']+)["']"""),
    )

    private fun artists(html: String): Pair<List<String>, String?> {
        val found = ARTIST_LINK.findAll(html).map { it.groupValues[1] to clean(it.groupValues[2]) }.filter { it.second.isNotBlank() }
            .distinctBy { it.first }.toList()
        return found.map { it.second } to found.firstOrNull()?.first
    }

    private fun normalizeCover(url: String): String =
        Scrape.absolute(BASE, url).replace(Regex("^http:"), "https:").replace(Regex("""\?[^#]*$"""), "").replace(Regex("""/melon/resize/.*$"""), "")

    private fun cover(html: String): String? {
        for (p in COVER) {
            val raw = p.find(html)?.groupValues?.get(1)?.replace("&amp;", "&")?.split(",")?.first()?.trim()?.split(" ")?.first() ?: continue
            if (raw.isBlank() || raw.startsWith("data:image") || raw.contains("blank.gif") || raw.contains("transparent")) continue
            return normalizeCover(raw)
        }
        return null
    }

    private fun parseRows(html: String): List<Track> {
        val seen = HashSet<String>()
        return Scrape.ROW.findAll(html).mapNotNull { m ->
            val row = m.value
            val trackId = first(row, TRACK_ID).ifBlank { return@mapNotNull null }
            val title = first(row, TRACK_NAME).ifBlank { return@mapNotNull null }
            val names = artists(row).first.ifEmpty { return@mapNotNull null }
            if (!seen.add(trackId)) return@mapNotNull null
            val albumName = ALBUM_LINK.findAll(row).map { clean(it.groupValues[1]) }.firstOrNull { it.isNotBlank() }
            Track(
                provider = id, id = trackId, title = title, artists = names, albumName = albumName,
                albumId = first(row, ALBUM_ID).ifBlank { null }, cover = cover(row),
                webUrl = "$BASE/song/detail.htm?songId=$trackId",
            )
        }.toList()
    }

    /** fillSearchCovers(): the mobile web song list carries each song's album image. */
    private fun withCovers(tracks: List<Track>, query: String): List<Track> {
        if (tracks.all { it.cover != null }) return tracks
        val res = runCatching {
            Http.get(
                "$MOBILE_WEB/search/mobile4web/searchsong_list.htm?keyword=${Scrape.enc(query)}&startIndex=1&pageSize=${tracks.size}",
                mapOf("User-Agent" to MOBILE_UA, "Accept" to "text/html,application/xhtml+xml")
            )
        }.getOrNull()?.takeIf { it.ok } ?: return tracks
        val bySong = HashMap<String, String>()
        val byAlbum = HashMap<String, String>()
        re("""<li\b[^>]*\bd-songId=["']\d+["'][^>]*>""").findAll(res.body).forEach { m ->
            val tag = m.value
            val img = first(tag, listOf(re("""\bd-albumImage=["']([^"']+)["']"""))).ifBlank { return@forEach }.let(::normalizeCover)
            first(tag, listOf(re("""\bd-songId=["'](\d+)["']"""))).takeIf { it.isNotBlank() }?.let { bySong[it] = img }
            first(tag, listOf(re("""\bd-albumId=["'](\d+)["']"""))).takeIf { it.isNotBlank() }?.let { byAlbum[it] = img }
        }
        return tracks.map { t -> if (t.cover != null) t else t.copy(cover = bySong[t.id] ?: t.albumId?.let { byAlbum[it] }) }
    }

    private fun hit(t: Track) = Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t)

    override suspend fun search(query: String, limit: Int): List<Hit> {
        val rows = parseRows(Scrape.html("$BASE/search/song/index.htm?q=${Scrape.enc(query)}", BASE)).take(limit)
        return withCovers(rows, query).map(::hit)
    }

    override suspend fun homeTracks(query: String, limit: Int): List<Hit> {
        val path = when (query) {
            "top hits" -> "/chart/index.htm"
            "new releases" -> "/new/index.htm"
            "love songs" -> "/genre/song_list.htm?gnrCode=GN0400"
            "workout" -> "/genre/song_list.htm?gnrCode=GN0200"
            else -> return search(query, limit)
        }
        return runCatching { parseRows(Scrape.html(BASE + path, BASE)) }.getOrDefault(emptyList()).take(limit).map(::hit)
    }

    /** elementContent(): the inner HTML of the first element with that class, nesting aware. */
    private fun element(html: String, tag: String, className: String): String {
        val open = re("""<$tag\b[^>]*class=["'][^"']*\b$className\b[^"']*["'][^>]*>""").find(html) ?: return ""
        val start = open.range.last + 1
        var depth = 1
        for (m in re("""</?$tag\b[^>]*>""").findAll(html, start)) {
            depth += if (m.value.startsWith("</")) -1 else 1
            if (depth == 0) return html.substring(start, m.range.first)
        }
        return ""
    }

    /** albumSongs(): running time, disc and track number from the mobile app's JSON. */
    private fun albumSongs(albumId: String): Map<String, Triple<Int, Int, Long>> = runCatching {
        val res = Http.get("$MOBILE_API/album/song/list.json?albumId=$albumId", mapOf("User-Agent" to "Mozilla/5.0", "Accept" to "application/json"), 10000)
        val response = JSONObject(res.body).optJSONObject("response") ?: return emptyMap()
        if (response.optString("RESULTCODE") != "0") return emptyMap()
        val out = HashMap<String, Triple<Int, Int, Long>>()
        response.optJSONArray("CDLIST")?.objects()?.forEach { cd ->
            cd.optJSONArray("SONGLIST")?.objects()?.forEach { s ->
                out[s.optString("SONGID")] = Triple(cd.optInt("CDNO", 1), s.optInt("TRACKNO", 0), s.optLong("PLAYTIME", 0L) * 1000)
            }
        }
        out
    }.getOrDefault(emptyMap())

    override suspend fun album(id: String): Album? {
        val html = Scrape.html("$BASE/album/detail.htm?albumId=$id", BASE)
        val info = element(html, "div", "section_info")
        val name = clean(element(info, "div", "song_name").replace(re("""<(?:strong|span)\b[^>]*class=["'][^"']*\bnone\b[^"']*["'][^>]*>[\s\S]*?</(?:strong|span)>"""), ""))
            .ifBlank { Scrape.meta(html, "og:title") }.ifBlank { return null }
        val artistNames = artists(element(info, "div", "artist")).first
        val cover = Scrape.meta(html, "og:image").ifBlank { null }?.let(::normalizeCover)
        val date = first(info, listOf(re("""<dt\b[^>]*>\s*발매일\s*</dt>\s*<dd\b[^>]*>([\s\S]*?)</dd>"""))).replace(".", "-")
        val label = first(info, listOf(re("""<dt\b[^>]*>\s*발매사\s*</dt>\s*<dd\b[^>]*>([\s\S]*?)</dd>"""))).ifBlank { null }
        val songs = albumSongs(id)
        val tracks = parseRows(element(html, "div", "service_list_song")).mapIndexed { i, t ->
            val s = songs[t.id]
            t.copy(albumId = id, albumName = name, cover = cover ?: t.cover, discNumber = s?.first ?: 1,
                trackNumber = s?.second?.takeIf { it > 0 } ?: (i + 1), durationMs = s?.third?.takeIf { it > 0 },
                year = date.take(4).toIntOrNull())
        }
        return Album(this.id, id, name, artistNames, cover, date.take(4).toIntOrNull(), tracks.size, "album", label, tracks,
            "$BASE/album/detail.htm?albumId=$id")
    }

    override suspend fun artist(id: String): Artist? {
        val page = Scrape.html("$BASE/artist/timeline.htm?artistId=$id", BASE)
        val name = Scrape.meta(page, "og:title").ifBlank { return null }
        val songs = runCatching { parseRows(Scrape.html("$BASE/artist/song.htm?artistId=$id&orderBy=POPULAR_SONG_LIST", BASE)).take(50) }
            .getOrDefault(emptyList())
        val albumHtml = runCatching { Scrape.html("$BASE/artist/album.htm?artistId=$id", BASE) }.getOrDefault("")
        val albums = re("""<li\b[^>]*class=["'][^"']*\balbum11_li\b[^"']*["'][^>]*>[\s\S]*?</li>""").findAll(albumHtml).mapNotNull { m ->
            val item = m.value
            val albumId = first(item, ALBUM_ID).ifBlank { return@mapNotNull null }
            val title = first(item, listOf(re("""<a\b[^>]*goAlbumDetail\([^>]*class=["'][^"']*\bellipsis\b[^"']*["'][^>]*>([\s\S]*?)</a>"""))).ifBlank { return@mapNotNull null }
            Album(this.id, albumId, title, listOf(name), cover(item),
                first(item, listOf(re("""<span\b[^>]*class=["']cnt_view["'][^>]*>([\s\S]*?)</span>"""))).take(4).toIntOrNull())
        }.distinctBy { it.id }.toList()
        val covers = albums.associate { it.id to it.cover }
        val top = withCovers(songs.map { s -> if (s.cover == null) s.copy(cover = s.albumId?.let { covers[it] }) else s }, name)
        return Artist(this.id, id, name, Scrape.meta(page, "og:image").ifBlank { null }?.let(::normalizeCover), albums, top,
            "$BASE/artist/timeline.htm?artistId=$id")
    }
}
