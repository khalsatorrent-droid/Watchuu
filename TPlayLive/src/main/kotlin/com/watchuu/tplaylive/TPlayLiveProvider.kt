package com.watchuu.tplaylive

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

/**
 * Live TV ported from the "T Play Ultimate" Android app.
 *
 * The app bundles a large channel list (its channels.js, XOR-obfuscated) and also merges a handful
 * of live iptv-org playlists, then plays each stream as plain HLS with no DRM or special headers.
 * This provider reproduces that: it loads the decoded channel list (committed in this repo) and the
 * same iptv-org sources, groups them, and hands the stream URLs straight to the player.
 */
class TPlayLiveProvider : MainAPI() {
    override var name = "TPlay Live"
    override var mainUrl = "https://iptv-org.github.io"
    override val supportedTypes = setOf(TvType.Live)
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "en"
    override val hasDownloadSupport = false

    companion object {
        // Decoded channel list from the app's channels.js, committed in this repo.
        private const val BUNDLED =
            "https://raw.githubusercontent.com/khalsatorrent-droid/Watchuu/main/TPlayLive/channels.json"

        // The same live playlists the app pulls in at runtime.
        private val SOURCES = listOf(
            "https://iptv-org.github.io/iptv/countries/bd.m3u",
            "https://iptv-org.github.io/iptv/languages/ben.m3u",
            "https://iptv-org.github.io/iptv/languages/hin.m3u",
            "https://iptv-org.github.io/iptv/categories/movies.m3u",
            "https://iptv-org.github.io/iptv/categories/sports.m3u",
            "https://iptv-org.github.io/iptv/categories/kids.m3u",
            "https://iptv-org.github.io/iptv/categories/music.m3u",
        )

        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val PAGE = 60
    }

    data class Ch(val name: String, val url: String, val logo: String?, val groups: List<String>)

    private val loadLock = Mutex()
    @Volatile private var channels: List<Ch> = emptyList()
    @Volatile private var byCategory: LinkedHashMap<String, MutableList<Ch>> = LinkedHashMap()
    @Volatile private var byUrl: HashMap<String, Ch> = HashMap()

    private fun splitGroups(raw: String?): List<String> {
        val g = raw?.split(';', ',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        return if (g.isNullOrEmpty()) listOf("Live") else g
    }

    private suspend fun ensureLoaded() {
        if (channels.isNotEmpty()) return
        loadLock.withLock {
            if (channels.isNotEmpty()) return
            val list = ArrayList<Ch>()
            val seen = HashSet<String>()

            // 1. the app's bundled list
            try {
                val txt = app.get(BUNDLED, headers = mapOf("User-Agent" to UA), timeout = 30L).text
                val arr = JSONArray(txt)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("u").trim()
                    val n = o.optString("n").trim()
                    if (!u.startsWith("http") || n.isEmpty() || !seen.add(u)) continue
                    list += Ch(n, u, o.optString("l").ifBlank { null }, splitGroups(o.optString("g")))
                }
            } catch (_: Throwable) {
            }

            // 2. the live iptv-org playlists
            for (src in SOURCES) {
                try {
                    val txt = app.get(src, headers = mapOf("User-Agent" to UA), timeout = 25L).text
                    for (ch in parseM3u(txt)) if (seen.add(ch.url)) list += ch
                } catch (_: Throwable) {
                }
            }

            val cats = LinkedHashMap<String, MutableList<Ch>>()
            val urls = HashMap<String, Ch>(list.size * 2)
            for (ch in list) {
                urls[ch.url] = ch
                for (g in ch.groups) cats.getOrPut(g) { ArrayList() }.add(ch)
            }
            // biggest categories first
            val ordered = LinkedHashMap<String, MutableList<Ch>>()
            cats.entries.sortedByDescending { it.value.size }.forEach { ordered[it.key] = it.value }

            channels = list
            byCategory = ordered
            byUrl = urls
        }
    }

    private fun parseM3u(text: String): List<Ch> {
        val out = ArrayList<Ch>()
        var ext: String? = null
        for (rawLine in text.replace("\r", "").split('\n')) {
            val l = rawLine.trim().removePrefix("\uFEFF").trim()
            if (l.isEmpty()) continue
            if (l.startsWith("#EXTINF")) { ext = l; continue }
            if (l.startsWith("#")) continue
            val e = ext
            ext = null
            if (e == null || !l.startsWith("http", true)) continue
            fun attr(k: String) = Regex("$k=\"([^\"]*)\"").find(e)?.groupValues?.get(1)?.trim().orEmpty()
            val name = e.substringAfter(',', "").trim().ifEmpty { "Unknown" }
            out += Ch(name, l, attr("tvg-logo").ifBlank { null }, splitGroups(attr("group-title")))
        }
        return out
    }

    override val mainPage by lazy {
        // Built once the list is first loaded; a stable default keeps the home screen populated
        // before the first refresh.
        mainPageOf(
            "Entertainment" to "Entertainment",
            "Movies" to "Movies",
            "News" to "News",
            "Sports" to "Sports",
            "Music" to "Music",
            "Kids" to "Kids",
            "Religious" to "Religious",
            "General" to "General",
            "Series" to "Series",
            "Documentary" to "Documentary",
            "Culture" to "Culture",
            "Lifestyle" to "Lifestyle",
            "Business" to "Business",
            "Live" to "Live",
        )
    }

    private fun Ch.toSearch(): SearchResponse =
        newLiveSearchResponse(name, url, TvType.Live) { this.posterUrl = logo }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureLoaded()
        val cat = request.data
        val all = byCategory[cat].orEmpty()
        val from = (page - 1) * PAGE
        val slice = if (from >= all.size) emptyList() else all.subList(from, minOf(from + PAGE, all.size))
        return newHomePageResponse(
            request.name,
            slice.map { it.toSearch() },
            hasNext = from + PAGE < all.size,
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        ensureLoaded()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return channels.asSequence()
            .filter { it.name.lowercase().contains(q) }
            .take(100)
            .map { it.toSearch() }
            .toList()
    }

    override suspend fun load(url: String): LoadResponse {
        ensureLoaded()
        val ch = byUrl[url]
        val title = ch?.name ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "Live channel" }
        return newLiveStreamLoadResponse(title, url, url) {
            this.posterUrl = ch?.logo
            this.plot = ch?.groups?.joinToString(", ")?.let { "Live TV • $it" } ?: "Live TV"
            this.tags = ch?.groups
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!data.startsWith("http")) return false
        ensureLoaded()
        val ch = byUrl[data]
        val low = data.lowercase().substringBefore('?')
        val type = when {
            low.contains(".m3u8") -> ExtractorLinkType.M3U8
            low.contains(".mpd") -> ExtractorLinkType.DASH
            low.endsWith(".ts") || low.endsWith(".mp4") -> ExtractorLinkType.VIDEO
            else -> ExtractorLinkType.M3U8 // live channels are overwhelmingly HLS
        }
        callback(
            newExtractorLink(name, ch?.name ?: name, data, type) {
                this.referer = ""
                this.quality = com.lagradost.cloudstream3.utils.Qualities.Unknown.value
                this.headers = mapOf("User-Agent" to UA)
            }
        )
        return true
    }
}
