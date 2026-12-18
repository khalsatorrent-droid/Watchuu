package com.watchuu.pahenime

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

/** Settings and debug log for the Pahenime extension. */
object PahenimeSettings {
    private var prefs: SharedPreferences? = null
    private const val KEY_DEBUG_LOG = "debug_log"

    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("pahenime_settings", Context.MODE_PRIVATE)
        }
    }

    var debugLog: Boolean
        get() = prefs?.getBoolean(KEY_DEBUG_LOG, true) ?: true
        set(v) { prefs?.edit()?.putBoolean(KEY_DEBUG_LOG, v)?.apply() }

    fun appendLog(msg: String) {
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg")
        }
    }

    fun getLogs(): String = synchronized(logBuffer) {
        if (logBuffer.isEmpty()) "No logs yet. Play something with debug logging enabled."
        else logBuffer.joinToString("\n")
    }

    fun clearLogs() {
        synchronized(logBuffer) { logBuffer.clear() }
    }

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
            text = "Pahenime Settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        root.addView(TextView(act).apply {
            text = "Anime from pahenime.com.\n" +
                "Episodes stream as image-wrapped HLS (PNG playlists, JPEG segments); the extension " +
                "decodes them through a localhost server so ExoPlayer gets a normal HLS stream in " +
                "every quality the site lists."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

        val cbDebug = CheckBox(act).apply {
            text = "Enable debug logging"
            isChecked = debugLog
        }
        root.addView(cbDebug)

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
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 400))
            }
            AlertDialog.Builder(act)
                .setTitle("Pahenime Debug Log (${logBuffer.size} entries)")
                .setView(logScroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ ->
                    clearLogs()
                    Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .show()
        })

        val scroll = ScrollView(act).apply { addView(root) }
        AlertDialog.Builder(act)
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                debugLog = cbDebug.isChecked
                Toast.makeText(act, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
