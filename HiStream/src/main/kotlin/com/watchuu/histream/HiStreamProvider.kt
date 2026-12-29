package com.watchuu.histream

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/**
 * HiStream (histream.dpdns.org).
 *
 *  - catalogue: /api/tmdb?action=trending|now_playing|top_rated|discover_movies|discover_tv|search|
 *    movie_detail|tv_detail|tv_season
 *  - its own players: /api/media/cinejoy/stream (four servers by name) and
 *    /api/media/direct/stream?provider=movy|imovies|moanatv. Both answer {ok, playlist, headers:{ref,org}}.
 *    What refuses us directly is played through the site's relay, as its own player does.
 *  - the other servers in its list are player pages of other sites, watched by [PagePlayer]
 *  - anime: /api/anime/embed/{key} forwards to the right page of an anime player
 *  - a title's address is /watch/{name}.{base64 of "movie:ID" or "tv:ID"}
 */
class HiStreamProvider : Catalog() {
    override var mainUrl = "https://histream.dpdns.org"
    override var name = "HiStream"
    override var lang = "en"

    override val mainPage = mainPageOf(
        "trending&type=all" to "Trending",
        "now_playing" to "Now Playing",
        "trending&type=movie" to "Trending Movies",
        "trending&type=tv" to "Trending TV Shows",
        "discover_movies&with_watch_providers=8&watch_region=US&sort_by=popularity.desc" to "Netflix",
        "discover_movies&with_watch_providers=9&watch_region=US&sort_by=popularity.desc" to "Prime Video",
        "discover_movies&with_watch_providers=337&watch_region=US&sort_by=popularity.desc" to "Disney+",
        "discover_tv&with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Anime",
        "discover_movies&with_original_language=hi&sort_by=popularity.desc" to "Hindi Movies",
        "discover_movies&with_genres=878&sort_by=popularity.desc&vote_count.gte=200" to "Sci-Fi",
        "top_rated&type=movie" to "Top Rated Movies",
        "top_rated&type=tv" to "Top Rated TV Shows",
    )

    private val asked get() = mapOf("User-Agent" to PagePlayer.UA, "Referer" to "$mainUrl/", "Accept" to "application/json")
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private suspend fun ask(path: String) = JSONObject(app.get("$mainUrl$path", headers = asked, timeout = 40L).text)

    override suspend fun row(data: String, page: Int) = ask("/api/tmdb?action=$data&page=$page")
    override suspend fun find(query: String, page: Int) = ask("/api/tmdb?action=search&q=${enc(query)}&page=$page")
    override suspend fun details(tv: Boolean, id: Int) = ask("/api/tmdb?action=${if (tv) "tv" else "movie"}_detail&id=$id")
    override suspend fun season(id: Int, number: Int) = ask("/api/tmdb?action=tv_season&tvId=$id&season=$number")

    override fun address(tv: Boolean, id: Int, title: String): String {
        val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "title" }
        val code = Base64.encodeToString("${if (tv) "tv" else "movie"}:$id".toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return "$mainUrl/watch/$slug.$code"
    }

    override fun identify(url: String): Pair<Boolean, Int>? {
        val code = url.substringAfter("/watch/", "").substringBefore('?').substringAfterLast('.')
        val text = runCatching { String(Base64.decode(code, Base64.URL_SAFE)) }.getOrDefault("")
        val m = Regex("^(movie|tv):(\\d+)").find(text) ?: return null
        return (m.groupValues[1] == "tv") to m.groupValues[2].toInt()
    }

    // ---------------------------------------------------------------------- servers

    private class Page(val name: String, val movie: String, val tv: String)

    /** {i} title, {s} season, {e} episode */
    private val pages = listOf(
        Page("CineSrc", "https://cinesrc.st/embed/movie/{i}", "https://cinesrc.st/embed/tv/{i}?s={s}&e={e}"),
        Page("VidFast", "https://vidfast.pro/movie/{i}?autoPlay=true", "https://vidfast.pro/tv/{i}/{s}/{e}?autoPlay=true"),
        Page("VidNest", "https://vidnest.fun/movie/{i}", "https://vidnest.fun/tv/{i}/{s}/{e}"),
        Page("Vidy", "https://www.vidy.st/movie/{i}?autoplay=true", "https://www.vidy.st/tv/{i}/{s}/{e}?autoplay=true"),
        Page("Cinezo", "https://player.cinezo.live/embed/movie/{i}", "https://player.cinezo.live/embed/tv/{i}/{s}/{e}"),
        Page("VidCore", "https://www.vidcore.org/embed/movie/{i}", "https://www.vidcore.org/embed/tv/{i}/{s}/{e}"),
        Page("VidRock", "https://vidrock.net/embed/movie/{i}", "https://vidrock.net/embed/tv/{i}/{s}/{e}"),
        Page("Atlantic", "https://atlantic.st/embed/movie/{i}?autoplay=true", "https://atlantic.st/embed/tv/{i}/{s}/{e}?autoplay=true"),
        Page("VidRift", "https://embed.vidrift.net/embed/movie/{i}", "https://embed.vidrift.net/embed/tv/{i}/{s}/{e}"),
        Page("Bingr", "https://bingr.st/watch/movie/{i}", "https://bingr.st/watch/tv/{i}/{s}/{e}"),
        Page("4Movie", "https://4movie.in/movie/{i}?play=1", "https://4movie.in/tv/{i}?s={s}&e={e}&play=1"),
        Page("Vumeto", "https://player.vumeto.live/embed/movie/{i}?autoplay=1", "https://player.vumeto.live/embed/tv/{i}/{s}/{e}?autoplay=1"),
        Page("VidCine", "https://player.vidcine.net/embed/movie/{i}", "https://player.vidcine.net/embed/tv/{i}/{s}/{e}"),
        Page("VidUP", "https://vidup.to/movie/{i}?autoPlay=true", "https://vidup.to/tv/{i}/{s}/{e}?autoPlay=true"),
        Page("XPASS", "https://play.xpass.top/e/movie/{i}", "https://play.xpass.top/e/tv/{i}/{s}/{e}"),
        Page("Videasy", "https://videasy.xyz/embed/movie/{i}?autoplay=true", "https://videasy.xyz/embed/tv/{i}/{s}/{e}?autoplay=true"),
        Page("VidNext", "https://vidnest.pro/movie/{i}", "https://vidnest.pro/tv/{i}/{s}/{e}"),
        Page("Vidora", "https://vidora.ac/movie/{i}", "https://vidora.ac/tv/{i}/{s}/{e}"),
        Page("Cinetaro", "https://cinextream.cc/api/embed/movie/{i}?noads=0&autoPlay=1", "https://cinextream.cc/api/embed/tv/{i}/{s}/{e}?noads=0&autoPlay=1"),
        Page("CineVU", "https://embed.cinevu.icu/embed/movie/{i}", "https://embed.cinevu.icu/embed/tv/{i}/{s}/{e}"),
        Page("FlixHeaven", "https://flixheaven.com/watch?type=movie&tmdb={i}", "https://flixheaven.com/watch?type=tv&tmdb={i}&s={s}&e={e}"),
        Page("StreamlyFun", "https://streamlyfun.nl/?watch={i}&type=movie", "https://streamlyfun.nl/?watch={i}&type=tv&s={s}&e={e}"),
        Page("Kaizoku", "https://kaizoku.site/watch/movie/{i}", "https://kaizoku.site/watch/show/{i}?s={s}&ep={e}"),
        Page("Cyneva", "https://cyneva.space/watch/movie/{i}", "https://cyneva.space/watch/tv/{i}/{s}/{e}"),
        Page("VidSrc", "https://vidsrc.su/embed/movie/{i}", "https://vidsrc.su/embed/tv/{i}/{s}/{e}"),
        Page("VidZee", "https://player.vidzee.wtf/embed/movie/{i}", "https://player.vidzee.wtf/embed/tv/{i}/{s}/{e}"),
        Page("Youplex", "https://youplex.site/embed/movie/{i}", "https://youplex.site/embed/tv/{i}/{s}/{e}"),
        Page("2Embed", "https://www.2embed.cc/embed/{i}", "https://www.2embed.cc/embedtv/{i}&s={s}&e={e}"),
        Page("Viduki", "https://www.viduki.net/1/movie/{i}", "https://www.viduki.net/1/tv/{i}/{s}/{e}"),
        Page("VidLux", "https://vidlux.xyz/embed/movie/{i}", "https://vidlux.xyz/embed/tv/{i}/{s}/{e}"),
        Page("GoodStream", "https://histream.dpdns.org/api/media/goodstream?{q}", "https://histream.dpdns.org/api/media/goodstream?{q}"),
    )

    private val animePages = listOf(
        "animeembed" to "AnimeEmbed", "anixo" to "Anixo", "xxiku" to "XXIKU", "aniembed" to "AniEmbed", "vidhawk" to "VidHawk",
        "aniflow" to "AniFlow", "megaplay" to "MegaPlay", "babastream" to "BabaStream", "animetvplus" to "animeTVplus",
    )

    /** every server with a page to open for its human check */
    fun checks(): List<Pair<String, String>> = pages.map { it.name to it.movie.replace("{i}", "27205").replace("{q}", "type=movie&id=27205&title=Inception&year=2010") }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean = com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, 1080, ahead = !isCasting, probe = false) { links(data, subtitleCallback, it) }

    private suspend fun links(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val w = Wanted.of(data) ?: return false
        val query = buildString {
            append("type=${w.type}&id=${w.id}")
            if (w.tv) append("&season=${w.season}&episode=${w.episode}")
            append("&title=${enc(w.title)}")
            if (w.year.isNotBlank()) append("&year=${w.year}")
        }
        val total = AtomicInteger(0)
        val playlists = ConcurrentHashMap.newKeySet<String>()
        val subtitles = ConcurrentHashMap.newKeySet<String>()

        suspend fun subtitle(language: String, url: String) {
            if (url.startsWith("http") && subtitles.add(url)) subtitleCallback(newSubtitleFile(language, url))
        }

        /** one of the site's own players */
        suspend fun own(label: String, path: String, relay: String): JSONObject? {
            val o = ask(path)
            val list = o.words("playlist")
            if (!list.startsWith("http")) {
                Log.d(name, "$label: ${o.toString().take(120)}")
                return o
            }
            o.optJSONArray("subtitles").items().forEach {
                subtitle(it.words("label", "language", "lang").ifBlank { "Unknown" }, it.words("url"))
            }
            val shown = o.words("server").let { if (it.isEmpty()) label else "Cinejoy $it" }
            if (!playlists.add(list.substringBefore('?'))) return o
            val h = o.optJSONObject("headers")
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = PagePlayer.UA
            headers["Referer"] = h?.words("ref").orEmpty().ifBlank { "$mainUrl/" }
            h?.words("org")?.takeIf { it.isNotEmpty() }?.let { headers["Origin"] = it }
            val height = Regex("/(\\d{3,4})p?/").find(list)?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            var n = PagePlayer.offer(name, shown, list, headers, callback, height)
            if (n == 0) {
                var via = "$mainUrl$relay?url=${enc(list)}"
                o.words("provider").takeIf { it.isNotEmpty() }?.let { via += "&provider=$it" }
                h?.words("ref")?.takeIf { it.isNotEmpty() }?.let { via += "&ref=${enc(it)}" }
                h?.words("org")?.takeIf { it.isNotEmpty() }?.let { via += "&org=${enc(it)}" }
                n = PagePlayer.offer(name, shown, via, mapOf("User-Agent" to PagePlayer.UA, "Referer" to "$mainUrl/"), callback, height)
            }
            Log.d(name, "OWN $shown: $n links")
            total.addAndGet(n)
            return o
        }

        suspend fun safely(what: String, block: suspend () -> Unit) = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(name, "$what: $e")
            Unit
        }

        PagePlayer.search({ total.get() }) {
            launch {
                safely("Cinejoy") {
                    val first = own("Cinejoy", "/api/media/cinejoy/stream?$query", "/api/media/cinejoy/hls")
                    val used = first?.words("server").orEmpty()
                    val others = first?.optJSONArray("servers").items().map { it.words("name") }.filter { it.isNotEmpty() && it != used }
                    coroutineScope {
                        others.forEach { s ->
                            launch { safely(s) { own("Cinejoy $s", "/api/media/cinejoy/stream?$query&server=${enc(s)}", "/api/media/cinejoy/hls") } }
                        }
                    }
                }
            }
            listOf("movy" to "Movy", "imovies" to "iMovies", "moanatv" to "MoanaTV").forEach { (key, label) ->
                launch { safely(label) { own(label, "/api/media/direct/stream?provider=$key&$query", "/api/media/direct/hls") } }
            }
            launch {
                safely("subtitles") {
                    ask("/api/media/cinejoy/subtitles?$query").optJSONArray("languages").items().take(40).forEach { l ->
                        val code = l.words("code")
                        l.optJSONArray("tracks").items().take(if (code == "en") 3 else 1).forEach { subtitle(l.words("name").ifBlank { code }, it.words("url")) }
                    }
                }
            }

            val gate = Semaphore(6)
            if (w.anime) animePages.forEach { (key, label) ->
                launch {
                    safely(label) {
                        val to = app.get("$mainUrl/api/anime/embed/$key?$query", headers = asked, allowRedirects = false, timeout = 20L)
                            .headers["location"]
                        if (to != null) gate.withPermit { total.addAndGet(PagePlayer.play(name, label, to, "$mainUrl/", 18_000L, callback)) }
                    }
                }
            }
            pages.forEach { p ->
                launch {
                    safely(p.name) {
                        gate.withPermit {
                            val url = (if (w.tv) p.tv else p.movie).replace("{i}", "${w.id}").replace("{s}", "${w.season}")
                                .replace("{e}", "${w.episode}").replace("{q}", query)
                            total.addAndGet(PagePlayer.play(name, p.name, url, "$mainUrl/", 18_000L, callback))
                        }
                    }
                }
            }
        }
        Log.d(name, "loadLinks: ${total.get()} links")
        return total.get() > 0
    }
}
