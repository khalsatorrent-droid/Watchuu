package com.watchuu.omoiko

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.lagradost.cloudstream3.CommonActivity
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Omoiko sometimes asks for a human check before it gives a video. This shows the site's own page in a
 * window so the person can complete it; the site then remembers this device by a cookie. Nothing here
 * answers the check.
 */
object HumanCheck {
    private const val PAGE = "https://omoiko.com/title/62kttq?ep=2ryjmd"
    private val one = Mutex()

    /** Shows the window and waits until [passed] says the site is satisfied, or the person closes it. */
    suspend fun complete(passed: suspend () -> Boolean): Boolean = one.withLock {
        // someone else may have completed it while this call was waiting
        if (passed()) return@withLock true
        val activity = CommonActivity.activity ?: return@withLock false
        val closed = AtomicBoolean(false)
        val dialog = withContext(Dispatchers.Main) { window(activity) { closed.set(true) } } ?: return@withLock false
        try {
            var before = CookieManager.getInstance().getCookie(PAGE)
            repeat(180) {
                delay(1_000)
                val now = CookieManager.getInstance().getCookie(PAGE)
                // the site is only asked again when its cookies changed, or at the end
                if (closed.get()) return@withLock passed()
                if (now != before) {
                    before = now
                    if (passed()) return@withLock true
                }
            }
            false
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                CookieManager.getInstance().flush()
                runCatching { dialog.dismiss() }
            }
        }
    }

    fun show(c: Context) {
        window(c) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun window(c: Context, onClose: () -> Unit): AlertDialog? = runCatching {
        if (c is Activity && (c.isFinishing || c.isDestroyed)) return@runCatching null
        val web = WebView(c)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportMultipleWindows(true)
        // the pass only counts for the browser name it was given to
        web.settings.userAgentString = OmoikoProvider.UA
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(v: WebView?, dialog: Boolean, gesture: Boolean, msg: Message?) = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, r: WebResourceRequest?): Boolean =
                r == null || (r.isForMainFrame && r.url.host != "omoiko.com") || r.url.scheme?.startsWith("http") != true
        }
        val box = FrameLayout(c)
        val high = (c.resources.displayMetrics.heightPixels * (if (com.watchuu.common.WatchuuCf.isTv(c)) 0.52 else 0.6)).toInt()
        box.addView(com.watchuu.common.WatchuuRemote.page(web), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, high))
        web.loadUrl(PAGE)
        AlertDialog.Builder(c)
            .setTitle("Omoiko: complete the check if one shows, then Done")
            .setView(box)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                CookieManager.getInstance().flush()
                com.watchuu.common.WatchuuRemote.detach(web)
                web.stopLoading()
                web.destroy()
                onClose()
            }
            .show()
    }.onFailure { Log.w("Omoiko", "check window: $it") }.getOrNull()
}
