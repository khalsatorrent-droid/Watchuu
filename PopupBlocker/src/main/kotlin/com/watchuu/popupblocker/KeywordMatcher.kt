package com.watchuu.popupblocker

/**
 * Keyword rules with include/exclude support.
 *
 * Lines prefixed with `include:` close popups containing that phrase.
 * Lines prefixed with `exclude:` protect popups containing that phrase from being closed,
 * even when an include rule matches.
 * Lines with no prefix are treated as include rules (backward compatible).
 *
 * Case-insensitive, extra spaces are collapsed.
 */
object KeywordMatcher {
    /** Shorter keywords would match nearly every dialog in the app. */
    const val MIN_LENGTH = 3

    private val spaces = Regex("[\\s\\u00A0]+")

    fun normalize(s: String): String = s.replace(spaces, " ").trim().lowercase()

    data class Rules(
        val includes: List<String>,
        val excludes: List<String>
    ) {
        val isEmpty get() = includes.isEmpty()
    }

    fun parse(raw: String): Rules {
        val includes = ArrayList<String>()
        val excludes = ArrayList<String>()
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isBlank()) continue
            when {
                trimmed.startsWith("exclude:", ignoreCase = true) -> {
                    val phrase = normalize(trimmed.removeRange(0, 8))
                    if (phrase.length >= MIN_LENGTH) excludes.add(phrase)
                }
                trimmed.startsWith("include:", ignoreCase = true) -> {
                    val phrase = normalize(trimmed.removeRange(0, 8))
                    if (phrase.length >= MIN_LENGTH) includes.add(phrase)
                }
                else -> {
                    val phrase = normalize(trimmed)
                    if (phrase.length >= MIN_LENGTH) includes.add(phrase)
                }
            }
        }
        return Rules(includes.distinct(), excludes.distinct())
    }

    /**
     * Returns the first include keyword that matches the text, but only if no exclude keyword
     * also matches. Returns null if the popup should be left alone.
     */
    fun firstMatch(text: String, rules: Rules): String? {
        if (rules.includes.isEmpty() || text.isBlank()) return null
        val haystack = normalize(text)
        // If any exclude phrase is found, protect this popup
        if (rules.excludes.any { haystack.contains(it) }) return null
        return rules.includes.firstOrNull { haystack.contains(it) }
    }

    // Backward-compatible overload used by older callers
    fun firstMatch(text: String, keywords: List<String>): String? {
        if (keywords.isEmpty() || text.isBlank()) return null
        val haystack = normalize(text)
        return keywords.firstOrNull { haystack.contains(it) }
    }
}
