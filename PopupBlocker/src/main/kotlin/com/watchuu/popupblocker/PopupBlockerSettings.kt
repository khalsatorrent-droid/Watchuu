package com.watchuu.popupblocker

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

/**
 * The words in use, and the screen to change them. Only the user's changes are stored (words added,
 * prebuilt words switched off), so prebuilt words added by an update work without a reset.
 */
object PopupBlockerSettings {
    private const val KEY_ENABLED = "enabled"
    private const val KEY_OLD_RULES = "keywords"
    private const val RED = 0xE53935
    private const val GREEN = 0x43A047

    /** The two word lists. */
    private enum class Kind(val key: String, val prebuilt: List<String>, val color: Int) {
        BLOCK("my_block", Prebuilt.BLOCK, RED),
        KEEP("my_keep", Prebuilt.KEEP, GREEN);

        val offKey get() = key + "_off"
    }

    private var prefs: SharedPreferences? = null

    @Volatile
    private var rules: KeywordMatcher.Rules = KeywordMatcher.Rules(Prebuilt.BLOCK, Prebuilt.KEEP)

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences("popup_blocker_settings", Context.MODE_PRIVATE)
        prefs = p
        p.getString(KEY_OLD_RULES, null)?.let { raw ->
            // Versions 1 to 3 kept one text. "support" was their only default and closed too much.
            val old = KeywordMatcher.parseOld(raw)
            p.edit().remove(KEY_OLD_RULES).apply()
            save(Kind.BLOCK, old.block - "support" - Prebuilt.BLOCK.toSet())
            save(Kind.KEEP, old.keep - Prebuilt.KEEP.toSet())
        }
        refresh()
    }

    private var enabled: Boolean
        get() = prefs?.getBoolean(KEY_ENABLED, true) ?: true
        set(on) {
            prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
        }

    fun activeRules(): KeywordMatcher.Rules = if (enabled) rules else KeywordMatcher.Rules.NONE

    // ------------------------------------------------------------------- words

    private fun read(key: String): List<String> = prefs?.getString(key, "").orEmpty().lines().filter { it.isNotBlank() }

    private fun mine(kind: Kind) = read(kind.key)
    private fun off(kind: Kind) = read(kind.offKey)

    private fun save(kind: Kind, words: List<String>) = store(kind.key, words)

    private fun store(key: String, words: List<String>) {
        prefs?.edit()?.putString(key, words.distinct().joinToString("\n"))?.apply()
        refresh()
    }

    private fun refresh() {
        fun active(kind: Kind) = (mine(kind) + (kind.prebuilt - off(kind).toSet())).distinct()
        rules = KeywordMatcher.Rules(active(Kind.BLOCK), active(Kind.KEEP))
    }

    /** Null when the word was added, otherwise why not. */
    private fun addWord(kind: Kind, raw: String): String? {
        val word = KeywordMatcher.normalize(raw)
        val other = if (kind == Kind.BLOCK) Kind.KEEP else Kind.BLOCK
        when {
            word.length < KeywordMatcher.MIN_LENGTH -> return "Use at least ${KeywordMatcher.MIN_LENGTH} letters"
            kind == Kind.BLOCK && KeywordMatcher.find(word, Prebuilt.SOLVER_TEXT) != null ->
                return "Human checks such as Cloudflare are never blocked"
            word in kind.prebuilt -> store(kind.offKey, off(kind) - word)
            else -> save(kind, mine(kind) + word)
        }
        if (word in mine(other)) save(other, mine(other) - word)
        return null
    }

    private fun reset() {
        prefs?.edit()?.remove(Kind.BLOCK.key)?.remove(Kind.BLOCK.offKey)?.remove(Kind.KEEP.key)?.remove(Kind.KEEP.offKey)?.apply()
        refresh()
    }

    // ------------------------------------------------------------------ screen

    fun show(context: Context) {
        val act = (context as? Activity) ?: CommonActivity.activity ?: return
        init(act)
        Screen(act).open()
    }

    private class Screen(val act: Activity) {
        private val body = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        private val expanded = HashSet<Kind>()

        private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

        private fun toast(text: String) = Toast.makeText(act, text, Toast.LENGTH_SHORT).show()

        fun open() {
            draw()
            val dialog = AlertDialog.Builder(act)
                .setView(ScrollView(act).apply { addView(body) })
                .setPositiveButton("Done", null)
                .show()
            // keep the keyboard closed until a text box is tapped
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        // ---------------------------------------------------------------- parts

        private fun label(t: String, size: Float = 13f, faded: Boolean = false, bold: Boolean = false, top: Int = 0) =
            TextView(act).apply {
                text = t
                textSize = size
                if (faded) alpha = 0.7f
                if (bold) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(top), 0, dp(4))
            }

        private fun button(t: String, onClick: () -> Unit) = Button(act, null, android.R.attr.borderlessButtonStyle).apply {
            text = t
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }

        /** A rounded word. The outline shows which one is selected with a remote. */
        private fun chip(t: String, color: Int, on: Boolean, what: String, onClick: () -> Unit) = TextView(act).apply {
            fun shape(focused: Boolean) = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor((if (on) 0x40000000 else 0x18000000) or color)
                setStroke(dp(2), if (focused) currentTextColor else ((if (on) 0x80000000.toInt() else 0x30000000) or color))
            }
            text = t
            textSize = 13f
            contentDescription = what
            if (!on) {
                alpha = 0.55f
                paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            }
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(true))
                addState(intArrayOf(android.R.attr.state_pressed), shape(true))
                addState(intArrayOf(), shape(false))
            }
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }

        // --------------------------------------------------------------- drawing

        /** Builds the screen again. With a remote, the selection stays where it was. */
        private fun draw() {
            val selected = body.findFocus()?.tag
            body.removeAllViews()
            build()
            if (selected == null || body.isInTouchMode) return
            val again = body.findViewWithTag<View>(selected)
                ?: body.findViewWithTag(selected.toString().substringBefore(':') + ":add") // the word is gone
            body.post { again?.requestFocus() }
        }

        private fun build() {
            body.addView(label("Popup Blocker", 20f, bold = true))
            PopupWatcher.startError?.let { body.addView(label("Popup blocking can't run on this device. $it")) }
            body.addView(Switch(act).apply {
                text = "Block popups"
                textSize = 16f
                isChecked = enabled
                setPadding(0, dp(8), 0, dp(4))
                setOnCheckedChangeListener { _, on -> enabled = on }
            })
            val n = PopupLog.closedCount
            body.addView(label(if (n == 0) "Nothing closed yet since CloudStream was opened." else "Closed $n popup${if (n == 1) "" else "s"} since CloudStream was opened.", faded = true))
            body.addView(button("Recent popups") { showRecent() })

            section(Kind.BLOCK, "Close popups that say", "Word or phrase to block")
            section(Kind.KEEP, "Never close popups that say", "Word or phrase to keep")
            body.addView(label("Cloudflare and other human checks always stay open, even if a blocked word is in them.", 12f, faded = true))
            body.addView(button("Reset to prebuilt words") { confirmReset() })
        }

        private fun section(kind: Kind, title: String, hintText: String) {
            body.addView(label(title, 16f, bold = true, top = 16))
            val input = EditText(act).apply {
                hint = hintText
                textSize = 14f
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
            }
            fun add() {
                val word = input.text.toString()
                val problem = addWord(kind, word)
                toast(problem ?: "Added")
                if (problem == null) draw()
            }
            input.setOnEditorActionListener { _, _, _ -> add(); true }
            body.addView(LinearLayout(act).apply {
                addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(button("Add") { add() }.apply { tag = "$kind:add" })
            })

            val own = mine(kind)
            if (own.isNotEmpty()) {
                body.addView(label("Your words. Tap to remove.", 12f, faded = true))
                body.addView(FlowLayout(act, dp(6)).apply {
                    own.forEach { w -> addView(chip("$w  \u2715", kind.color, true, "Remove $w") { save(kind, mine(kind) - w); draw() }.apply { tag = "$kind:my $w" }) }
                })
            }

            val off = off(kind).toSet()
            val on = kind.prebuilt.count { it !in off }
            val open = kind in expanded
            body.addView(button("${if (open) "\u25BE" else "\u25B8"} Prebuilt words ($on of ${kind.prebuilt.size} on)") {
                if (!expanded.remove(kind)) expanded.add(kind)
                draw()
            }.apply { tag = "$kind:prebuilt" })
            if (open) {
                body.addView(label("Tap a word to turn it off or on.", 12f, faded = true))
                body.addView(FlowLayout(act, dp(6)).apply {
                    kind.prebuilt.forEach { w ->
                        val isOn = w !in off
                        addView(chip(w, kind.color, isOn, "Turn $w ${if (isOn) "off" else "on"}") {
                            val now = off(kind)
                            store(kind.offKey, if (isOn) now + w else now - w)
                            draw()
                        }.apply { tag = "$kind:$w" })
                    }
                })
            }
        }

        private fun confirmReset() {
            val added = mine(Kind.BLOCK).size + mine(Kind.KEEP).size
            AlertDialog.Builder(act)
                .setTitle("Reset to prebuilt words?")
                .setMessage(
                    (if (added == 0) "" else "This removes the $added word${if (added == 1) "" else "s"} you added. ") +
                        "All prebuilt words are turned back on."
                )
                .setPositiveButton("Reset") { _, _ ->
                    reset()
                    draw()
                    toast("Prebuilt words restored")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // ---------------------------------------------------------------- recent

        private fun showRecent() {
            val list = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
            }
            val entries = PopupLog.all()
            if (entries.isEmpty()) list.addView(label("No popups since CloudStream was opened.", 14f))
            var dialog: AlertDialog? = null
            for (e in entries) {
                val times = if (e.times > 1) " (${e.times} times)" else ""
                list.addView(
                    label(
                        when (e.state) {
                            PopupLog.State.CLOSED -> "Closed$times: \u201C${e.word}\u201D"
                            PopupLog.State.SHOWN -> "Shown$times"
                            PopupLog.State.PROTECTED -> "Kept open$times: human check or website"
                        }, 14f, bold = true, top = 12
                    )
                )
                list.addView(label(e.snippet, 13f))
                if (e.opener.isNotEmpty()) list.addView(label("From ${e.opener.substringBefore('$')}", 11f, faded = true))
                val kind = when (e.state) {
                    PopupLog.State.CLOSED -> Kind.KEEP
                    PopupLog.State.SHOWN -> Kind.BLOCK
                    PopupLog.State.PROTECTED -> null
                }
                if (kind != null) {
                    list.addView(button(if (kind == Kind.BLOCK) "Block this popup" else "Stop closing this popup") {
                        askWord(kind, e.title) { dialog?.dismiss() }
                    })
                }
            }
            dialog = AlertDialog.Builder(act)
                .setTitle("Recent popups")
                .setView(ScrollView(act).apply { addView(list) })
                .setPositiveButton("Close", null)
                .show()
        }

        /** Adds a word taken from a popup; the user can shorten it first. */
        private fun askWord(kind: Kind, suggestion: String, done: () -> Unit) {
            val input = EditText(act).apply {
                setText(suggestion)
                setSelection(text.length)
                setSingleLine()
                hint = "Words from the popup"
            }
            AlertDialog.Builder(act)
                .setTitle(if (kind == Kind.BLOCK) "Close popups that say" else "Never close popups that say")
                .setView(LinearLayout(act).apply {
                    setPadding(dp(20), dp(8), dp(20), 0)
                    addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                })
                .setPositiveButton("Add") { _, _ ->
                    val problem = addWord(kind, input.text.toString())
                    toast(problem ?: "Added")
                    if (problem == null) {
                        done()
                        draw()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /** Lays its children out in lines, like words in a text. */
    private class FlowLayout(context: Context, private val gap: Int) : ViewGroup(context) {
        private fun flow(width: Int, place: Boolean): Int {
            var x = 0
            var y = 0
            var line = 0
            for (i in 0 until childCount) {
                val c: View = getChildAt(i)
                if (x > 0 && x + c.measuredWidth > width) {
                    x = 0
                    y += line + gap
                    line = 0
                }
                if (place) c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
                x += c.measuredWidth + gap
                line = maxOf(line, c.measuredHeight)
            }
            return y + line
        }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val width = MeasureSpec.getSize(widthSpec)
            for (i in 0 until childCount) {
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            }
            setMeasuredDimension(width, flow(width, false))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            flow(r - l, true)
        }
    }
}
