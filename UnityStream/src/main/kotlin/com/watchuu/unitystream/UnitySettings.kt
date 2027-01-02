package com.watchuu.unitystream

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object UnitySettings {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun extensionCount(): Int {
        val list = APIHolder.apis
        return list.withLock { list.count { it.name != "Unity Stream" } }
    }

    fun show(context: Context) {
        val act = (context as? Activity)
            ?: (CommonActivity.activity as? Activity)
            ?: return
        UnityTmdb.init(act)
        UnityPrefs.init(act)

        val dp = act.resources.displayMetrics.density
        val pad = (18 * dp).toInt()

        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun text(t: String, size: Float = 13f) = TextView(act).apply {
            this.text = t
            textSize = size
            setPadding(0, 8, 0, 8)
        }

        fun button(t: String, onClick: () -> Unit) = Button(act).apply {
            text = t
            isAllCaps = false
            setOnClickListener { onClick() }
        }

        root.addView(text("Unity Stream", 20f))
        root.addView(
            text(
                "Unity Stream uses TMDB for its catalogue, search and episode pages. When you play something it searches " +
                    "every other enabled extension for that title (and episode), matches the page, and brings all found " +
                    "streams together here. A TMDB key is built in so it works as it is; paste your own below only if you " +
                    "want to use that instead (the short v3 key or the long read-access token both work)."
            )
        )

        // only what the user typed: the built-in key is not shown, so saving cannot turn it into "yours"
        val keyField = EditText(act).apply {
            hint = "empty = built-in key"
            setText(UnityTmdb.userKey)
            textSize = 14f
        }
        root.addView(text("TMDB api key", 15f))
        root.addView(keyField)

        val status = TextView(act).apply {
            textSize = 13f
            setPadding(0, 8, 0, 8)
        }
        fun refresh() {
            status.text = buildString {
                append("TMDB key: ").append(if (UnityTmdb.usingBuiltInKey) "built in" else "yours").append('\n')
                append("other extensions installed: ").append(extensionCount()).append('\n')
                val chosen = UnityPrefs.searchOrder?.let { order -> order.count { it !in UnityPrefs.searchOff } }
                append("extensions Unity Stream searches: ").append(
                    when {
                        chosen == null -> "all that suit the title"
                        chosen == 0 -> "none (choose below)"
                        else -> "$chosen chosen, in your order"
                    }
                ).append('\n')
                append("Simkl: ").append(
                    UnitySimkl.userName()?.let { "connected as $it, watched titles are updated at 80 %" }
                        ?: "not connected - log in under CloudStream Settings > Accounts > Simkl"
                ).append('\n')
                append("adult, live, music and torrent-only extensions are skipped automatically")
            }
        }

        root.addView(button("Save") {
            UnityTmdb.apiKey = keyField.text.toString()
            refresh()
            Toast.makeText(act, "Unity Stream: saved", Toast.LENGTH_SHORT).show()
        })

        // ---- which extensions are searched, and in which order
        root.addView(text("Extensions to search", 15f))
        root.addView(text("Tick the extensions Unity Stream should search. Put the ones you trust most at the top: they are asked first. Unticked extensions are never searched."))
        val searchable = UnityAggregator.searchableProviders().map { it.name }.distinct()
        if (searchable.isEmpty()) {
            root.addView(text("No searchable extension is installed yet. Adult, live, music and torrent-only extensions are never searched."))
        } else {
            class Row(val view: LinearLayout, val box: CheckBox, val up: Button, val down: Button)

            val savedOrder = UnityPrefs.searchOrder
            val savedOff = UnityPrefs.searchOff
            val enabled = HashSet<String>()
            if (savedOrder == null) enabled.addAll(searchable)
            else savedOrder.filter { it in searchable && it !in savedOff }.forEach { enabled.add(it) }

            val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            val rows = LinkedHashMap<String, Row>()
            val summary = TextView(act).apply {
                textSize = 13f
                setPadding(0, 8, 0, 8)
            }
            fun orderInList(): List<String> = (0 until listBox.childCount).map { listBox.getChildAt(it).tag as String }
            fun update() {
                val names = orderInList()
                listBox.post {
                    rows.forEach { (_, row) ->
                        val i = listBox.indexOfChild(row.view)
                        row.up.isEnabled = i > 0
                        row.down.isEnabled = i in 0 until listBox.childCount - 1
                    }
                }
                summary.text = buildString {
                    append(enabled.count { it in names }).append(" of ").append(names.size)
                    append(" installed extension(s) will be searched")
                    if (enabled.none { it in names }) append(" - tick one, or nothing is searched")
                }
            }
            fun save() {
                UnityPrefs.searchOrder = orderInList()
                UnityPrefs.searchOff = orderInList().filter { it !in enabled }.toSet()
                update()
            }
            fun move(row: Row, by: Int) {
                val i = listBox.indexOfChild(row.view)
                val j = i + by
                if (i < 0 || j < 0 || j >= listBox.childCount) return
                listBox.removeViewAt(i)
                listBox.addView(row.view, j)
                save()
            }

            val initial = if (savedOrder == null) searchable
            else savedOrder.filter { it in searchable }.distinct() + searchable.filter { it !in savedOrder }
            for (name in initial) {
                val box = CheckBox(act).apply {
                    text = name
                    isChecked = name in enabled
                }
                val row = Row(
                    LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL },
                    box,
                    Button(act).apply {
                        text = "Up"
                        isAllCaps = false
                    },
                    Button(act).apply {
                        text = "Down"
                        isAllCaps = false
                    },
                )
                row.view.tag = name
                row.view.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.view.addView(row.up, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                row.view.addView(row.down, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                box.setOnCheckedChangeListener { _, on ->
                    if (on) enabled.add(name) else enabled.remove(name)
                    save()
                }
                row.up.setOnClickListener { move(row, -1) }
                row.down.setOnClickListener { move(row, 1) }
                rows[name] = row
                listBox.addView(row.view)
            }
            root.addView(listBox)
            root.addView(summary)
            root.addView(button("Reset to automatic order") {
                listBox.removeAllViews()
                enabled.clear()
                enabled.addAll(searchable)
                for (name in searchable) {
                    val row = rows[name] ?: continue
                    row.box.setOnCheckedChangeListener(null)
                    row.box.isChecked = true
                    listBox.addView(row.view)
                }
                rows.forEach { (name, row) ->
                    row.box.setOnCheckedChangeListener { _, on ->
                        if (on) enabled.add(name) else enabled.remove(name)
                        save()
                    }
                }
                UnityPrefs.searchOrder = null
                UnityPrefs.searchOff = emptySet()
                update()
            })
            update()
        }

        root.addView(text("Extensions searched at the same time", 15f))
        root.addView(text("Lower is lighter on slow phones and TV boxes but takes longer; every extension is still searched. Try 4 if the app lags or crashes, 12 or more on a fast device."))
        lateinit var parallelButton: Button
        fun parallelLabel() = "${UnityPrefs.parallel} at a time (tap to change)"
        parallelButton = button(parallelLabel()) {
            val choices = UnityPrefs.PARALLEL_CHOICES
            AlertDialog.Builder(act)
                .setTitle("Extensions searched at the same time")
                .setSingleChoiceItems(choices.map { it.toString() }.toTypedArray(), choices.indexOf(UnityPrefs.parallel)) { dialog, which ->
                    UnityPrefs.parallel = choices[which]
                    parallelButton.text = parallelLabel()
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        root.addView(parallelButton)

        root.addView(CheckBox(act).apply {
            text = "Block pop-ups during videos"
            isChecked = UnityPrefs.blockPopups
            setOnCheckedChangeListener { _, on -> UnityPrefs.blockPopups = on }
        })
        root.addView(text("Closes windows other extensions open over the player, including \"are you human\" checks. An extension that needs such a check gives no streams here until you pass the check by playing something from that extension directly."))

        root.addView(button("Test TMDB") {
            scope.launch {
                val ok = UnityTmdb.movieDetails("550") != null
                withContext(Dispatchers.Main) {
                    refresh()
                    Toast.makeText(
                        act,
                        if (ok) "Unity Stream: TMDB ok" else "Unity Stream: TMDB refused - check the key",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        })

        root.addView(button("Clear catalogue cache") {
            UnityTmdb.clearCache()
            Toast.makeText(act, "Unity Stream: cache cleared", Toast.LENGTH_SHORT).show()
        })

        root.addView(status)
        refresh()
        AlertDialog.Builder(act).setView(ScrollView(act).apply { addView(root) })
            .setNegativeButton("Close", null).show()
    }
}
