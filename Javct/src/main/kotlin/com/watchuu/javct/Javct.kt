package com.watchuu.javct

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class Javct : MainAPI() {
    override var mainUrl = "https://javct.net"
    override var name = "Javct"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)
    override val vpnStatus = VPNStatus.MightBeNeeded

    // the site sits behind Cloudflare; plain OkHttp gets a bot challenge
    private val cf by lazy { CloudflareKiller() }

    // "<category>|<sort>"; the category slugs carry a suffix on the site and are resolved on first use
    override val mainPage = mainPageOf(
        "censored|new-releases" to "Censored - latest",
        "uncensored|new-releases" to "Uncensored - latest",
        "amateur|new-releases" to "Amateur - latest",
        "subtitle|new-releases" to "Subtitled - latest",
        "censored|most-viewed" to "Censored - most viewed",
        "uncensored|most-viewed" to "Uncensored - most viewed",
        "amateur|most-viewed" to "Amateur - most viewed",
        "subtitle|most-viewed" to "Subtitled - most viewed",
    )

    private val canonical = ConcurrentHashMap<String, String>(
        mapOf(
            "censored" to "$mainUrl/censored-z3jicb2p/",
            "uncensored" to "$mainUrl/uncensored-y67pfu7w/",
            "amateur" to "$mainUrl/amateur-7wcuqoax/",
        )
    )

    private suspend fun page(url: String, referer: String? = null) =
        app.get(url, interceptor = cf, referer = referer ?: "$mainUrl/")

    private suspend fun base(category: String): String {
        canonical[category]?.let { return it }
        // /subtitle and friends redirect to the slugged address; the redirect target is the base for paging
        val res = page("$mainUrl/$category")
        val final = res.url.substringBefore("?").trimEnd('/') + "/"
        canonical[category] = final
        return final
    }

    /** More pages exist when the site offers a "Next" link or a numbered page above the current one. */
    private fun org.jsoup.nodes.Document.hasNext(current: Int, cards: Int): Boolean {
        if (cards == 0) return false
        val links = select("ul.pagination a")
        if (links.any { it.text().contains("Next", true) }) return true
        val highest = links.mapNotNull { Regex("""pg-(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull()
        return highest != null && highest > current
    }

    // how this site writes a page address for a row, learned from the pagination links of its first page
    private val pageTemplates = ConcurrentHashMap<String, String>()

    private fun org.jsoup.nodes.Document.learnTemplate(key: String) {
        val href = select("ul.pagination a[href*=pg-2]").firstOrNull()?.absUrl("href")?.takeIf { it.isNotBlank() } ?: return
        pageTemplates[key] = href.replace(Regex("""pg-2(?!\d)"""), "pg-{N}")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (category, sort) = request.data.split("|").let { it[0] to it.getOrElse(1) { "new-releases" } }
        val root = base(category)
        val first = "$root?sort=$sort"
        var doc: org.jsoup.nodes.Document
        if (page <= 1) {
            doc = page(first).document
            doc.learnTemplate(request.data)
        } else {
            var template = pageTemplates[request.data]
            if (template == null) { // the first page of this row was never opened here: read its pagination
                page(first).document.learnTemplate(request.data)
                template = pageTemplates[request.data]
            }
            val candidates = listOfNotNull(template?.replace("pg-{N}", "pg-$page"), "${root}pg-$page?sort=$sort", "${root}pg-$page").distinct()
            doc = org.jsoup.nodes.Document("")
            for (url in candidates) {
                doc = page(url).document
                if (doc.select("div.card").isNotEmpty()) break
            }
        }
        val items = doc.toCards()
        return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = true), hasNext = doc.hasNext(page, items.size))
    }

    private fun org.jsoup.nodes.Document.toCards(): List<SearchResponse> =
        select("div.card").mapNotNull { it.toCard() }.distinctBy { it.url }

    private fun Element.toCard(): SearchResponse? {
        val href = selectFirst("a.card__play[href], h3.card__title a[href], a[href*='/v/']")?.attr("href")
            ?.let { fixUrlNull(it) } ?: return null
        if (!href.contains("/v/")) return null
        val img = selectFirst("img")
        val title = selectFirst("h3.card__title a")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val code = selectFirst("span.card__category a")?.text()?.trim()
        val poster = img?.attr("data-src")?.takeIf { it.isNotBlank() } ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        val shown = if (!code.isNullOrBlank() && !title.contains(code, true)) "$code $title" else title
        return newMovieSearchResponse(shown, href, TvType.NSFW) { this.posterUrl = fixUrlNull(poster) }
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1)?.items ?: emptyList()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val doc = page("$mainUrl/search/$q" + if (page > 1) "/pg-$page" else "").document
        val items = doc.toCards()
        return newSearchResponseList(items, doc.hasNext(page, items.size))
    }

    private class Session(val filmId: String, var pt: String, var pk: String, val servers: List<Pair<String, String>>, val token: String, val socket: String)

    private fun org.jsoup.nodes.Document.session(html: String): Session? {
        val filmId = Regex("""filmId\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)
            ?: select("button.switch-source").firstOrNull()?.attr("data-source")
            ?: return null
        val pt = Regex("""__pt\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1) ?: ""
        val pk = Regex("""__pk\s*=\s*["']([^"']*)["']""").find(html)?.groupValues?.get(1) ?: ""
        val servers = select("button.switch-source").mapNotNull { b ->
            val id = b.attr("data-id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            id to b.text().trim().ifBlank { "Server" }
        }.sortedBy { it.first.startsWith("-") } // the VIP server goes last
        val token = selectFirst("meta[name=_token]")?.attr("value") ?: ""
        val socket = selectFirst("meta[name=_socket]")?.attr("value") ?: ""
        return Session(filmId, pt, pk, servers, token, socket)
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = page(url).document
        val title = doc.selectFirst("h1.section__title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() ?: "Javct"
        val poster = fixUrlNull(
            doc.selectFirst("div.card__cover img")?.let { it.attr("src").ifBlank { it.attr("data-src") } }
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        )
        var year: Int? = null
        var duration: Int? = null
        val tags = ArrayList<String>()
        val actors = ArrayList<Actor>()
        val extra = ArrayList<String>()
        for (li in doc.select("ul.card__meta li")) {
            val label = li.selectFirst("span")?.text()?.trim()?.trimEnd(':') ?: continue
            val values = li.select("a").map { it.text().trim() }.filter { it.isNotBlank() }
            val text = li.text().removePrefix(li.selectFirst("span")?.text() ?: "").trim()
            when {
                label.startsWith("Model") -> values.forEach { actors.add(Actor(it)) }
                label.startsWith("Categories") -> tags.addAll(values)
                label.startsWith("Release") -> year = Regex("""(19|20)\d{2}""").find(text)?.value?.toIntOrNull()
                label.startsWith("Running") -> duration = Regex("""\d+""").find(text)?.value?.toIntOrNull()
                label.startsWith("Views") -> {}
                values.isNotEmpty() -> extra.add("$label: ${values.joinToString(", ")}")
            }
        }
        val plot = listOfNotNull(
            doc.selectFirst("div.card__description")?.text()?.trim()?.takeIf { it.isNotBlank() },
            extra.joinToString("\n").takeIf { it.isNotBlank() },
        ).joinToString("\n\n").ifBlank { null }
        val recommendations = doc.select("div.card").mapNotNull { it.toCard() }.filter { it.url != url }.distinctBy { it.url }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
            this.recommendations = recommendations
            this.actors = actors.map { ActorData(it) }
        }
    }

    private fun xor(encoded: String, key: String): String {
        val bytes = android.util.Base64.decode(encoded.trim(), android.util.Base64.DEFAULT)
        if (key.isEmpty()) return String(bytes, Charsets.ISO_8859_1)
        val k = key.toByteArray(Charsets.ISO_8859_1)
        val out = ByteArray(bytes.size) { (bytes[it].toInt() xor k[it % k.size].toInt()).toByte() }
        return String(out, Charsets.UTF_8)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // the page token is single use, so a fresh page is fetched for every play
        val html = page(data).text
        val doc = Jsoup.parse(html, data)
        val s = doc.session(html) ?: return false
        val auth = "Basic " + android.util.Base64.encodeToString("${s.token}:${s.socket}".toByteArray(), android.util.Base64.NO_WRAP)
        var found = false

        val servers = s.servers.ifEmpty { listOf("0" to "Default") }
        for ((episode, label) in servers) {
            val player = runCatching {
                val res = app.post(
                    "$mainUrl/ajax/player",
                    data = mapOf("episode" to episode, "filmId" to s.filmId, "pt" to s.pt),
                    headers = mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Authorization" to auth,
                        "Origin" to mainUrl,
                        "Accept" to "*/*",
                    ),
                    referer = data,
                    interceptor = cf,
                ).text
                val json = JSONObject(res)
                val key = s.pk // the answer is encrypted with the key held before the new one arrives
                json.optString("next_pt").takeIf { it.isNotBlank() }?.let { s.pt = it }
                json.optString("next_pk").takeIf { it.isNotBlank() }?.let { s.pk = it }
                val enc = json.optString("player_enc")
                if (json.optString("error").isNotBlank() || enc.isBlank()) null else xor(enc, key)
            }.getOrNull() ?: continue

            val frame = Jsoup.parse(player)
            val sources = frame.select("iframe[src], source[src], video[src]").map { it.attr("src") }.filter { it.isNotBlank() }
                .ifEmpty { Regex("""https?:[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*""").findAll(player).map { it.value }.toList() }
            for (raw in sources) {
                val src = if (raw.startsWith("//")) "https:$raw" else raw
                runCatching {
                    if (src.contains(".m3u8")) {
                        found = true
                        callback(newExtractorLink(label, label, src, ExtractorLinkType.M3U8) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                        })
                    } else {
                        // "found" is set by the links that really arrive, not by loadExtractor's answer
                        loadExtractor(src, "$mainUrl/", subtitleCallback) { link -> found = true; callback(link) }
                    }
                }
            }
        }
        return found
    }
}
