package com.watchuu.atlantic

import android.util.Log
import com.lagradost.cloudstream3.app
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/**
 * Atlantic's video server is quick over many connections but a single one often crawls or stops, and a
 * player loads one piece at a time. This serves the playlists on the phone itself and fetches the pieces
 * ahead over several connections, starting another where one has stalled. It also gives each quality a
 * playlist of its own that keeps the separate sound.
 */
object AtlanticStream {
    private const val TAG = "Atlantic"
    private const val AHEAD_VIDEO = 5
    private const val AHEAD_SOUND = 3

    class Quality(val height: Int, val link: String)

    private class Media(val url: String, val headers: Map<String, String>, val sound: Boolean) {
        @Volatile var pieces: List<String> = emptyList()
    }

    private class Refused(val code: Int) : IOException("HTTP $code")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicInteger(1)
    private val masters = ConcurrentHashMap<Int, String>()
    private val medias = ConcurrentHashMap<Int, Media>()
    private val loading = HashMap<Pair<Int, Int>, Deferred<ByteArray>>()

    private val client: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1)) // HTTP/2 would put everything on one connection again
            .dispatcher(Dispatcher().apply { maxRequests = 32; maxRequestsPerHost = 16 })
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    // -------------------------------------------------------------- playlists

    private val SIZE = Regex("RESOLUTION=(\\d+)x(\\d+)")
    private val ADDRESS = Regex("URI=\"([^\"]+)\"")

    /** One local playlist for each quality in the playlist [text] found at [base]; empty when it lists none. */
    fun qualities(text: String, base: String, headers: Map<String, String>): List<Quality> {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.none { it.startsWith("#EXT-X-STREAM-INF") }) return emptyList()
        val port = port() ?: return emptyList()
        // the oldest ones belong to videos opened long ago
        if (masters.size > 60) { masters.clear(); medias.clear() }

        fun local(address: String, sound: Boolean): String {
            val id = ids.getAndIncrement()
            medias[id] = Media(URI(base).resolve(address).toString(), headers, sound)
            return "http://127.0.0.1:$port/p/$id.m3u8"
        }

        val tracks = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map { line ->
            val address = ADDRESS.find(line)?.groupValues?.get(1) ?: return@map line
            line.replace(address, local(address, true))
        }
        val head = lines.filter { it.startsWith("#EXT-X-VERSION") || it.startsWith("#EXT-X-INDEPENDENT") }
        val out = LinkedHashMap<Int, Quality>()
        lines.forEachIndexed { i, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
            val size = SIZE.find(line)?.groupValues ?: return@forEachIndexed
            val address = lines.getOrNull(i + 1)?.takeIf { !it.startsWith("#") } ?: return@forEachIndexed
            val height = com.watchuu.common.WatchuuLinks.qualityClass(size[1].toInt(), size[2].toInt())
            if (height in out) return@forEachIndexed
            val id = ids.getAndIncrement()
            masters[id] = (listOf("#EXTM3U") + head + tracks + line + local(address, false)).joinToString("\n", postfix = "\n")
            out[height] = Quality(height, "http://127.0.0.1:$port/m/$id.m3u8")
        }
        return out.values.sortedByDescending { it.height }
    }

    /** The media playlist with its pieces pointed here. */
    private suspend fun playlist(id: Int, media: Media): String {
        val text = piece(media.url, media.headers).toString(Charsets.UTF_8)
        if (!text.trimStart('\uFEFF').startsWith("#EXTM3U")) throw IOException("not a playlist")
        val base = URI(media.url)
        // pieces that are parts of one file are left to the player
        val direct = text.contains("#EXT-X-BYTERANGE") || text.contains("BYTERANGE=")
        val pieces = ArrayList<String>()
        fun local(address: String): String {
            val full = base.resolve(address).toString()
            if (direct) return full
            pieces.add(full)
            return "/s/$id/${pieces.size - 1}"
        }
        val out = text.lines().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> line
                !line.startsWith("#") -> local(line)
                line.startsWith("#EXT-X-MAP") || line.startsWith("#EXT-X-KEY") ->
                    ADDRESS.find(line)?.groupValues?.get(1)?.let { line.replace(it, local(it)) } ?: line
                else -> line
            }
        }
        media.pieces = pieces
        Log.d(TAG, "playlist ${if (media.sound) "sound" else "video"}: ${pieces.size} pieces${if (direct) " (direct)" else ""}")
        return out
    }

    // -------------------------------------------------------------- pieces

    /** Piece [index], with the ones after it already on their way. */
    private suspend fun take(id: Int, media: Media, index: Int): ByteArray {
        val last = minOf(index + if (media.sound) AHEAD_SOUND else AHEAD_VIDEO, media.pieces.size - 1)
        val wanted = synchronized(loading) {
            // after a skip, or a change of quality, the old ones are no longer needed
            val old = loading.keys.filter { (m, i) ->
                if (m == id) i !in (index - 1)..last else medias[m]?.sound == media.sound
            }
            old.forEach { loading.remove(it)?.cancel() }
            for (i in index..last) {
                val known = loading[id to i]
                if (known == null || known.isCancelled) {
                    loading[id to i] = scope.async { piece(media.pieces[i], media.headers) }
                }
            }
            loading.getValue(id to index)
        }
        return try {
            wanted.await()
        } catch (e: Exception) {
            synchronized(loading) { if (loading[id to index] === wanted) loading.remove(id to index) }
            throw e
        }
    }

    /** Downloads [url]; a second and third connection join in when the ones before have nearly stopped. */
    private suspend fun piece(url: String, headers: Map<String, String>): ByteArray = coroutineScope {
        val result = CompletableDeferred<ByteArray>()
        val received = AtomicLong(0)
        val failed = AtomicInteger(0)
        val tries = (0 until 3).map { n ->
            launch {
                val started = System.currentTimeMillis()
                // the next one starts when those before failed, or bring less than 40 KB a second
                while (n > 0 && failed.get() < n) {
                    delay(250)
                    val spent = System.currentTimeMillis() - started
                    if (spent > 4_000L * n && received.get() < spent * 40) break
                }
                if (n > 0) Log.d(TAG, "try ${n + 1} for a slow piece")
                try {
                    result.complete(download(url, headers, received))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (failed.incrementAndGet() == 3 || (e is Refused && e.code in 400..499)) result.completeExceptionally(e)
                }
            }
        }
        try {
            result.await()
        } finally {
            tries.forEach { it.cancel() }
        }
    }

    private suspend fun download(url: String, headers: Map<String, String>, received: AtomicLong): ByteArray =
        suspendCancellableCoroutine { c ->
            val request = Request.Builder().url(url)
            headers.forEach { (k, v) -> request.header(k, v) }
            val call = client.newCall(request.build())
            c.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (c.isActive) c.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use { r ->
                            if (!r.isSuccessful) throw Refused(r.code)
                            val expected = r.body.contentLength()
                            val out = ByteArrayOutputStream(if (expected in 1..60_000_000) expected.toInt() else 65_536)
                            val buffer = ByteArray(32_768)
                            val input = r.body.byteStream()
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                received.addAndGet(n.toLong())
                            }
                            out.toByteArray()
                        }
                        if (c.isActive) c.resume(bytes)
                    } catch (e: Exception) {
                        if (c.isActive) c.resumeWithException(e)
                    }
                }
            })
        }

    // -------------------------------------------------------------- the server on the phone

    private var server: ServerSocket? = null

    @Synchronized
    private fun port(): Int? {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        return try {
            val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server = s
            Thread({
                while (!s.isClosed) {
                    val socket = try { s.accept() } catch (e: IOException) { break }
                    scope.launch { answer(socket) }
                }
            }, "atlantic-stream").apply { isDaemon = true }.start()
            s.localPort
        } catch (e: IOException) {
            Log.w(TAG, "local server: $e")
            null
        }
    }

    private suspend fun answer(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 15_000
                val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val path = input.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return
                while (!input.readLine().isNullOrEmpty()) Unit
                val parts = path.trim('/').removeSuffix(".m3u8").split('/')
                val id = parts.getOrNull(1)?.toIntOrNull() ?: -1
                var type = "application/vnd.apple.mpegurl"
                var code = 200
                val body = try {
                    when (parts[0]) {
                        "m" -> masters[id]?.toByteArray()
                        "p" -> medias[id]?.let { playlist(id, it).toByteArray() }
                        "s" -> medias[id]?.let { m ->
                            type = "application/octet-stream"
                            val index = parts.getOrNull(2)?.toIntOrNull() ?: -1
                            if (index in m.pieces.indices) take(id, m, index) else null
                        }
                        else -> null
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "$path: $e")
                    code = (e as? Refused)?.code ?: 503
                    ByteArray(0)
                } ?: ByteArray(0).also { code = 404 }
                val out = s.getOutputStream()
                out.write("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body)
                out.flush()
            }
        } catch (e: IOException) {
            // the player closed the connection, as it does on a skip
        }
    }
}
