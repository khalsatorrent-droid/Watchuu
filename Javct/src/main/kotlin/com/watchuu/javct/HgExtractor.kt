package com.watchuu.javct

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject

/**
 * The jwplayer embeds javct uses (f4scdn.com, ryderjet.com, trailerhg.xyz). The page carries a packed
 * script that holds `var links={"hls2":"...","hls3":"...","hls4":"..."}`; the player plays hls4, then
 * hls3, then hls2, so every one that is present is offered in that order.
 */
open class HgExtractor : ExtractorApi() {
    override var name = "Javct"
    override var mainUrl = "https://f4scdn.com"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val origin = Regex("^(https?://[^/]+)").find(url)?.groupValues?.get(1) ?: mainUrl
        val html = app.get(url, referer = referer ?: "https://javct.net/").text
        val script = if (html.contains("eval(function(p,a,c,k,e")) runCatching { getAndUnpack(html) }.getOrNull() else null
        val body = script ?: html
        val raw = Regex("""var\s+links\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
        val out = ArrayList<ExtractorLink>()
        val headers = mapOf("Origin" to origin, "Referer" to "$origin/")
        if (raw != null) {
            val json = runCatching { JSONObject(raw.replace("\\/", "/")) }.getOrNull()
            if (json != null) {
                for (key in listOf("hls4", "hls3", "hls2")) {
                    var link = json.optString(key).takeIf { it.isNotBlank() } ?: continue
                    if (link.startsWith("//")) link = "https:$link" else if (link.startsWith("/")) link = origin + link
                    out.add(
                        newExtractorLink(name, "$name ${key.uppercase()}", link, ExtractorLinkType.M3U8) {
                            this.referer = "$origin/"
                            this.quality = Qualities.Unknown.value
                            this.headers = headers
                        }
                    )
                }
            }
        }
        if (out.isEmpty()) {
            // some pages put the playlist straight into the player setup
            Regex("""["'](https?:[^"']+?\.(?:m3u8|txt)[^"']*)["']""").findAll(body).map { it.groupValues[1].replace("\\/", "/") }
                .distinct().forEach { link ->
                    out.add(
                        newExtractorLink(name, name, link, ExtractorLinkType.M3U8) {
                            this.referer = "$origin/"
                            this.quality = Qualities.Unknown.value
                            this.headers = headers
                        }
                    )
                }
        }
        return out
    }
}

class F4Cdn : HgExtractor() {
    override var name = "F4"
    override var mainUrl = "https://f4scdn.com"
}

class RyderJet : HgExtractor() {
    override var name = "RyderJet"
    override var mainUrl = "https://ryderjet.com"
}

class TrailerHg : HgExtractor() {
    override var name = "Trailer"
    override var mainUrl = "https://trailerhg.xyz"
}
