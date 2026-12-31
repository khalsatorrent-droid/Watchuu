package com.watchuu.apexmovies

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.watchuu.common.WatchuuLinks
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** What is being played. [season] and [episode] are null for a film. */
class Target(val tmdbId: String, val season: Int?, val episode: Int?) {
    val isMovie get() = episode == null
    val type get() = if (isMovie) "movie" else "tv"
    val coords get() = if (isMovie) "movie/$tmdbId" else "tv/$tmdbId/$season/$episode"
}

/** The site's embedded players, asked together. A null name means the site does not have that player. */
class EmbedSources(
    private val source: String,
    private val vidsrcName: String,
    private val chillflixName: String?,
    private val subtitle: (SubtitleFile) -> Unit,
    private val callback: (ExtractorLink) -> Unit,
) {
    private companion object {
        const val TAG = "ApexMovies"
        const val UA = VidSrc.UA
        const val CHILLFLIX = "https://www.chillflix.pw"
    }

    private val found = AtomicInteger(0)

    suspend fun run(t: Target): Boolean {
        coroutineScope {
            listOfNotNull(
                async { server(vidsrcName) { vidsrc(t) } },
                chillflixName?.let { async { server(it) { chillflix(it, t) } } },
            ).awaitAll()
        }
        return found.get() > 0
    }

    /** One failing or slow server must never hold up or break the others. */
    private suspend fun server(name: String, block: suspend () -> Unit) {
        val start = System.currentTimeMillis()
        val result = try {
            if (withTimeoutOrNull(20_000L) { block(); true } == null) "too slow" else "ok"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "failed: ${e.message?.take(120)}"
        }
        Log.d(TAG, "$name $result in ${System.currentTimeMillis() - start} ms, ${found.get()} links so far")
    }

    private suspend fun vidsrc(t: Target) {
        VidSrc.streams(t).forEachIndexed { i, s ->
            found.incrementAndGet()
            callback(
                newExtractorLink(source, "$source $vidsrcName" + if (i > 0) " (${i + 1})" else "", s.url, ExtractorLinkType.M3U8) {
                    this.referer = VidSrc.REFERER
                    this.quality = WatchuuLinks.qualityClass(s.width, s.height)
                    this.headers = mapOf("User-Agent" to UA, "Referer" to VidSrc.REFERER)
                    this.extractorData = VidSrc.DATA_PREFIX + s.token
                }
            )
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private suspend fun chillflix(name: String, t: Target) {
        val query = "type=${t.type}&tmdbId=${t.tmdbId}" + if (t.isMovie) "" else "&season=${t.season}&episode=${t.episode}"
        val media = mapOf("User-Agent" to UA, "Referer" to "$CHILLFLIX/")
        val r = app.get("$CHILLFLIX/api/cinepro/sources?$query&provider=rivestream", headers = media, timeout = 18L)
        if (r.code != 200) throw IllegalStateException("HTTP ${r.code}")
        val answer = JSONObject(r.text)
        for (s in answer.optJSONArray("sources").objects()) {
            val url = s.optString("url").takeIf { it.startsWith("http") } ?: continue
            val quality = s.optString("quality")
            val audio = s.optJSONArray("audioTracks").objects().firstOrNull()?.optString("label").orEmpty()
                .takeIf { it.isNotBlank() && !it.equals("Original", true) }
            found.incrementAndGet()
            callback(
                newExtractorLink(
                    source, listOfNotNull(source, name, audio).joinToString(" "), url,
                    if (s.optString("type").equals("hls", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                ) {
                    this.referer = "$CHILLFLIX/"
                    this.quality = Regex("(2160|1440|1080|720|480|360)").find(quality)?.value?.toInt() ?: Qualities.Unknown.value
                    this.headers = media
                }
            )
        }
        answer.optJSONArray("subtitles").objects().forEach {
            val url = it.optString("url")
            if (url.startsWith("http")) subtitle(newSubtitleFile(it.optString("label").ifBlank { it.optString("language", "English") }, url))
        }
    }
}
