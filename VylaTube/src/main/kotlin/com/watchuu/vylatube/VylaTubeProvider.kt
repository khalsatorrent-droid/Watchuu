package com.watchuu.vylatube

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/**
 * VylaTube (yt.vyla.cc). The site is one script: the catalogue is TMDB, asked with the key in that
 * script, and every server in its list is the player page of another site, watched by [PagePlayer].
 * A title's address is /watch/movie/ID or /watch/tv/ID/SEASON/EPISODE.
 */
class VylaTubeProvider : Catalog() {
    override var mainUrl = "https://yt.vyla.cc"
    override var name = "VylaTube"
    override var lang = "en"

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular TV Shows",
        "/movie/now_playing" to "Now Playing",
        "/movie/upcoming" to "Upcoming",
        "/discover/movie?with_original_language=hi&sort_by=popularity.desc" to "Hindi Movies",
        "/discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Anime",
        "/discover/movie?with_genres=28&sort_by=popularity.desc" to "Action Movies",
        "/discover/movie?with_genres=35&sort_by=popularity.desc" to "Comedy Movies",
        "/discover/movie?with_genres=27&sort_by=popularity.desc" to "Horror Movies",
        "/movie/top_rated" to "Top Rated Movies",
    )

    /** Some networks block TMDB's usual address; its second one gives the same answers. */
    private suspend fun tmdb(path: String): JSONObject {
        var problem: Exception? = null
        for (host in listOf("https://api.themoviedb.org/3", "https://api.tmdb.org/3")) {
            try {
                val o = JSONObject(app.get("$host$path${if ('?' in path) "&" else "?"}api_key=$KEY&language=en-US", timeout = 15L).text)
                if (!o.has("status_code")) return o
                problem = ErrorLoadingException("TMDB: ${o.optString("status_message")}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e
            }
        }
        throw problem ?: ErrorLoadingException("TMDB does not answer")
    }

    override suspend fun row(data: String, page: Int) = tmdb("$data${if ('?' in data) "&" else "?"}page=$page")
    override suspend fun find(query: String, page: Int) = tmdb("/search/multi?query=${URLEncoder.encode(query, "UTF-8")}&page=$page")
    override suspend fun details(tv: Boolean, id: Int) =
        tmdb("/${if (tv) "tv" else "movie"}/$id?append_to_response=credits,videos,recommendations")
    override suspend fun season(id: Int, number: Int) = tmdb("/tv/$id/season/$number")

    override fun address(tv: Boolean, id: Int, title: String) = if (tv) "$mainUrl/watch/tv/$id/1/1" else "$mainUrl/watch/movie/$id"
    override fun identify(url: String): Pair<Boolean, Int>? =
        Regex("/watch/(movie|tv)/(\\d+)").find(url)?.let { (it.groupValues[1] == "tv") to it.groupValues[2].toInt() }

    private class Page(val name: String, val movie: String, val tv: String)

    /** {i} title, {s} season, {e} episode */
    private val pages = listOf(
        Page("CineSrc", "https://cinesrc.st/embed/movie/{i}", "https://cinesrc.st/embed/tv/{i}?s={s}&e={e}"),
        Page("VidFast", "https://vidfast.vc/movie/{i}", "https://vidfast.vc/tv/{i}/{s}/{e}"),
        Page("VidNest", "https://vidnest.fun/movie/{i}", "https://vidnest.fun/tv/{i}/{s}/{e}"),
        Page("VidUp", "https://vidup.to/movie/{i}", "https://vidup.to/tv/{i}/{s}/{e}"),
        Page("VidLink", "https://vidlink.pro/movie/{i}", "https://vidlink.pro/tv/{i}/{s}/{e}"),
        Page("Filmu", "https://embed.filmu.in/movie/{i}", "https://embed.filmu.in/tv/{i}/{s}/{e}"),
        Page("VidMario", "https://player.vidmario.net/embed/movie/{i}", "https://player.vidmario.net/embed/tv/{i}/{s}/{e}"),
        Page("Vidy", "https://www.vidy.st/movie/{i}", "https://www.vidy.st/tv/{i}/{s}/{e}"),
        Page("Cinezo", "https://player.cinezo.live/embed/movie/{i}", "https://player.cinezo.live/embed/tv/{i}/{s}/{e}"),
        Page("VidBolt", "https://vidbolt.xyz/movie/{i}", "https://vidbolt.xyz/tv/{i}/{s}/{e}"),
        Page("VidCore", "https://vidcore.io/movie/{i}", "https://vidcore.io/tv/{i}/{s}/{e}"),
        Page("VidRock", "https://vidrock.net/movie/{i}", "https://vidrock.net/tv/{i}/{s}/{e}"),
        Page("Mapple", "https://mapple.fun/watch/movie/{i}", "https://mapple.fun/watch/tv/{i}-{s}-{e}"),
        Page("nxsha", "https://nxsha.space/embed/movie/{i}?lang=hi&sub=en&disable_app_ad=true&server=MhPly-[Multi-Lang]", "https://nxsha.space/embed/tv/{i}/{s}/{e}?lang=hi&sub=en&disable_app_ad=true&server=MhPly-[Multi-Lang]"),
        Page("FlaxMovies", "https://flaxmovies.xyz/embed/movie/{i}", "https://flaxmovies.xyz/embed/tv/{i}/{s}/{e}"),
        Page("Atlantic", "https://atlantic.st/embed/movie/{i}", "https://atlantic.st/embed/tv/{i}/{s}/{e}"),
        Page("VidStuck", "https://vidstuck.cc/embed/movie/{i}", "https://vidstuck.cc/embed/tv/{i}/{s}/{e}"),
        Page("ZXCStream", "https://zxcstream.cc/player/movie/{i}", "https://zxcstream.cc/player/tv/{i}/{s}/{e}"),
        Page("VSEmbed", "https://vsembed.ru/embed/movie/{i}", "https://vsembed.ru/embed/tv/{i}/{s}/{e}"),
        Page("VidSrc.to", "https://vidsrc.to/embed/movie/{i}", "https://vidsrc.to/embed/tv/{i}/{s}/{e}"),
        Page("VidSrc.me", "https://vidsrc.me/embed/movie/{i}", "https://vidsrc.me/embed/tv/{i}/{s}/{e}"),
        Page("AutoEmbed CO", "https://autoembed.co/movie/tmdb/{i}", "https://autoembed.co/tv/tmdb/{i}-{s}-{e}"),
        Page("CinemaOS", "https://cinemaos.tech/player/{i}", "https://cinemaos.tech/player/{i}/{s}/{e}"),
        Page("Bingr", "https://bingr.one/watch/movie/{i}", "https://bingr.one/watch/tv/{i}/{s}/{e}"),
        Page("Vumeto", "https://vumeto.xyz/embed/movie/{i}", "https://vumeto.xyz/embed/tv/{i}/{s}/{e}"),
        Page("VixSrc", "https://vixsrc.to/movie/{i}", "https://vixsrc.to/tv/{i}/{s}/{e}"),
        Page("VidZee", "https://player.vidzee.wtf/embed/movie/{i}", "https://player.vidzee.wtf/embed/tv/{i}/{s}/{e}"),
        Page("Videm", "https://videm.cc/embed/movie/{i}", "https://videm.cc/embed/tv/{i}/{s}/{e}"),
        Page("Viduki", "https://www.viduki.net/1/movie/{i}", "https://www.viduki.net/1/tv/{i}/{s}/{e}"),
        Page("PrimeSrc", "https://primesrc.me/embed/movie?tmdb={i}", "https://primesrc.me/embed/tv?tmdb={i}&season={s}&episode={e}"),
        Page("MultiEmbed", "https://multiembed.mov/?video_id={i}&tmdb=1", "https://multiembed.mov/?video_id={i}&tmdb=1&s={s}&e={e}"),
        Page("EmbedMaster", "https://embedmaster.link/py4vltalbjyhkaae/movie/{i}", "https://embedmaster.link/py4vltalbjyhkaae/tv/{i}/{s}/{e}"),
        Page("EmbedHeaven", "https://player.embedheaven.st/movie/{i}", "https://player.embedheaven.st/tv/{i}/{s}/{e}"),
        Page("EmbedAPI", "https://watch.embed-api.stream/embed/movie/{i}", "https://watch.embed-api.stream/embed/tv/{i}/{s}/{e}"),
        Page("NontonGo", "https://www.nontongo.win/embed/movie/{i}", "https://www.nontongo.win/embed/tv/{i}/{s}/{e}"),
        Page("CineJoy", "https://cinejoy.pk/watch/movie/{i}", "https://cinejoy.pk/watch/tv/{i}/{s}/{e}"),
        Page("VAPlayer", "https://vaplayer.ru/embed/movie/{i}", "https://vaplayer.ru/embed/tv/{i}/{s}/{e}"),
        Page("XPass", "https://play.xpass.top/e/movie/{i}", "https://play.xpass.top/e/tv/{i}/{s}/{e}"),
        Page("Stellar", "https://stellar.rip/en/watch/embed/movie/{i}", "https://stellar.rip/en/watch/embed/tv/{i}-{s}-{e}"),
        Page("Youplex", "https://youplex.site/embed/movie/{i}#live-player", "https://youplex.site/embed/tv/{i}/{s}/{e}#live-player"),
        Page("PStream", "https://embed.pstream.cfd/movie/{i}", "https://embed.pstream.cfd/tv/{i}/{s}/{e}"),
        Page("VidAPI", "https://vidapi.ru/embed/movie/{i}", "https://vidapi.ru/embed/tv/{i}/{s}/{e}"),
        Page("VidSrc.sh", "https://vidsrc.sh/embed/movie/{i}", "https://vidsrc.sh/embed/tv/{i}/{s}/{e}"),
        Page("EmbedWave", "https://embedwave.cc/embed/movie/{i}", "https://embedwave.cc/embed/tv/{i}/{s}/{e}"),
        Page("VidFlix", "https://vidflix.club/movie/{i}", "https://vidflix.club/tv/{i}/{s}/{e}"),
        Page("Velarium", "https://velarium.cc/en/watch/movie/{i}", "https://velarium.cc/en/watch/tv/{i}-{s}-{e}"),
        Page("2Embed (.skin)", "https://www.2embed.skin/embed/{i}", "https://www.2embed.skin/embedtv/{i}&s={s}&e={e}"),
        Page("Cinextream", "https://cinextream.cc/api/embed/movie/{i}", "https://cinextream.cc/api/embed/tv/{i}/{s}/{e}"),
        Page("FramesTV", "https://framextv.xyz/embed/{i}", "https://framextv.xyz/embed/{i}/{s}/{e}"),
        Page("FMov", "https://fmov.my/embed/movie/{i}", "https://fmov.my/embed/series/{i}/{s}/{e}"),
        Page("VidGold", "https://player.vidgold.net/embed/movie/{i}", "https://player.vidgold.net/embed/tv/{i}/{s}/{e}"),
        Page("Vidly", "https://vidly.pro/movie/{i}", "https://vidly.pro/tv/{i}/{s}/{e}"),
        Page("VidZen", "https://vidzen.fun/movie/{i}", "https://vidzen.fun/tv/{i}/{s}/{e}"),
        Page("VidRift (.net)", "https://embed.vidrift.net/embed/movie/{i}", "https://embed.vidrift.net/embed/tv/{i}/{s}/{e}"),
        Page("VidBolt (.pro)", "https://vidbolt.pro/movie/{i}", "https://vidbolt.pro/tv/{i}/{s}/{e}"),
        Page("VidCore (.net)", "https://vidcore.net/movie/{i}", "https://vidcore.net/tv/{i}/{s}/{e}"),
        Page("VidRock (.to)", "https://vidrock.to/movie/{i}", "https://vidrock.to/tv/{i}/{s}/{e}"),
        Page("Mapple (.rip)", "https://mapple.rip/watch/movie/{i}", "https://mapple.rip/watch/tv/{i}-{s}-{e}"),
        Page("Nxsha (.app)", "https://web.nxsha.app/embed/movie/{i}", "https://web.nxsha.app/embed/tv/{i}/{s}/{e}"),
        Page("YTHD (Max)", "https://ythd.org/embed/{i}", "https://ythd.org/embed/{i}/{s}-{e}"),
        Page("VidSpark", "https://vidnest.pro/movie/{i}", "https://vidnest.pro/tv/{i}/{s}/{e}"),
        Page("2Embed (.stream)", "https://www.2embed.stream/embed/movie/{i}", "https://www.2embed.stream/embed/tv/{i}/{s}/{e}"),
        Page("MPlay", "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id={i}", "https://rozgarlelo.modiplay.xyz/embed/tmdb/tv?id={i}&s={s}&e={e}"),
        Page("SuperFlix (PT)", "https://superflixapi.lifestyle/filme/{i}", "https://superflixapi.lifestyle/serie/{i}/{s}/{e}"),
        Page("Frembed (FR)", "https://frembed.uno/embed/movie/{i}", "https://frembed.uno/embed/serie/{i}?sa={s}&epi={e}"),
        Page("RiveStream", "https://www.rivestream.app/embed?type=movie&id={i}", "https://www.rivestream.app/embed?type=tv&id={i}&season={s}&episode={e}"),
    )

    /** every server with a page to open for its human check */
    fun checks(): List<Pair<String, String>> = pages.map { it.name to it.movie.replace("{i}", "27205") }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean = com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, 1080, ahead = !isCasting, probe = false) { links(data, it) }

    private suspend fun links(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        val w = Wanted.of(data) ?: return false
        val total = AtomicInteger(0)
        val gate = Semaphore(6)
        PagePlayer.search({ total.get() }) {
            pages.forEach { p ->
                launch {
                    gate.withPermit {
                        try {
                            val url = (if (w.tv) p.tv else p.movie)
                                .replace("{i}", "${w.id}").replace("{s}", "${w.season}").replace("{e}", "${w.episode}")
                            total.addAndGet(PagePlayer.play(name, p.name, url, "$mainUrl/", 18_000L, callback))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.d(name, "${p.name}: $e")
                        }
                    }
                }
            }
        }
        Log.d(name, "loadLinks: ${total.get()} links")
        return total.get() > 0
    }

    private companion object {
        /** the site's own key, from its public script */
        const val KEY = "3f6703f3e2a0b2b40fe4fbb3e1546244"
    }
}
