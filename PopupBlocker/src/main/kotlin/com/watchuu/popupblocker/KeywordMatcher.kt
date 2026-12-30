package com.watchuu.popupblocker

/** Finds blocked and protected words in a popup's text. Capitals and extra spaces don't matter. */
object KeywordMatcher {
    /** Shorter words would match nearly every popup. */
    const val MIN_LENGTH = 3

    private val spaces = Regex("[\\s\\u00A0]+")

    fun normalize(s: String): String = s.replace('\u2019', '\'').replace(spaces, " ").trim().lowercase()

    data class Rules(val block: List<String>, val keep: List<String>) {
        val isEmpty get() = block.isEmpty()

        companion object {
            val NONE = Rules(emptyList(), emptyList())
        }
    }

    /** The first word of [words] found in [text], or null. */
    fun find(text: String, words: List<String>): String? {
        if (words.isEmpty() || text.isBlank()) return null
        val haystack = normalize(text)
        return words.firstOrNull { haystack.contains(it) }
    }

    /** The word that blocks this text, or null when nothing matches or a protected word is there too. */
    fun blockedBy(text: String, rules: Rules): String? {
        val word = find(text, rules.block) ?: return null
        return if (find(text, rules.keep) == null) word else null
    }

    /** Reads the rule list of versions 1 to 3: `include: word`, `exclude: word` or just `word` on each line. */
    fun parseOld(raw: String): Rules {
        val block = LinkedHashSet<String>()
        val keep = LinkedHashSet<String>()
        for (line in raw.lines().map { it.trim() }) {
            val excluded = line.startsWith("exclude:", ignoreCase = true)
            val prefixed = excluded || line.startsWith("include:", ignoreCase = true)
            val word = normalize(if (prefixed) line.drop(8) else line)
            if (word.length >= MIN_LENGTH) (if (excluded) keep else block).add(word)
        }
        return Rules(block.toList(), keep.toList())
    }
}
