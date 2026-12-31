package com.watchuu.apexmovies

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * vidsrc.sh. Its player page carries a token for the stream list; the list is decrypted by a small
 * WebAssembly module that changes every 5 minutes, and each stream host gives out its own token.
 * That token goes on every request, and each video piece has a picture in front that is cut off.
 */
object VidSrc {
    private const val TAG = "ApexMovies"
    private const val SITE = "https://vidsrc.sh"
    const val REFERER = "https://stellarconductornexus.com/"
    const val DATA_PREFIX = "vidsrc-token:"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private val PIECE = Regex("/staticp/([0-9a-f]{7})[0-9a-f]{25}/[0-9a-f]{32}/[A-Za-z0-9_-]{22}-([0-9a-f]{1,10})\\.jpg")
    private val VARIANT = Regex("#EXT-X-STREAM-INF:[^\\n]*?RESOLUTION=(\\d+)x(\\d+)[^\\n]*\\n([^#\\s]+)")
    private val BASE64 = Regex("[A-Za-z0-9+/=]+")

    @Volatile var context: Context? = null

    /** Tokens are tied to the address they were asked from, so everything here goes out over IPv4. */
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                Dns.SYSTEM.lookup(hostname).let { all -> all.filter { it is Inet4Address }.ifEmpty { all } }
        })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    class Stream(val url: String, val width: Int, val height: Int, val token: String)

    private suspend fun bytes(url: String, referer: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", UA).header("Referer", referer).header("Accept", "*/*").build()
        client.newCall(request).execute().use {
            if (!it.isSuccessful) throw IllegalStateException("${request.url.host} HTTP ${it.code}")
            it.body.bytes()
        }
    }

    private suspend fun text(url: String, referer: String) = String(bytes(url, referer))

    private fun config(html: String, name: String): JSONObject {
        val start = "window.$name = "
        val at = html.indexOf("$start{")
        if (at < 0) throw IllegalStateException("no $name on the player page")
        return JSONTokener(html.substring(at + start.length)).nextValue() as JSONObject
    }

    suspend fun streams(t: Target): List<Stream> {
        val query = "type=${t.type}&id=${t.tmdbId}" + if (t.isMovie) "" else "&season=${t.season}&episode=${t.episode}"
        val landing = JSONObject(text("$SITE/vs_src.php?$query&autoplay=0", "$SITE/embed/${t.coords}")).getString("src").toHttpUrl()
        val player = landing.resolve(config(text(landing.toString(), "$SITE/"), "CFG").getString("playerUrl"))
            ?: throw IllegalStateException("no player address")
        val page = config(text(player.toString(), landing.toString()), "CONFIG")
        val meta = page.getString("metaApi")
        val token = page.optString("apiToken").ifBlank { throw IllegalStateException("the player asked for a check") }
        val host = JSONObject(text(meta, REFERER)).optJSONObject("data")?.optString("stream_urls_api_host").orEmpty()
        val api = "$meta&stream_urls".toHttpUrl().newBuilder().apply { if (host.isNotBlank()) host(host) }
            .addQueryParameter("api_token", token).build()
        val answer = JSONObject(text(api.toString(), REFERER))
        val urls = when (val list = answer.getJSONObject("data").opt("stream_urls")) {
            is JSONArray -> (0 until list.length()).map { list.getString(it) }
            is String -> decrypt(answer.getJSONObject("vs"), list).split('\n').filter { it.startsWith("http") }
            else -> emptyList()
        }
        val hostToken = answer.optString("gen_token").ifBlank { token }
        return coroutineScope {
            urls.map { url ->
                async {
                    try {
                        stream(url, hostToken)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "vidsrc stream: ${e.message}")
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun stream(url: String, apiToken: String): Stream {
        val base = url.toHttpUrl()
        val token = text("${base.scheme}://${base.host}/generate.php?api_token=${URLEncoder.encode(apiToken, "UTF-8")}", REFERER).trim()
        val master = text(base.newBuilder().setQueryParameter("token", token).build().toString(), REFERER)
        if (!master.startsWith("#EXTM3U")) throw IllegalStateException("not a playlist")
        val best = VARIANT.findAll(master).maxByOrNull { it.groupValues[1].toInt() } ?: return Stream(url, 0, 0, token)
        val (width, height, uri) = best.destructured
        return Stream(base.resolve(uri).toString(), width.toInt(), height.toInt(), token)
    }

    private suspend fun decrypt(vs: JSONObject, encrypted: String): String {
        val wasm = vs.optString("wasm").ifBlank { Base64.encodeToString(bytes(vs.getString("wasm_url"), REFERER), Base64.NO_WRAP) }
        return withTimeoutOrNull(8_000L) { runModule(wasm, encrypted) } ?: throw IllegalStateException("the stream list was not decrypted")
    }

    private class Bridge(private val done: CompletableDeferred<String?>) {
        @JavascriptInterface
        fun result(text: String?) {
            done.complete(text)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runModule(wasm: String, encrypted: String): String? = withContext(Dispatchers.Main) {
        // both end up inside a script
        if (!BASE64.matches(wasm) || !BASE64.matches(encrypted)) return@withContext null
        val done = CompletableDeferred<String?>()
        val web = WebView(context ?: return@withContext null)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.blockNetworkLoads = true
            web.addJavascriptInterface(Bridge(done), "bridge")
            web.loadDataWithBaseURL(
                null,
                """<script>(async()=>{try{const b=s=>Uint8Array.from(atob(s),c=>c.charCodeAt(0)),e=b("$encrypted"),
                x=(await WebAssembly.instantiate(b("$wasm"),{})).instance.exports,p=x.alloc(e.length);
                new Uint8Array(x.memory.buffer,p,e.length).set(e);const n=x.decrypt(p,e.length);
                bridge.result(new TextDecoder().decode(new Uint8Array(x.memory.buffer,p+12,n)))}catch(_){bridge.result(null)}})()</script>""",
                "text/html", "utf-8", null,
            )
            done.await()
        } finally {
            web.destroy()
        }
    }

    // ---------------------------------------------------------------- playback

    fun interceptor(link: ExtractorLink): Interceptor? {
        val token = link.extractorData?.takeIf { it.startsWith(DATA_PREFIX) }?.removePrefix(DATA_PREFIX) ?: return null
        val host = link.url.toHttpUrl().host
        return Interceptor { chain ->
            val request = chain.request()
            if (request.url.host != host) return@Interceptor chain.proceed(request)
            val signed = request.newBuilder().url(request.url.newBuilder().setQueryParameter("token", token).build()).build()
            withoutPicture(client.newCall(signed).execute())
        }
    }

    private fun withoutPicture(response: Response): Response {
        val body = response.body
        val piece = PIECE.find(response.request.url.encodedPath) ?: return response
        val picture = piece.groupValues[2].toLong(16) - piece.groupValues[1].toLong(16)
        if (response.code != 200 || picture <= 0) return response
        val length = body.contentLength()
        val source = body.source()
        source.skip(picture)
        return response.newBuilder().removeHeader("Content-Length")
            .body(source.asResponseBody(null, if (length > picture) length - picture else -1L)).build()
    }
}
