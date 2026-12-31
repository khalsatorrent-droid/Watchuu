package com.watchuu.dramamango

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * DramaMango (dramamango.com) - a static short-drama site with a tiny public JSON API.
 *
 *  - Listing pages (/new, /new/{n}, /trope/{slug}/{n}, /search?q=) are plain HTML; every card is
 *    an <article class="card" data-id="..."> with a /drama/{slug} link and /c/{id}.webp poster.
 *  - A drama page embeds window.__DB = {drama_id, total} and /api/eps/{drama_id} returns the
 *    mirrors: [{host, urls:[episode1, episode2, ...]}]. Each url is a plain public HLS playlist.
 *  - A handful of hosts are only served through the site's /px/ relay; those get rewritten the
 *    same way player.js does.
 */
class DramaMangoProvider : MainAPI() {
    override var mainUrl = "https://dramamango.com"
    override var name = "DramaMango"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "new" to "New Releases",
        "trope:romance" to "Romance",
        "trope:billionaire-ceo" to "Billionaire & CEO",
        "trope:revenge" to "Revenge",
        "trope:family-drama" to "Family Drama",
        "trope:heir-heiress" to "Heir & Heiress",
        "trope:cheating-betrayal" to "Cheating & Betrayal",
        "trope:hidden-identity" to "Hidden Identity",
        "trope:mafia-gangster" to "Mafia & Gangster",
        "trope:fantasy-magic" to "Fantasy & Magic",
        "trope:divorce-exes" to "Divorce & Exes",
    )

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Referer" to "$mainUrl/",
    )

    private fun abs(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> mainUrl + u
            else -> "$mainUrl/$u"
        }
    }

    private suspend fun getDoc(url: String): Document =
        Jsoup.parse(app.get(url, headers = headers(), timeout = 30L).text, url)

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (card in doc.select("article.card, .card[data-id]")) {
            val a = card.selectFirst("a[href*=/drama/]") ?: continue
            val href = abs(a.attr("href"))
            if (!seen.add(href)) continue
            val img = card.selectFirst("img")
            val title = card.selectFirst("h3.card-title")?.text()?.trim().orEmpty()
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
                .ifBlank { card.attr("data-title").trim() }
                .ifBlank { href.substringAfterLast("/").replace('-', ' ') }
            val poster = img?.let { it.attr("src").ifBlank { it.attr("data-src") } }?.trim().orEmpty()
            out.add(
                newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                    this.posterUrl = poster.takeIf { it.isNotBlank() }?.let { abs(it) }
                }
            )
        }
        return out
    }

    private fun hasNextPage(doc: Document, basePath: String, page: Int): Boolean {
        val next = "$basePath/${page + 1}"
        for (a in doc.select("a[href]")) {
            val h = a.attr("href").substringBefore("?").trimEnd('/')
            if (h == next || h == abs(next).trimEnd('/')) return true
        }
        return false
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val basePath = when {
            data == "new" -> "/new"
            data.startsWith("trope:") -> "/trope/${data.substringAfter("trope:")}"
            else -> "/new"
        }
        val path = if (page <= 1) basePath else "$basePath/$page"
        return try {
            val doc = getDoc(mainUrl + path)
            val items = parseCards(doc)
            val more = items.isNotEmpty() && hasNextPage(doc, basePath, page)
            newHomePageResponse(request.name, items, more)
        } catch (e: Throwable) {
            newHomePageResponse(request.name, emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        try {
            val items = parseCards(getDoc("$mainUrl/search?q=$enc"))
            if (items.isNotEmpty()) return items
        } catch (_: Throwable) {
        }
        // Fallback: the JSON suggestion endpoint used by the header search box.
        return try {
            val arr = JSONArray(app.get("$mainUrl/api/suggest?q=$enc", headers = headers(), timeout = 25L).text)
            val out = mutableListOf<SearchResponse>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val slug = o.optString("s").trim()
                if (slug.isEmpty()) continue
                val title = o.optString("t").trim().ifBlank { slug.replace('-', ' ') }
                val poster = o.optString("c").trim().takeIf { it.isNotBlank() }?.let { abs(it) }
                out.add(newTvSeriesSearchResponse(title, "$mainUrl/drama/$slug", TvType.AsianDrama) {
                    this.posterUrl = poster
                })
            }
            out
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private fun regexGroup(text: String, pattern: String): String? =
        Regex(pattern).find(text)?.groupValues?.getOrNull(1)

    override suspend fun load(url: String): LoadResponse {
        val target = abs(url)
        val html = app.get(target, headers = headers(), timeout = 30L).text
        val doc = Jsoup.parse(html, target)

        val ld = Regex("<script type=\"application/ld\\+json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.getOrNull(1)?.let { runCatching { JSONObject(it) }.getOrNull() }

        val player = doc.selectFirst("#player")
        val dramaId = regexGroup(html, "\"drama_id\"\\s*:\\s*(\\d+)")
            ?: player?.attr("data-id")?.takeIf { it.isNotBlank() }
            ?: ""
        val title = player?.attr("data-title")?.trim().orEmpty()
            .ifBlank { ld?.optString("name")?.trim().orEmpty() }
            .ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
            .ifBlank { target.substringAfterLast("/").replace('-', ' ') }
        val poster = ld?.optString("image")?.trim().orEmpty()
            .ifBlank { player?.attr("data-cover")?.trim().orEmpty() }
            .ifBlank { doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty() }
            .takeIf { it.isNotBlank() }?.let { abs(it) }
        val plot = ld?.optString("description")?.trim().orEmpty()
            .ifBlank { doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty() }
            .ifBlank { null }
        val tags = mutableListOf<String>()
        ld?.optJSONArray("genre")?.let { g ->
            for (i in 0 until g.length()) g.optString(i).trim().takeIf { it.isNotEmpty() }?.let { tags.add(it) }
        }

        var count = regexGroup(html, "\"total\"\\s*:\\s*(\\d+)")?.toIntOrNull()
            ?: player?.attr("data-total")?.toIntOrNull()
            ?: ld?.optInt("numberOfEpisodes", 0)?.takeIf { it > 0 }
            ?: 0

        val mirrors = mutableListOf<Pair<String, List<String>>>()
        if (dramaId.isNotBlank()) {
            try {
                val arr = JSONArray(app.get("$mainUrl/api/eps/$dramaId", headers = headers(), timeout = 30L).text)
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val urls = m.optJSONArray("urls") ?: continue
                    val list = mutableListOf<String>()
                    for (j in 0 until urls.length()) {
                        val u = urls.optString(j).trim()
                        if (u.isNotEmpty()) list.add(u)
                    }
                    if (list.isNotEmpty()) mirrors.add(m.optString("host").trim() to list)
                }
            } catch (_: Throwable) {
            }
        }
        val maxUrls = mirrors.maxOfOrNull { it.second.size } ?: 0
        if (maxUrls > count) count = maxUrls

        val episodes = (1..count).map { n ->
            val data = JSONObject().put("id", dramaId).put("ep", n).toString()
            newEpisode(data) {
                this.name = "Episode $n"
                this.season = 1
                this.episode = n
                this.posterUrl = poster
            }
        }

        return newTvSeriesLoadResponse(title, target, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags.distinct().take(12)
        }
    }

    private fun viaRelay(url: String): String {
        val u = url.trim()
        if (!u.startsWith("https://")) return u
        val host = u.removePrefix("https://").substringBefore("/")
        val relay = Regex("^video-v\\d+\\.mydramawave\\.com$").matches(host) ||
            host in setOf(
                "video.toonshort.com",
                "oss.sixthshort.com",
                "volcengine-forward.blinkdrama.life",
                "akamai-static.blinkdrama.life",
                "akamai-static.storyreel.life",
                "dirjqbe1kaah2.cloudfront.net",
            )
        return if (relay) "$mainUrl/px/" + u.removePrefix("https://") else u
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { cb ->
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@process false
        val id = obj.optString("id").trim()
        val ep = obj.optInt("ep", 1).coerceAtLeast(1)
        if (id.isEmpty()) return@process false
        val arr = JSONArray(app.get("$mainUrl/api/eps/$id", headers = headers(), timeout = 30L).text)
        var emitted = 0
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val urls = m.optJSONArray("urls") ?: continue
            if (ep > urls.length()) continue
            val raw = urls.optString(ep - 1).trim()
            if (raw.isEmpty()) continue
            val url = viaRelay(raw)
            val host = m.optString("host").trim().ifBlank { raw.substringAfter("://").substringBefore("/") }
            val type = if (url.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            cb.invoke(
                newExtractorLink(name, "$name ${host.ifBlank { "HLS" }}", url, type) {
                    this.quality = Qualities.Unknown.value
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")
                }
            )
            emitted++
        }
        emitted > 0
    }
}
