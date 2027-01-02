package com.watchuu.animotv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLEncoder

class AnimoTVProvider : MainAPI() {
    override var mainUrl = "https://animotv.to"
    override var name = "AnimoTV"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.OVA)

    override val mainPage = mainPageOf(
        "/anime/?status=&type=&order=update" to "Latest Update",
        "/anime/?status=&type=&order=popular" to "Popular",
        "/anime/?status=ongoing&type=&order=update" to "Ongoing",
        "/anime/?status=completed&type=&order=update" to "Completed",
    )

    companion object {
        const val TAG = "AnimoTV"
        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }

    private val headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/")

    private val CARD_RE = Regex(
        """<article[^>]*class="[^"]*\bbs\b[^"]*"[^>]*>.*?<a\s+[^>]*class="[^"]*\btip\b[^"]*"\s+href="([^"]+)"[^>]*title="([^"]+)".*?<img[^>]+src="([^"]+)".*?</article>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1)
            "$mainUrl/anime/page/$page/${request.data.substringAfter("/anime/")}"
        else
            "$mainUrl${request.data}"
        val html = app.get(url, headers = headers, timeout = 20L).text
        val items = parseCards(html)
        val hasNext = html.contains("class=\"next page-numbers\"") || html.contains("class='next page-numbers'")
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val html = app.get("$mainUrl/?s=$enc", headers = headers, timeout = 20L).text
        return parseCards(html)
    }

    private fun parseCards(html: String): List<SearchResponse> {
        return CARD_RE.findAll(html).mapNotNull { m ->
            val href = m.groupValues[1]
            val title = m.groupValues[2]
            val poster = m.groupValues[3].substringBefore("?")
            if (href.contains("/anime/")) {
                newAnimeSearchResponse(title, href, TvType.Anime) {
                    posterUrl = poster
                }
            } else null
        }.toList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = app.get(url, headers = headers, timeout = 20L).text
        val title = Regex("""<h1[^>]*class="entry-title"[^>]*>([^<]+)""").find(html)?.groupValues?.get(1)?.trim()
            ?: return null
        val altTitle = Regex("""<span[^>]*class="alter"[^>]*>([^<]+)""").find(html)?.groupValues?.get(1)?.trim()
        val poster = Regex("""<div[^>]*class="thumb"[^>]*>.*?<img[^>]+src="([^"]+)"[^>]*class="[^"]*ts-post-image""",
            RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.substringBefore("?")
        val banner = Regex("""<div[^>]*class="bigcover"[^>]*>.*?<img[^>]+src="([^"]+)"""",
            RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
        val synopsis = Regex("""<div[^>]*class="ts-syn-full"[^>]*>(.*?)</div>""",
            RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim()
        val genres = Regex("""<div[^>]*class="genxed"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)?.let {
                Regex("""<a[^>]*>([^<]+)""").findAll(it).map { m -> m.groupValues[1].trim() }.toList()
            }
        val year = Regex("""Released:.*?(\d{4})""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)?.toIntOrNull()
        val status = when {
            html.contains("is-ongoing") -> ShowStatus.Ongoing
            html.contains("is-completed") -> ShowStatus.Completed
            else -> null
        }

        val aapEps = Regex("""window\.AAP_EPS\s*=\s*(\{.*?\})\s*;""").find(html)?.groupValues?.get(1)
        val epMeta = runCatching { JSONObject(aapEps ?: "{}") }.getOrNull()

        val episodes = Regex("""<li>\s*<a[^>]+href="([^"]+)"[^>]*>.*?<div[^>]*class="[^"]*epl-num[^"]*"[^>]*>([^<]+).*?<div[^>]*class="[^"]*epl-title[^"]*"[^>]*>([^<]*)""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).findAll(html).mapNotNull { m ->
            val epUrl = m.groupValues[1]
            val num = m.groupValues[2].trim().toIntOrNull() ?: return@mapNotNull null
            val epName = m.groupValues[3].trim().ifBlank { null }
            val meta = epMeta?.optJSONObject(num.toString())
            newEpisode(epUrl) {
                name = meta?.optString("t")?.ifBlank { null } ?: epName ?: "Episode $num"
                episode = num
                posterUrl = meta?.optString("i")?.ifBlank { null }
            }
        }.toList().reversed()

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            engName = title
            japName = altTitle
            posterUrl = poster
            backgroundPosterUrl = banner
            plot = synopsis
            this.year = year
            this.showStatus = status
            tags = genres
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback, ahead = !isCasting, probe = false) { cb ->
            AnimoTVSources.extract(data, subtitleCallback, cb, headers)
        }
}
