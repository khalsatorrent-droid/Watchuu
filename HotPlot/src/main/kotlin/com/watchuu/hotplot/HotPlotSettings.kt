package com.watchuu.hotplot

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

/**
 * Settings for the HotPlot extension.
 *
 * HotPlot plays every episode for a signed-in account. The extension creates a free anonymous
 * account automatically (the same "app-auto" flow the HotPlot Android app uses) and stores its
 * session cookies here so the account survives restarts.
 */
object HotPlotSettings {
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val KEY_DEBUG_LOG = "debug_log"
    private const val KEY_DEVICE = "hp_device"
    private const val KEY_SESSION = "hp_session"
    private const val KEY_USER = "hp_user"
    private const val KEY_CREDITS = "hp_credits"
    private const val KEY_VIP = "hp_vip"

    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("hotplot_settings", Context.MODE_PRIVATE)
        }
    }

    var debugLog: Boolean
        get() = prefs?.getBoolean(KEY_DEBUG_LOG, true) ?: true
        set(v) { prefs?.edit()?.putBoolean(KEY_DEBUG_LOG, v)?.apply() }

    // ------------------------------------------------------------ account cookies

    fun cookieMap(): Map<String, String> {
        val p = prefs ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        p.getString(KEY_DEVICE, null)?.takeIf { it.isNotBlank() }?.let { out["hp_device"] = it }
        p.getString(KEY_SESSION, null)?.takeIf { it.isNotBlank() }?.let { out["hp_session"] = it }
        return out
    }

    fun saveCookies(cookies: Map<String, String>) {
        val p = prefs ?: return
        val editor = p.edit()
        cookies["hp_device"]?.let { editor.putString(KEY_DEVICE, it) }
        cookies["hp_session"]?.let { editor.putString(KEY_SESSION, it) }
        editor.apply()
    }

    fun saveAccount(name: String, credits: String, vip: Boolean) {
        prefs?.edit()
            ?.putString(KEY_USER, name)
            ?.putString(KEY_CREDITS, credits)
            ?.putBoolean(KEY_VIP, vip)
            ?.apply()
    }

    fun accountName(): String = prefs?.getString(KEY_USER, null).orEmpty().ifBlank { "not signed in yet" }
    fun credits(): String = prefs?.getString(KEY_CREDITS, null).orEmpty().ifBlank { "?" }
    fun vip(): Boolean = prefs?.getBoolean(KEY_VIP, false) ?: false

    fun clearAccount() {
        prefs?.edit()?.remove(KEY_DEVICE)?.remove(KEY_SESSION)
            ?.remove(KEY_USER)?.remove(KEY_CREDITS)?.remove(KEY_VIP)?.apply()
    }

    // ------------------------------------------------------------ logging

    fun appendLog(msg: String) {
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg")
        }
    }

    fun getLogs(): String {
        synchronized(logBuffer) {
            return if (logBuffer.isEmpty()) "No logs yet. Play something with debug logging enabled."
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

    // ------------------------------------------------------------ dialog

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
            text = "HotPlot Settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        root.addView(TextView(act).apply {
            text = "Short dramas from HotPlot (hotplot.ai) - the catalogue aggregates ReelShort, DramaBox, " +
                "ShortMax, GoodShort, NetShort and more.\n" +
                "Every episode is unlocked: the extension creates a free anonymous HotPlot account through " +
                "the official app's automatic sign-in endpoint, so full-length playback, seeking and all " +
                "subtitle languages are available without ads or coins."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

        val vip = vip()
        root.addView(TextView(act).apply {
            text = "Account: ${accountName()}\n" +
                "Credits: ${credits()} | VIP: ${if (vip) "ACTIVE" else "not needed (all episodes play free)"}\n" +
                "Session: ${if (cookieMap()["hp_session"].isNullOrBlank()) "none yet - created on first use" else "stored"}"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 12))
        })

        val cbDebug = CheckBox(act).apply {
            text = "Enable debug logging"
            isChecked = debugLog
            setPadding(0, 0, 0, dp(act, 4))
        }
        root.addView(cbDebug)
        root.addView(TextView(act).apply {
            text = "When enabled, API requests and playback decisions are logged. Use \"View Logs\" to see them."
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
                setTypeface(typeface, Typeface.MONOSPACE)
                setPadding(dp(act, 12), dp(act, 12), dp(act, 12), dp(act, 12))
                movementMethod = ScrollingMovementMethod()
                setTextIsSelectable(true)
            }
            val logScroll = ScrollView(act).apply {
                addView(logView)
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 400))
            }
            AlertDialog.Builder(act)
                .setTitle("HotPlot Debug Log (${logBuffer.size} entries)")
                .setView(logScroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ ->
                    clearLogs()
                    Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Copy") { _, _ ->
                    try {
                        val clip = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clip.setPrimaryClip(android.content.ClipData.newPlainText("HotPlot Logs", logs))
                        Toast.makeText(act, "Logs copied to clipboard", Toast.LENGTH_SHORT).show()
                    } catch (_: Throwable) {
                        Toast.makeText(act, "Failed to copy", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        })

        root.addView(button("Reset Account (new anonymous account)") {
            clearAccount()
            Toast.makeText(act, "Account cleared - a fresh one is created on next use", Toast.LENGTH_LONG).show()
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
