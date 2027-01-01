package com.watchuu.vylatube

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast

/**
 * The extension's settings: lists the servers and opens the chosen one in a visible window, where the
 * person completes its human check. The site then remembers this device by a cookie, which the hidden
 * player pages share. Nothing here answers a check by itself.
 */
object HumanCheck {
    private const val STORE = "watchuu_vylatube_checks"

    private fun host(url: String) = Uri.parse(url).host.orEmpty()
    private fun store(c: Context) = c.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    /** Remembers whether the server at [page] last stopped at a human check. */
    fun mark(c: Context, page: String, waiting: Boolean) {
        val s = store(c)
        if (s.getBoolean(host(page), false) != waiting) s.edit().putBoolean(host(page), waiting).apply()
    }

    fun show(c: Context, servers: List<Pair<String, String>>, referer: String) {
        val s = store(c)
        val (waiting, others) = servers.partition { s.getBoolean(host(it.second), false) }
        val sorted = waiting + others
        val names = sorted.map { if (it in waiting) "⚠ ${it.first} - check needed" else it.first }
        AlertDialog.Builder(c)
            .setTitle(if (waiting.isEmpty()) "Human check: pick a server" else "${waiting.size} servers need a human check")
            .setItems(names.toTypedArray()) { _, i -> window(c, sorted, sorted[i], referer) }
            .setNegativeButton("Close", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun window(c: Context, servers: List<Pair<String, String>>, server: Pair<String, String>, referer: String) {
        val web = WebView(c)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportMultipleWindows(true)
        // the pass only counts for the browser name it was given to, so it must be the hidden page's
        web.settings.userAgentString = PagePlayer.UA
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(v: WebView?, dialog: Boolean, gesture: Boolean, msg: Message?) = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, r: WebResourceRequest?): Boolean =
                r == null || r.isForMainFrame || r.url.scheme?.startsWith("http") != true
        }
        val box = FrameLayout(c)
        val high = (c.resources.displayMetrics.heightPixels * (if (com.watchuu.common.WatchuuCf.isTv(c)) 0.52 else 0.6)).toInt()
        box.addView(com.watchuu.common.WatchuuRemote.page(web), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, high))
        PagePlayer.frame(web, server.second, referer)

        AlertDialog.Builder(c)
            .setTitle("${server.first}: complete the check, then Done")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                CookieManager.getInstance().flush()
                mark(c, server.second, false)
                Toast.makeText(c, "Saved. Open the title again to try ${server.first}.", Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("Reload", null)
            .setNegativeButton("Back") { _, _ -> show(c, servers, referer) }
            .setOnDismissListener {
                com.watchuu.common.WatchuuRemote.detach(web)
                web.stopLoading()
                web.destroy()
            }
            .show()
            .getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { PagePlayer.frame(web, server.second, referer) }
    }
}
