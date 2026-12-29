package com.watchuu.histream

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/** A video address a player page asked for, with the headers it sent. */
class Found(val url: String, val headers: Map<String, String>)

/**
 * Opens a player page out of sight and writes down which playlists its player asks for. Video pieces,
 * pictures and ads are never downloaded, and the page cannot open windows or leave for another site.
 */
object PagePlayer {
    private const val TAG = "HiStream"
    const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    @Volatile private var context: Context? = null

    fun attach(c: Context) {
        context = c.applicationContext
    }

    private val PLAYLIST = Regex("(?i)\\.m3u8|\\.mpd(?:$|[?&#])|/m3u8[/?]|mpegurl|/plp/")
    private val MAYBE = Regex("(?i)/(?:proxy|mt|hls|stream|playlist|source)s?(?:[/?.]|$)|[?&](?:u|url)=")
    private val VIDEO = Regex("(?i)\\.(?:mp4|mkv|webm)$")
    private val PIECE = Regex("(?i)\\.(?:ts|m4s|m4a|aac|jpe?g|png|gif|webp|svg|woff2?|ttf|ico)$")
    private val NOISE = Regex(
        "(?i)google-analytics|googletagmanager|googlesyndication|doubleclick|histats|yandex\\.ru/metrika|" +
            "clarity\\.ms|cloudflareinsights|facebook\\.net|disqus|/notifications/|/interstitial/|/gambling/|popads|popcash|propeller|adsterra|exoclick|onclick"
    )

    /** A tap in the middle of the player, where its play button is. */
    private fun tap(web: WebView) {
        val at = SystemClock.uptimeMillis()
        for ((action, later) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 60L)) {
            val e = MotionEvent.obtain(at, at + later, action, WIDTH / 2f, HEIGHT / 2f, 0)
            web.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    private const val WIDTH = 1280
    private const val HEIGHT = 720

    /** Opens [page] inside a page of the site, the way the site itself shows it. */
    fun frame(web: WebView, page: String, referer: String) {
        val address = page.replace("&", "&amp;").replace("\"", "&quot;")
        web.loadDataWithBaseURL(
            referer,
            "<html><head><meta name=\"viewport\" content=\"width=device-width\"></head>" +
                "<body style=\"margin:0;background:#000\"><iframe src=\"$address\" " +
                "style=\"border:0;width:100vw;height:100vh\" allow=\"autoplay; fullscreen; encrypted-media\" " +
                "allowfullscreen referrerpolicy=\"origin\"></iframe></body></html>",
            "text/html", "utf-8", null,
        )
    }

    private fun nothing() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun watch(page: String, referer: String, limitMs: Long): List<Found> {
        val ctx = context ?: return emptyList()
        val found = ConcurrentLinkedQueue<Found>()
        val known = ConcurrentHashMap.newKeySet<String>()
        val asked = ConcurrentLinkedQueue<String>()
        val maybe = ConcurrentLinkedQueue<Found>()
        // the page is dead, or it shows a human check: that is left alone, never tapped
        val over = AtomicBoolean(false)
        val guarded = AtomicBoolean(false)

        val web = withContext(Dispatchers.Main) {
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = UA
                settings.blockNetworkImage = true
                settings.setSupportMultipleWindows(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                val w = View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY)
                val h = View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY)
                measure(w, h)
                layout(0, 0, WIDTH, HEIGHT)
                webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(v: WebView?, dialog: Boolean, gesture: Boolean, msg: Message?) = false
                }
                webViewClient = object : WebViewClient() {
                    // the frame may move between player pages, but nothing may replace the page around it
                    override fun shouldOverrideUrlLoading(view: WebView?, r: WebResourceRequest?): Boolean =
                        r == null || r.isForMainFrame || r.url.scheme?.startsWith("http") != true

                    override fun onReceivedError(view: WebView?, r: WebResourceRequest?, e: WebResourceError?) {
                        if (r?.url?.toString() == page.substringBefore('#')) over.set(true)
                    }

                    override fun onReceivedHttpError(view: WebView?, r: WebResourceRequest?, e: WebResourceResponse?) {
                        if (e?.responseHeaders.orEmpty().any { it.key.equals("cf-mitigated", true) }) {
                            guarded.set(true)
                            if (r?.isForMainFrame == false && r.url.host == Uri.parse(page).host) over.set(true)
                        }
                        if (r?.url?.toString() == page.substringBefore('#')) over.set(true)
                    }

                    override fun onRenderProcessGone(view: WebView?, d: RenderProcessGoneDetail?): Boolean {
                        over.set(true)
                        return true
                    }

                    override fun shouldInterceptRequest(view: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                        val address = r?.url?.toString() ?: return null
                        val path = address.substringBefore('?').substringBefore('#')
                        if (r.url.host == "challenges.cloudflare.com") guarded.set(true)
                        val playlist = PLAYLIST.containsMatchIn(address)
                        if (NOISE.containsMatchIn(address)) return nothing()
                        if ((playlist && !PIECE.containsMatchIn(path)) || VIDEO.containsMatchIn(path)) {
                            if (known.add(address)) {
                                val keep = r.requestHeaders.orEmpty().filterKeys {
                                    it.equals("referer", true) || it.equals("origin", true)
                                }
                                found.add(Found(address, keep + ("User-Agent" to UA)))
                            }
                            return if (playlist) null else nothing()
                        }
                        if (PIECE.containsMatchIn(path) || NOISE.containsMatchIn(address)) return nothing()
                        if (!path.endsWith(".js") && !path.endsWith(".css")) {
                            asked.add(address.take(70))
                            // some players fetch their playlist from an address that does not look like one
                            if (!r.isForMainFrame && MAYBE.containsMatchIn(address) && known.add(address)) {
                                val keep = r.requestHeaders.orEmpty().filterKeys {
                                    it.equals("referer", true) || it.equals("origin", true)
                                }
                                maybe.add(Found(address, keep + ("User-Agent" to UA)))
                            }
                        }
                        return null
                    }
                }
                // under the app's own screen: a page that is not on any screen stops its animations and timers
                (CommonActivity.activity?.window?.decorView as? ViewGroup)?.addView(this, 0, ViewGroup.LayoutParams(WIDTH, HEIGHT))
                frame(this, page, referer)
            }
        }

        try {
            val started = System.currentTimeMillis()
            var pressed = 0
            var firstAt = 0L
            while (true) {
                delay(250)
                val now = System.currentTimeMillis()
                if (now - started > limitMs + (if (guarded.get()) 8_000L else 0L) || (over.get() && found.isEmpty())) break
                if (found.isNotEmpty()) {
                    if (firstAt == 0L) firstAt = now
                    if (now - firstAt > 1_500) break // the other qualities follow at once, if any
                } else if (!guarded.get() && now - started > 3_000L * (pressed + 1)) {
                    pressed++
                    withContext(Dispatchers.Main) { tap(web) }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                web.stopLoading()
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
            }
        }
        HumanCheck.mark(ctx, page, found.isEmpty() && guarded.get())
        if (found.isEmpty()) Log.d(TAG, "SILENT ${page.take(60)} dead=${over.get()} check=${guarded.get()} ${asked.size} asked: ${asked.toList().takeLast(4)}")
        return found.toList().ifEmpty { maybe.take(8) }
    }

    // ------------------------------------------------------------ turning playlists into links

    private class Opened(val code: Int, val text: String?, val base: HttpUrl)

    private suspend fun open(url: String, headers: Map<String, String>): Opened? = try {
        val raw = app.get(url, headers = headers, timeout = 12L).okhttpResponse
        try {
            val text = if (!raw.isSuccessful) null else withContext(Dispatchers.IO) { raw.peekBody(3_000_000L).string() }
            Opened(raw.code, text, raw.request.url)
        } finally {
            raw.close()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun sizeOf(url: String, headers: Map<String, String>): Long = try {
        val raw = app.get(url, headers = headers + ("Range" to "bytes=0-1"), timeout = 12L).okhttpResponse
        try {
            if (!raw.isSuccessful) 0L
            else raw.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: raw.body.contentLength()
        } finally {
            raw.close()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        0L
    }

    /**
     * The app starts playing when the search for links ends, so it ends after 45 seconds once something was
     * found; the servers known to work come first. `setprop log.tag.HiStream VERBOSE` tries every one.
     */
    suspend fun search(found: () -> Int, block: suspend CoroutineScope.() -> Unit) = coroutineScope {
        val work = launch { coroutineScope(block) }
        val clock = launch {
            if (Log.isLoggable(TAG, Log.VERBOSE)) return@launch
            delay(45_000)
            while (found() == 0) delay(500)
            work.cancel()
        }
        work.join()
        clock.cancel()
    }

    private fun height(width: Int, height: Int): Int = when {
        width >= 3000 || height >= 1800 -> 2160
        width >= 2300 || height >= 1300 -> 1440
        width >= 1700 || height >= 900 -> 1080
        width >= 1100 || height >= 650 -> 720
        width >= 750 || height >= 430 -> 480
        else -> 360
    }

    /**
     * Opens [url] and offers each quality in it as a link of its own. Returns how many that were, so 0
     * means it is dead. 4K stays in the list but is not what the player starts with: few servers send it
     * fast enough.
     */
    suspend fun offer(
        source: String,
        label: String,
        url: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit,
        stated: Int = Qualities.Unknown.value,
    ): Int {
        suspend fun link(target: String, quality: Int, type: ExtractorLinkType): Int {
            val large = quality > Qualities.P1080.value
            val title = if (!large) label else label + (if (quality >= 2160) " 4K" else " 1440p")
            callback(
                newExtractorLink(source, title, target, type) {
                    this.quality = if (large) Qualities.Unknown.value else quality
                    this.referer = headers.entries.firstOrNull { it.key.equals("referer", true) }?.value.orEmpty()
                    this.headers = headers
                }
            )
            return 1
        }

        val path = url.substringBefore('?')
        if (VIDEO.containsMatchIn(path)) {
            val size = sizeOf(url, headers)
            if (size < 30_000_000L) { // an advert, or nothing
                Log.d(TAG, "$label: video of $size bytes left out ${url.take(110)}")
                return 0
            }
            return link(url, stated, ExtractorLinkType.VIDEO)
        }
        val page = open(url, headers)
        val text = page?.text?.trimStart('\uFEFF', ' ', '\n', '\r')
        if (page == null || text == null) {
            Log.d(TAG, "$label: ${page?.code ?: "no answer"} ${url.take(110)}")
            return 0
        }
        if (text.startsWith("<?xml") || text.startsWith("<MPD")) return link(url, stated, ExtractorLinkType.DASH)
        if (!text.startsWith("#EXTM3U")) return 0

        val lines = text.lines().map { it.trim() }
        val qualities = LinkedHashMap<Int, String>()
        var best = 0
        lines.forEachIndexed { i, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
            val size = Regex("RESOLUTION=(\\d+)x(\\d+)").find(line)?.groupValues
            val q = if (size == null) stated else height(size[1].toInt(), size[2].toInt())
            val next = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@forEachIndexed
            val target = page.base.resolve(next)?.toString() ?: return@forEachIndexed
            if (q !in qualities) qualities[q] = target
            best = maxOf(best, q)
        }
        // when sound comes in a playlist of its own, one quality alone would be silent
        val ownSound = lines.any { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("URI=") }
        if (qualities.isEmpty()) return link(url, stated, ExtractorLinkType.M3U8)
        if (ownSound) return link(url, minOf(best, Qualities.P1080.value), ExtractorLinkType.M3U8)
        return qualities.entries.sumOf { (q, target) -> link(target, q, ExtractorLinkType.M3U8) }
    }

    /** Watches a player page and offers what works of the things it asked for. */
    suspend fun play(
        source: String,
        label: String,
        page: String,
        referer: String,
        limitMs: Long,
        callback: (ExtractorLink) -> Unit,
    ): Int {
        val started = System.currentTimeMillis()
        val found = watch(page, referer, limitMs)
        var count = 0
        // the first playlist a player opens is the one holding all qualities
        for (f in found.take(8)) {
            count = offer(source, label, f.url, f.headers, callback)
            if (count > 0) break
        }
        Log.d(TAG, "PLAYER $label: ${found.size} seen, $count links, ${(System.currentTimeMillis() - started) / 1000}s ${found.firstOrNull()?.url?.take(90).orEmpty()}")
        return count
    }
}
