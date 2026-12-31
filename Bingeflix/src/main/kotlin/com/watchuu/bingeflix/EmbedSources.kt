package com.watchuu.bingeflix

import android.util.Log
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.watchuu.common.WatchuuLinks
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** What is being played. [season] and [episode] are null for a film. */
class Target(val tmdbId: String, val season: Int?, val episode: Int?) {
    val isMovie get() = episode == null
    val type get() = if (isMovie) "movie" else "tv"
    val coords get() = if (isMovie) "movie/$tmdbId" else "tv/$tmdbId/$season/$episode"
}

/** The site's embedded player that works; its other servers are dead, blocked or too slow to watch. */
class EmbedSources(
    private val source: String,
    private val vidsrcName: String,
    private val callback: (ExtractorLink) -> Unit,
) {
    private companion object {
        const val TAG = "Bingeflix"
        const val UA = VidSrc.UA
    }

    private val found = AtomicInteger(0)

    suspend fun run(t: Target): Boolean {
        server(vidsrcName) { vidsrc(t) }
        return found.get() > 0
    }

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
}
