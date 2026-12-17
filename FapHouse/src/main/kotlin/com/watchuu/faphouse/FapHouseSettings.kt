package com.watchuu.faphouse

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.InputType
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Settings for the FapHouse extension.
 *
 * The cookies field is optional: paste the Cookie header of a logged-in FapHouse
 * session (e.g. "PHPSESSID=...; prs=...; ...") and premium videos will be requested
 * with that session. Without it the extension still browses the site and plays the
 * public trailers.
 */
object FapHouseSettings {
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val KEY_DEBUG_LOG = "debug_log"
    private const val KEY_COOKIES = "cookies"

    // In-memory log buffer (last N entries)
    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    @Volatile
    var lastLinkReport: String = "No video played yet."

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("faphouse_settings", Context.MODE_PRIVATE)
        }
    }

    var debugLog: Boolean
        get() = prefs?.getBoolean(KEY_DEBUG_LOG, true) ?: true
        set(v) { prefs?.edit()?.putBoolean(KEY_DEBUG_LOG, v)?.apply() }

    /** Raw Cookie header for a logged-in FapHouse session, or blank for anonymous. */
    var cookies: String
        get() = prefs?.getString(KEY_COOKIES, "") ?: ""
        set(v) { prefs?.edit()?.putString(KEY_COOKIES, v.trim())?.apply() }

    fun appendLog(msg: String) {
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg")
        }
    }

    fun getLogs(): String {
        synchronized(logBuffer) {
            return if (logBuffer.isEmpty()) "No logs yet. Play a video with debug logging enabled."
            else logBuffer.joinToString("\n")
        }
    }

    fun clearLogs() {
        synchronized(logBuffer) { logBuffer.clear() }
    }

    fun toast(msg: String) {
        scope.launch(Dispatchers.Main) {
            try {
                CommonActivity.showToast(msg, Toast.LENGTH_LONG)
            } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ dialog

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun show(context: Context) {
        val act = (context as? android.app.Activity)
            ?: try { CommonActivity.activity } catch (_: Throwable) { null }
            ?: return
        init(act)
        val pad = dp(act, 16)

        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(act).apply {
            text = "FapHouse Settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        root.addView(TextView(act).apply {
            text = "Videos from faphouse2.com. Anonymous requests play the public trailers; paste your FapHouse session cookies to play premium videos."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

        root.addView(TextView(act).apply {
            text = "Session cookies (optional)"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        })
        val etCookies = EditText(act).apply {
            setText(cookies)
            hint = "PHPSESSID=...; prs=...; ..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            textSize = 11f
            setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 8))
        }
        root.addView(etCookies)
        root.addView(TextView(act).apply {
            text = "Copy the Cookie request header from your logged-in FapHouse session (browser dev tools or a cookie export app). Leave empty to stay anonymous."
            textSize = 11f
            alpha = 0.6f
            setPadding(dp(act, 4), 0, 0, dp(act, 12))
        })

        val cbDebug = CheckBox(act).apply {
            text = "Enable debug logging"
            isChecked = debugLog
            setPadding(0, 0, 0, dp(act, 4))
        }
        root.addView(cbDebug)
        root.addView(TextView(act).apply {
            text = "When enabled, all requests and responses are logged. Use \"View Logs\" to see them."
            textSize = 11f
            alpha = 0.6f
            setPadding(dp(act, 4), 0, 0, dp(act, 12))
        })

        fun button(t: String, onClick: () -> Unit) = Button(act).apply {
            text = t
            isAllCaps = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(act, 4) }
        }

        root.addView(button("View Debug Logs") {
            val logs = getLogs()
            val logView = TextView(act).apply {
                text = logs
                textSize = 10f
                setTypeface(Typeface.MONOSPACE)
                setPadding(dp(act, 12), dp(act, 12), dp(act, 12), dp(act, 12))
                movementMethod = ScrollingMovementMethod()
                setTextIsSelectable(true)
            }
            val logScroll = ScrollView(act).apply {
                addView(logView)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(act, 400)
                )
            }
            AlertDialog.Builder(act)
                .setTitle("FapHouse Debug Log (${logBuffer.size} entries)")
                .setView(logScroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ ->
                    clearLogs()
                    Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Copy") { _, _ ->
                    try {
                        val clip = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clip.setPrimaryClip(android.content.ClipData.newPlainText("FapHouse Logs", logs))
                        Toast.makeText(act, "Logs copied to clipboard", Toast.LENGTH_SHORT).show()
                    } catch (_: Throwable) {
                        Toast.makeText(act, "Failed to copy", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        })

        root.addView(button("Show Last Link Report") {
            AlertDialog.Builder(act)
                .setTitle("Last Link Report")
                .setMessage(lastLinkReport)
                .setPositiveButton("OK", null)
                .show()
        })

        val scroll = ScrollView(act).apply { addView(root) }
        AlertDialog.Builder(act)
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                cookies = etCookies.text.toString()
                debugLog = cbDebug.isChecked
                Toast.makeText(act, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
