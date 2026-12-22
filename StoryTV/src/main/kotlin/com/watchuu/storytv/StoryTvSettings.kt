package com.watchuu.storytv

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * Settings for the Story TV extension.
 * Provides a persistent anonymous device id, a debug log toggle and a log viewer.
 */
object StoryTvSettings {
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val KEY_DEBUG_LOG = "debug_log"
    private const val KEY_DEVICE_ID = "device_id"

    // In-memory log buffer (last N entries)
    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    @Volatile
    var lastLinkReport: String = "No episode played yet."

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("storytv_settings", Context.MODE_PRIVATE)
        }
    }

    var debugLog: Boolean
        get() = prefs?.getBoolean(KEY_DEBUG_LOG, true) ?: true
        set(v) { prefs?.edit()?.putBoolean(KEY_DEBUG_LOG, v)?.apply() }

    private fun randomDeviceId(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private val deviceIdLock = Any()

    /** Anonymous device id used by the Story TV API headers. Generated once and persisted. */
    val deviceId: String
        get() = synchronized(deviceIdLock) {
            val p = prefs ?: return@synchronized randomDeviceId()
            p.getString(KEY_DEVICE_ID, null)?.let { return@synchronized it }
            val id = randomDeviceId()
            p.edit().putString(KEY_DEVICE_ID, id).commit()
            id
        }

    /** Forget the current device id; a new one is generated on next use. */
    fun resetDeviceId() {
        prefs?.edit()?.remove(KEY_DEVICE_ID)?.apply()
    }

    fun appendLog(msg: String) {
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg")
        }
    }

    fun getLogs(): String {
        synchronized(logBuffer) {
            return if (logBuffer.isEmpty()) "No logs yet. Play an episode with debug logging enabled."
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

        // Title
        root.addView(TextView(act).apply {
            text = "Story TV Settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        // Status
        root.addView(TextView(act).apply {
            text = "Short-form vertical dramas from storytv.asia\nAll episodes (including premium) are played without login."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

        // Device id
        root.addView(TextView(act).apply {
            text = "Device ID: ${deviceId}"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, 0, 0, dp(act, 12))
        })

        // Debug log toggle
        val cbDebug = CheckBox(act).apply {
            text = "Enable debug logging"
            isChecked = debugLog
            setPadding(0, 0, 0, dp(act, 4))
        }
        root.addView(cbDebug)
        root.addView(TextView(act).apply {
            text = "When enabled, all API requests and responses are logged. Use \"View Logs\" to see them."
            textSize = 11f
            alpha = 0.6f
            setPadding(dp(act, 4), 0, 0, dp(act, 12))
        })

        // Buttons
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
                .setTitle("Story TV Debug Log (${logBuffer.size} entries)")
                .setView(logScroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ ->
                    clearLogs()
                    Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Copy") { _, _ ->
                    try {
                        val clip = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clip.setPrimaryClip(android.content.ClipData.newPlainText("Story TV Logs", logs))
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

        root.addView(button("Generate New Device ID") {
            resetDeviceId()
            Toast.makeText(act, "New device id: ${deviceId}", Toast.LENGTH_SHORT).show()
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
