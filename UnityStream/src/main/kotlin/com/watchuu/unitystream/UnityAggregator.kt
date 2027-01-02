package com.watchuu.unitystream

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.watchuu.common.WatchuuMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min

/**
 * What [UnityStreamProvider.loadLinks] needs to find the title in every other extension: the TMDB
 * and IMDb ids (to confirm a page), the titles (to search and score results), the year and, for a
 * series, the season / episode and TMDB's season sizes (to find the episode on pages that number
 * it differently). Card urls stay human-readable; the data url handed to playback is this as JSON.
 */
data class PlayData(
    val kind: String,
    val tmdbId: String,
    val imdbId: String?,
    val title: String,
    val originalTitle: String?,
    val altTitles: List<String>,
    val localized: Map<String, String>,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val episodeTitle: String?,
    val seasonCounts: Map<Int, Int>,
    /** The page this was opened from; the app keeps a movie's position under it. */
    val pageUrl: String? = null,
) {
    val isSeries: Boolean get() = kind == "series" && season != null && episode != null

    /** The running number (all earlier seasons + this one) for shows numbered in one list. */
    val absoluteEpisode: Int?
        get() {
            if (!isSeries) return null
            val s = season ?: return null
            val e = episode ?: return null
            if (s <= 1) return e
            if (seasonCounts.isEmpty()) return null
            var total = 0
            for (i in 1 until s) {
                val c = seasonCounts[i] ?: return null
                total += c
            }
            return total + e
        }

    /** Titles a single-episode entry can carry. */
    val entryTitles: List<String>
        get() = listOfNotNull(title, originalTitle).map { it.trim() }.filter { it.length >= 2 }.distinctBy { it.lowercase() }

    fun toJson(): String {
        val o = JSONObject()
        o.put("v", 1)
        o.put("kind", if (isSeries || kind == "series") "series" else "movie")
        o.put("tmdb", tmdbId)
        imdbId?.let { o.put("imdb", it) }
        o.put("title", title)
        originalTitle?.let { o.put("orig", it) }
        if (altTitles.isNotEmpty()) o.put("alts", JSONArray(altTitles))
        if (localized.isNotEmpty()) {
            val l = JSONObject()
            localized.forEach { (k, v) -> l.put(k, v) }
            o.put("loc", l)
        }
        year?.let { o.put("year", it) }
        season?.let { o.put("season", it) }
        episode?.let { o.put("episode", it) }
        episodeTitle?.let { o.put("epTitle", it) }
        pageUrl?.let { o.put("page", it) }
        if (seasonCounts.isNotEmpty()) {
            val c = JSONObject()
            seasonCounts.forEach { (k, v) -> c.put(k.toString(), v) }
            o.put("counts", c)
        }
        return o.toString()
    }

    companion object {
        fun parse(raw: String): PlayData? {
            val t = raw.trim()
            if (!t.startsWith("{")) return null
            val o = runCatching { JSONObject(t) }.getOrNull() ?: return null
            val kind = if (o.optString("kind") == "series") "series" else "movie"
            val tmdb = o.optString("tmdb").trim()
            val imdb = o.optString("imdb").trim().takeIf { it.startsWith("tt") }
            val title = o.optString("title").trim()
            if (tmdb.isBlank() && title.isBlank()) return null
            val alts = ArrayList<String>()
            o.optJSONArray("alts")?.let { a ->
                for (i in 0 until a.length()) a.optString(i).trim().takeIf { it.isNotEmpty() }?.let { alts += it }
            }
            val loc = LinkedHashMap<String, String>()
            o.optJSONObject("loc")?.let { l ->
                val keys = l.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = l.optString(k).trim()
                    if (k.length == 2 && v.isNotEmpty()) loc[k] = v
                }
            }
            val counts = LinkedHashMap<Int, Int>()
            o.optJSONObject("counts")?.let { c ->
                val keys = c.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val s = k.toIntOrNull() ?: continue
                    val n = c.optInt(k, 0)
                    if (s > 0 && n > 0) counts[s] = n
                }
            }
            return PlayData(
                kind = kind,
                tmdbId = tmdb,
                imdbId = imdb,
                title = title,
                originalTitle = o.optString("orig").trim().takeIf { it.isNotEmpty() },
                altTitles = alts.distinctBy { it.lowercase() },
                localized = loc,
                year = o.optInt("year", 0).takeIf { it in 1800..2200 },
                season = o.optInt("season", 0).takeIf { it > 0 && kind == "series" },
                episode = o.optInt("episode", 0).takeIf { it > 0 && kind == "series" },
                episodeTitle = o.optString("epTitle").trim().takeIf { it.isNotEmpty() },
                seasonCounts = counts,
                pageUrl = o.optString("page").trim().takeIf { it.isNotEmpty() },
            )
        }

        /** Older card urls (".../movie/438631/title", ".../tv/1399/1/5"): ids only, fields filled from TMDB later. */
        fun fromCardUrl(raw: String): PlayData? {
            Regex("/movie/(\\d+)").find(raw)?.let { m ->
                return PlayData("movie", m.groupValues[1], null, "", null, emptyList(), emptyMap(), null, null, null, null, emptyMap())
            }
            Regex("/tv/(\\d+)/(\\d+)/(\\d+)").find(raw)?.let { m ->
                return PlayData(
                    "series", m.groupValues[1], null, "", null, emptyList(), emptyMap(), null,
                    m.groupValues[2].toIntOrNull(), m.groupValues[3].toIntOrNull(), null, emptyMap(),
                )
            }
            return null
        }
    }
}

/**
 * Brings the streams of every other installed extension together for one title.
 *
 * The pipeline follows the CNCVerse-Bridge reference: a generic search + load matching pass per
 * extension (remembered page, learned id links, scored search results, id search, other titles /
 * localized titles, loose fallback) with ID confirmation, then that extension's own loadLinks.
 * Extensions run side by side; links are emitted as each one answers, deduplicated by address +
 * headers, and filtered so a file named after another episode is not offered. Every extension gets its
 * turn: links reach the app as they are found, and the app's own skip button ends the wait sooner.
 */
object UnityAggregator {
    private const val TAG = "UnityStream"

    /** Safety limit for the whole search; it normally ends when the last extension has answered. */
    private const val HARD_DEADLINE_MS = 450_000L

    /** What the app is asked to allow for loadLinks: longer than our own limit, so ours ends first. */
    const val APP_TIMEOUT_MS = 480_000L

    // per-extension limits (ms)
    private const val PROVIDER_TIMEOUT_MS = 90_000L
    private const val LOW_GRADE_TIMEOUT_MS = 45_000L
    private const val SEARCH_TIMEOUT_MS = 25_000L
    private const val LOAD_TIMEOUT_MS = 30_000L
    private const val FIND_BY_ID_TIMEOUT_MS = 6_000L

    private const val MAX_MATCH_PAGES = 11
    private const val MAX_LINKS = 600
    private const val MAX_SUBS = 80

    // ------------------------------------------------------------------ provider filtering

    private val MOVIE_TYPES = setOf(TvType.Movie, TvType.AnimeMovie, TvType.Cartoon, TvType.Documentary)
    private val SERIES_TYPES = setOf(TvType.TvSeries, TvType.Anime, TvType.OVA, TvType.AsianDrama, TvType.Cartoon, TvType.Documentary)
    private val SUITED_TYPES = MOVIE_TYPES + SERIES_TYPES

    /**
     * Names that mark an adult extension. Ones typed only NSFW have no suited type and are skipped anyway;
     * this catches ones that use the generic Movie / TvSeries types. A normal extension that also lists
     * NSFW is searched, but its NSFW results are ignored (see toResults).
     */
    private val ADULT_WORDS = listOf(
        "porn", "xxx", "nsfw", "adult", "hentai", "jav", "erotic", "milf", "fetish", "bdsm", "nude", "sex",
        "cam", "cams", "webcam", "onlyfans", "brazz", "bangbros", "beeg", "xvideo", "xnxx", "xhamster", "youporn",
        "redtube", "spankbang", "eporner", "porner", "hqporner", "pornh", "taboo", "fap", "stripchat",
        "chaturbate", "bongacams", "livejasmin", "faphouse", "drtuber", "txxx", "mms", "hotmovies",
        "blumovies", "archivebate", "camraja", "superjav", "javct", "xfantazy", "youperv", "familyporn",
        "freeuse", "fullvideo", "latestporn", "mmshunt", "mmsvibex", "dropmms", "desimaal", "pornxday", "porneec",
    )

    private class ProviderStat {
        @Volatile var attempts = 0
        @Volatile var consecutiveFailures = 0
        @Volatile var lastSuccessAt = 0L
        @Volatile var lastLinks = 0
    }

    private val stats = ConcurrentHashMap<String, ProviderStat>()

    private fun statOf(api: MainAPI): ProviderStat = stats.getOrPut(api.name) { ProviderStat() }

    private fun isLowGrade(api: MainAPI): Boolean {
        val s = stats[api.name] ?: return false
        return s.consecutiveFailures >= 3 || (s.lastSuccessAt == 0L && s.attempts >= 6)
    }

    private fun isBlockedProvider(api: MainAPI): Boolean {
        if (api.providerType == ProviderType.MetaProvider) return true
        if (api.vpnStatus == VPNStatus.Torrent) return true
        val types = api.supportedTypes
        if (types.isEmpty()) return true
        if (types.none { it in SUITED_TYPES }) return true
        val text = (api.name + " " + api.mainUrl + " " + (api.sourcePlugin ?: "")).lowercase()
        val tokens = text.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        return tokens.any { tok -> ADULT_WORDS.any { kw -> tok == kw || (kw != "cam" && tok.startsWith(kw)) } }
    }

    private fun autoOrder(wanted: Set<TvType>): Comparator<MainAPI> =
        // extensions often list too few types, so the others are still asked, after the suited ones
        compareByDescending<MainAPI> { api -> api.supportedTypes.any { it in wanted } }
            .thenByDescending { (stats[it.name]?.lastSuccessAt ?: 0L) > 0L }
            .thenBy { isLowGrade(it) }
            .thenByDescending { stats[it.name]?.lastLinks ?: 0 }
            .thenBy { it.name.lowercase() }

    /** Every extension Unity Stream can search, in the automatic order; the settings screen lists these. */
    fun searchableProviders(): List<MainAPI> {
        val list: List<MainAPI> = APIHolder.apis.let { l -> l.withLock { l.toList() } }
        return list
            .filter { api ->
                if (api.name.equals("Unity Stream", true) && api.mainUrl == "https://unity.stream") return@filter false
                !isBlockedProvider(api)
            }
            .sortedWith(autoOrder(SUITED_TYPES))
    }

    /** The extensions to search for [data], in the order their turns are handed out. */
    private fun eligibleProviders(self: MainAPI, data: PlayData): List<MainAPI> {
        val list: List<MainAPI> = APIHolder.apis.let { l -> l.withLock { l.toList() } }
        val wanted = if (data.isSeries) SERIES_TYPES else MOVIE_TYPES
        val candidates = list
            .filter { api ->
                if (api === self) return@filter false
                if (api.name.equals(self.name, true) && api.mainUrl == self.mainUrl) return@filter false
                !isBlockedProvider(api)
            }
            .sortedWith(autoOrder(wanted))
        val saved = UnityPrefs.searchOrder ?: return candidates
        val off = UnityPrefs.searchOff
        val picked = saved.filter { it !in off }.distinct()
        // the user's own list and order, for the extensions that are still installed
        val byName = LinkedHashMap<String, MainAPI>()
        candidates.forEach { byName.putIfAbsent(it.name, it) }
        val chosen = picked.mapNotNull { byName[it] }
        // nothing picked, or none of the picked ones installed any more (another device, a fresh start): search all
        if (chosen.isEmpty() && (picked.isEmpty() || picked.none { byName.containsKey(it) })) return candidates
        return chosen
    }

    // ------------------------------------------------------------------ entry point

    suspend fun collectLinks(
        self: MainAPI,
        rawData: String,
        data: PlayData,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (data.title.isBlank()) {
            Log.d(TAG, "no title to search for")
            return false
        }
        val providers = eligibleProviders(self, data)
        if (providers.isEmpty()) {
            Log.d(TAG, "no extension selected or installed")
            return false
        }

        val started = System.currentTimeMillis()
        val closed = AtomicBoolean(false)
        val lock = Any()
        val seenLinks = ConcurrentHashMap.newKeySet<String>()
        val seenSubs = ConcurrentHashMap.newKeySet<String>()
        val linksCount = AtomicInteger(0)
        val subsCount = AtomicInteger(0)
        val providersWithLinks = AtomicInteger(0)

        fun emitLink(link: ExtractorLink) {
            if (closed.get() || linksCount.get() >= MAX_LINKS) return
            // the same address with other headers is a different source, so both stay
            val headers = link.headers.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            if (!seenLinks.add(link.url + "|" + link.referer + "|" + headers)) return
            linksCount.incrementAndGet()
            synchronized(lock) {
                if (closed.get()) return
                try {
                    callback(link)
                } catch (e: Throwable) {
                    Log.w(TAG, "link callback failed: ${e.message}")
                }
            }
        }

        fun emitSub(sub: SubtitleFile) {
            if (closed.get() || subsCount.get() >= MAX_SUBS) return
            val url = sub.url.trim()
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
            if (!seenSubs.add(url)) return
            subsCount.incrementAndGet()
            synchronized(lock) {
                if (closed.get()) return
                try {
                    subtitleCallback(sub)
                } catch (e: Throwable) {
                    Log.w(TAG, "subtitle callback failed: ${e.message}")
                }
            }
        }

        // Detached from the caller's job tree on purpose: when the wait below ends, extensions still
        // busy are cancelled, and a misbehaving extension that ignores cancellation can never keep
        // the player waiting or call back after this function returned (closed is set in finally).
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            // OpenSubtitles for the title itself, in parallel with the extensions
            runCatching { WatchuuMeta.subtitleKey(rawData) }.getOrNull()?.let { key ->
                scope.launch {
                    try {
                        WatchuuMeta.loadSubtitles(key) { s -> if (!closed.get()) emitSub(s) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }

            // One turn each, in the list's order: the first extensions are asked first and as one
            // finishes the next in the list takes its place. (A channel hands the names out in order;
            // separate launches would race for the first turns.)
            val workers = minOf(UnityPrefs.parallel, providers.size).coerceAtLeast(1)
            val queue = Channel<MainAPI>(Channel.UNLIMITED)
            providers.forEach { queue.trySend(it) }
            queue.close()
            val jobs = List(workers) {
                scope.launch {
                    for (api in queue) {
                        if (closed.get()) break
                        var finished = false
                        val got = AtomicInteger(0)
                        val timeout = if (isLowGrade(api)) LOW_GRADE_TIMEOUT_MS else PROVIDER_TIMEOUT_MS
                        try {
                            withTimeoutOrNull(timeout) {
                                runProvider(
                                    api = api,
                                    data = data,
                                    isCasting = isCasting,
                                    isClosed = { closed.get() },
                                    onLink = { link ->
                                        if (!closed.get()) {
                                            if (got.getAndIncrement() == 0) providersWithLinks.incrementAndGet()
                                            emitLink(link)
                                        }
                                    },
                                    onSub = { sub -> if (!closed.get()) emitSub(sub) },
                                )
                            }
                            finished = true
                        } catch (e: CancellationException) {
                            // cancelled because the wait ended (time limit or user skipped): not the extension's fault
                            throw e
                        } catch (e: Throwable) {
                            Log.d(TAG, "[${api.name}] failed: ${e.message}")
                            finished = true
                        } finally {
                            if (finished) {
                                val st = statOf(api)
                                synchronized(st) {
                                    st.attempts++
                                    if (got.get() > 0) {
                                        st.lastSuccessAt = System.currentTimeMillis()
                                        st.consecutiveFailures = 0
                                        st.lastLinks = got.get()
                                    } else {
                                        st.consecutiveFailures++
                                        st.lastLinks = 0
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Wait for every extension. When the user skips, the app cancels this call and the finally
            // below stops the ones still busy.
            val all = withTimeoutOrNull(HARD_DEADLINE_MS) { jobs.joinAll() } != null
            if (!all) Log.d(TAG, "time limit reached, ${jobs.count { it.isActive }} extension(s) still busy")
            val took = System.currentTimeMillis() - started
            Log.d(TAG, "${linksCount.get()} link(s), ${subsCount.get()} subtitle(s) from ${providersWithLinks.get()}/${providers.size} extension(s) in ${took}ms")
            return linksCount.get() > 0
        } finally {
            closed.set(true)
            job.cancel()
        }
    }

    // ------------------------------------------------------------------ per-extension pipeline

    private suspend fun runProvider(
        api: MainAPI,
        data: PlayData,
        isCasting: Boolean,
        isClosed: () -> Boolean,
        onLink: (ExtractorLink) -> Unit,
        onSub: (SubtitleFile) -> Unit,
    ): Int {
        if (isClosed()) return 0
        val match = findMatch(api, data) ?: return 0
        if (isClosed()) return 0
        return resolveLinks(api, match, data, isCasting, isClosed, onLink, onSub)
    }

    private fun yearOf(resp: SearchResponse): Int? = com.watchuu.unitystream.yearOf(resp)

    private fun toResults(list: List<SearchResponse>?): List<TitleResult> = list.orEmpty().mapNotNull { r ->
        val u = r.url.trim()
        val n = r.name.trim()
        if (r.type == TvType.NSFW || u.isBlank() || n.isBlank()) null else TitleResult(n, u, yearOf(r), r.type)
    }

    /**
     * Search one extension. Uses the paginated search when it works, and the plain one when the
     * paginated call is not implemented, fails or returns nothing. A broken extension returns an
     * empty list; only cancellation propagates.
     */
    private suspend fun searchProvider(api: MainAPI, query: String): List<TitleResult> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val list: List<SearchResponse>? = try {
            withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                val first = try {
                    api.search(q, 1)
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                if (first != null) first.items else try {
                    api.search(q)
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            }
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        }
        return toResults(list)
    }

    private fun episodeLabelOf(ep: Episode, fallbackSeason: Int?, fallbackEpisode: Int?): String {
        val s = ep.season ?: fallbackSeason
        val e = ep.episode ?: fallbackEpisode ?: TitleMatch.episodeNumberFromName(ep.name)
        val numbers = listOfNotNull(s?.let { "S$it" }, e?.let { "E$it" }).joinToString("")
        return listOfNotNull(numbers.takeIf { it.isNotEmpty() }, ep.name?.trim()?.takeIf { it.isNotEmpty() })
            .joinToString(" · ").takeIf { it.isNotEmpty() } ?: ""
    }

    private fun idHitsOf(results: List<TitleResult>, imdb: String?, tmdb: String?, kind: String): List<TitleResult> {
        if (imdb == null && tmdb == null) return emptyList()
        return results.filter { r -> IdLinks.carriesId(r.url, imdb, tmdb, kind) }
    }

    private data class ProviderMatch(
        val matchName: String,
        val url: String,
        val dataUrl: String,
        val episodeLabel: String?,
    )

    /**
     * Finds the movie / episode in one extension: the page remembered from an earlier match first,
     * then learned id links, then the search results scored by [TitleMatch.score] (episode entries,
     * today's picks, season-specific entries and fuzzy matches as candidates too), up to 4 pages
     * opened two at a time. A page is accepted when its IMDb / TMDB id is the requested one, rejected
     * when that id is another one; without an id a movie page must have about the same year and not
     * be a series, and a series page must have the episode (the season can come from the entry's
     * title). Nothing fits: up to a few other spellings / titles are searched, then a loose fallback.
     */
    private suspend fun findMatch(api: MainAPI, data: PlayData): ProviderMatch? {
        val kind = if (data.isSeries) "series" else "movie"
        val title = data.title
        val year = data.year
        val season = if (data.isSeries) data.season else null
        val episode = if (data.isSeries) data.episode else null
        val absolute = if (data.isSeries) data.absoluteEpisode else null
        val wantImdb = data.imdbId?.takeIf { it.startsWith("tt") }
        val tmdbId = data.tmdbId.takeIf { it.isNotBlank() }
        val wantTmdb = tmdbId
        val memScheme = when {
            wantTmdb != null -> "tmdb"
            wantImdb != null -> "imdb"
            else -> null
        }
        val memKey = MatchMemory.key(api.name, memScheme, wantTmdb ?: wantImdb, season)
        val tried = HashSet<String>()
        var noEpisode = false
        var tmdbFound: String? = wantTmdb
        var tmdbLooked = false

        suspend fun tmdbKey(): String? {
            if (tmdbFound != null || tmdbLooked) return tmdbFound
            tmdbLooked = true
            val imdb = wantImdb
            if (imdb != null) {
                tmdbFound = try {
                    withTimeoutOrNull(FIND_BY_ID_TIMEOUT_MS) { UnityTmdb.findByImdb(imdb) }?.let { j ->
                        val arr = if (kind == "movie") j.optJSONArray("movie_results") else j.optJSONArray("tv_results")
                        arr?.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 }?.toString()
                    }
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            }
            return tmdbFound
        }

        suspend fun loadInfo(url: String): LoadResponse? = try {
            withTimeoutOrNull(LOAD_TIMEOUT_MS) { api.load(url) }
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Log.d(TAG, "[${api.name}] load failed for $url: ${e.message}")
            null
        }

        fun pageIds(mi: LoadResponse): Pair<String?, String?> {
            val imdb = runCatching { mi.getImdbId() }.getOrNull()?.trim()?.takeIf { it.startsWith("tt") }
            val tmdb = runCatching { mi.getTMDbId() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            return imdb to tmdb
        }

        fun idVerdict(mi: LoadResponse): Boolean? {
            val (pageImdb, pageTmdb) = pageIds(mi)
            if (wantImdb != null && pageImdb != null) return pageImdb.equals(wantImdb, true)
            if (wantTmdb != null && pageTmdb != null) return pageTmdb == wantTmdb
            // an IMDb request whose TMDB id is known (looked up for the id checks below): a page with only a TMDB id
            if (tmdbFound != null && pageTmdb != null) return pageTmdb == tmdbFound
            return null
        }

        // titles an episode's own entry can carry (the site's language's title joins later)
        val entryTitles = data.entryTitles.toMutableList()

        fun accept(c: TitleResult, mi: LoadResponse): ProviderMatch? {
            val verdict = idVerdict(mi)
            if (verdict == false) {
                Log.d(TAG, "[${api.name}] '${c.name}' is another title (id ${runCatching { mi.getImdbId() }.getOrNull() ?: runCatching { mi.getTMDbId() }.getOrNull()})")
                return null
            }
            val eps = episodesOf(mi)
            if (season == null || episode == null) {
                if (verdict == null) {
                    val my = mi.year
                    if (year != null && my != null && abs(my - year) > 1) {
                        Log.d(TAG, "[${api.name}] '${c.name}' is from $my, not $year")
                        return null
                    }
                    if (isSeriesPage(mi, eps)) {
                        Log.d(TAG, "[${api.name}] '${c.name}' is a series page")
                        return null
                    }
                }
                val dataUrl = (mi as? MovieLoadResponse)?.dataUrl?.takeIf { it.isNotBlank() } ?: mi.url
                return ProviderMatch(c.name.ifBlank { mi.name }, c.url, dataUrl, null)
            }
            // a site that lists every episode as its own entry: the entry is the episode
            if (TitleMatch.isEpisodeEntry(c.name, entryTitles, season, episode)) {
                val own = eps.firstOrNull { (it.season ?: season) == season && TitleMatch.numberOf(it) == episode } ?: eps.singleOrNull()
                val dataUrl = own?.data?.takeIf { it.isNotBlank() }
                    ?: (mi as? MovieLoadResponse)?.dataUrl?.takeIf { it.isNotBlank() }
                    ?: mi.url
                Log.d(TAG, "[${api.name}] '${c.name}' is the episode itself")
                return ProviderMatch(
                    c.name.ifBlank { mi.name }, c.url, dataUrl,
                    own?.let { episodeLabelOf(it, season, episode) } ?: "S${season}E$episode",
                )
            }
            // a post of several seasons ("S01-S03") is not one season's entry
            val entrySeason = if (TitleMatch.seasonRange(c.name) != null) null
                else TitleMatch.seasonFromTitle(c.name) ?: TitleMatch.seasonFromTitle(mi.name)
            val ep = TitleMatch.findSeriesEpisode(eps, season, episode, entrySeason, absolute)
            if (ep == null) {
                noEpisode = true
                Log.d(TAG, "[${api.name}] '${c.name}' has no S${season}E$episode")
                return null
            }
            return ProviderMatch(c.name.ifBlank { mi.name }, c.url, ep.data, episodeLabelOf(ep, season, episode))
        }

        suspend fun tryCandidates(cands: List<TitleResult>, how: String, budget: Int): ProviderMatch? {
            val todo = cands.filter { it.url.isNotBlank() && it.url !in tried }.take(budget)
            if (todo.isEmpty()) return null
            tried.addAll(todo.map { it.url })
            for (pair in todo.chunked(2)) {
                val infos = coroutineScope { pair.map { c -> async { c to loadInfo(c.url) } }.awaitAll() }
                val accepted = infos.mapNotNull { (c, mi) ->
                    mi?.let { m -> accept(c, m)?.let { match -> Triple(match, idVerdict(m), m) } }
                }
                val pick = accepted.firstOrNull { it.second == true } ?: accepted.firstOrNull()
                if (pick != null) {
                    val m = pick.first
                    Log.d(TAG, "[${api.name}] Match: '${m.matchName}' ($how${if (pick.second == true) ", id confirmed" else ""})")
                    MatchMemory.put(memKey, m.url, m.matchName)
                    if (pick.second == true) {
                        runCatching {
                            val (pageImdb, pageTmdb) = pageIds(pick.third)
                            IdLinks.learn(api.name, kind, m.url, wantImdb ?: pageImdb, tmdbKey() ?: pageTmdb, title, year)
                        }
                    }
                    return m
                }
            }
            return null
        }

        // 1. the page that had this title / season last time
        MatchMemory.get(memKey)?.let { (url, name) ->
            tryCandidates(listOf(TitleResult(name, url, null, null)), "remembered page", 1)?.let { return it }
            MatchMemory.forget(memKey)
        }

        // 1b. by id, without searching: an extension built on TMDB opens a title by a link that is the
        //     same for every title but its TMDB / IMDb id - taken only when the page confirms the id again.
        run {
            val links = IdLinks.linksFor(api.name, kind, wantImdb, tmdbKey())
            for (u in links) {
                if (!tried.add(u)) continue
                val mi = loadInfo(u) ?: continue
                if (idVerdict(mi) != true) {
                    Log.d(TAG, "[${api.name}] id link $u did not confirm the id")
                    continue
                }
                val t = if (kind == "series") TvType.TvSeries else TvType.Movie
                val m = accept(TitleResult(mi.name.ifBlank { title }, u, mi.year, t), mi) ?: continue
                Log.d(TAG, "[${api.name}] Match: '${m.matchName}' (by id, no search)")
                MatchMemory.put(memKey, m.url, m.matchName)
                return m
            }
        }

        val firstResults = searchProvider(api, title)

        // 2. the scored results of the first search, plus today's picks (exact "<title> season N" post,
        //    exact / partial title, fuzzy); every result is kept for the loose fallback pass at the end
        val seenResults = LinkedHashMap<String, TitleResult>()
        fun candidatesOf(results: List<TitleResult>): List<TitleResult> {
            results.forEach { seenResults.putIfAbsent(it.url, it) }
            val episodeEntries = if (season != null && episode != null) {
                results.filter { TitleMatch.isEpisodeEntry(it.name, entryTitles, season, episode) }
            } else emptyList()
            val ranked = episodeEntries + TitleMatch.rank(results, title, year, season)
            val legacy = buildList {
                if (season != null) {
                    val wanted = TitleMatch.normalizeTitle(title)
                    val seasonRx = Regex("^" + Regex.escape(wanted) + " (?:season 0*$season|s0*$season)(?: |$)")
                    results.find { r -> seasonRx.containsMatchIn(TitleMatch.normalizeTitle(r.name)) }?.let { add(it) }
                }
                TitleMatch.pickBestMatch(results, title, year)?.let { add(it) }
                AnimeMatcher.pickFuzzy(results, title, year, season)?.let { add(it) }
            }
            return (ranked + legacy).distinctBy { it.url }
        }

        var budget = 5
        // 2a. a result whose own link carries the title's TMDB / IMDb id goes first, whatever its name
        val idHits = idHitsOf(firstResults, wantImdb, tmdbKey(), kind)
        if (idHits.isNotEmpty()) {
            Log.d(TAG, "[${api.name}] ${idHits.size} result(s) carry the title's id: ${idHits.take(3).joinToString { "'${it.name}'" }}")
            tryCandidates(idHits, "id in the result's link", 3)?.let { return it }
        }
        val first = candidatesOf(firstResults)
        tryCandidates(first, "search '$title'", budget)?.let { return it }
        budget -= min(budget, first.size)

        // 2b. the IMDb id itself: many sites index it, so typing "tt1234567" into their search finds
        //     exactly that post. Its results still have to fit the title loosely, or be confirmed by the page.
        if (wantImdb != null) {
            val byId = searchProvider(api, wantImdb)
            if (byId.isNotEmpty()) {
                byId.forEach { seenResults.putIfAbsent(it.url, it) }
                val cands = TitleMatch.rank(byId, title, year, season, minScore = 0.45, loose = true).filter { it.url !in tried }
                if (cands.isNotEmpty()) {
                    Log.d(TAG, "[${api.name}] IMDb id search '$wantImdb': ${byId.size} result(s)")
                    tryCandidates(cands, "search by IMDb id", 2)?.let { return it }
                }
            }
        }

        // 3. other spellings: no punctuation, no subtitle, other titles, title + year (at most two or three more
        //    searches); an extension in another language is asked for TMDB's title in that language first
        val providerLang = api.lang.trim().lowercase().substringBefore('-')
        val local = providerLang.takeIf { it.length == 2 && it != "en" }?.let { l ->
            data.localized[l]?.takeIf { it.isNotBlank() && TitleMatch.normalizeTitle(it) != TitleMatch.normalizeTitle(title) }
        }
        local?.let { if (entryTitles.none { t -> t.equals(it, true) }) entryTitles += it }
        val others = buildList {
            local?.let { add(it) }
            addAll(data.altTitles)
            data.originalTitle?.let { add(it) }
        }.filter { it.isNotBlank() }
        val variants = TitleMatch.queryVariants(title, year, others, max = if (local != null) 4 else 3)
        for (q in variants) {
            if (tried.size >= MAX_MATCH_PAGES) break
            val more = searchProvider(api, q)
            // results of another title (the site's language, another name) are also scored against that title itself
            val byQuery = if (q == local || !TitleMatch.normalizeTitle(q).startsWith(TitleMatch.normalizeTitle(title.substringBefore(":")))) {
                val episodeEntries = if (season != null && episode != null) {
                    more.filter { TitleMatch.isEpisodeEntry(it.name, listOf(q), season, episode) }
                } else emptyList()
                episodeEntries + TitleMatch.rank(more, q, year, season, minScore = 0.75)
            } else emptyList()
            val cands = (byQuery + candidatesOf(more)).distinctBy { it.url }.filter { it.url !in tried }
            if (cands.isEmpty()) continue
            tryCandidates(cands, "search '$q'", budget.coerceAtLeast(2).coerceAtMost(MAX_MATCH_PAGES - tried.size))?.let { return it }
            budget -= min(budget, cands.size)
        }

        // 4. fallback: looser rules over everything the searches returned (same letters without spaces, the
        //    title inside a longer post name, a shorter name with the same year, season packs "S01-S04")
        val loose = TitleMatch.rank(seenResults.values.toList(), title, year, season, loose = true).filter { it.url !in tried }
        if (loose.isNotEmpty()) {
            Log.d(TAG, "[${api.name}] no page by the title - trying loose matches: ${loose.take(3).joinToString { "'${it.name}'" }}")
            tryCandidates(loose, "loose match", 3)?.let { return it }
        }

        if (tried.isEmpty()) Log.d(TAG, "[${api.name}] no result matches '$title'" + (year?.let { " ($it)" } ?: ""))
        else if (noEpisode) Log.d(TAG, "[${api.name}] S${season}E$episode not found on ${tried.size} page(s)")
        else Log.d(TAG, "[${api.name}] ${tried.size} page(s) opened, none is '$title'")
        return null
    }

    // ------------------------------------------------------------------ links

    private suspend fun resolveLinks(
        api: MainAPI,
        match: ProviderMatch,
        data: PlayData,
        isCasting: Boolean,
        isClosed: () -> Boolean,
        onLink: (ExtractorLink) -> Unit,
        onSub: (SubtitleFile) -> Unit,
    ): Int {
        if (isClosed()) return 0
        val count = AtomicInteger(0)
        val season = data.season
        val episode = data.episode
        val absolute = data.absoluteEpisode
        val linkCb: (ExtractorLink) -> Unit = { raw ->
            if (!isClosed()) {
                var keep = true
                // a link whose release / file name is another episode of the show is not offered
                if (data.isSeries && season != null && episode != null) {
                    val names = ArrayList<String>(2)
                    if (raw.name.isNotBlank()) names += raw.name
                    val file = raw.url.substringBefore('?').substringBefore('#').substringAfterLast('/')
                    if (file.isNotBlank()) names += runCatching { URLDecoder.decode(file, "UTF-8") }.getOrDefault(file)
                    keep = TitleMatch.fileFitsEpisode(names, season, episode, absolute)
                    if (!keep) Log.d(TAG, "[${api.name}] dropped link of another episode: ${raw.name}")
                }
                if (keep) {
                    val link = normalizeLink(api.name, raw)
                    if (link != null) {
                        count.incrementAndGet()
                        onLink(link)
                    }
                }
            }
        }
        val subCb: (SubtitleFile) -> Unit = { s ->
            if (!isClosed() && s.url.startsWith("http", true)) onSub(s)
        }
        try {
            api.loadLinks(match.dataUrl, isCasting, subCb, linkCb)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Log.d(TAG, "[${api.name}] loadLinks failed: ${e.message}")
        }
        return count.get()
    }

    private val TRAILING_QUALITY = Regex(
        "(?i)\\s*[-–—|·:]?\\s*(?:4k|uhd|2160p|1440p|1080p|720p|576p|480p|360p|240p|fhd|hd|sd)\\s*$"
    )

    /** The provider's name followed by the link's own name (without a trailing quality word the player prints anyway). */
    private fun displayName(providerName: String, rawName: String): String {
        val n = TRAILING_QUALITY.replace(rawName.trim(), "").trim(' ', '-', '–', '—', '|', '·', ':')
        if (n.isBlank()) return providerName
        if (n.contains(providerName, ignoreCase = true)) return n
        return "$providerName · $n"
    }

    /** Copy of a plain link under the extension's name; DRM and other special links are passed through untouched. */
    @Suppress("DEPRECATION")
    private fun normalizeLink(providerName: String, raw: ExtractorLink): ExtractorLink? {
        val url = raw.url.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        if (raw::class != ExtractorLink::class) return raw
        val unknown = raw.quality <= 0 || raw.quality == Qualities.Unknown.value
        val quality = if (!unknown) raw.quality else {
            val detected = TitleMatch.qualityFromText(raw.name)
            if (detected != Qualities.Unknown.value) detected else TitleMatch.qualityFromText(url)
        }
        return ExtractorLink(
            source = raw.source.ifBlank { providerName },
            name = displayName(providerName, raw.name),
            url = url,
            referer = raw.referer,
            quality = quality,
            headers = raw.headers,
            extractorData = raw.extractorData,
            type = raw.type,
            audioTracks = raw.audioTracks,
        )
    }
}
