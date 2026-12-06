package com.watchuu.musicbox.core

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.lagradost.cloudstream3.CommonActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Background gateway verification.
 *
 * The ZARZ gateway sends a verification page (a Cloudflare-style check) before it mints a session.
 * Most of the time that check clears by itself once a real browser engine has run its script, so
 * the page is first opened in a hidden WebView and the `grant` redirect is caught without the user
 * seeing anything. The visible dialog ([WebAuth.grantFlow]) is only shown when the page really
 * wants a click, or the hidden attempt runs out of time.
 *
 * Why this works while a plain HTTP request does not: the WebView is attached to the running
 * activity (inside a 1x1, clipped, touch-transparent container) and given a real 360x640dp surface.
 * A detached or zero-sized WebView does not run challenge scripts reliably.
 *
 * Escalation rules (learned from how AnimePahe / StreamPlay decide when to show their popup):
 *  - the page is probed once a second and classified none / auto / click / blocked;
 *  - two consecutive click/blocked probes -> give up, the user is needed;
 *  - no grant after 15s (30s once the "verifying you are human" spinner was seen) -> give up;
 *  - after a failed silent attempt, further silent attempts are skipped for 30s, so a broken
 *    gateway never makes every request wait;
 *  - the visible dialog opens at most once a minute.
 */
object SilentVerify {
    private const val POLL_MS = 500L
    private const val PROBE_EVERY_MS = 1000L
    private const val CLICK_CONFIRMATIONS = 2
    private const val UNKNOWN_TIMEOUT_MS = 15_000L
    private const val AUTO_TIMEOUT_MS = 30_000L
    private const val COOLDOWN_MS = 30_000L
    private const val DIALOG_THROTTLE_MS = 60_000L
    private const val DIALOG_WAIT_SECONDS = 180L
    private const val ACTIVITY_WAIT_MS = 5_000L

    private enum class Probe { NONE, AUTO, CLICK, BLOCKED }

    /**
     * The background check can take up to ~30s, so it only runs while a caller that is willing to
     * wait (playback, the settings Authorize button) has switched it on. Browsing and home rows
     * must never sit behind it: they fail fast and the user authorizes from settings or on play.
     */
    private val allowers = java.util.concurrent.atomic.AtomicInteger(0)
    fun enter() { allowers.incrementAndGet() }
    fun exit() { allowers.updateAndGet { if (it > 0) it - 1 else 0 } }
    val allowed: Boolean get() = allowers.get() > 0

    @Volatile private var lastFailAt = 0L
    @Volatile private var lastDialogAt = 0L
    private val main = Handler(Looper.getMainLooper())

    /** Page text markers. "click" wins over "auto" so a visible widget is never waited on in vain. */
    private const val PROBE_JS = """
        (function () {
          try {
            var t = ((document.body && document.body.innerText) || '').toLowerCase();
            var title = (document.title || '').toLowerCase();
            var has = function (list) {
              return list.some(function (p) { return t.indexOf(p) >= 0 || title.indexOf(p) >= 0; });
            };
            if (has(['access denied', 'you have been blocked', 'error 1020', 'error 1015',
                     'sorry, you have been blocked'])) return 'blocked';
            var click = has(['completing the action below', 'verify you are human by', 'click to verify',
                             'click the checkbox', 'confirm you are human', 'press and hold',
                             "i'm not a robot", 'i am not a robot', 'select all images',
                             'solve the challenge', 'tick the box']);
            var visibleWidget = false;
            var nodes = document.querySelectorAll(
              'iframe[src*="challenges.cloudflare.com"], iframe[src*="hcaptcha.com"], iframe[src*="recaptcha"], ' +
              '.cf-turnstile, .h-captcha, .g-recaptcha, #turnstile-wrapper');
            for (var i = 0; i < nodes.length; i++) {
              var r = nodes[i].getBoundingClientRect();
              if (r.width >= 100 && r.height >= 40) { visibleWidget = true; break; }
            }
            var auto = has(['verifying you are human', 'this may take a few seconds', 'checking your browser',
                            'checking if the site connection is secure', 'please wait',
                            'performing security verification', 'just a moment']);
            if (click) return 'click';
            if (visibleWidget && !auto) return 'click';
            if (auto) return 'auto';
            return 'none';
          } catch (e) { return 'none'; }
        })();
    """

    /**
     * Tries to finish verification without the user. Returns the grant, or null when the user is
     * needed (or the attempt could not run). Blocks the calling worker thread, never the UI thread.
     */
    fun solve(authUrl: String): String? {
        if (authUrl.isBlank()) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Diag.log("silent", "refusing to block the UI thread")
            return null
        }
        val sinceFail = System.currentTimeMillis() - lastFailAt
        if (sinceFail < COOLDOWN_MS) {
            Diag.log("silent", "skipped, last silent attempt failed ${sinceFail / 1000}s ago")
            return null
        }
        val activity = awaitActivity() ?: return null

        val result = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        main.post {
            try {
                start(activity, authUrl) { grant ->
                    result.set(grant)
                    done.countDown()
                }
            } catch (t: Throwable) {
                Diag.log("silent", "could not start: ${t.message}")
                done.countDown()
            }
        }
        done.await(AUTO_TIMEOUT_MS + 10_000L, TimeUnit.MILLISECONDS)

        val grant = result.get()
        if (grant == null) lastFailAt = System.currentTimeMillis()
        return grant
    }

    /**
     * Last resort: the visible verification dialog, opened from a background thread and waited on.
     * Throttled so a page that keeps failing cannot pop up over and over.
     */
    fun askUser(authUrl: String): String? {
        if (authUrl.isBlank()) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val sinceDialog = System.currentTimeMillis() - lastDialogAt
        if (sinceDialog < DIALOG_THROTTLE_MS) {
            Diag.log("silent", "verification dialog throttled (${sinceDialog / 1000}s since the last one)")
            return null
        }
        val activity = awaitActivity() ?: return null
        lastDialogAt = System.currentTimeMillis()

        val result = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        main.post {
            try {
                WebAuth.grantFlow(activity, authUrl) { grant ->
                    result.set(grant)
                    done.countDown()
                }
            } catch (t: Throwable) {
                Diag.log("silent", "dialog failed: ${t.message}")
                done.countDown()
            }
        }
        done.await(DIALOG_WAIT_SECONDS, TimeUnit.SECONDS)
        lastDialogAt = System.currentTimeMillis()
        return result.get()
    }

    private fun awaitActivity(): Activity? {
        var waited = 0L
        while (waited < ACTIVITY_WAIT_MS) {
            val a: Activity? = runCatching { CommonActivity.activity }.getOrNull()
            if (a != null && !a.isFinishing && !a.isDestroyed) return a
            Thread.sleep(250)
            waited += 250
        }
        Diag.log("silent", "no foreground activity to host the check")
        return null
    }

    /** Runs on the main thread. [onDone] is called exactly once. */
    private fun start(activity: Activity, authUrl: String, onDone: (String?) -> Unit) {
        val root = activity.window?.decorView as? ViewGroup
        if (root == null) {
            onDone(null)
            return
        }
        val density = activity.resources.displayMetrics.density

        val container = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false
        }.apply {
            clipChildren = true
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val web = WebAuth.newWebView(activity).apply {
            isFocusable = false
            setBackgroundColor(0)
        }

        var finished = false
        var elapsed = 0L
        var clickSeen = 0
        var sawAuto = false
        var poll: Runnable? = null

        fun finish(grant: String?) {
            if (finished) return
            finished = true
            poll?.let { main.removeCallbacks(it) }
            runCatching { container.removeAllViews() }
            runCatching { root.removeView(container) }
            runCatching { web.stopLoading() }
            runCatching { web.destroy() }
            Diag.log("silent", if (grant != null) "grant captured in the background" else "silent attempt ended, user needed")
            onDone(grant)
        }

        fun inspect(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val grant = runCatching { Uri.parse(url).getQueryParameter("grant") }.getOrNull()
            if (!grant.isNullOrBlank()) {
                finish(grant)
                return true
            }
            return false
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                inspect(request?.url?.toString())

            @Deprecated("kept for older WebView")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = inspect(url)

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                inspect(url)
            }
        }

        val tick = Runnable {
            if (finished) return@Runnable
            elapsed += POLL_MS
            if (clickSeen >= CLICK_CONFIRMATIONS) {
                Diag.log("silent", "page needs a click after ${elapsed}ms")
                finish(null)
                return@Runnable
            }
            val limit = if (sawAuto) AUTO_TIMEOUT_MS else UNKNOWN_TIMEOUT_MS
            if (elapsed >= limit) {
                Diag.log("silent", "gave up after ${elapsed}ms (auto spinner seen: $sawAuto)")
                finish(null)
                return@Runnable
            }
            if (elapsed % PROBE_EVERY_MS == 0L) {
                probe(web) { state ->
                    if (!finished) when (state) {
                        Probe.CLICK, Probe.BLOCKED -> clickSeen++
                        Probe.AUTO -> { sawAuto = true; clickSeen = 0 }
                        Probe.NONE -> clickSeen = 0
                    }
                }
            }
            poll?.let { main.postDelayed(it, POLL_MS) }
        }
        poll = tick

        container.addView(web, FrameLayout.LayoutParams((360 * density).toInt(), (640 * density).toInt()))
        root.addView(container, 0, ViewGroup.LayoutParams(1, 1))
        Diag.log("silent", "background check started")
        web.loadUrl(authUrl)
        main.postDelayed(tick, POLL_MS)
    }

    private fun probe(web: WebView, onResult: (Probe) -> Unit) {
        try {
            web.evaluateJavascript(PROBE_JS) { raw ->
                val v = raw?.trim()?.trim('"') ?: ""
                onResult(
                    when (v) {
                        "blocked" -> Probe.BLOCKED
                        "click" -> Probe.CLICK
                        "auto" -> Probe.AUTO
                        else -> Probe.NONE
                    }
                )
            }
        } catch (t: Throwable) {
            onResult(Probe.NONE)
        }
    }
}
