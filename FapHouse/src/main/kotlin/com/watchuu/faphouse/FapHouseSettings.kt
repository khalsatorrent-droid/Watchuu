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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Settings for the FapHouse extension.
 *
 * The session can be filled two ways: by signing in with a FapHouse account
 * (the site's own /api/auth/signin) or by pasting a Cookie header. The cookie
 * string is what the provider sends; the password is never stored.
 */
object FapHouseSettings {
    private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val KEY_DEBUG_LOG = "debug_log"
    private const val KEY_COOKIES = "cookies"
    private const val UA = "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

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

    // ------------------------------------------------------------------ sign in

    private fun collectCookies(fields: Map<String, List<String>>?, jar: MutableMap<String, String>) {
        fields?.forEach { (key, values) ->
            if (key == null || !key.equals("Set-Cookie", true)) return@forEach
            for (raw in values) {
                val pair = raw.substringBefore(';').trim()
                if (pair.contains('=')) {
                    jar[pair.substringBefore('=')] = pair
                }
            }
        }
    }

    private fun http(
        url: String,
        method: String,
        body: String?,
        jar: MutableMap<String, String>
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 30000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        conn.setRequestProperty("Accept", "application/json, text/html;q=0.9,*/*;q=0.8")
        if (jar.isNotEmpty()) conn.setRequestProperty("Cookie", jar.values.joinToString("; "))
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        collectCookies(conn.headerFields, jar)
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }

    /**
     * Sign in on faphouse2.com and persist the resulting session cookies.
     * Runs in the background and reports back on the main thread.
     */
    fun signIn(email: String, password: String, onDone: (Boolean, String) -> Unit) {
        scope.launch {
            val jar = linkedMapOf<String, String>()
            var ok = false
            var message = "Sign-in failed"
            try {
                http("https://faphouse2.com/", "GET", null, jar)
                val body = JSONObject().put("login", email).put("password", password).toString()
                val (code, text) = http("https://faphouse2.com/api/auth/signin", "POST", body, jar)
                if (code in 200..399) {
                    ok = true
                    cookies = jar.values.joinToString("; ")
                    message = "Signed in - session saved"
                } else {
                    val json = try { JSONObject(text) } catch (_: Throwable) { null }
                    val errors = json?.optJSONObject("errors")
                    val msgs = mutableListOf<String>()
                    if (errors != null) {
                        for (key in errors.keys()) {
                            val arr = errors.optJSONArray(key)
                            if (arr != null) {
                                for (i in 0 until arr.length()) msgs.add(arr.optString(i))
                            } else {
                                msgs.add(errors.optString(key))
                            }
                        }
                    }
                    message = if (msgs.isNotEmpty()) msgs.joinToString("; ") else "HTTP $code"
                }
            } catch (e: Throwable) {
                message = "Sign-in error: ${e.message}"
            }
            appendLog("signIn($email): $message")
            withContext(Dispatchers.Main) { onDone(ok, message) }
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
            text = "Videos from faphouse2.com. Sign in with your FapHouse account (or paste session cookies) to play premium videos; anonymous requests play the public trailers."
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, dp(act, 12))
        })

        fun fieldLabel(t: String) = TextView(act).apply {
            text = t
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }

        fun input(hintText: String, value: String, multiline: Boolean, password: Boolean = false) = EditText(act).apply {
            setText(value)
            hint = hintText
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT
            }
            if (multiline) minLines = 3
            textSize = if (multiline) 11f else 14f
            setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 8))
        }

        root.addView(fieldLabel("Account login (optional)"))
        val etEmail = input("Email", "", false)
        root.addView(etEmail)
        val etPassword = input("Password", "", false, password = true)
        root.addView(etPassword)

        root.addView(TextView(act).apply {
            text = "The password is used once for the login request and is not saved."
            textSize = 11f
            alpha = 0.6f
            setPadding(dp(act, 4), 0, 0, dp(act, 8))
        })

        root.addView(fieldLabel("Session cookies (optional)"))
        val etCookies = input("PHPSESSID=...; prs=...; ...", cookies, true)
        root.addView(etCookies)
        root.addView(TextView(act).apply {
            text = "Filled automatically after sign-in, or paste the Cookie header from a logged-in FapHouse session. Leave empty to stay anonymous."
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

        root.addView(button("Sign in and save session") {
            val email = etEmail.text.toString().trim()
            val password = etPassword.text.toString()
            if (email.isBlank() || password.isBlank()) {
                Toast.makeText(act, "Enter email and password", Toast.LENGTH_SHORT).show()
            } else {
                signIn(email, password) { ok, msg ->
                    Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
                    if (ok) etCookies.setText(cookies)
                }
            }
        })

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
