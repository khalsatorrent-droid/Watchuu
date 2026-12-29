package com.watchuu.primewire

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import com.watchuu.common.WatchuuCf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * PrimeWire's Cloudflare check.
 *
 * A title's pages and its server list are plain HTML/JSON, but the address behind each server
 * (/links/go/...) is handed out only after a "Verify you are human" check. That check wants a
 * person, so the real page opens in a visible window: the user ticks the box once, the window
 * closes by itself when Cloudflare lets the page through, and the pass (the browser's cookies
 * plus its user agent) is reused for later requests until it expires.
 */
object PrimeWireGate {
    private const val TAG = "PrimeWireGate"
    private const val FALLBACK_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val CHALLENGE = Regex(
        "just a moment|attention required|security verification|checking your browser|verify you are human|challenge-platform|cf-challenge|cf-turnstile|challenges\\.cloudflare\\.com",
        RegexOption.IGNORE_CASE,
    )

    private val READY_JS =
        "(function(){try{var t=document.title||'';" +
            "if(/just a moment|attention required|security verification|checking your browser|un instant|einen moment/i.test(t))return false;" +
            "if(document.readyState!=='complete')return false;" +
            "if(document.querySelector('#challenge-form,#cf-challenge-running,#challenge-stage,#challenge-body-text,iframe[src*=\"challenges.cloudflare.com\"]'))return false;" +
            "return true;}catch(e){return false;}})()"

    private val main = Handler(Looper.getMainLooper())
    private val solveLock = Mutex()

    @Volatile private var defaultUa: String? = null
    @Volatile private var lastSolvedAt = 0L
    @Volatile private var declinedAt = 0L

    private fun activity(): Activity? = try {
        CommonActivity.activity
    } catch (_: Throwable) {
        null
    }

    /** The WebView's own user agent; Cloudflare ties the pass to it, so requests reuse it. */
    fun userAgent(): String {
        defaultUa?.let { return it }
        val ctx: Context? = try {
            activity()
        } catch (_: Throwable) {
            null
        }
        val ua = try {
            ctx?.let { WebSettings.getDefaultUserAgent(it) }
        } catch (_: Throwable) {
            null
        } ?: FALLBACK_UA
        defaultUa = ua
        return ua
    }

    fun cookie(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    fun hasClearance(url: String): Boolean = cookie(url)?.contains("cf_clearance") == true

    private fun headers(url: String, referer: String?): Map<String, String> = buildMap {
        put("User-Agent", userAgent())
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9")
        if (referer != null) put("Referer", referer)
        cookie(url)?.let { put("Cookie", it) }
    }

    private class Answer(val text: String, val challenge: Boolean)

    private suspend fun request(url: String, referer: String?, timeout: Long): Answer {
        val res = app.get(url, headers = headers(url, referer), timeout = timeout)
        val text = res.text
        val mitigated = res.headers["cf-mitigated"]?.equals("challenge", ignoreCase = true) == true
        val looksLikeCheck = (res.code == 403 || res.code == 503 || res.code == 429 || mitigated) &&
            CHALLENGE.containsMatchIn(text.take(6000))
        return Answer(text, mitigated || looksLikeCheck)
    }

    /** GET [url]; if Cloudflare answers with its check, let the user tick it and try once more. */
    suspend fun fetch(url: String, referer: String? = null, timeout: Long = 30L): String {
        val first = request(url, referer, timeout)
        if (!first.challenge) return first.text
        if (solve(url, referer)) {
            val second = request(url, referer, timeout)
            if (!second.challenge) return second.text
        }
        return first.text
    }

    private suspend fun solve(url: String, referer: String?): Boolean {
        if (System.currentTimeMillis() - lastSolvedAt < 10_000L) return true
        return solveLock.withLock {
            if (System.currentTimeMillis() - lastSolvedAt < 10_000L) return@withLock true
            if (System.currentTimeMillis() - declinedAt < 30_000L) return@withLock false
            val act = activity() ?: return@withLock false
            if (act.isFinishing) return@withLock false
            val done = CompletableDeferred<Boolean>()
            withContext(Dispatchers.Main) { openWindow(act, done, url, referer) }
            val ok = withTimeoutOrNull(5 * 60_000L) { done.await() } ?: false
            if (ok) lastSolvedAt = System.currentTimeMillis() else declinedAt = System.currentTimeMillis()
            ok
        }
    }

    @SuppressLint("SetTextI18n")
    private fun openWindow(act: Activity, done: CompletableDeferred<Boolean>, url: String, referer: String?) {
        try {
            CookieManager.getInstance().setAcceptCookie(true)
        } catch (_: Throwable) {
        }
        val density = act.resources.displayMetrics.density
        val dialog = Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = (10 * density).toInt()
            setPadding(p, p, p, p)
            setBackgroundColor(Color.rgb(30, 30, 30))
        }
        val info = TextView(act).apply {
            text = "PrimeWire: tick \"Verify you are human\" below. This window closes by itself when done."
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = Button(act).apply {
            text = "Close"
            isAllCaps = false
        }
        bar.addView(info)
        bar.addView(close)

        val wv = WebView(act)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(WatchuuCf.solverView(act, wv), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(root)

        var finished = false
        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            try {
                CookieManager.getInstance().flush()
            } catch (_: Throwable) {
            }
            try {
                wv.stopLoading()
                wv.destroy()
            } catch (_: Throwable) {
            }
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (_: Throwable) {
            }
            done.complete(ok)
            try {
                CommonActivity.showToast(
                    if (ok) "PrimeWire: check passed" else "PrimeWire: check not completed",
                    android.widget.Toast.LENGTH_LONG,
                )
            } catch (_: Throwable) {
            }
        }

        val passed = { hasClearance(url) }

        close.setOnClickListener { finish(passed()) }
        dialog.setOnDismissListener { finish(passed()) }

        var readyCount = 0
        val poll = object : Runnable {
            override fun run() {
                if (finished) return
                try {
                    wv.evaluateJavascript(READY_JS) { raw ->
                        try {
                            // Two checks in a row: the cookie is set and the page is no longer the check.
                            readyCount = if (raw == "true" && passed()) readyCount + 1 else 0
                            if (readyCount >= 2) {
                                info.text = "Passed - closing..."
                                main.postDelayed({ if (!finished) finish(true) }, 700L)
                            } else if (!finished) {
                                main.postDelayed(this, 1000L)
                            }
                        } catch (_: Throwable) {
                            if (!finished) main.postDelayed(this, 1000L)
                        }
                    }
                } catch (_: Throwable) {
                    if (!finished) main.postDelayed(this, 1000L)
                }
            }
        }
        try {
            dialog.show()
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            val extra = if (referer != null) mapOf("Referer" to referer) else emptyMap()
            wv.loadUrl(url, extra)
            main.postDelayed(poll, 1500L)
        } catch (_: Throwable) {
            finish(false)
        }
    }
}
