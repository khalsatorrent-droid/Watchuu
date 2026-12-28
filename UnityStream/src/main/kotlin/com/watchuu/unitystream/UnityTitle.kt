package com.watchuu.unitystream

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.Qualities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** A provider's search result with the year lifted out of its own class, so matching stays simple. */
data class TitleResult(val name: String, val url: String, val year: Int?, val type: TvType? = null)

fun yearOf(r: SearchResponse): Int? = when (r) {
    is MovieSearchResponse -> r.year
    is TvSeriesSearchResponse -> r.year
    is AnimeSearchResponse -> r.year
    else -> null
}

/** Every episode of a load response, whichever shape the extension uses. */
fun episodesOf(resp: LoadResponse): List<Episode> = when (resp) {
    is TvSeriesLoadResponse -> resp.episodes
    is AnimeLoadResponse -> resp.episodes.values.flatten()
        .distinctBy { it.data + "|" + it.season + "|" + it.episode }
    else -> emptyList()
}

/** Whether a page with [episodes] is an episode-based page (used to reject series pages for movie requests). */
fun isSeriesPage(resp: LoadResponse, episodes: List<Episode>): Boolean {
    if (episodes.size <= 1) return false
    if (resp is TvSeriesLoadResponse || resp is AnimeLoadResponse) return true
    val t = resp.type.name.lowercase()
    return t.contains("series") || t.contains("anime") || t.contains("drama") || t.contains("cartoon") || t.contains("ova")
}

/**
 * Matching a movie / series against an extension's own search results (sites that do not use TMDB
 * catalogs): a score for every result instead of the first one that looks right, the search words
 * typed the way those sites need them, the season read from an entry's title, and episode numbers
 * read from episode names. Logic follows the CNCVerse-Bridge reference (TitleMatch / AnimeMatcher).
 */
object TitleMatch {
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val BRACKETS = Regex("[\\(\\[\\{][^\\)\\]\\}]*[\\)\\]\\}]")
    private val YEAR = Regex("(?<![0-9])(19[0-9]{2}|20[0-9]{2})(?![0-9])")

    /** Words sites add to a post title that are not part of the name (language, quality, encodes, "full movie"...). */
    private val TAG_WORDS = Regex(
        "\\b(hindi|english|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|urdu|korean|japanese|chinese|" +
            "dual audio|multi audio|dual|multi|dubbed|dub|subbed|org|esubs?|msubs?|hevc|x264|x265|h264|h265|10bit|8bit|hdr10|hdr|dv|" +
            "web dl|webdl|web rip|webrip|web|hd rip|hdrip|blu ray|bluray|brrip|bdrip|dvdrip|dvd|hdtc|hdts|hdcam|camrip|cam|pre dvd|predvd|" +
            "2160p|1440p|1080p|720p|576p|480p|360p|240p|4k|uhd|fhd|hd|sd|full movie|movie|film|full series|web series|series|" +
            "complete|all episodes|episodes|ddp?5 1|dd5 1|ddp?2 0|aac|atmos|uncut|extended|remastered|unrated|imax|proper|repack|" +
            "download|watch online)\\b"
    )
    private val SEASON_RX = listOf(
        Regex("\\bseason\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        Regex("\\bstaffel\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        Regex("\\b([0-9]{1,2})(?:st|nd|rd|th)\\s+season\\b", RegexOption.IGNORE_CASE),
        Regex("\\bs0*([0-9]{1,2})(?:\\s*e[0-9]{1,4})?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bseries\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
    )
    private val PART_RX = Regex("\\b(?:part|cour|vol(?:ume)?)\\.?\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE)
    private val SEASON_WORDS_RX = Regex(
        "\\bseason\\s*[0-9]{1,2}\\b|\\bstaffel\\s*[0-9]{1,2}\\b|\\b[0-9]{1,2}(?:st|nd|rd|th)\\s+season\\b|\\bs[0-9]{1,2}(?:\\s*e[0-9]{1,4})?\\b|\\bseries\\s*[0-9]{1,2}\\b",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODE_RX = Regex("(?:\\bs[0-9]{1,2}\\s*e|\\b[0-9]{1,2}x(?=[0-9]{2,3}\\b)|\\bepisode|\\bfolge|\\bepi|\\bep|\\be|#)\\s*\\.?\\s*0*([0-9]{1,4})(?![0-9])", RegexOption.IGNORE_CASE)
    private val QUERY_BREAKERS = Regex("[&#?%:'\"’`!]")
    private val COMBINING_MARKS = Regex("\\p{Mn}+")

    private val SEASON_RANGE_RX = listOf(
        Regex("\\bs0*([0-9]{1,2})\\s*(?:-|–|~|to)\\s*s?0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        Regex("\\bseasons?\\s*0*([0-9]{1,2})\\s*(?:-|–|~|to|&|and)\\s*(?:season\\s*)?0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
    )
    private val EP_SEASON_RX = Regex("\\bs0*([0-9]{1,2})\\s*e\\s*0*[0-9]{1,4}\\b", RegexOption.IGNORE_CASE)
    private val EP_SEASON_X_RX = Regex("(?<![0-9a-z])0*([0-9]{1,2})x[0-9]{2,3}(?![0-9])", RegexOption.IGNORE_CASE)
    private val POSSESSIVE = Regex("['’`]s\\b")
    private val APOSTROPHES = Regex("['’`]")
    private val NON_ALNUM_SPACES = Regex("\\s+")

    /** Lower case with German umlauts spelled out (ä -> ae, ß -> ss) and other accents dropped. */
    fun fold(s: String): String =
        Normalizer.normalize(
            Normalizer.normalize(s, Normalizer.Form.NFC).lowercase()
                .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss"),
            Normalizer.Form.NFD,
        ).replace(COMBINING_MARKS, "")

    /** The name without year, brackets, season words, language / quality tags and punctuation. */
    fun baseName(name: String): String {
        val plain = baseNameOf(name, dropYear = true)
        return plain.ifEmpty { baseNameOf(name, dropYear = false) }
    }

    private fun baseNameOf(name: String, dropYear: Boolean): String {
        var t = fold(name).replace("&", " and ")
        t = BRACKETS.replace(t, " ")
        if (dropYear) t = YEAR.replace(t, " ")
        t = SEASON_WORDS_RX.replace(t, " ")
        t = NON_ALNUM.replace(t, " ")
        t = TAG_WORDS.replace(" $t ", " ")
        return NON_ALNUM.replace(t, " ").trim()
    }

    fun seasonRange(name: String?): IntRange? {
        val n = name ?: return null
        for (rx in SEASON_RANGE_RX) rx.find(n)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return@let
            val b = m.groupValues[2].toIntOrNull() ?: return@let
            if (a in 0..60 && b in a + 1..60) return a..b
        }
        return null
    }

    fun seasonOfEpisodeName(name: String?): Int? = name?.let {
        EP_SEASON_RX.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: EP_SEASON_X_RX.find(it)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun yearOf(name: String): Int? = YEAR.find(name)?.groupValues?.get(1)?.toIntOrNull()

    fun seasonFromTitle(name: String?, allowPart: Boolean = false): Int? {
        val n = name ?: return null
        for (rx in SEASON_RX) rx.find(n)?.let { m -> m.groupValues[1].toIntOrNull()?.takeIf { it in 1..60 }?.let { return it } }
        if (allowPart) PART_RX.find(n)?.let { m -> return m.groupValues[1].toIntOrNull() }
        return null
    }

    fun episodeNumberFromName(name: String?): Int? {
        val n = name ?: return null
        return EPISODE_RX.find(n)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..5000 }
    }

    /** The search words without the characters that break URL-pasting sites. */
    fun cleanQuery(q: String): String {
        var t = q.replace("&", " and ")
        t = POSSESSIVE.replace(t, "")
        t = APOSTROPHES.replace(t, "")
        return NON_ALNUM_SPACES.replace(QUERY_BREAKERS.replace(t, " "), " ").trim()
    }

    /** Other ways to type [title] for a site's search box, best first, never [title] itself. */
    fun queryVariants(title: String, year: Int?, otherTitles: List<String> = emptyList(), max: Int = 3): List<String> {
        val out = LinkedHashSet<String>()
        fun add(q: String?) {
            val t = q?.trim()?.takeIf { it.length >= 2 } ?: return
            if (t.equals(title.trim(), true)) return
            if (out.any { it.equals(t, true) }) return
            out += t
        }
        val clean = cleanQuery(title)
        if (clean != title.trim()) add(clean)
        val head = title.substringBefore(":").substringBefore(" - ").substringBefore(" – ").trim()
        if (head.length >= 3 && head != title.trim()) add(cleanQuery(head))
        for (o in otherTitles) {
            // Latin-script names only: the site's search box rarely knows the other scripts
            if (o.count { it.code < 0x250 } * 10 < o.length * 8) continue
            add(cleanQuery(o))
        }
        if (year != null) add("${cleanQuery(head.ifBlank { title })} $year")
        return out.take(max)
    }

    /** 0..1 how well a search result fits [title] / [year] / [season]. */
    fun score(resultName: String, resultYear: Int?, title: String, year: Int?, season: Int?, loose: Boolean = false): Double {
        val br = baseName(resultName)
        val bt = baseName(title)
        if (br.isEmpty() || bt.isEmpty()) return 0.0
        val ry = resultYear ?: yearOf(resultName)
        val sameYear = year != null && ry != null && abs(ry - year) <= 1
        var s = when {
            br == bt -> 1.0
            loose && br.replace(" ", "") == bt.replace(" ", "") -> 0.97
            " $br ".startsWith(" $bt ") || " $br ".endsWith(" $bt ") -> {
                val extra = br.split(' ').size - bt.split(' ').size
                (0.88 - 0.06 * (extra - 1).coerceAtLeast(0)).coerceAtLeast(0.55)
            }
            loose && " $br ".contains(" $bt ") -> {
                val extra = br.split(' ').size - bt.split(' ').size
                (0.82 - 0.06 * (extra - 1).coerceAtLeast(0)).coerceAtLeast(0.5)
            }
            " $bt ".contains(" $br ") && br.length >= 4 ->
                if (loose && sameYear && br.length >= 6) maxOf(0.7, 0.7 * br.length / bt.length + 0.15) else 0.7 * br.length / bt.length + 0.15
            else -> AnimeMatcher.dice(br, bt) * 0.95
        }
        if (year != null && ry != null) {
            val d = ry - year
            when {
                d == 0 -> s += 0.05
                abs(d) <= 1 -> {}
                season != null && d > 0 -> {}
                season == null -> s -= 0.45
                else -> s -= 0.3
            }
        }
        val range = if (loose) seasonRange(resultName) else null
        if (range != null) {
            if (season != null) { if (season in range) s += 0.03 else s -= 0.5 }
            return s.coerceIn(0.0, 1.0)
        }
        val rs = seasonFromTitle(resultName)
        if (season != null && rs != null && rs != season) s -= 0.5
        if (season == null && rs != null && rs > 1) s -= 0.3
        if (season != null && rs != null && rs == season) s += 0.03
        return s.coerceIn(0.0, 1.0)
    }

    /** Results that fit, best first ([minScore] and above), at most [limit]. */
    fun rank(
        results: List<TitleResult>,
        title: String,
        year: Int?,
        season: Int?,
        minScore: Double = 0.6,
        limit: Int = 6,
        loose: Boolean = false,
    ): List<TitleResult> = results.distinctBy { it.url }
        .map { it to score(it.name, it.year, title, year, season, loose) }
        .filter { it.second >= minScore }
        .sortedByDescending { it.second }
        .take(limit)
        .map { it.first }

    /** Lower-cases and strips punctuation/extra spaces so "Spider-Man: No Way Home" == "spider man no way home". */
    fun normalizeTitle(s: String): String = fold(s)
        .replace("&", " and ")
        .replace(NON_ALNUM, " ")
        .replace(NON_ALNUM_SPACES, " ")
        .trim()

    /**
     * Picks the search result for [title]/[year], in order of confidence:
     *  1. exact title + same year, 2. exact title, no year, 3. partial title + same year, 4. partial title, no year.
     */
    fun pickBestMatch(results: List<TitleResult>, title: String, year: Int?): TitleResult? {
        val wanted = normalizeTitle(title)
        if (wanted.isEmpty()) return null
        val candidates = results.map { it to normalizeTitle(it.name) }
        val exact = candidates.filter { (_, n) -> n == wanted }.map { it.first }
        val partial = candidates.filter { (_, n) -> n != wanted && " $n ".contains(" $wanted ") }.map { it.first }
        if (year == null) return exact.firstOrNull() ?: partial.firstOrNull()
        return exact.firstOrNull { it.year == year }
            ?: exact.firstOrNull { it.year == null }
            ?: partial.firstOrNull { it.year == year }
            ?: partial.firstOrNull { it.year == null }
    }

    /**
     * Whether [name] is the single entry of episode [season]x[episode] of one of [titles]: sites like
     * FilmPalast list every episode as its own entry ("VisionQuest S01E02", "… 1x02", "… Staffel 1 Folge 2").
     */
    fun isEpisodeEntry(name: String, titles: List<String>, season: Int, episode: Int): Boolean {
        val n = normalizeTitle(name)
        return titles.any { t ->
            val w = normalizeTitle(t)
            w.isNotEmpty() && Regex(
                "^" + Regex.escape(w) +
                    " (?:s0*$season ?e0*$episode|0*${season}x0*$episode|(?:season|staffel) 0*$season (?:episode|folge|e) 0*$episode)( |$)"
            ).containsMatchIn(n)
        }
    }

    fun numberOf(ep: Episode): Int? = ep.episode ?: episodeNumberFromName(ep.name)

    /** The list in viewing order: reversed when the numbers count down, or dates run newest first with no numbers. */
    fun ordered(episodes: List<Episode>): List<Episode> {
        if (episodes.size < 2) return episodes
        if (episodes.all { numberOf(it) == null } && episodes.all { it.date != null }) {
            val first = episodes.first().date!!
            val last = episodes.last().date!!
            return if (first > last) episodes.reversed() else episodes
        }
        val nums = episodes.mapNotNull { numberOf(it) }
        if (nums.size >= 2 && nums.first() > nums.last()) return episodes.reversed()
        return episodes
    }

    /**
     * The episode [season]x[episode] of a series page. [entrySeason] is the season the entry's title
     * names (sites that list each season on its own and leave the episodes' season empty); [absolute]
     * is the running number (all earlier seasons + this one) for pages that number the whole show in one list.
     */
    fun findSeriesEpisode(episodes: List<Episode>?, season: Int, episode: Int, entrySeason: Int?, absolute: Int?): Episode? {
        val list = episodes.orEmpty()
        if (list.isEmpty()) return null
        val noSeasons = list.all { it.season == null }
        fun effSeason(e: Episode) = e.season ?: seasonOfEpisodeName(e.name) ?: (if (noSeasons) entrySeason else null) ?: 1
        list.firstOrNull { effSeason(it) == season && numberOf(it) == episode }?.let { return it }
        // a one-list page of the whole show
        if (absolute != null && season > 1) list.firstOrNull { effSeason(it) == 1 && numberOf(it) == absolute }?.let { return it }
        // no numbers at all: the position, on a page that is this season (or the only season)
        if (list.all { numberOf(it) == null } && (entrySeason == season || (season == 1 && entrySeason == null))) {
            return ordered(list).getOrNull(episode - 1)
        }
        return null
    }

    // ------------------------------------------------------------------ link file names

    private val FILE_EPISODE_RX = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,4})((?:[ ._]?e\\d{1,4})*)(?:[ ._]?[-–~][ ._]?e?(\\d{1,4}))?(?![0-9])")
    private val EXTRA_E_RX = Regex("(?i)e(\\d{1,4})")
    private val FILE_X_RX = Regex("(?<![0-9a-zA-Z])(\\d{1,2})x(\\d{2,3})(?![0-9])")

    /**
     * Whether a link whose release / file name is one of [names] may be kept for S[season]E[episode].
     * A link that names no episode, a season pack, or a range that holds the episode is kept; a link that
     * names another episode of the show is dropped. [absolute] counts for shows numbered in one run.
     */
    fun fileFitsEpisode(names: List<String>, season: Int, episode: Int, absolute: Int?): Boolean {
        var named = false
        var ok = false
        fun fits(s: Int, e1: Int, e2: Int?, extra: List<Int> = emptyList()): Boolean {
            val range = if (e2 != null && e2 > e1) e1..e2 else e1..e1
            if (s == season && (episode in range || episode in extra)) return true
            if (absolute != null && s <= 1 && (absolute in range || absolute in extra)) return true
            return false
        }
        for (n in names) {
            if (n.isBlank()) continue
            for (m in FILE_EPISODE_RX.findAll(n)) {
                named = true
                val extra = EXTRA_E_RX.findAll(m.groupValues[3]).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
                if (fits(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[4].toIntOrNull(), extra)) ok = true
            }
            if (!named) for (m in FILE_X_RX.findAll(n)) {
                named = true
                if (fits(m.groupValues[1].toInt(), m.groupValues[2].toInt(), null)) ok = true
            }
        }
        return !named || ok
    }

    // ------------------------------------------------------------------ quality

    /** "1080p" -> 1080, "4K"/"2160p" -> 2160, "720" -> 720; anything else stays Unknown. */
    fun qualityFromText(text: String?): Int {
        val t = text?.lowercase() ?: return Qualities.Unknown.value
        Regex("(?<![0-9])(\\d{3,4})\\s*p(?![a-z0-9])").find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { q ->
            if (q in 144..2160) return q
        }
        if (Regex("(?<![a-z0-9])4k(?![a-z0-9])").containsMatchIn(t) || Regex("(?<![0-9])2160(?![0-9])").containsMatchIn(t)) return 2160
        Regex("(?<![0-9])(1440|1080|720|576|480|360|240)(?![0-9])").find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return Qualities.Unknown.value
    }
}

/** Fuzzy helpers for movies and series: normalizing, title similarity (Sorensen-Dice), fuzzy pick, other search words. */
object AnimeMatcher {
    private val TAGS = Regex("[\\(\\[][^\\)\\]]*\\b(dub|dubbed|sub|subbed|english|hindi|tamil|telugu|multi|uncensored|raw|hd|1080p|720p)\\b[^\\)\\]]*[\\)\\]]")
    private val AUDIO_WORDS = Regex("\\b(english|hindi|tamil|telugu)\\s+(dub|dubbed|sub|subbed)\\b|\\b(dubbed|subbed|dub)\\b")
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val SEASON_WORDS = listOf(
        Regex("\\bseason\\s*(\\d{1,2})\\b"),
        Regex("\\b(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b"),
        Regex("\\bs(\\d{1,2})\\b"),
    )
    private val ROMAN_END = Regex("\\s(ii|iii|iv|v)$")
    private val PART = Regex("\\b(?:part|cour)\\s*\\d{1,2}\\b")

    /** Lower case, no dub/sub tags, punctuation as single spaces. */
    fun normalize(s: String): String {
        var t = TitleMatch.fold(s)
        t = TAGS.replace(t, " ")
        t = t.replace("&", " and ")
        t = AUDIO_WORDS.replace(t, " ")
        return NON_ALNUM.replace(t, " ").trim()
    }

    /** Season number a (normalized) title names: "season 2", "2nd season", "s2", "... ii"; null when none. */
    fun seasonNumber(n: String): Int? {
        for (rx in SEASON_WORDS) rx.find(n)?.let { m -> return m.groupValues[1].toIntOrNull() }
        ROMAN_END.find(n)?.let { m ->
            return when (m.groupValues[1]) {
                "ii" -> 2; "iii" -> 3; "iv" -> 4; "v" -> 5; else -> null
            }
        }
        return null
    }

    /** The title without season / part words. */
    private fun base(n: String): String {
        var t = n
        for (rx in SEASON_WORDS) t = rx.replace(t, " ")
        t = ROMAN_END.replace(t, "")
        t = PART.replace(t, " ")
        return NON_ALNUM.replace(t, " ").trim()
    }

    private fun bigrams(s: String): Map<String, Int> {
        val m = HashMap<String, Int>()
        for (i in 0 until s.length - 1) m.merge(s.substring(i, i + 2), 1, Int::plus)
        return m
    }

    /** Sorensen-Dice similarity of character pairs, 0..1. */
    fun dice(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val x = bigrams(a)
        val y = bigrams(b)
        var common = 0
        for ((k, v) in x) common += minOf(v, y[k] ?: 0)
        return 2.0 * common / ((a.length - 1) + (b.length - 1))
    }

    /** Fuzzy pick for movies and series: close spelling, same year (or none), same season. */
    fun pickFuzzy(results: List<TitleResult>, title: String, year: Int?, season: Int?, minScore: Double = 0.84): TitleResult? {
        val nt = normalize(title)
        val bt = base(nt)
        if (bt.isEmpty()) return null
        val wantSeason = season ?: seasonNumber(nt) ?: 1
        var best: TitleResult? = null
        var bestScore = 0.0
        for (r in results) {
            val nr = normalize(r.name)
            val br = base(nr)
            if (br.isEmpty()) continue
            var sc = if (br == bt) 1.0 else dice(br, bt)
            if (sc < 0.5) continue
            val gotSeason = seasonNumber(nr)
            if (season != null && gotSeason != null && gotSeason != wantSeason) continue
            if (season == null && gotSeason != null && gotSeason != 1 && seasonNumber(nt) == null) continue
            val ry = r.year
            if (year != null && ry != null) {
                val d = abs(ry - year)
                if (d == 0) sc = minOf(1.0, sc + 0.04) else if (d > 1 && season == null) continue
            }
            if (sc > bestScore) {
                bestScore = sc
                best = r
            }
        }
        return if (bestScore >= minScore) best else null
    }

    /** Other ways to type a title for the site's own search box. */
    fun altQueries(title: String): List<String> {
        val out = ArrayList<String>()
        val head = title.substringBefore(":").substringBefore(" - ").trim()
        if (head.length >= 3 && head != title) out += head
        val n = normalize(title)
        if (n.isNotBlank() && !n.equals(title, true)) out += n
        val noThe = n.removePrefix("the ").trim()
        if (noThe.isNotBlank() && noThe != n) out += noThe
        return out.distinct()
    }
}

/**
 * A match an extension confirmed (the episode was found on that page): next time the same title /
 * season is asked of that extension, its page is tried first and the search is skipped when it still
 * has the episode. Kept on the device for 5 days.
 */
object MatchMemory {
    private const val TTL_MS = 5L * 24 * 3600_000
    private data class Hit(val url: String, val name: String, val at: Long)
    private val map = ConcurrentHashMap<String, Hit>()
    @Volatile private var file: File? = null
    private val lock = Any()
    private val savePlanned = AtomicBoolean(false)

    fun init(cacheDir: File) {
        val f = File(cacheDir, "unitystream_match_memory.json")
        file = f
        runCatching {
            if (f.exists()) {
                val o = JSONObject(f.readText())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val h = o.optJSONObject(k) ?: continue
                    val url = h.optString("url")
                    if (url.isNotBlank()) map[k] = Hit(url, h.optString("name"), h.optLong("at"))
                }
            }
        }
        val now = System.currentTimeMillis()
        map.entries.removeIf { now - it.value.at > TTL_MS }
    }

    /** "provider|tmdb:438631|1" (season 0 for movies); null when the request has no id. */
    fun key(provider: String, scheme: String?, id: String?, season: Int?): String? {
        if (scheme == null || id.isNullOrBlank()) return null
        return "$provider|$scheme:$id|${season ?: 0}"
    }

    fun get(key: String?): Pair<String, String>? {
        val h = map[key ?: return null] ?: return null
        if (System.currentTimeMillis() - h.at > TTL_MS) {
            map.remove(key)
            return null
        }
        return h.url to h.name
    }

    fun put(key: String?, url: String, name: String) {
        val k = key ?: return
        val now = System.currentTimeMillis()
        val old = map[k]
        if (old != null && old.url == url && now - old.at < 12 * 3600_000L) return
        if (map.size > 5_000) map.entries.sortedBy { it.value.at }.take(1_500).forEach { map.remove(it.key) }
        map[k] = Hit(url, name, now)
        save()
    }

    fun forget(key: String?) {
        if (key != null && map.remove(key) != null) save()
    }

    private fun save() {
        val f = file ?: return
        if (!savePlanned.compareAndSet(false, true)) return
        Thread({
            runCatching { Thread.sleep(5_000) }
            savePlanned.set(false)
            runCatching {
                synchronized(lock) {
                    val o = JSONObject()
                    map.forEach { (k, h) ->
                        o.put(k, JSONObject().put("url", h.url).put("name", h.name).put("at", h.at))
                    }
                    f.parentFile?.mkdirs()
                    f.writeText(o.toString())
                }
            }
        }, "unity-match-memory").apply {
            isDaemon = true
            start()
        }
    }
}

/**
 * Movies and series: links by which an extension built on TMDB opens a title, the same for every
 * title but its id - learned from matches whose page confirmed the id. A link that also carries the
 * title's name, year or poster is never learned. Kept per extension and kind, at most 3 each.
 */
object IdLinks {
    private const val TTL_MS = 30L * 24 * 3600_000
    private data class Tpl(val tpl: String, val hits: Int, val at: Long)
    private val map = ConcurrentHashMap<String, List<Tpl>>()
    @Volatile private var file: File? = null
    private val lock = Any()
    private val savePlanned = AtomicBoolean(false)

    fun init(cacheDir: File) {
        val f = File(cacheDir, "unitystream_id_links.json")
        file = f
        runCatching {
            if (f.exists()) {
                val o = JSONObject(f.readText())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = o.optJSONArray(k) ?: continue
                    val list = ArrayList<Tpl>()
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        val tpl = t.optString("tpl")
                        if (tpl.isNotBlank()) list += Tpl(tpl, t.optInt("hits", 1), t.optLong("at"))
                    }
                    if (list.isNotEmpty()) map[k] = list
                }
            }
        }
        val now = System.currentTimeMillis()
        map.replaceAll { _, l -> l.filter { now - it.at < TTL_MS } }
        map.entries.removeIf { it.value.isEmpty() }
    }

    private fun kind(type: String) = if (type == "movie") "movie" else "series"

    private fun decoded(u: String) = runCatching { URLDecoder.decode(u, "UTF-8") }.getOrDefault(u)

    private fun tmdbRx(tmdb: String, type: String): Regex {
        val path = if (type == "movie") "movie" else "tv"
        return Regex("(?:tmdb[a-z_]*|(?<![a-z])id|/$path)[\"'\\s:=/_-]{1,4}" + Regex.escape(tmdb) + "(?![0-9])", RegexOption.IGNORE_CASE)
    }

    private fun imdbRx(imdb: String) = Regex("(?<![0-9a-z])" + Regex.escape(imdb) + "(?![0-9])", RegexOption.IGNORE_CASE)

    /** Whether [url] carries the IMDb id, or the TMDB id where it is named as one (not a bare number elsewhere). */
    fun carriesId(url: String, imdb: String?, tmdb: String?, type: String): Boolean {
        val u = decoded(url)
        return (imdb != null && imdbRx(imdb).containsMatchIn(u)) || (tmdb != null && tmdbRx(tmdb, type).containsMatchIn(u))
    }

    fun learn(provider: String, type: String, url: String, imdb: String?, tmdb: String?, title: String, year: Int?) {
        val tpl = when {
            imdb != null && imdbRx(imdb).findAll(url).count() == 1 -> url.replace(imdbRx(imdb), "{imdb}")
            tmdb != null && tmdbRx(tmdb, type).findAll(url).count() == 1 -> {
                val m = tmdbRx(tmdb, type).find(url)!!
                url.substring(0, m.range.last + 1 - tmdb.length) + "{tmdb}" + url.substring(m.range.last + 1)
            }
            else -> return
        }
        val rest = decoded(tpl).lowercase()
        // the title's own name, year or poster in the link: not a link for every title
        val words = title.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }
        if (words.any { rest.contains(it) }) return
        if (year != null && rest.contains(year.toString())) return
        if (rest.contains("image.tmdb") || rest.contains("poster") || rest.contains(".jpg") || rest.contains(".png")) return
        if (rest.length > 600) return
        val key = "$provider|${kind(type)}"
        val now = System.currentTimeMillis()
        val old = map[key].orEmpty()
        val same = old.find { it.tpl == tpl }
        val next = (listOf(Tpl(tpl, (same?.hits ?: 0) + 1, now)) + old.filter { it.tpl != tpl })
            .sortedByDescending { it.hits }.take(3)
        if (same != null && now - same.at < 12 * 3600_000L) {
            map[key] = next
            return
        }
        if (map.size > 2_000) map.clear()
        map[key] = next
        save()
    }

    /** The learned links of [provider] filled with this title's ids (most used first). */
    fun linksFor(provider: String, type: String, imdb: String?, tmdb: String?): List<String> =
        map["$provider|${kind(type)}"].orEmpty().mapNotNull { t ->
            when {
                t.tpl.contains("{imdb}") && imdb != null -> t.tpl.replace("{imdb}", imdb)
                t.tpl.contains("{tmdb}") && tmdb != null -> t.tpl.replace("{tmdb}", tmdb)
                else -> null
            }
        }.distinct()

    private fun save() {
        val f = file ?: return
        if (!savePlanned.compareAndSet(false, true)) return
        Thread({
            runCatching { Thread.sleep(5_000) }
            savePlanned.set(false)
            runCatching {
                synchronized(lock) {
                    val o = JSONObject()
                    map.forEach { (k, l) ->
                        val arr = JSONArray()
                        l.forEach { t -> arr.put(JSONObject().put("tpl", t.tpl).put("hits", t.hits).put("at", t.at)) }
                        o.put(k, arr)
                    }
                    f.parentFile?.mkdirs()
                    f.writeText(o.toString())
                }
            }
        }, "unity-id-links").apply {
            isDaemon = true
            start()
        }
    }
}

/** Loads both device-kept memories (confirmed pages and learned id links). */
object TitleMemory {
    fun init(cacheDir: File) {
        runCatching { MatchMemory.init(cacheDir) }
        runCatching { IdLinks.init(cacheDir) }
    }
}
