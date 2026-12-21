package com.watchuu.flixoid

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings of the Flixoid extension: the Cloudflare bypass, a connection test and a debug log.
 * Open it from Extensions -> Flixoid -> the gear icon.
 */
object FlixoidSettings {
    private const val SITE = "https://api.tmdb.org/3"
    private const val MAX_LINES = 400
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lines = ArrayDeque<String>()

    @Volatile
    var lastLinkReport: String = "No episode played yet."

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("flixoid_settings", Context.MODE_PRIVATE)
        }
    }

    private fun get(key: String, def: Boolean): Boolean = prefs?.getBoolean(key, def) ?: def
    private fun set(key: String, value: Boolean) {
        prefs?.edit()?.putBoolean(key, value)?.apply()
    }

    /** Send the requests through CloudflareKiller. */
    var useCloudflare: Boolean
        get() = get("use_cloudflare", false)
        set(value) = set("use_cloudflare", value)

    /** Keep a log of the requests, answers and errors. */
    var debugLog: Boolean
        get() = get("debug_log", true)
        set(value) = set("debug_log", value)

    fun log(message: String) {
        if (!debugLog) return
        synchronized(lines) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + message)
        }
    }

    fun logs(): String = synchronized(lines) {
        if (lines.isEmpty()) "Nothing logged yet. Turn the debug log on and use the extension."
        else lines.joinToString("\n")
    }

    fun clearLogs() = synchronized(lines) { lines.clear() }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun show(context: Context) {
        val act = (context as? Activity)
            ?: try { CommonActivity.activity } catch (_: Throwable) { null }
            ?: return
        init(act)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 16), dp(act, 16), dp(act, 16))
        }
        fun header(text: String) = TextView(act).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            textSize = 15f
            setPadding(0, dp(act, 12), 0, dp(act, 4))
        }
        fun button(text: String, onClick: () -> Unit) = Button(act).apply {
            this.text = text
            isAllCaps = false
            setOnClickListener { onClick() }
        }

        root.addView(TextView(act).apply {
            text = "Flixoid settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        })

        root.addView(header("Cloudflare"))
        val cbCf = CheckBox(act).apply {
            text = "Use the Cloudflare bypass (CloudflareKiller)"
            isChecked = useCloudflare
        }
        root.addView(cbCf)
        val cfStatus = TextView(act).apply {
            text = "When the site shows a challenge, the bypass solves it in a hidden web view."
            textSize = 12f
        }
        root.addView(cfStatus)
        root.addView(button("Test the site connection") {
            cfStatus.text = "Testing..."
            scope.launch {
                val message = try {
                    val res = app.get(SITE, timeout = 25L)
                    "HTTP " + res.code + " - " + res.text.length + " chars" +
                        if (res.code in 200..299) "" else " (blocked?)"
                } catch (e: Throwable) {
                    "Failed: " + (e.message ?: e.javaClass.simpleName)
                }
                withContext(Dispatchers.Main) { cfStatus.text = message }
            }
        })

        root.addView(header("Last playback"))
        root.addView(button("Show the last link report") {
            AlertDialog.Builder(act)
                .setTitle("Last link report")
                .setMessage(lastLinkReport)
                .setPositiveButton("OK", null)
                .show()
        })

        root.addView(header("Debug log"))
        val cbLog = CheckBox(act).apply {
            text = "Keep a debug log (requests, answers, errors)"
            isChecked = debugLog
        }
        root.addView(cbLog)
        root.addView(button("View the log") {
            val view = TextView(act).apply {
                text = logs()
                textSize = 10f
                setTypeface(Typeface.MONOSPACE)
                setTextIsSelectable(true)
                movementMethod = ScrollingMovementMethod()
            }
            AlertDialog.Builder(act)
                .setTitle("Debug log")
                .setView(ScrollView(act).apply { addView(view) })
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ -> clearLogs() }
                .show()
        })

        AlertDialog.Builder(act)
            .setView(root)
            .setPositiveButton("Save") { _, _ ->
                useCloudflare = cbCf.isChecked
                debugLog = cbLog.isChecked
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
