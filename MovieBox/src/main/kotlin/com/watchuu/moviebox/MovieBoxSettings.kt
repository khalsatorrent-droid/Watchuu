package com.watchuu.moviebox

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

object MovieBoxSettings {
    private var prefs: SharedPreferences? = null

    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    fun init(context: Context) {
        if (prefs == null)
            prefs = context.applicationContext.getSharedPreferences("moviebox_settings", Context.MODE_PRIVATE)
    }

    fun log(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast("[$ts] $msg")
        }
    }

    fun getLogs(): String = synchronized(logBuffer) {
        if (logBuffer.isEmpty()) "No logs yet. Open the MovieBox homepage or search for something."
        else logBuffer.joinToString("\n")
    }

    fun clearLogs() = synchronized(logBuffer) { logBuffer.clear() }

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
            text = "MovieBox Debug"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        root.addView(TextView(act).apply {
            text = "Movies, TV shows, anime and shorts from MovieBox+ (aoneroom.com). " +
                "Tap 'View Debug Logs' to see API requests and responses, then 'Copy' to share."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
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
            showLogDialog(act)
        })

        root.addView(button("Clear Logs") {
            clearLogs()
            Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
        })

        val scroll = ScrollView(act).apply { addView(root) }
        AlertDialog.Builder(act)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showLogDialog(act: android.app.Activity) {
        val logs = getLogs()
        val pad = dp(act, 12)
        val logView = TextView(act).apply {
            text = logs
            textSize = 10f
            setTypeface(Typeface.MONOSPACE)
            setPadding(pad, pad, pad, pad)
            movementMethod = ScrollingMovementMethod()
            setTextIsSelectable(true)
        }
        val logScroll = ScrollView(act).apply {
            addView(logView)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 400)
            )
        }
        AlertDialog.Builder(act)
            .setTitle("MovieBox Log (${logBuffer.size} entries)")
            .setView(logScroll)
            .setPositiveButton("Close", null)
            .setNegativeButton("Copy") { _, _ ->
                try {
                    val clip = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clip.setPrimaryClip(android.content.ClipData.newPlainText("MovieBox Logs", logs))
                    Toast.makeText(act, "Logs copied to clipboard", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                    Toast.makeText(act, "Failed to copy", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }
}
