package com.watchuu.common

import android.util.Log
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/**
 * Loads HLS videos ahead. A player fetches one piece at a time over one connection, and the servers behind
 * many sites are slow per connection. [wrap] points a link at this small server on the phone, which fetches
 * the next pieces over several connections at once and starts another where one has stalled.
 */
object WatchuuStream {
    private const val TAG = "WatchuuStream"
    private const val AHEAD_VIDEO = 6
    private const val AHEAD_SOUND = 3
    private const val AHEAD_BYTES = 48_000_000L // 4K pieces can be 20 MB each, too many would fill the memory
    private const val AHEAD_PATIENT = 3
    private const val PART = 1_000_000L // large pieces are fetched in parts of about this size, side by side

    private class Media(val url: String, val headers: Map<String, String>, val kind: String, val cap: Int, val patient: Boolean) {
        @Volatile var pieces: List<Piece> = emptyList()
        /** Where each piece is in [pieces]: a playlist that is read again keeps its numbers. */
        val places = HashMap<String, Int>()
        @Volatile var largest = 0L
        /** The pieces asked for so far; used under the lock of [loading]. */
        val asked = HashSet<Int>()
    }

    private class Load(val bytes: Deferred<ByteArray>) {
        var waiting = 0
    }

    /** A file, or [length] bytes of it from [offset]. */
    private class Piece(val url: String, val offset: Long = 0, val length: Long = -1)

    private class Refused(val code: Int) : IOException("HTTP $code")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicInteger(1)
    private val known = ConcurrentHashMap<String, Int>()
    private val medias = ConcurrentHashMap<Int, Media>()
    private val loading = HashMap<Pair<Int, Int>, Load>()
    // after a skip the piece needed now does not queue behind the ones being fetched ahead
    private val nowLane = Semaphore(8)
    private val aheadLane = Semaphore(8)

    private val client: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1)) // HTTP/2 would put everything on one connection again
            .dispatcher(Dispatcher().apply { maxRequests = 32; maxRequestsPerHost = 16 })
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val patientClient: OkHttpClient by lazy { client.newBuilder().readTimeout(40, TimeUnit.SECONDS).build() }

    // -------------------------------------------------------------- playlists

    private val SIZE = Regex("RESOLUTION=(\\d+)x(\\d+)")
    private val ADDRESS = Regex("URI=\"([^\"]+)\"")
    private val RANGE = Regex("BYTERANGE[:=]\"?(\\d+)(?:@(\\d+))?\"?")
    private val BANDWIDTH = Regex("[:,]BANDWIDTH=(\\d+)")
    private val KIND = Regex("TYPE=([A-Z-]+)")
    private val ENDING = Regex("\\.[A-Za-z0-9]{2,4}$")
    private val RANGE_ATTRIBUTE = Regex(",BYTERANGE=\"[^\"]*\"")

    /**
     * The same link, loaded ahead; the link itself when that is not possible. [patient] is for servers that
     * fetch the video themselves first: a piece may take long to begin, and asking twice only adds to their work.
     */
    suspend fun wrap(
        link: ExtractorLink,
        cap: Int = if (link.quality > 0) link.quality else 1080,
        patient: Boolean = false,
    ): ExtractorLink {
        if (link.type != ExtractorLinkType.M3U8 || !link.url.startsWith("http")) return link
        val port = port() ?: return link
        val headers = LinkedHashMap<String, String>()
        link.getAllHeaders().forEach { (k, v) ->
            if (v.isNotBlank() && !k.equals("accept-encoding", true) && !k.equals("range", true)) headers[k] = v
        }
        if (headers.keys.none { it.equals("user-agent", true) }) headers["User-Agent"] = USER_AGENT
        val id = register(link.url, headers, "VIDEO", cap, patient)
        return newExtractorLink(link.source, link.name, "http://127.0.0.1:$port/p/$id.m3u8", ExtractorLinkType.M3U8) {
            this.quality = link.quality
            this.extractorData = link.extractorData
            this.audioTracks = link.audioTracks
        }
    }

    private fun register(url: String, headers: Map<String, String>, kind: String, cap: Int, patient: Boolean): Int =
        known.getOrPut("$kind $cap $patient $url $headers") {
            // the oldest ones belong to videos opened long ago
            if (medias.size > 800) {
                val old = medias.keys.sorted().take(400).toSet()
                medias.keys.removeAll(old)
                known.values.removeAll(old)
            }
            ids.getAndIncrement().also { medias[it] = Media(url, headers, kind, cap, patient) }
        }

    private suspend fun playlist(id: Int, media: Media): String {
        val text = piece(Piece(media.url), media.headers, media.patient).toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n')
        if (!text.startsWith("#EXTM3U")) throw IOException("not a playlist")
        val base = media.url.toHttpUrl()
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) master(media, base, lines) else pieces(id, media, base, lines)
    }

    /**
     * A list of qualities. Everything comes from this phone at full speed, so the player cannot judge the
     * connection and would always take the largest: it gets one, the best within what the link promised.
     */
    private fun master(media: Media, base: HttpUrl, lines: List<String>): String {
        fun local(address: String, kind: String): String? =
            base.resolve(address)?.let { "/p/${register(it.toString(), media.headers, kind, media.cap, media.patient)}.m3u8" }

        class Choice(val line: String, val address: String) {
            val quality = SIZE.find(line)?.groupValues?.let { WatchuuLinks.qualityClass(it[1].toInt(), it[2].toInt()) } ?: 0
            val bandwidth = BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
        val choices = ArrayList<Choice>()
        lines.forEachIndexed { i, line ->
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                lines.drop(i + 1).firstOrNull { !it.startsWith("#") }?.let { choices += Choice(line, it) }
            }
        }
        val best = compareBy<Choice> { it.quality }.thenBy { it.bandwidth }
        val pick = choices.filter { it.quality <= media.cap }.maxWithOrNull(best) ?: choices.minWithOrNull(best) ?: throw IOException("empty playlist")
        val out = ArrayList<String>()
        for (line in lines) {
            if (!line.startsWith("#") || line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-I-FRAME")) continue
            val address = if (line.startsWith("#EXT-X-MEDIA:")) ADDRESS.find(line)?.groupValues?.get(1) else null
            val mine = address?.let { local(it, KIND.find(line)?.groupValues?.get(1) ?: "OTHER") }
            out += if (mine != null) line.replace(address, mine) else line
        }
        out += pick.line
        out += local(pick.address, "VIDEO") ?: throw IOException("bad address")
        return out.joinToString("\n", postfix = "\n")
    }

    /** One quality, with its pieces pointed here. */
    private fun pieces(id: Int, media: Media, base: HttpUrl, lines: List<String>): String = synchronized(media.places) {
        val all = ArrayList(media.pieces)
        var end = 0L // a section without a start follows the one before it
        fun local(address: String, range: MatchResult?): String {
            // an address of another kind, such as data:, is left as it is
            val full = base.resolve(address)?.toString() ?: return address
            val piece = if (range == null) Piece(full) else {
                val length = range.groupValues[1].toLong()
                val offset = range.groupValues[2].toLongOrNull() ?: end
                end = offset + length
                Piece(full, offset, length)
            }
            val place = media.places.getOrPut("${piece.offset} ${piece.length} $full") { all.add(piece); all.size - 1 }
            return "/s/$id/$place" + (ENDING.find(full.substringBefore('?').substringBefore('#'))?.value ?: "")
        }
        val out = ArrayList<String>()
        var next: MatchResult? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-BYTERANGE") -> next = RANGE.find(line)
                !line.startsWith("#") -> { out += local(line, next); next = null }
                line.startsWith("#EXT-X-MAP") || line.startsWith("#EXT-X-KEY") -> {
                    val address = ADDRESS.find(line)?.groupValues?.get(1)
                    out += if (address == null) line
                    else line.replace(RANGE_ATTRIBUTE, "").replace(address, local(address, RANGE.find(line)))
                }
                else -> out += line
            }
        }
        media.pieces = all
        Log.d(TAG, "playlist $id ${media.kind}: ${all.size} pieces${if (all.any { it.length > 0 }) " (sections)" else ""} ${base.host}")
        out.joinToString("\n", postfix = "\n")
    }

    // -------------------------------------------------------------- pieces

    /**
     * Piece [index]. When the one before it was asked for too, somebody is reading along, and the next ones
     * are fetched as well. The app reads each video twice, once to play it and once in jumps for the
     * preview pictures, so a jump starts nothing extra and a piece somebody waits for is never dropped.
     */
    private suspend fun take(id: Int, media: Media, index: Int): ByteArray {
        val key = id to index
        var along = false
        val wanted = synchronized(loading) {
            // a patient one is only read by the player: after a skip it goes on from there (0 is the header)
            along = if (media.patient) index > 0 else (index - 1) in media.asked
            media.asked.add(index)
            var last = index
            if (along) {
                val size = maxOf(media.largest, media.pieces[index].length, 1L)
                val ahead = minOf((if (media.patient) AHEAD_PATIENT else if (media.kind == "VIDEO") AHEAD_VIDEO else AHEAD_SOUND).toLong(), maxOf(1L, AHEAD_BYTES / size)).toInt()
                last = minOf(index + ahead, media.pieces.size - 1)
                // after a skip, or a change of quality, the old ones are no longer needed
                val old = loading.filter { (k, load) ->
                    load.waiting == 0 && if (k.first == id) k.second !in (index - 1)..last else medias[k.first]?.kind == media.kind
                }
                old.forEach { (k, load) -> loading.remove(k); load.bytes.cancel() }
            }
            for (i in index..last) {
                if (loading[id to i]?.bytes?.isCancelled != false) {
                    loading[id to i] = Load(scope.async {
                        val started = System.currentTimeMillis()
                        whole(media.pieces[i], media.headers, if (i == index) nowLane else aheadLane, media.patient).also {
                            if (it.size > media.largest) media.largest = it.size.toLong()
                            Log.d(TAG, "$id/$i ${it.size / 1000} KB in ${System.currentTimeMillis() - started} ms${if (i == index) "" else " ahead"}")
                        }
                    })
                }
            }
            loading.getValue(key).also { it.waiting++ }
        }
        var ok = false
        try {
            return wanted.bytes.await().also { ok = true }
        } finally {
            synchronized(loading) {
                wanted.waiting--
                // one from a jump is not kept, it would only fill the memory
                if (wanted.waiting == 0 && loading[key] === wanted && (!ok || if (media.patient) !along else (index - 1) !in media.asked)) loading.remove(key)
            }
        }
    }

    /** Downloads [piece], in parts when it is known to be large: many servers limit each connection. */
    private suspend fun whole(piece: Piece, headers: Map<String, String>, lane: Semaphore, patient: Boolean): ByteArray = coroutineScope {
        if (piece.length < PART * 2) return@coroutineScope lane.withPermit { piece(piece, headers, patient) }
        val count = (piece.length / PART).toInt()
        val size = piece.length / count
        val parts = (0 until count).map { n ->
            val from = n * size
            val length = if (n == count - 1) piece.length - from else size
            async { lane.withPermit { piece(Piece(piece.url, piece.offset + from, length), headers, patient) } }
        }.awaitAll()
        val out = ByteArray(piece.length.toInt())
        var at = 0
        for (part in parts) { part.copyInto(out, at); at += part.size }
        out
    }

    /** Downloads [piece]; a second and third connection join in when the ones before have nearly stopped. */
    private suspend fun piece(piece: Piece, headers: Map<String, String>, patient: Boolean): ByteArray = coroutineScope {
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
                    if (!patient && spent > 4_000L * n && received.get() < spent * 40) break
                }
                if (n > 0) Log.d(TAG, "try ${n + 1} for a slow piece")
                try {
                    result.complete(download(piece, headers, received, patient))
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

    private suspend fun download(piece: Piece, headers: Map<String, String>, received: AtomicLong, patient: Boolean): ByteArray =
        suspendCancellableCoroutine { c ->
            val request = Request.Builder().url(piece.url)
            headers.forEach { (k, v) -> request.header(k, v) }
            if (piece.length > 0) request.header("Range", "bytes=${piece.offset}-${piece.offset + piece.length - 1}")
            val call = (if (patient) patientClient else client).newCall(request.build())
            c.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (c.isActive) c.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use { r ->
                            if (!r.isSuccessful) throw Refused(r.code)
                            // a server that ignores the range sends the file from its start
                            var skip = if (piece.length > 0 && r.code != 206) piece.offset else 0L
                            val expected = if (piece.length > 0) piece.length else r.body.contentLength()
                            val out = ByteArrayOutputStream(if (expected in 1..60_000_000) expected.toInt() else 65_536)
                            val buffer = ByteArray(32_768)
                            val input = r.body.byteStream()
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                received.addAndGet(n.toLong())
                                val from = minOf(skip, n.toLong()).toInt()
                                skip -= from
                                val room = if (piece.length > 0) piece.length - out.size() else Long.MAX_VALUE
                                out.write(buffer, from, minOf((n - from).toLong(), room).toInt())
                                if (piece.length > 0 && out.size() >= piece.length) break
                            }
                            if (piece.length > 0 && out.size() < piece.length) throw IOException("section cut short")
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
            }, "watchuu-stream").apply { isDaemon = true }.start()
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
                var preview = false
                while (true) {
                    val header = input.readLine()
                    if (header.isNullOrEmpty()) break
                    if (header.startsWith("user-agent: stagefright", true)) preview = true
                }
                val parts = path.trim('/').removeSuffix(".m3u8").split('/')
                val id = parts.getOrNull(1)?.toIntOrNull() ?: -1
                var type = "application/vnd.apple.mpegurl"
                var code = 200
                val body = try {
                    when (parts[0]) {
                        "p" -> medias[id]?.let { playlist(id, it).toByteArray() }
                        "s" -> medias[id]?.let { m ->
                            type = "application/octet-stream"
                            val index = parts.getOrNull(2)?.substringBefore('.')?.toIntOrNull() ?: -1
                            // the pictures for the seek bar come from all over the film, and a slow server
                            // would fetch those instead of what is being watched
                            if (preview && m.patient) null
                            else if (index in m.pieces.indices) take(id, m, index) else null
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
