package com.watchuu.popupblocker

/** Keyword rules: one keyword or phrase per line, ignoring upper/lower case and extra spaces. */
object KeywordMatcher {
    /** Shorter keywords would match nearly every dialog in the app. */
    const val MIN_LENGTH = 3

    private val spaces = Regex("[\\s\\u00A0]+")

    fun normalize(s: String): String = s.replace(spaces, " ").trim().lowercase()

    fun parse(raw: String): List<String> =
        raw.lines().map { normalize(it) }.filter { it.length >= MIN_LENGTH }.distinct()

    fun firstMatch(text: String, keywords: List<String>): String? {
        if (keywords.isEmpty() || text.isBlank()) return null
        val haystack = normalize(text)
        return keywords.firstOrNull { haystack.contains(it) }
    }
}
