package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Album
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Hit
import com.watchuu.tgmusic.core.Http
import com.watchuu.tgmusic.core.Links
import com.watchuu.tgmusic.core.MusicProvider
import com.watchuu.tgmusic.core.Track
import com.watchuu.tgmusic.core.array
import com.watchuu.tgmusic.core.jsonOrNull
import com.watchuu.tgmusic.core.objects
import com.watchuu.tgmusic.core.optIntOrNull
import com.watchuu.tgmusic.core.optLongOrNull
import com.watchuu.tgmusic.core.optStringOrNull
import org.json.JSONObject

/**
 * Apple Music catalogue through the public iTunes Search API (no account, no key).
 *
 * Its job here is the song link: many Telegram music bots take an Apple Music link such as
 * https://music.apple.com/in/song/attention/1293229677 and answer with the audio file, so the web
 * address handed to the bot is built in exactly that form.
 */
object AppleMusic : MusicProvider {
    override val id = "apple"
    override val label = "Apple Music"
    override val canCatalogue = true
    override val canStream = false

    private const val API = "https://itunes.apple.com"
    private const val COUNTRY = "in"

    private fun get(path: String): JSONObject? {
        var last = ""
        for (attempt in 1..2) {
            try {
                val res = Http.get("$API$path", mapOf("Accept" to "application/json"))
                if (res.ok) {
                    jsonOrNull(res.body)?.let { return it }
                    last = "not JSON: ${res.body.take(80)}"
                } else {
                    last = "HTTP ${res.code}"
                }
            } catch (e: Throwable) {
                last = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        Diag.log("apple", "$path failed ($last)")
        throw java.io.IOException("Apple Music catalogue unreachable ($last)")
    }

    private fun slug(text: String): String {
        val s = text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        return s.ifEmpty { "song" }
    }

    private fun countryOf(url: String?): String =
        url?.let { Regex("music\\.apple\\.com/([a-z]{2})/").find(it)?.groupValues?.get(1) } ?: COUNTRY

    private fun art(item: JSONObject): String? =
        item.optStringOrNull("artworkUrl100")?.replace(Regex("/\\d+x\\d+bb\\."), "/600x600bb.")

    private fun trackOf(item: JSONObject): Track? {
        val trackId = item.optLongOrNull("trackId")?.toString() ?: return null
        val title = item.optStringOrNull("trackName") ?: return null
        val cc = countryOf(item.optStringOrNull("trackViewUrl"))
        return Track(
            provider = id,
            id = trackId,
            title = title,
            artists = listOfNotNull(item.optStringOrNull("artistName")),
            albumName = item.optStringOrNull("collectionName"),
            albumId = item.optLongOrNull("collectionId")?.toString(),
            cover = art(item),
            durationMs = item.optLongOrNull("trackTimeMillis")?.takeIf { it > 0 },
            isrc = null,
            trackNumber = item.optIntOrNull("trackNumber"),
            discNumber = item.optIntOrNull("discNumber"),
            year = item.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull(),
            explicit = item.optStringOrNull("trackExplicitness") == "explicit",
            webUrl = "https://music.apple.com/$cc/song/${slug(title)}/$trackId",
        )
    }

    private fun albumOf(item: JSONObject, tracks: List<Track> = emptyList()): Album? {
        val albumId = item.optLongOrNull("collectionId")?.toString() ?: return null
        return Album(
            provider = id,
            id = albumId,
            title = item.optStringOrNull("collectionName") ?: "",
            artists = listOfNotNull(item.optStringOrNull("artistName")),
            cover = art(item),
            year = item.optStringOrNull("releaseDate")?.take(4)?.toIntOrNull(),
            trackCount = item.optIntOrNull("trackCount"),
            albumType = null,
            label = null,
            tracks = tracks,
            webUrl = item.optStringOrNull("collectionViewUrl"),
        )
    }

    override suspend fun search(query: String, limit: Int): List<Hit> {
        val out = ArrayList<Hit>()
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        get("/search?term=$q&media=music&entity=song&country=$COUNTRY&limit=$limit")
            ?.array("results")?.objects()?.forEach { item ->
                trackOf(item)?.let { t ->
                    out.add(Hit(Hit.Kind.TRACK, t.title, t.artistLine, t.cover, Links.track(id, t.id), track = t))
                }
            }
        get("/search?term=$q&media=music&entity=album&country=$COUNTRY&limit=10")
            ?.array("results")?.objects()?.forEach { item ->
                albumOf(item)?.let { a ->
                    out.add(Hit(Hit.Kind.ALBUM, a.title, a.artists.joinToString(", "), a.cover, Links.album(id, a.id), album = a))
                }
            }
        return out
    }

    override suspend fun track(id: String): Track? {
        val found = try {
            get("/lookup?id=$id&country=$COUNTRY&entity=song")?.array("results")?.objects()?.firstNotNullOfOrNull { trackOf(it) }
        } catch (e: Throwable) {
            Diag.log("apple", "lookup $id failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (found != null) return found
        // Apple's links work with any name in the middle, so the id alone is enough to send to a bot.
        Diag.log("apple", "lookup $id found nothing; using the id alone")
        return Track(
            provider = this.id,
            id = id,
            title = "Apple Music song $id",
            artists = emptyList(),
            webUrl = "https://music.apple.com/$COUNTRY/song/song/$id",
        )
    }

    override suspend fun album(id: String): Album? {
        val rows = get("/lookup?id=$id&entity=song&country=$COUNTRY")?.array("results")?.objects()?.toList() ?: return null
        val head = rows.firstOrNull { it.optStringOrNull("wrapperType") == "collection" } ?: return null
        val tracks = rows.filter { it.optStringOrNull("wrapperType") == "track" }.mapNotNull { trackOf(it) }
        return albumOf(head, tracks)
    }
}
