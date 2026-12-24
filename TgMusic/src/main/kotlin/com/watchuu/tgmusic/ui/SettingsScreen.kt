package com.watchuu.tgmusic.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.watchuu.tgmusic.core.Bot
import com.watchuu.tgmusic.core.Bots
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.mtproto.TelegramClient
import com.watchuu.tgmusic.providers.Catalogues
import com.watchuu.tgmusic.tg.TgSession

/** Settings: Telegram sign-in, bots, catalogues and a log. */
object SettingsScreen {

    private val main = Handler(Looper.getMainLooper())

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun themed(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attr, tv, true)) return fallback
        if (tv.resourceId != 0) {
            @Suppress("DEPRECATION")
            return runCatching { context.resources.getColorStateList(tv.resourceId).defaultColor }.getOrDefault(fallback)
        }
        return tv.data
    }

    private fun primary(c: Context): Int = themed(c, android.R.attr.textColorPrimary, Color.parseColor("#1B1B1F"))
    private fun secondary(c: Context): Int = themed(c, android.R.attr.textColorSecondary, Color.parseColor("#4A4A55"))
    private fun isDark(c: Context): Boolean {
        val p = primary(c)
        return (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000 > 128
    }
    private fun accent(c: Context): Int = Color.parseColor(if (isDark(c)) "#5FD6A8" else "#0B6E4F")
    private fun warn(c: Context): Int = Color.parseColor(if (isDark(c)) "#FFB74D" else "#8A5A00")

    private fun title(c: Context, text: String) = TextView(c).apply {
        this.text = text; setTextColor(primary(c)); textSize = 17f
        setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(c, 18), 0, dp(c, 6))
    }

    private fun body(c: Context, text: String) = TextView(c).apply {
        this.text = text; setTextColor(secondary(c)); textSize = 13.5f; setPadding(0, 0, 0, dp(c, 6))
    }

    private fun status(c: Context, text: String, good: Boolean) = TextView(c).apply {
        this.text = text; setTextColor(if (good) accent(c) else warn(c)); textSize = 13.5f
        setPadding(0, dp(c, 2), 0, dp(c, 6))
    }

    private fun button(c: Context, label: String, onClick: () -> Unit) = Button(c).apply {
        text = label; textSize = 12f; isAllCaps = false; setOnClickListener { onClick() }
    }

    private fun input(c: Context, hint: String, value: String = "", secret: Boolean = false, number: Boolean = false) =
        EditText(c).apply {
            this.hint = hint
            setText(value)
            setTextColor(primary(c))
            setHintTextColor(secondary(c))
            setSingleLine(true)
            inputType = when {
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT
            }
        }

    private fun row(c: Context, vararg views: View) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v ->
            if (i == 0 && v is TextView && v !is Button && views.size > 1) {
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            } else addView(v)
        }
    }

    private fun divider(c: Context) = View(c).apply {
        setBackgroundColor((secondary(c) and 0x00FFFFFF) or 0x40000000)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1))
    }

    /** A line at the top of the dialog that keeps the last message on screen (a toast is gone in seconds). */
    @Volatile private var live: TextView? = null

    private fun toast(c: Context, text: String) = main.post {
        live?.let { it.text = text; it.visibility = View.VISIBLE }
        Toast.makeText(c, text, Toast.LENGTH_LONG).show()
    }

    /** Errors get a dialog of their own so they cannot be missed. */
    private fun fail(c: Context, text: String) = main.post {
        live?.let { it.text = text; it.visibility = View.VISIBLE }
        try {
            AlertDialog.Builder(c).setTitle("Telegram Music").setMessage(text).setPositiveButton("OK", null).show()
        } catch (e: Throwable) {
            Toast.makeText(c, text, Toast.LENGTH_LONG).show()
        }
    }

    /** Runs [work] off the main thread, then [done] on it. Errors become a toast. */
    private fun <T> background(c: Context, work: () -> T, done: (T) -> Unit) {
        Thread {
            try {
                val result = work()
                main.post { done(result) }
            } catch (e: TelegramClient.NeedPassword) {
                main.post { toast(c, "Two-step password needed") }
            } catch (e: Throwable) {
                Diag.log("ui", "error: ${e.javaClass.simpleName}: ${e.message}")
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                val hint = if (e is java.io.IOException)
                    "\n\nCould not reach Telegram. Use \"Test connection\" in section 1 to see which addresses this network allows."
                else ""
                fail(c, reason + hint)
            }
        }.start()
    }

    /**
     * Entry point from the plugin's gear button. Dialogs need an activity, so one is used when the
     * caller handed over anything else, and a failure is shown on screen and logged instead of
     * leaving a button that does nothing.
     */
    fun open(context: Context) {
        val host: Context = (context as? android.app.Activity)
            ?: runCatching { com.lagradost.cloudstream3.CommonActivity.activity }.getOrNull()
            ?: context
        try {
            show(host)
        } catch (t: Throwable) {
            Diag.log("ui", "settings failed to open: ${t.javaClass.simpleName}: ${t.message}")
            val detail = buildString {
                append(t.javaClass.simpleName).append(": ").append(t.message ?: "no message")
                t.stackTrace.take(6).forEach { append("\n  at ").append(it) }
                t.cause?.let { append("\nCaused by ").append(it.javaClass.simpleName).append(": ").append(it.message) }
            }
            main.post {
                try {
                    AlertDialog.Builder(host).setTitle("Telegram Music")
                        .setMessage("Settings could not open.\n\n$detail")
                        .setPositiveButton("Close", null)
                        .setNeutralButton("Copy") { _, _ ->
                            val cm = host.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("TgMusic error", detail))
                        }.show()
                } catch (e: Throwable) {
                    Toast.makeText(host, "Telegram Music settings: ${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Builds one section; a failure in it is logged and shown as a line instead of killing the screen. */
    private fun guarded(context: Context, root: LinearLayout, name: String, build: () -> Unit) {
        try {
            build()
        } catch (t: Throwable) {
            Diag.log("ui", "section $name failed: ${t.javaClass.simpleName}: ${t.message}")
            root.addView(title(context, name))
            root.addView(status(context, "Could not load this section: ${t.message ?: t.javaClass.simpleName}", false))
        }
    }

    fun show(context: Context) {
        Creds.init(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 24))
        }
        val scroll = ScrollView(context).apply { addView(root) }
        val liveView = TextView(context).apply {
            setTextColor(accent(context)); textSize = 13.5f
            setPadding(dp(context, 18), dp(context, 8), dp(context, 18), dp(context, 4))
            visibility = View.GONE
        }
        live = liveView
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(liveView)
            addView(scroll)
        }
        val dialog = AlertDialog.Builder(context).setTitle("Telegram Music").setView(container)
            .setPositiveButton("Close", null).create()

        lateinit var render: () -> Unit

        fun sectionAccount() {
            root.addView(title(context, "1. Telegram account"))
            root.addView(button(context, "Test connection to Telegram") {
                toast(context, "Testing the connection…")
                background(context, { TgSession.probe() }) { report ->
                    live?.let { it.text = report.substringBefore("\n"); it.visibility = View.VISIBLE }
                    AlertDialog.Builder(context).setTitle("Connection test").setMessage(report)
                        .setPositiveButton("Close", null).show()
                }
            })
            if (TgSession.isLoggedIn()) {
                root.addView(status(context, "Signed in: ${TgSession.userLabel()}", true))
                root.addView(button(context, "Sign out") {
                    background(context, { TgSession.client().logOut(); TgSession.forgetChats() }) {
                        toast(context, "Signed out")
                        render()
                    }
                })
                return
            }
            root.addView(
                body(
                    context,
                    "Telegram needs an API ID and hash for every app that signs in. Get yours (free) at " +
                        "my.telegram.org → API development tools, then type them here."
                )
            )
            val apiId = input(context, "API ID", Creds.get("tg.api_id") ?: "", number = true)
            val apiHash = input(context, "API hash", Creds.get("tg.api_hash") ?: "")
            val phone = input(context, "Phone, e.g. +919876543210", Creds.get("tg.phone") ?: "")
            root.addView(apiId); root.addView(apiHash); root.addView(phone)
            val code = input(context, "Login code", "", number = true)
            root.addView(button(context, "Send code") {
                Creds.set("tg.api_id", apiId.text.toString().trim())
                Creds.set("tg.api_hash", apiHash.text.toString().trim())
                Creds.set("tg.phone", phone.text.toString().trim())
                if (!TgSession.hasApiKeys()) {
                    toast(context, "Enter a valid API ID and API hash first")
                    return@button
                }
                toast(context, "Contacting Telegram…")
                background(context, { TgSession.client().sendCode(phone.text.toString()) }) { where ->
                    toast(context, where)
                    if (TgSession.isLoggedIn()) render()
                }
            })
            root.addView(code)
            root.addView(button(context, "Sign in") {
                val entered = code.text.toString()
                background(context, {
                    try {
                        TgSession.client().signIn(entered)
                        null
                    } catch (e: TelegramClient.NeedPassword) {
                        e.hint ?: ""
                    }
                }) { hint ->
                    if (hint == null) {
                        toast(context, "Signed in")
                        render()
                    } else {
                        askPassword(context, hint) { render() }
                    }
                }
            })
        }

        fun sectionBots() {
            root.addView(divider(context))
            root.addView(title(context, "2. Bots"))
            root.addView(
                body(
                    context,
                    "Add the Telegram bots that download music. When you play a song, its link is sent to the " +
                        "bot and the audio file it sends back is played. Bots are tried from the top; the next one is tried " +
                        "only if a bot sends no file in its wait time. Use ▲ ▼ to change the order."
                )
            )
            val bots = Bots.all()
            if (bots.isEmpty()) root.addView(status(context, "No bots yet.", false))
            for ((n, bot) in bots.withIndex()) {
                val state = if (bot.enabled) "" else "  (off)"
                val label = TextView(context).apply {
                    text = "${n + 1}. ${bot.handle}$state"
                    setTextColor(primary(context)); textSize = 15f; setTypeface(typeface, Typeface.BOLD)
                }
                val detail = TextView(context).apply {
                    text = "Gets ${modeLabel(bot.mode)} · waits ${bot.waitSeconds}s"
                    setTextColor(secondary(context)); textSize = 12.5f
                }
                val buttons = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    listOf(
                        button(context, "▲") { Bots.move(bot.username, -1); render() },
                        button(context, "▼") { Bots.move(bot.username, 1); render() },
                        button(context, "Edit") { editBot(context, bot) { render() } },
                        button(context, "Remove") { Bots.remove(bot.username); render() },
                    ).forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
                }
                root.addView(label)
                root.addView(detail)
                root.addView(buttons)
                root.addView(divider(context))
            }
            root.addView(button(context, "Restore built-in bots") { Bots.restoreBuiltIn(); render() })
            root.addView(button(context, "Add bot") { editBot(context, null) { render() } })
            val pm = com.watchuu.tgmusic.providers.PencariMovie
            root.addView(button(context, if (pm.base() == null) "PencariMovie server (fallback): off" else "PencariMovie server (fallback): ${pm.base()}") {
                val field = input(context, "Server address, e.g. http://192.168.1.5:8088/TOKEN/music/manifest.json", Creds.get("pencarimovie.base") ?: "")
                AlertDialog.Builder(context).setTitle("PencariMovie server")
                    .setMessage("Used only when no bot gives a lossless file. Built in: ${pm.DEFAULT}. Paste another address to replace it, type off to turn the fallback off, or leave empty for the built-in one.")
                    .setView(LinearLayout(context).apply { setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0); addView(field) })
                    .setPositiveButton("Save") { _, _ -> pm.setBase(field.text.toString()); render() }
                    .setNegativeButton("Cancel", null).show()
            })
            root.addView(android.widget.TextView(context).apply {
                text = "All enabled bots are asked at once. The first lossless file that is really this song (title, artist and length checked) plays; if none is lossless, the biggest file that arrives is used."
                setTextColor(primary(context))
                setPadding(0, 12, 0, 12)
            })
        }

        fun sectionCatalogues() {
            root.addView(divider(context))
            root.addView(title(context, "3. Catalogues"))
            root.addView(body(context, "Search looks in every catalogue ticked here."))
            for (p in Catalogues.all) {
                root.addView(CheckBox(context).apply {
                    text = p.label
                    setTextColor(primary(context))
                    isChecked = Catalogues.isEnabled(p.id)
                    setOnCheckedChangeListener { _, on -> Catalogues.setEnabled(p.id, on) }
                })
            }
        }

        fun sectionLog() {
            root.addView(divider(context))
            root.addView(title(context, "4. Log"))
            root.addView(body(context, "What the extension did most recently. Copy it when something fails."))
            root.addView(
                row(
                    context,
                    button(context, "Show log") {
                        val text = Diag.dump().ifBlank { "(empty)" }
                        AlertDialog.Builder(context).setTitle("Log")
                            .setMessage(text).setPositiveButton("Close", null)
                            .setNeutralButton("Copy") { _, _ ->
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("TgMusic log", text))
                                toast(context, "Copied")
                            }.show()
                    },
                    button(context, "Clear") { Diag.clear(); toast(context, "Cleared") },
                )
            )
        }

        render = {
            root.removeAllViews()
            guarded(context, root, "1. Telegram account") { sectionAccount() }
            guarded(context, root, "2. Bots") { sectionBots() }
            guarded(context, root, "3. Catalogues") { sectionCatalogues() }
            guarded(context, root, "4. Log") { sectionLog() }
        }
        render()
        dialog.show()
    }

    private fun askPassword(context: Context, hint: String, done: () -> Unit) {
        val field = input(context, if (hint.isBlank()) "Two-step password" else "Password (hint: $hint)", secret = true)
        AlertDialog.Builder(context).setTitle("Two-step verification")
            .setView(LinearLayout(context).apply {
                setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
                addView(field)
            })
            .setPositiveButton("OK") { _, _ ->
                val pw = field.text.toString()
                background(context, { TgSession.client().checkPassword(pw) }) {
                    toast(context, "Signed in")
                    done()
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editBot(context: Context, existing: Bot?, done: () -> Unit) {
        val name = input(context, "Bot username, e.g. @MyMusicBot", existing?.handle ?: "")
        val template = input(context, "Message to send", existing?.template ?: "{url}")
        val button = input(context, "Button to press (optional), e.g. FLAC", existing?.button ?: "")
        val wait = input(context, "Seconds to wait for the file", (existing?.waitSeconds ?: 8).toString(), number = true)
        var mode = existing?.mode ?: "own"
        val modeButton = Button(context).apply {
            text = "Gets: ${modeLabel(mode)}  (tap to change)"
            setOnClickListener {
                mode = MODES[(MODES.indexOf(mode) + 1) % MODES.size]
                text = "Gets: ${modeLabel(mode)}  (tap to change)"
            }
        }
        var then = existing?.thenLink ?: ""
        fun thenLabel() = "Then also sends: ${if (then.isEmpty()) "nothing" else then + " link"}  (tap to change)"
        val thenButton = Button(context).apply {
            text = thenLabel()
            setOnClickListener {
                val opts = listOf("", "spotify", "apple", "tidal")
                then = opts[(opts.indexOf(then) + 1) % opts.size]
                text = thenLabel()
            }
        }
        val enabled = CheckBox(context).apply {
            text = "Enabled"; setTextColor(primary(context)); isChecked = existing?.enabled ?: true
        }
        val help = body(
            context,
            "Message: {url} is the song's page on its catalogue, {title} and {artist} are its name. " +
                "Button: some bots answer with a menu; the first button containing this text is pressed, or * for the first button. " +
                "Wait: seconds to wait for the file before the next bot is tried (restarts after a button press)."
        )
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
            listOf<View>(name, modeButton, thenButton, template, button, wait, enabled, help).forEach { addView(it) }
        }
        AlertDialog.Builder(context).setTitle(if (existing == null) "Add bot" else "Edit bot")
            .setView(ScrollView(context).apply { addView(form) })
            .setPositiveButton("Save") { _, _ ->
                val u = name.text.toString().trim().trimStart('@')
                if (u.isEmpty()) {
                    toast(context, "Enter the bot's username")
                    return@setPositiveButton
                }
                if (existing != null && !existing.username.equals(u, true)) Bots.remove(existing.username)
                Bots.upsert(
                    Bot(
                        username = u,
                        enabled = enabled.isChecked,
                        template = template.text.toString().ifBlank { "{url}" },
                        button = button.text.toString().trim(),
                        waitSeconds = wait.text.toString().toIntOrNull()?.coerceIn(3, 300) ?: 8,
                        mode = mode,
                        thenLink = then,
                    )
                )
                done()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private val MODES = listOf("own", "spotify", "apple", "either", "tidal", "search")

    private fun modeLabel(mode: String): String = when (mode) {
        "spotify" -> "Spotify link"
        "apple" -> "Apple Music link"
        "either" -> "Apple or Spotify link"
        "tidal" -> "TIDAL link (Apple link if the song is from Apple)"
        "search" -> "song and artist name"
        else -> "link of the song's own catalogue"
    }
}
