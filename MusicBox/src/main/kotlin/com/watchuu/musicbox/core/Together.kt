package com.watchuu.musicbox.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/** Requests that do not need each other's answers, sent side by side instead of one after the other. */
internal object Together {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How much longer than the songs the rest of a search (albums, artists) may take. */
    private const val GRACE_MS = 800L

    /**
     * Runs all of [work] (blocking requests) at the same time. The first one is what the search is about: when it fails the
     * search fails, and once it is done the others get [GRACE_MS] more and count as empty (null) after that.
     */
    suspend fun <T> songsFirst(vararg work: () -> T?): List<T?> {
        val jobs = work.map { w -> scope.async { w() } }
        val rest = jobs.drop(1)
        val first = try { jobs[0].await() } catch (e: Throwable) { rest.forEach { it.cancel() }; throw e }
        withTimeoutOrNull(GRACE_MS) { rest.joinAll() }
        return listOf(first) + rest.map { job -> if (job.isCompleted) runCatching { job.await() }.getOrNull() else null.also { job.cancel() } }
    }
}
