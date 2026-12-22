package com.watchuu.common

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared link post-processing for every Watchuu extension.
 *
 * Wrap a provider's loadLinks with [process]:
 *  - HLS master playlists are opened once and collapsed to their best variant, and the link is
 *    labelled with the variant's real resolution (no more "4K" on a 400p stream). When the master
 *    keeps its audio in separate renditions it is left as-is and only relabelled, so audio is never lost.
 *  - The same URL is never offered twice.
 *  - English subtitles from OpenSubtitles are added when [WatchuuMeta] matched the title to IMDb.
 *  - If the provider throws after some links were found, those links still count as success.
 */
object WatchuuLinks {
    private const val TAG = "WatchuuLinks"
    private const val PROBE_TIMEOUT_MS = 9_000L

    suspend fun process(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        block: suspend (callback: (ExtractorLink) -> Unit) -> Boolean,
    ): Boolean = coroutineScope {
        val seen: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val emitted = AtomicInteger(0)
        val jobs: MutableList<Job> = Collections.synchronizedList(ArrayList())

        fun deliver(link: ExtractorLink) {
            if (!seen.add(link.url)) return
            emitted.incrementAndGet()
            try {
                callback(link)
            } catch (e: Throwable) {
                Log.w(TAG, "callback failed: ${e.message}")
            }
        }

        WatchuuMeta.subtitleKey(data)?.let { key ->
            jobs += launch { WatchuuMeta.loadSubtitles(key, subtitleCallback) }
        }

        val wrapped: (ExtractorLink) -> Unit = { link ->
            if (shouldProbe(link)) {
                jobs += launch {
                    val verified = try {
                        withTimeoutOrNull(PROBE_TIMEOUT_MS) { verify(link) }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        null
                    }
                    deliver(verified ?: link)
                }
            } else {
                deliver(link)
            }
        }

        var result = false
        var error: Throwable? = null
        try {
            result = block(wrapped)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            error = e
        }
        synchronized(jobs) { jobs.toList() }.joinAll()

        if (emitted.get() > 0) return@coroutineScope true
        if (error != null) throw error
        result
    }

    private fun shouldProbe(link: ExtractorLink): Boolean {
        if (link::class != ExtractorLink::class) return false // DRM and other special links stay untouched
        if (link.type != ExtractorLinkType.M3U8) return false
        val host = link.url.toHttpUrlOrNull()?.host ?: return false
        return host != "127.0.0.1" && host != "localhost" && host != "0.0.0.0"
    }

    private class Variant(val width: Int, val height: Int, val bandwidth: Long, val url: String) {
        val quality: Int get() = qualityClass(width, height)
    }

    /** Height class for a frame size; uses width too so 1920x800 (cinema crop) counts as 1080p. */
    fun qualityClass(width: Int, height: Int): Int = when {
        width >= 3600 || height >= 2000 -> 2160
        width >= 2400 || height >= 1350 -> 1440
        width >= 1800 || height >= 1000 -> 1080
        width >= 1200 || height >= 680 -> 720
        width >= 800 || height >= 450 -> 480
        width >= 600 || height >= 330 -> 360
        width >= 400 || height >= 220 -> 240
        else -> 144
    }

    private val BANDWIDTH = Regex("(?:^|,)BANDWIDTH=(\\d+)")
    private val RESOLUTION = Regex("RESOLUTION=(\\d+)x(\\d+)")
    private val QUALITY_WORDS = Regex(
        "(?i)(?<![A-Za-z0-9])(2160p|1440p|1080p|720p|540p|480p|360p|240p|4k|8k|uhd|qhd|fhd|full ?hd|hd)(?![A-Za-z0-9])"
    )

    private suspend fun verify(link: ExtractorLink): ExtractorLink? {
        val res = app.get(link.url, headers = link.getAllHeaders(), timeout = 8L)
        if (!res.isSuccessful) return null
        val text = res.text
        if (!text.trimStart().startsWith("#EXTM3U") || !text.contains("#EXT-X-STREAM-INF")) return null
        val base = res.okhttpResponse.request.url

        val lines = text.lines()
        var separateAudio = false
        val variants = ArrayList<Variant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO") && line.contains("URI=")) {
                separateAudio = true
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.substringAfter(':')
                val size = RESOLUTION.find(attrs)
                val bw = BANDWIDTH.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                val uri = lines.getOrNull(j)?.trim()
                val abs = uri?.let { base.resolve(it)?.toString() }
                if (size != null && abs != null) {
                    variants += Variant(
                        size.groupValues[1].toIntOrNull() ?: 0,
                        size.groupValues[2].toIntOrNull() ?: 0,
                        bw,
                        abs,
                    )
                }
                i = j
            }
            i++
        }
        val best = variants.filter { it.height > 0 }
            .maxWithOrNull(compareBy<Variant> { it.quality }.thenBy { it.bandwidth }) ?: return null

        val url = if (separateAudio) link.url else best.url
        val name = link.name.replace(QUALITY_WORDS, " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim(' ', '-', '|', '·', ':', '(', ')', '[', ']')
            .ifBlank { link.source }
        Log.d(TAG, "${link.name}: ${variants.size} variants -> ${best.width}x${best.height} (${best.quality}p)")
        return newExtractorLink(link.source, name, url, ExtractorLinkType.M3U8) {
            this.referer = link.referer
            this.quality = best.quality
            this.headers = link.headers
            this.extractorData = link.extractorData
            this.audioTracks = link.audioTracks
        }
    }
}
