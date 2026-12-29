package com.watchuu.common

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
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
 *  - With `ahead`, HLS links are loaded through [WatchuuStream]; not for casting, the TV cannot reach it.
 *  - `probe = false` is for providers that opened every playlist themselves already.
 *  - If the provider throws after some links were found, those links still count as success.
 */
object WatchuuLinks {
    private const val TAG = "WatchuuLinks"
    private const val PROBE_TIMEOUT_MS = 6_000L
    private const val MAX_PLAYLIST_BYTES = 1_000_000L

    suspend fun process(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        maxQuality: Int? = null,
        ahead: Boolean = false,
        probe: Boolean = true,
        block: suspend (callback: (ExtractorLink) -> Unit) -> Boolean,
    ): Boolean = coroutineScope {
        val seen: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val emitted = AtomicInteger(0)
        val jobs: MutableList<Job> = Collections.synchronizedList(ArrayList())

        fun deliver(link: ExtractorLink) {
            // the same address with other headers is a different source, so both stay
            val headers = link.headers.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            if (!seen.add(link.url + "|" + link.referer + "|" + headers)) return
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
            // isActive: a link that arrives after loadLinks has ended can't start a check, only be passed on
            if (this@coroutineScope.isActive && shouldProbe(link)) {
                jobs += this@coroutineScope.launch {
                    val verified = if (!probe) null else try {
                        withTimeoutOrNull(PROBE_TIMEOUT_MS) { verify(link, maxQuality) }
                    } catch (e: Throwable) {
                        null // cancelled or failed: the link itself is still good
                    }
                    val good = verified ?: link
                    deliver(if (ahead) WatchuuStream.wrap(good) else good)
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

        if (emitted.get() > 0) {
            if (error != null) Log.w(TAG, "provider failed after ${emitted.get()} link(s): ${error.message}")
            return@coroutineScope true
        }
        if (error != null) throw error
        result
    }

    private fun shouldProbe(link: ExtractorLink): Boolean = try {
        canProbe(link)
    } catch (_: Throwable) {
        false
    }

    private fun canProbe(link: ExtractorLink): Boolean {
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

    /** The playlist at [url] and the address it was finally served from; null when it isn't one. */
    private suspend fun playlist(url: String, headers: Map<String, String>): Pair<String, HttpUrl>? {
        val res = app.get(url, headers = headers, timeout = 5L)
        val raw = res.okhttpResponse
        return try {
            // Some links are typed as HLS but are the video itself: never download that.
            val type = raw.header("Content-Type").orEmpty().lowercase()
            if (!raw.isSuccessful || (type.startsWith("video/") && !type.contains("mpegurl"))) return null
            val text = withContext(Dispatchers.IO) { raw.peekBody(MAX_PLAYLIST_BYTES).string() }
            if (text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")) text to raw.request.url else null
        } finally {
            raw.close()
        }
    }

    /**
     * [maxQuality] caps which variant is picked (e.g. 1080): the best one at or below it. When every
     * variant is above it, the smallest is used, so the link still plays on slow connections.
     */
    private suspend fun verify(link: ExtractorLink, maxQuality: Int?): ExtractorLink? {
        val (text, base) = playlist(link.url, link.getAllHeaders()) ?: return null
        if (!text.contains("#EXT-X-STREAM-INF")) return null

        val lines = text.lines()
        var separateTracks = false
        val variants = ArrayList<Variant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("URI=")) {
                separateTracks = true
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
        val usable = variants.filter { it.height > 0 }
        if (usable.isEmpty()) return null
        val under = if (maxQuality != null) usable.filter { it.quality <= maxQuality } else usable
        val best = if (under.isNotEmpty()) {
            under.maxWithOrNull(compareBy<Variant> { it.quality }.thenBy { it.bandwidth })
        } else {
            usable.minWithOrNull(compareBy<Variant> { it.quality }.thenBy { it.bandwidth })
        } ?: return null

        val keepMaster = separateTracks || playlist(best.url, link.getAllHeaders()) == null
        val url = if (keepMaster) link.url else best.url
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
