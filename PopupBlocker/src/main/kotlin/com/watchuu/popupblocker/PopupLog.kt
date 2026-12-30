package com.watchuu.popupblocker

/** Popups seen since the app was opened, newest first. Kept in memory only. */
object PopupLog {
    enum class State { CLOSED, SHOWN, PROTECTED }

    class Entry(var lines: List<String>, val opener: String, var state: State, val word: String? = null, var times: Int = 1) {
        val snippet: String get() = lines.joinToString(" ").take(160).ifEmpty { "(no readable text)" }

        /** A line that is likely to be the popup's title: the first one with a few words in it. */
        val title: String
            get() = (lines.firstOrNull { l -> l.count { it.isLetter() } >= 8 } ?: lines.firstOrNull().orEmpty())
                .trim { !it.isLetterOrDigit() }.take(60).trim()
    }

    private const val MAX = 30
    private val entries = ArrayList<Entry>()

    /** How many popups were closed since the app was opened. */
    var closedCount = 0
        private set

    private fun linesOf(text: String) = text.lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }

    @Synchronized
    fun add(text: String, opener: String, state: State, word: String? = null): Entry {
        if (state == State.CLOSED) closedCount++
        val lines = linesOf(text)
        // The same popup from many extensions is one line with a counter.
        val same = entries.firstOrNull { it.state == state && it.word == word && it.title == Entry(lines, "", state).title }
        val entry = same?.also { it.times++ } ?: Entry(lines, opener, state, word)
        entries.remove(entry)
        entries.add(0, entry)
        while (entries.size > MAX) entries.removeAt(entries.size - 1)
        return entry
    }

    /** Text that arrived after the popup had opened. */
    @Synchronized
    fun improve(entry: Entry, text: String) {
        val lines = linesOf(text)
        if (lines.sumOf { it.length } > entry.lines.sumOf { it.length }) entry.lines = lines
    }

    @Synchronized
    fun remove(entry: Entry) {
        if (--entry.times <= 0) entries.remove(entry)
    }

    @Synchronized
    fun all(): List<Entry> = entries.toList()
}
