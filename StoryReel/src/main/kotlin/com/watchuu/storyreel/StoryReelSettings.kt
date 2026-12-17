package com.watchuu.storyreel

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

object StoryReelSettings {
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val logBuffer = ArrayDeque<String>(500)
    private const val MAX_LOG_LINES = 500

    @Volatile
    var lastLinkReport: String = "No episode played yet."

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("storyreel_settings", Context.MODE_PRIVATE)
        }
    }

    var debugLog: Boolean
        get() = prefs?.getBoolean("debug_log", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("debug_log", v)?.apply() }

    @Volatile private var cachedDeviceId: String? = null
    @Volatile private var cachedRc4Key: String? = null

    /** Persistent device ID (like the app's ReelDeviceHelper) — generated once, reused. */
    @get:Synchronized
    val deviceId: String
        get() {
            cachedDeviceId?.let { return it }
            val id = prefs?.getString("device_id", null) ?: java.util.UUID.randomUUID().toString()
            prefs?.edit()?.putString("device_id", id)?.apply()
            cachedDeviceId = id
            return id
        }

    /** Persistent RC4 key (like the app's cl.wis.U) — generated once, reused across logins. */
    @get:Synchronized
    val rc4Key: String
        get() {
            cachedRc4Key?.let { return it }
            val k = prefs?.getString("rc4_key", null) ?: StoryReelCrypto.randomKey(32)
            prefs?.edit()?.putString("rc4_key", k)?.apply()
            cachedRc4Key = k
            return k
        }

    /** Cached auth token, persisted so it survives across browses. */
    var authToken: String?
        get() = prefs?.getString("auth_token", null)
        set(v) { prefs?.edit()?.putString("auth_token", v)?.apply() }

    fun clearAuth() {
        prefs?.edit()?.remove("auth_token")?.apply()
    }

    /**
     * Tourist reset — mirrors the app's clearAndCreateTouristForTest():
     * new deviceId (timestamp), new RC4 key, cleared auth.
     * The unlock set (unlocked_eps2) is cleared because it tracks per-account
     * unlock state, BUT the video URL cache (video_url_cache) is KEPT because
     * video URLs aren't account-locked — they work regardless of identity.
     * This creates a fresh identity so coin farming yields a full balance again.
     */
    @Synchronized
    fun resetIdentity() {
        val newDeviceId = System.currentTimeMillis().toString()
        val newRc4Key = StoryReelCrypto.randomKey(32)
        prefs?.edit()
            ?.putString("device_id", newDeviceId)
            ?.putString("rc4_key", newRc4Key)
            ?.remove("auth_token")
            ?.remove("unlocked_eps2")
            ?.apply()
        cachedDeviceId = newDeviceId
        cachedRc4Key = newRc4Key
    }

    /** Episode drama ids we've already unlocked (persisted) — the dramaListV5 "lock"
     *  field stays stale after unlock, so we track our own set to avoid re-spending
     *  limited ad credits / gold on episodes already unlocked. */
    // key is versioned (v2) to discard an earlier set that was poisoned by marking
    // episodes from the unreliable dramaListV5 "lock" field.
    @Synchronized
    fun isUnlocked(epId: String): Boolean =
        prefs?.getStringSet("unlocked_eps2", emptySet())?.contains(epId) ?: false

    @Synchronized
    fun markUnlocked(epId: String) {
        val cur = HashSet(prefs?.getStringSet("unlocked_eps2", emptySet()) ?: emptySet())
        cur.add(epId)
        prefs?.edit()?.putStringSet("unlocked_eps2", cur)?.apply()
    }

    // ---- Video URL cache ----
    // Video URLs aren't account-locked — once fetched they work regardless of identity.
    // This cache survives tourist resets so we don't re-unlock episodes we already have URLs for.
    // Stored as a JSON object { "epId": "videoUrlJson", ... } in SharedPreferences.

    @Synchronized
    fun getCachedVideoUrl(epId: String): String? {
        val json = prefs?.getString("video_url_cache", null) ?: return null
        return try {
            val obj = org.json.JSONObject(json)
            obj.optString(epId, "").takeIf { it.isNotBlank() }
        } catch (e: Exception) { null }
    }

    @Synchronized
    fun cacheVideoUrl(epId: String, videoUrl: String) {
        if (videoUrl.isBlank()) return
        val json = prefs?.getString("video_url_cache", null) ?: "{}"
        val obj = try { org.json.JSONObject(json) } catch (e: Exception) { org.json.JSONObject() }
        obj.put(epId, videoUrl)
        prefs?.edit()?.putString("video_url_cache", obj.toString())?.apply()
    }

    @Synchronized
    fun hasVideoUrl(epId: String): Boolean {
        val json = prefs?.getString("video_url_cache", null) ?: return false
        return try {
            val obj = org.json.JSONObject(json)
            obj.optString(epId, "").isNotBlank()
        } catch (e: Exception) { false }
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
            text = "StoryReel Settings"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(act, 8))
        })

        root.addView(TextView(act).apply {
            text = "Short-form vertical dramas from storyreel.life\nAll episodes (including locked) are playable."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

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
                .setTitle("StoryReel Debug Log (${logBuffer.size} entries)")
                .setView(logScroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ ->
                    clearLogs()
                    Toast.makeText(act, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Copy") { _, _ ->
                    try {
                        val clip = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clip.setPrimaryClip(android.content.ClipData.newPlainText("StoryReel Logs", logs))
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

        root.addView(button("Clear Auth (re-login)") {
            clearAuth()
            Toast.makeText(act, "Auth cleared — will re-login on next browse", Toast.LENGTH_SHORT).show()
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
