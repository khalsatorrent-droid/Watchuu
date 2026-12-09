package com.watchuu.monochrome

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Monochrome's playback session, read from the site's bundle (assets/index-*.js) on 2026-12-09.
 *
 * Every file on search-api / tracks / senl.monochrome.st now needs `?s=<session>`; without it the
 * answer is 401, which is why the extension stopped playing. The site gets a session like this:
 *
 *   1. Cloudflare Turnstile, sitekey 0x4AAAAAAGmew3RJQYpSCpQZ, appearance "interaction-only" -
 *      normally invisible, it only asks for a tick when Cloudflare is unsure of the visitor
 *   2. POST https://search-api.monochrome.st/session  {"token": <turnstile token>}
 *        -> {"session": "...", "expires": <unix seconds>}          (about ten hours)
 *   3. it renews 30 minutes before `expires` (M0 = 1800)
 *
 * The widget runs in a WebView whose page address is https://monochrome.st/challenge, so
 * Cloudflare sees the site's own origin. A hidden WebView is tried first; if Cloudflare wants an
 * interaction, or nothing comes back in time, a small window shows the check for one tap. The
 * session is kept on the device and reused until it is close to expiry.
 */
object MonochromeSession {
    private const val SITEKEY = "0x4AAAAAAGmew3RJQYpSCpQZ"
    private const val SESSION_URL = "https://search-api.monochrome.st/session"
    private const val ORIGIN = "https://monochrome.st"
    private const val RENEW_EARLY_S = 1800L

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null
    private val lock = Mutex()

    /** Why the last attempt failed, for the settings screen. */
    @Volatile
    var lastProblem: String? = null
        private set

    fun init(context: Context) {
        appContext = context.applicationContext
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("monochrome_session", Context.MODE_PRIVATE)
    }

    private fun now() = System.currentTimeMillis() / 1000

    /** A session that is still good for more than half an hour, or null. */
    fun current(): String? {
        val p = prefs ?: return null
        val s = p.getString("session", null)?.takeIf { it.isNotBlank() } ?: return null
        return if (p.getLong("expires", 0L) - RENEW_EARLY_S > now()) s else null
    }

    fun expiresInMinutes(): Long = ((prefs?.getLong("expires", 0L) ?: 0L) - now()) / 60

    fun forget() {
        prefs?.edit()?.remove("session")?.remove("expires")?.apply()
    }

    /**
     * Returns a usable session, getting a new one if needed. [allowWindow] lets the visible check
     * appear when the hidden one cannot finish (true when the user is waiting on playback).
     */
    suspend fun ensure(allowWindow: Boolean = true): String? = lock.withLock {
        current()?.let { return@withLock it }
        val token = withTimeoutOrNull(15_000L) { solve(visible = false) }
            ?: if (allowWindow) withTimeoutOrNull(120_000L) { solve(visible = true) } else null
        if (token == null) {
            lastProblem = lastProblem ?: "The playback check did not finish"
            return@withLock null
        }
        exchange(token)
    }

    /** Step 2: trade the Turnstile token for the playback session. */
    private suspend fun exchange(token: String): String? {
        return try {
            val r = app.post(
                SESSION_URL,
                headers = mapOf(
                    "Origin" to ORIGIN,
                    "Referer" to "$ORIGIN/",
                    "Accept" to "application/json",
                ),
                requestBody = JSONObject().put("token", token).toString().toRequestBody("application/json".toMediaType()),
                timeout = 20L,
            )
            val j = runCatching { JSONObject(r.text) }.getOrNull()
            val session = j?.optString("session").orEmpty()
            if (r.code !in 200..299 || session.isBlank()) {
                lastProblem = "Session refused (HTTP ${r.code}) ${j?.optString("error").orEmpty()}".trim()
                return null
            }
            // the site's own fallback when `expires` is missing: now + 30 min + 10 min
            val expires = j?.optLong("expires", 0L)?.takeIf { it > 0 } ?: (now() + RENEW_EARLY_S + 600)
            prefs?.edit()?.putString("session", session)?.putLong("expires", expires)?.apply()
            lastProblem = null
            session
        } catch (e: Throwable) {
            lastProblem = "Session request failed: ${e.message}"
            null
        }
    }

    private fun page(): String = """
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;background:#111;color:#eee;font-family:sans-serif;display:flex;align-items:center;justify-content:center;min-height:80px}</style>
        </head><body><div id="w"></div>
        <script>
        window.onTurnstile = function () {
          turnstile.render('#w', {
            sitekey: '$SITEKEY',
            appearance: 'interaction-only',
            'timeout-callback': function () { turnstile.reset(); }
          });
        };
        </script>
        <script src="https://challenges.cloudflare.com/turnstile/v0/api.js?onload=onTurnstile&render=explicit" async defer></script>
        </body></html>
    """.trimIndent()

    /**
     * Reads the widget state from the page: "t:<token>" once Turnstile has passed, "i" while it shows a
     * box to tick, "" while it is still working.
     */
    private const val PROBE = "(function(){try{" +
        "var t=window.turnstile&&turnstile.getResponse&&turnstile.getResponse();" +
        "if(t)return 't:'+t;" +
        "var f=document.querySelector('#w iframe');" +
        "return f&&f.offsetHeight>20?'i':'';" +
        "}catch(e){return ''}})()"

    /** Holds the WebView on screen without showing it, so Cloudflare's widget really runs. */
    private fun attachHidden(act: Activity, wv: WebView): ViewGroup? {
        val root = act.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val d = act.resources.displayMetrics.density
        wv.alpha = 0f
        wv.isFocusable = false
        root.addView(wv, ViewGroup.LayoutParams((300 * d).toInt(), (80 * d).toInt()))
        return root
    }

    /**
     * Step 1: run Turnstile and wait for its token.
     *
     * v6 drew its own copy of the widget into an unattached WebView. That WebView was never on
     * screen, so Cloudflare's frame often never finished, and every play waited 25 s for nothing
     * before the window opened. Now the WebView is attached to the screen (invisible for the quiet
     * attempt) and the token is read straight from the widget, the way the site's own check page
     * (https://monochrome.st/challenge, embedded by its desktop app) is read.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun solve(visible: Boolean): String? {
        val token = CompletableDeferred<String?>()
        var webView: WebView? = null
        var host: ViewGroup? = null
        var dialog: AlertDialog? = null
        try {
            withContext(Dispatchers.Main) {
                val act: Activity? = CommonActivity.activity
                if (visible && act == null) {
                    lastProblem = "No screen to show the playback check on"
                    token.complete(null)
                    return@withContext
                }
                val ctx: Context = act ?: appContext ?: run {
                    token.complete(null)
                    return@withContext
                }
                val wv = WebView(ctx)
                webView = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                wv.webViewClient = WebViewClient()
                // The widget is drawn on the site's own origin. Loading monochrome.st/challenge by
                // address is not used: a WebView that ever opened the site gets its service worker,
                // which answers every page with the full app instead of the check page.
                wv.loadDataWithBaseURL("$ORIGIN/challenge", page(), "text/html", "utf-8", null)

                if (!visible && act != null) host = attachHidden(act, wv)
                if (visible && act != null) {
                    val box = LinearLayout(act).apply {
                        orientation = LinearLayout.VERTICAL
                        val p = (16 * act.resources.displayMetrics.density).toInt()
                        setPadding(p, p, p, p)
                        addView(TextView(act).apply {
                            text = "Monochrome asks for a quick check before playback. If a box appears, tick it."
                            textSize = 14f
                        })
                        addView(wv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (90 * act.resources.displayMetrics.density).toInt()))
                    }
                    dialog = AlertDialog.Builder(act)
                        .setView(box)
                        .setNegativeButton("Cancel") { _, _ -> token.complete(null) }
                        .setOnCancelListener { token.complete(null) }
                        .show()
                }

                // poll the widget twice a second
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                val poll = object : Runnable {
                    override fun run() {
                        if (token.isCompleted) return
                        runCatching {
                            wv.evaluateJavascript(PROBE) { raw ->
                                val v = raw?.trim('"').orEmpty()
                                when {
                                    v.startsWith("t:") && v.length > 10 -> token.complete(v.substring(2))
                                    // the quiet attempt cannot be ticked: hand over to the window
                                    v == "i" && !visible -> {
                                        lastProblem = null
                                        token.complete(null)
                                    }
                                }
                            }
                        }
                        if (!token.isCompleted) handler.postDelayed(this, 500L)
                    }
                }
                handler.postDelayed(poll, 800L)
            }
            return token.await()
        } finally {
            // runs even when the attempt was timed out, so the WebView never leaks
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching { dialog?.dismiss() }
                runCatching { host?.removeView(webView) }
                runCatching { webView?.stopLoading(); webView?.destroy() }
            }
        }
    }
}
