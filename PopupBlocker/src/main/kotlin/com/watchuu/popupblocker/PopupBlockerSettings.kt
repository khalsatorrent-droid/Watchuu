package com.watchuu.popupblocker

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

object PopupBlockerSettings {
    const val OWN_DIALOG_TAG = "watchuu_popup_blocker"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_KEYWORDS = "keywords"
    private const val MAX_RECENT = 20

    private var prefs: SharedPreferences? = null

    @Volatile
    private var keywords: List<String> = emptyList()

    /** Popups seen since the app started, newest first. Kept in memory only. */
    private val recent = ArrayDeque<String>()

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences("popup_blocker_settings", Context.MODE_PRIVATE)
        prefs = p
        keywords = KeywordMatcher.parse(p.getString(KEY_KEYWORDS, "").orEmpty())
    }

    private val enabled: Boolean get() = prefs?.getBoolean(KEY_ENABLED, true) ?: true

    fun activeKeywords(): List<String> = if (enabled) keywords else emptyList()

    fun record(text: String, closed: Boolean) {
        val snippet = text.replace(Regex("\\s+"), " ").trim().take(160).ifEmpty { "(no readable text)" }
        synchronized(recent) {
            recent.addFirst((if (closed) "CLOSED: " else "Shown: ") + snippet)
            while (recent.size > MAX_RECENT) recent.removeLast()
        }
    }

    private fun save(on: Boolean, raw: String) {
        prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.putString(KEY_KEYWORDS, raw)?.apply()
        keywords = KeywordMatcher.parse(raw)
    }

    // ------------------------------------------------------------------ dialog

    fun show(context: Context) {
        val act = (context as? Activity) ?: CommonActivity.activity ?: return
        init(act)
        fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

        fun label(t: String, size: Float, faded: Boolean = false) = TextView(act).apply {
            text = t
            textSize = size
            if (faded) alpha = 0.7f
            setPadding(0, 0, 0, dp(8))
        }

        val root = LinearLayout(act).apply {
            tag = OWN_DIALOG_TAG
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        root.addView(label("Popup Blocker", 18f).apply { setTypeface(typeface, Typeface.BOLD) })
        PopupWatcher.startError?.let {
            root.addView(label("Popup blocking can't run on this device. $it", 13f))
        }

        val enabledBox = CheckBox(act).apply {
            text = "Block popups"
            isChecked = enabled
        }
        root.addView(enabledBox)

        root.addView(label("Keywords, one per line", 14f).apply { setPadding(0, dp(12), 0, 0) })
        val input = EditText(act).apply {
            setText(prefs?.getString(KEY_KEYWORDS, "").orEmpty())
            hint = "Type a word or phrase from the popup"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            maxLines = 8
        }
        root.addView(input)
        root.addView(
            label(
                "Any popup containing one of these is closed. Capital letters don't matter. " +
                    "Use a phrase only that popup has: common words can also close CloudStream's own dialogs. " +
                    "Keywords need at least ${KeywordMatcher.MIN_LENGTH} characters.",
                12f, faded = true
            )
        )
        root.addView(Button(act).apply {
            text = "Recent popups"
            isAllCaps = false
            setOnClickListener { showRecent(act, dp(16)) }
        })

        AlertDialog.Builder(act)
            .setView(ScrollView(act).apply { addView(root) })
            .setPositiveButton("Save") { _, _ ->
                save(enabledBox.isChecked, input.text.toString())
                val msg = when {
                    !enabledBox.isChecked -> "Popup blocking is off"
                    keywords.isEmpty() -> "Saved. Add a keyword to start blocking"
                    else -> "Saved. Blocking ${keywords.size} keyword(s)"
                }
                Toast.makeText(act, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecent(act: Activity, pad: Int) {
        val list = synchronized(recent) { recent.joinToString("\n\n") }
        val view: View = TextView(act).apply {
            tag = OWN_DIALOG_TAG
            text = list.ifEmpty { "No popups since CloudStream was opened." }
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(act)
            .setTitle("Recent popups")
            .setView(ScrollView(act).apply { addView(view) })
            .setPositiveButton("Close", null)
            .show()
    }
}
