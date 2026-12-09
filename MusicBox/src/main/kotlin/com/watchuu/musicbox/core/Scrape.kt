package com.watchuu.musicbox.core

/**
 * The regex helpers Mornye's Korean chart sources (Bugs, Genie, Melon) share: they read the
 * sites' server-rendered HTML with patterns rather than a DOM, and so does this port.
 */
object Scrape {
    private val TAG = Regex("<[^>]*>")
    private val SPACE = Regex("\\s+")
    private val NUM_ENTITY = Regex("&#(x[0-9a-fA-F]+|\\d+);")
    val ROW = Regex("<tr[^>]*>[\\s\\S]*?</tr>", RegexOption.IGNORE_CASE)

    /** cleanText(): strip tags, decode the common entities, collapse whitespace. */
    fun clean(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        var s = TAG.replace(value, "")
            .replace("&nbsp;", " ", true).replace("&amp;", "&", true).replace("&quot;", "\"", true)
            .replace("&#39;", "'").replace("&lt;", "<", true).replace("&gt;", ">", true)
        s = NUM_ENTITY.replace(s) { m ->
            val v = m.groupValues[1]
            val code = if (v.startsWith("x", true)) v.substring(1).toIntOrNull(16) else v.toIntOrNull()
            if (code == null || code < 0 || code > 0x10ffff) m.value else String(Character.toChars(code))
        }
        return SPACE.replace(s, " ").trim()
    }

    fun re(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    /** firstMatch(): the first pattern whose group 1 is non-empty, cleaned. */
    fun first(text: String, patterns: List<Regex>): String {
        for (p in patterns) {
            val g = p.find(text)?.groupValues?.getOrNull(1)
            if (!g.isNullOrEmpty()) return clean(g)
        }
        return ""
    }

    fun absolute(base: String, url: String?): String {
        if (url.isNullOrBlank()) return ""
        val u = url.replace("&amp;", "&", true).trim()
        return when {
            u.startsWith("//") -> "https:$u"
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("/") -> base + u
            else -> "$base/$u"
        }
    }

    fun clockMs(value: String?): Long? {
        val m = Regex("""^(?:(\d+):)?(\d+):(\d{2})$""").find(value?.trim() ?: return null) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0
        return ((h * 3600) + m.groupValues[2].toLong() * 60 + m.groupValues[3].toLong()) * 1000
    }

    fun html(url: String, base: String): String {
        val res = Http.get(url, mapOf("User-Agent" to "Mozilla/5.0", "Accept" to "text/html,application/xhtml+xml", "Referer" to "$base/"))
        if (!res.ok) throw IllegalStateException("HTTP ${res.code}: $url")
        return res.body
    }

    fun meta(html: String, property: String): String =
        first(html, listOf(re("<meta[^>]*property=[\"']$property[\"'][^>]*content=[\"']([^\"']+)[\"']")))

    fun artists(line: String): List<String> =
        line.split(",").map { it.trim() }.filter { it.isNotBlank() }

    fun enc(text: String): String = java.net.URLEncoder.encode(text.trim(), "UTF-8")
}
