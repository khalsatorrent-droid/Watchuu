package com.watchuu.megahd

import android.os.Build
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * MegaBox HD - the original app's catalogue.
 *
 * Its API is a single query-string endpoint on the server recovered from the APK:
 *
 *   GET {base}?select=main&type=movie|tvshow&page=&total=&sort=&filter=   + auth
 *   GET {base}?select=detail&id={catalogId}                              + auth
 *   GET {base}?select=stream&id={filmId}&cataid={catalogId}              + auth
 *   GET {base}?select=search&q=&page=&total=                             + auth
 *   GET {base}?select=config                                           + auth
 *
 *   auth = os=android&version=1.0.2&versioncode=102&extra_1={MD5(package).upper}
 *          &deviceid=..&extra_3=..&extra_4=..&extra_5=..
 *          &token={MD5(epoch)}&time={epoch}&devicename=..
 *
 * Responses are AES/ECB/PKCS5 base64 (key A of MegaHDCrypto) and carry:
 *   main   : totalrecord, numpage, categories[{catalog_id, catalog_name, catalog_icon}], content[]
 *   detail : content[0]{year, imdb, status, genres, descrip, ...}, listvideos[{film_id, film_name}]
 *   stream : videos[0].film_link  (a hoster page or a direct m3u8/mp4, key B)
 *
 * The original domain is parked now, so the base address is editable in the settings.
 */
class MegaHDProvider : MainAPI() {
    override var mainUrl = MegaHDSettings.DEFAULT_BASE_URL
    override var name = "MegaHD"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val cf by lazy { CloudflareKiller() }

    override val mainPage = mainPageOf(
        "movie" to "Movies",
        "tvshow" to "TV Shows",
    )

    private fun dbg(message: String) = MegaHDSettings.log(message)

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }.joinToString(" ").replace(" ", "-")

    private fun auth(): String {
        val time = (System.currentTimeMillis() / 1000).toString()
        return buildList {
            add("os=android")
            add("version=1.0.2")
            add("versioncode=102")
            add("extra_1=${MegaHDCrypto.extra1}")
            add("deviceid=${Integer.toHexString(Build.FINGERPRINT.hashCode())}")
            add("extra_3=${URLEncoder.encode(Build.DEVICE, "UTF-8")}")
            add("extra_4=${URLEncoder.encode(Locale.getDefault().country, "UTF-8")}")
            add("extra_5=${URLEncoder.encode(Locale.getDefault().country, "UTF-8")}")
            add("token=${MegaHDCrypto.token(time)}")
            add("time=$time")
            add("devicename=${URLEncoder.encode(deviceName(), "UTF-8")}")
        }.joinToString("&")
    }

    private suspend fun apiGet(query: String): JSONObject? {
        val base = MegaHDSettings.baseUrl
        val url = base + "?" + query.trimStart('?', '&') + "&" + auth()
        dbg("GET $url")
        val text = try {
            val res = app.get(
                url,
                headers = mapOf("User-Agent" to UA),
                interceptor = if (MegaHDSettings.useCloudflare) cf else null,
                timeout = 30L,
            )
            dbg("  -> HTTP ${res.code}, ${res.text.length} chars")
            res.text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            dbg("  -> failed: ${e.message}")
            MegaHDSettings.lastLinkReport = "Request failed: ${e.message}"
            return null
        }
        val json = runCatching { JSONObject(text) }.getOrNull()
        if (json != null) return json
        val decrypted = MegaHDCrypto.decrypt(text, MegaHDCrypto.keyA)
            ?: MegaHDCrypto.decrypt(text, MegaHDCrypto.keyB)
        if (decrypted == null) {
            dbg("  -> response is neither JSON nor AES")
            return null
        }
        dbg("  -> decrypted ${decrypted.length} chars")
        return runCatching { JSONObject(decrypted) }.getOrNull()
    }

    private fun firstArray(root: JSONObject, names: List<String>): JSONArray? {
        for (n in names) {
            val a = root.optJSONArray(n)
            if (a != null && a.length() > 0) return a
        }
        return null
    }

    private fun str(o: JSONObject, names: List<String>): String {
        for (n in names) {
            val v = o.optString(n).trim()
            if (v.isNotEmpty() && v != "null") return v
        }
        return ""
    }

    private fun itemOf(o: JSONObject): SearchResponse? {
        val id = str(o, listOf("catalog_id", "film_id", "cate_id", "id", "category_id"))
        val title = str(o, listOf("catalog_name", "film_name", "name", "title"))
        if (id.isEmpty() || title.isEmpty()) return null
        val image = str(o, listOf("catalog_icon", "film_image", "image", "poster", "thumb", "icon"))
        return newMovieSearchResponse(title, "$mainUrl/detail/$id", TvType.Movie) {
            this.posterUrl = image.takeIf { it.startsWith("http") }
        }
    }

    private fun itemsOf(root: JSONObject): List<SearchResponse> {
        val arr = firstArray(root, listOf("content", "listvideos", "videos", "data", "result", "categories"))
            ?: return emptyList()
        val out = ArrayList<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            itemOf(o)?.let { out.add(it) }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val root = apiGet("select=main&type=${request.data}&page=$page&total=&sort=&filter=")
        val items = root?.let { itemsOf(it) } ?: emptyList()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        return apiGet("select=search&q=$q&page=1&total=")?.let { itemsOf(it) } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfter("/detail/", "").substringBefore('?').trim('/')
        if (id.isBlank()) return null
        val root = apiGet("select=detail&id=$id") ?: return null
        val content = root.optJSONArray("content")?.optJSONObject(0)
        val title = content?.let { str(it, listOf("name", "title", "film_name")) }?.ifBlank { "MegaHD $id" } ?: "MegaHD $id"
        val plot = content?.let { str(it, listOf("descrip", "description", "plot")) }?.ifBlank { null }
        val year = content?.let { str(it, listOf("year")) }?.take(4)?.toIntOrNull()
        val image = content?.let { str(it, listOf("image", "poster", "thumb", "film_image")) }
            ?.takeIf { it.startsWith("http") }
        val tags = ArrayList<String>()
        content?.let { str(it, listOf("genres")) }?.split(',', '/')
            ?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach { tags.add(it) }

        val episodes = ArrayList<Episode>()
        val videos = root.optJSONArray("listvideos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val filmId = str(v, listOf("film_id", "id"))
                if (filmId.isEmpty()) continue
                val payload = JSONObject().put("id", filmId).put("cataid", id).toString()
                episodes.add(
                    newEpisode(payload) {
                        this.name = str(v, listOf("film_name", "name", "title"))
                            .ifBlank { "Video ${i + 1}" }
                        this.season = 1
                        this.episode = i + 1
                        this.posterUrl = image
                    }
                )
            }
        }

        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, JSONObject().put("id", id).put("cataid", id).toString()) {
                this.posterUrl = image
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = image
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val id = o.optString("id")
        val cataid = o.optString("cataid")
        if (id.isBlank()) return false
        val root = apiGet("select=stream&id=$id&cataid=$cataid") ?: return false
        val video = root.optJSONArray("videos")?.optJSONObject(0)
            ?: root.optJSONArray("content")?.optJSONObject(0)
            ?: root.optJSONArray("data")?.optJSONObject(0)
        val raw = video?.let { str(it, listOf("film_link", "link", "url", "embed")) }.orEmpty()
        if (raw.isEmpty()) {
            MegaHDSettings.lastLinkReport = "The stream response had no film_link."
            return false
        }
        val link = if (raw.startsWith("http")) raw else MegaHDCrypto.decrypt(raw, MegaHDCrypto.keyB) ?: raw
        dbg("stream link: ${link.take(160)}")
        MegaHDSettings.lastLinkReport = "Stream: ${link.take(200)}"
        if (link.startsWith("http") && (link.contains(".m3u8") || link.contains(".mp4"))) {
            val hls = link.contains(".m3u8")
            callback.invoke(
                newExtractorLink(name, "$name Stream", link, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.Unknown.value
                    this.referer = MegaHDSettings.baseUrl
                }
            )
            return true
        }
        if (link.startsWith("http")) {
            loadExtractor(link, MegaHDSettings.baseUrl, subtitleCallback, callback)
            return true
        }
        return false
    }

    companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
