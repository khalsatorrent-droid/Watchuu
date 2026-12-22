package com.watchuu.ramenflix

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Transport for ramenflix.com.
 *
 * The site itself sits behind a Cloudflare challenge, so requests go through the rungs chosen in
 * the extension settings (see [RamenflixSettings.Mode]):
 *   1. plain HTTP carrying the cookies the WebView has already earned
 *   2. Cloudstream's own CloudflareKiller
 *   3. a hidden WebView that loads the site and runs fetch() from inside the page
 *   4. a visible solver window: the real site opens, the box is ticked, cf_clearance is kept
 *
 * The anime API (animeapi.ramenflix.com) answers plain requests today; if it ever starts
 * challenging, the same rungs cover it. A pasted cookie in the settings skips rungs 2-4.
 */
object RamenflixBrowser {
    const val SITE = "https://ramenflix.com"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** Once a solve has worked, the clearance lasts a while - do not re-prompt for it. */
    private const val SOLVED_TRUST_MS = 10 * 60_000L

    /** After a window is dismissed unsolved, do not nag again immediately. */
    private const val PROMPT_BACKOFF_MS = 60_000L

    private var ctx: Context? = null
    private var hidden: WebView? = null
    private val domLock = Mutex()

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Pair<Int, String>>>()

    @Volatile
    private var solving: CompletableDeferred<Boolean>? = null
    private val solveLock = Mutex()
    @Volatile
    private var lastSolvedAt = 0L
    @Volatile
    private var lastSolvedHost = ""
    @Volatile
    private var lastPromptAt = 0L

    private val killer by lazy { CloudflareKiller() }

    fun init(context: Context) {
        if (ctx == null) ctx = context.applicationContext
    }

    /** Custom user agent when one is set, otherwise the built-in one. */
    fun userAgent(): String = RamenflixSettings.customUa.ifBlank { UA }

    // ------------------------------------------------------------------ entry point

    /** GET a url as text, going through Cloudflare the way the settings say. */
    suspend fun get(url: String, referer: String = "$SITE/"): String {
        plain(url, referer)?.let { return it }

        when (RamenflixSettings.mode) {
            RamenflixSettings.Mode.COOKIE -> Unit

            RamenflixSettings.Mode.CLOUDSTREAM -> {
                viaKiller(url, referer)?.let { return it }
            }

            RamenflixSettings.Mode.HIDDEN -> {
                fetchInPage(url)?.let { (code, body) -> if (ok(code, body)) return body }
            }

            RamenflixSettings.Mode.SOLVER -> {
                if (solveIfAllowed()) {
                    plain(url, referer)?.let { return it }
                    fetchInPage(url)?.let { (code, body) -> if (ok(code, body)) return body }
                }
            }

            RamenflixSettings.Mode.AUTO -> {
                viaKiller(url, referer)?.let { return it }
                if (!hasClearance()) solveIfAllowed()
                plain(url, referer)?.let { return it }
                fetchInPage(url)?.let { (code, body) -> if (ok(code, body)) return body }
            }
        }

        throw ErrorLoadingException(
            if (RamenflixSettings.mode == RamenflixSettings.Mode.COOKIE)
                "Ramenflix: the pasted cookie was rejected. Paste a fresh cf_clearance + matching user agent in the extension settings."
            else
                "Ramenflix: Cloudflare did not let the request through. Open Extensions > Ramenflix > settings and tap \"Solve Cloudflare now\"."
        )
    }

    private suspend fun solveIfAllowed(): Boolean =
        RamenflixSettings.autoPrompt && solveInteractive(RamenflixSettings.currentActivity())

    private fun ok(code: Int, body: String): Boolean =
        code in 200..299 && !isChallenge(code, body)

    // ------------------------------------------------------------------ rung 1

    private suspend fun plain(url: String, referer: String): String? = try {
        val res = app.get(url, headers = headers(url, referer), timeout = 25L)
        if (ok(res.code, res.text)) res.text else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun headers(url: String, referer: String): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = userAgent()
        h["Referer"] = referer
        h["Accept-Language"] = "en-US,en;q=0.9"
        h["Accept"] = if (url.contains("/api/") || url.contains("animeapi.")) {
            "application/json, text/plain, */*"
        } else {
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        }
        val manual = RamenflixSettings.manualCookie
        val jar = cookiesFor(url).orEmpty()
        val combined = listOf(manual, jar).filter { it.isNotBlank() }.joinToString("; ")
        if (combined.isNotBlank()) h["Cookie"] = combined
        return h
    }

    // ------------------------------------------------------------------ rung 2

    private suspend fun viaKiller(url: String, referer: String): String? = try {
        val res = app.get(
            url,
            headers = mapOf("User-Agent" to userAgent(), "Referer" to referer),
            interceptor = killer,
            timeout = 40L,
        )
        if (ok(res.code, res.text)) res.text else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    // ------------------------------------------------------------------ rung 3: hidden browser

    private class Bridge {
        @android.webkit.JavascriptInterface
        fun onFetched(id: String, status: Int, body: String) {
            pending.remove(id)?.complete(Pair(status, body))
        }
    }

    private fun cookiesFor(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)?.ifBlank { null }
    } catch (_: Throwable) {
        null
    }

    private fun applyManualCookie() {
        val raw = RamenflixSettings.manualCookie
        if (raw.isBlank()) return
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            raw.split(";").map { it.trim() }.filter { it.contains("=") }.forEach {
                cm.setCookie(SITE, "$it; path=/; secure")
            }
            cm.flush()
        } catch (_: Throwable) {
        }
    }

    fun hasClearance(url: String = SITE): Boolean = try {
        applyManualCookie()
        CookieManager.getInstance().getCookie(url)?.contains("cf_clearance") == true
    } catch (_: Throwable) {
        RamenflixSettings.manualCookie.contains("cf_clearance")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHidden(context: Context): WebView {
        applyManualCookie()
        val wv = WebView(context)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = userAgent()
        }
        try {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
        } catch (_: Throwable) {
        }
        val dm = context.resources.displayMetrics
        wv.layout(0, 0, dm.widthPixels.coerceAtLeast(360), dm.heightPixels.coerceAtLeast(640))
        wv.addJavascriptInterface(Bridge(), "rfBridge")
        wv.webViewClient = object : WebViewClient() {}
        wv.loadUrl(SITE, mapOf("X-Requested-With" to ""))
        return wv
    }

    private fun destroyHidden() {
        val wv = hidden ?: return
        hidden = null
        try {
            com.watchuu.common.WatchuuCf.release(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.removeJavascriptInterface("rfBridge")
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    private suspend fun eval(wv: WebView?, js: String): String? = withContext(Dispatchers.Main) {
        if (wv == null) return@withContext null
        val d = CompletableDeferred<String?>()
        try {
            wv.evaluateJavascript(js) { value -> d.complete(value) }
        } catch (_: Throwable) {
            d.complete(null)
        }
        withTimeoutOrNull(5_000L) { d.await() }
    }

    private const val READY_JS =
        "(function(){try{return document.readyState!=='loading'&&" +
            "!/just a moment|attention required|security verification|einen moment|un instant/i.test(document.title)&&" +
            "!document.querySelector('#challenge-form,#cf-challenge-running,#challenge-stage')}catch(e){return false}})()"

    /** Opens (or reuses) the hidden page and waits until Cloudflare lets it through. */
    private suspend fun ensure(timeoutMs: Long = RamenflixSettings.timeoutSec * 1000L): Boolean = domLock.withLock {
        val context = ctx
            ?: try { CommonActivity.activity?.applicationContext } catch (_: Throwable) { null }
            ?: return@withLock false
        withContext(Dispatchers.Main) {
            if (hidden == null) hidden = createHidden(context)
        }
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (eval(hidden, READY_JS) == "true") {
                try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
                return@withLock true
            }
            com.watchuu.common.WatchuuCf.nudge(hidden)
            delay(700L)
        }
        withContext(Dispatchers.Main) { destroyHidden() }
        false
    }

    /** fetch() from inside the (already cleared) page. Returns status + body, or null. */
    private suspend fun fetchInPage(url: String, timeoutMs: Long = 25_000L): Pair<Int, String>? {
        if (!ensure()) return null
        val id = UUID.randomUUID().toString()
        val d = CompletableDeferred<Pair<Int, String>>()
        pending[id] = d
        val js = "(function(){var id=" + JSONObject.quote(id) + ";fetch(" + JSONObject.quote(url) +
            ",{credentials:'include'}).then(function(r){return r.text().then(function(t){rfBridge.onFetched(id,r.status,t)})})" +
            ".catch(function(e){rfBridge.onFetched(id,0,String(e))})})()"
        eval(hidden, js)
        val r = withTimeoutOrNull(timeoutMs) { d.await() }
        pending.remove(id)
        return r
    }

    // ------------------------------------------------------------------ rung 4: visible solver

    /**
     * Shows the real site full-screen so the challenge can be ticked. Closes by itself once the
     * page is through and a cf_clearance cookie exists. Concurrent callers share one window.
     */
    suspend fun solveInteractive(activity: Activity?, url: String = SITE): Boolean {
        val host = hostOf(url)
        solving?.let { return it.await() }
        val result = solveLock.withLock {
            solving?.let { return@withLock it.await() }
            if (lastSolvedHost == host && System.currentTimeMillis() - lastSolvedAt < SOLVED_TRUST_MS) {
                return@withLock true
            }
            if (System.currentTimeMillis() - lastPromptAt < PROMPT_BACKOFF_MS) return@withLock false
            lastPromptAt = System.currentTimeMillis()

            var act = activity ?: RamenflixSettings.currentActivity()
            var waited = 0
            while (act == null && waited < 6_000) {
                delay(500L)
                waited += 500
                act = RamenflixSettings.currentActivity()
            }
            if (act == null) return@withLock false

            val d = CompletableDeferred<Boolean>()
            solving = d
            withContext(Dispatchers.Main) { openSolver(act, d, url) }
            val ok = withTimeoutOrNull(5 * 60_000L) { d.await() } ?: false
            solving = null
            ok
        }
        if (result) {
            lastSolvedAt = System.currentTimeMillis()
            lastSolvedHost = host
            withContext(Dispatchers.Main) { destroyHidden() }
        }
        return result
    }

    private fun openSolver(act: Activity, done: CompletableDeferred<Boolean>, startUrl: String) {
        if (act.isFinishing) {
            done.complete(false)
            return
        }
        applyManualCookie()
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
            text = "Ramenflix: tick \"Verify you are human\" below if it is shown. " +
                "This window closes by itself once the check passes."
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
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgent()
        }
        try {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
        } catch (_: Throwable) {
        }

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(com.watchuu.common.WatchuuCf.solverView(act, wv), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(root)

        var finished = false
        fun finish(success: Boolean) {
            if (finished) return
            finished = true
            try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
            try { wv.stopLoading(); wv.destroy() } catch (_: Throwable) {}
            try { if (dialog.isShowing) dialog.dismiss() } catch (_: Throwable) {}
            done.complete(success)
            RamenflixSettings.toast(if (success) "Ramenflix: Cloudflare passed" else "Ramenflix: challenge not passed")
        }

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (hasClearance(startUrl)) finish(true)
            }
        }

        close.setOnClickListener { finish(hasClearance(startUrl)) }
        dialog.setOnDismissListener { finish(hasClearance(startUrl)) }

        dialog.show()
        com.watchuu.common.WatchuuCf.autoTap(wv) { finished }
        wv.loadUrl(startUrl)

        // a tick can pass without a new page load, so poll for the cookie as well
        wv.postDelayed(object : Runnable {
            private var ticks = 0
            override fun run() {
                if (finished) return
                if (hasClearance(startUrl)) {
                    finish(true)
                    return
                }
                if (++ticks < 120) wv.postDelayed(this, 1_000L)
            }
        }, 2_000L)
    }

    // ------------------------------------------------------------------ helpers

    private fun hostOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.get(1) ?: SITE

    /**
     * A page is judged by what it says. A 2xx JSON answer is always fine; an HTML page is a
     * challenge only when it carries the challenge markers (the passive Cloudflare script alone
     * is on every page, so that string is not enough).
     */
    fun isChallenge(code: Int, body: String?): Boolean {
        if (body == null) return true
        val trimmed = body.trimStart()
        if (code in 200..299) {
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
            if (!trimmed.startsWith("<")) return false
        }
        val head = body.take(6000)
        return code == 403 || code == 503 || code == 429 ||
            head.contains("Just a moment", true) ||
            head.contains("Performing security verification", true) ||
            head.contains("Attention Required", true) ||
            (head.contains("challenge-platform", true) && head.contains("cf_chl", true))
    }

    /** Reports what a plain request currently gets, for the settings screen. */
    suspend fun test(): String {
        val cookie = if (hasClearance()) "present" else "absent"
        val res = try {
            app.get("$SITE/home", headers = headers("$SITE/home", "$SITE/"), timeout = 20L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return if (res == null) {
            "No response from the site.\ncf_clearance cookie: $cookie\nUser agent:\n${userAgent()}"
        } else {
            buildString {
                append("HTTP ").append(res.code).append('\n')
                append("Body: ").append(res.text.length).append(" chars\n")
                append("Challenge page: ").append(if (isChallenge(res.code, res.text)) "yes" else "no").append('\n')
                append("cf_clearance cookie: ").append(cookie).append('\n')
                append("Mode: ").append(RamenflixSettings.mode.label).append('\n')
                append("User agent:\n").append(userAgent())
            }
        }
    }

    /** Drops the hidden browser, and optionally the stored cookies. */
    suspend fun reset(clearCookies: Boolean, uaChanged: Boolean = false) {
        withContext(Dispatchers.Main) { destroyHidden() }
        if (clearCookies) {
            try {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            } catch (_: Throwable) {
            }
            lastSolvedAt = 0L
            lastPromptAt = 0L
        } else if (uaChanged) {
            lastSolvedAt = 0L
        }
    }
}
