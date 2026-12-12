package com.watchuu.javct

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URLEncoder

/**
 * The F4 server. f4scdn.com/e/<id> redirects to the f4stream player page, whose root element carries
 * data-api="/api/play/<id>". That endpoint answers {url, src}: src is the playlist.m3u8 on a proxy
 * (url is a signed redirect to the same). The proxy only accepts the player page's own Origin.
 */
open class FalconExtractor : ExtractorApi() {
    override var name = "F4"
    override var mainUrl = "https://f4scdn.com"
    override val requiresReferer = true

    private fun origin(u: String) = Regex("^(https?://[^/]+)").find(u)?.groupValues?.get(1) ?: mainUrl

    private fun absolute(u: String, base: String): String = when {
        u.startsWith("http") -> u
        u.startsWith("//") -> "https:$u"
        u.startsWith("/") -> origin(base) + u
        else -> base.substringBeforeLast('/') + "/" + u
    }

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val ref = referer ?: "https://javct.net/"
        var page = runCatching { app.get(url, referer = ref) }.getOrNull()
        var api = page?.let { findApi(it.text) }
        if (api == null) {
            page = runCatching { app.get(url, referer = ref, interceptor = CloudflareKiller()) }.getOrNull()
            api = page?.let { findApi(it.text) }
        }
        if (page == null || api == null) return null
        val embed = page.url
        val site = origin(embed)
        val apiUrl = absolute(api, embed).let {
            it + (if (it.contains("?")) "&" else "?") + "ab=0&sb=1&r=" + URLEncoder.encode(ref, "UTF-8")
        }
        val text = app.get(apiUrl, headers = mapOf("Accept" to "application/json"), referer = embed).text
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val src = json.optString("src").ifBlank { json.optString("url") }.takeIf { it.isNotBlank() } ?: return null
        val stream = absolute(src.replace("\\/", "/"), embed)
        val headers = mapOf("Origin" to site, "Referer" to "$site/")

        if (json.optString("type") == "file" || stream.substringBefore("?").endsWith(".mp4")) {
            return listOf(
                newExtractorLink(name, name, stream, ExtractorLinkType.VIDEO) {
                    this.referer = "$site/"
                    this.quality = Qualities.Unknown.value
                    this.headers = headers
                }
            )
        }
        // label each rendition by what its playlist states; fall back to one link
        val variants = runCatching {
            M3u8Helper.generateM3u8(name, stream, "$site/", headers = headers)
        }.getOrDefault(emptyList())
        if (variants.isNotEmpty()) return variants
        return listOf(
            newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                this.referer = "$site/"
                this.quality = Qualities.Unknown.value
                this.headers = headers
            }
        )
    }

    private fun findApi(html: String): String? =
        Regex("""data-api\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)?.replace("&amp;", "&")
}

class F4Cdn : FalconExtractor() {
    override var mainUrl = "https://f4scdn.com"
}

class F4Stream : FalconExtractor() {
    override var mainUrl = "https://f4stream.com"
}

class F4SPlay : FalconExtractor() {
    override var mainUrl = "https://f4splay.vip"
}
