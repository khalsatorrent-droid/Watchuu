package com.watchuu.vivarium

import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.Response

/**
 * The site spreads the pieces of a video over several servers, and every server can deliver every
 * piece. The player stops at the first piece it cannot get, so one server that refuses or hangs
 * ends the video. A failed piece is therefore asked for again from the other servers, and a server
 * that just failed is tried last for a while.
 */
object VivariumMirrors : Interceptor {
    private const val TAG = "VivariumMirrors"
    private const val DOMAIN = "itsmeowenthankyouforyourservice.online"
    private const val TRIES = 5
    private const val BENCH_MS = 60_000L
    private const val MAX_PLAYLIST = 1_000_000L

    private val HOST = Regex("https://([a-z0-9-]+\\.${Regex.escape(DOMAIN)})/")

    /** Server name to the time it last failed (0 = never). Filled from the playlists themselves. */
    private val servers = ConcurrentHashMap<String, Long>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host
        if (!host.endsWith(".$DOMAIN")) return chain.proceed(request).also { learn(it) }

        servers.putIfAbsent(host, 0L)
        val now = System.currentTimeMillis()
        val (resting, good) = (listOf(host) + (servers.keys - host).shuffled())
            .partition { now - (servers[it] ?: 0L) < BENCH_MS }
        val order = (good + resting).take(TRIES)

        var lastError: IOException? = null
        order.forEachIndexed { i, server ->
            val last = i == order.lastIndex
            try {
                val response = chain
                    .withConnectTimeout(6, TimeUnit.SECONDS)
                    .withReadTimeout(if (last) 20 else 8, TimeUnit.SECONDS)
                    .proceed(request.newBuilder().url(request.url.newBuilder().host(server).build()).build())
                if (response.isSuccessful) {
                    if (i > 0) Log.i(TAG, "piece came from $server instead")
                    return response
                }
                Log.w(TAG, "$server answered ${response.code}")
                servers[server] = System.currentTimeMillis()
                if (last) return response
                response.close()
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                Log.w(TAG, "$server failed: ${e.message}")
                servers[server] = System.currentTimeMillis()
                lastError = e
            }
        }
        throw lastError ?: IOException("no server had this piece")
    }

    /** Playlists name the servers in use; they change over time. */
    private fun learn(response: Response) {
        if (!response.isSuccessful || !response.header("Content-Type").orEmpty().contains("mpegurl", true)) return
        runCatching {
            HOST.findAll(response.peekBody(MAX_PLAYLIST).string()).map { it.groupValues[1] }.distinct()
                .forEach { servers.putIfAbsent(it, 0L) }
        }
    }
}
