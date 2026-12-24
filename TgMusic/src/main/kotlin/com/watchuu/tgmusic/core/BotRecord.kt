package com.watchuu.tgmusic.core

/** What each bot has brought so far: how often a lossless file, and how long it took. */
object BotRecord {
    private class Rec(val times: Int, val lossless: Int, val averageMs: Long)

    private fun key(bot: Bot) = "bot.record." + bot.username.lowercase()

    private fun of(bot: Bot): Rec = Creds.get(key(bot))?.split(':')?.mapNotNull { it.toLongOrNull() }?.takeIf { it.size == 3 }
        ?.let { Rec(it[0].toInt(), it[1].toInt(), it[2]) } ?: Rec(0, 0, 0)

    @Synchronized
    fun note(bot: Bot, tookMs: Long, lossless: Boolean) {
        val r = of(bot)
        val n = minOf(r.times, 20) // the last twenty or so count
        val keptLossless = if (r.times == 0) 0.0 else r.lossless.toDouble() * n / r.times
        Creds.set(key(bot), "${n + 1}:${Math.ceil(keptLossless + if (lossless) 1.0 else 0.0).toInt()}:${(r.averageMs * n + tookMs) / (n + 1)}")
    }

    /**
     * Until when waiting for this bot may still bring a lossless file, when a lossy one is already here: not at all for a bot that
     * has never sent one (after three files), twice its usual time for the others, without limit while it is not known well enough.
     */
    fun worthWaiting(bot: Bot, askedAt: Long): Long {
        val r = of(bot)
        return when {
            r.times < 3 -> Long.MAX_VALUE
            r.lossless == 0 -> 0L
            else -> askedAt + maxOf(8_000L, r.averageMs * 2)
        }
    }
}

/** Songs all bots were asked for without one lossless file, so playing them again does not ask everyone once more. */
object NoLossless {
    private const val KEY = "songs.nolossless"
    private const val DAYS = 2

    private fun day() = System.currentTimeMillis() / 86_400_000L

    private fun all(): List<Pair<Long, String>> = Creds.get(KEY).orEmpty().split('\n').mapNotNull { l ->
        val at = l.substringBefore('|', "").toLongOrNull() ?: return@mapNotNull null
        (at to l.substringAfter('|')).takeIf { day() - at < DAYS }
    }

    @Synchronized fun knows(song: String): Boolean = all().any { it.second == song.replace('\n', ' ') }

    @Synchronized fun note(song: String) {
        val s = song.replace('\n', ' ')
        Creds.set(KEY, (all().filter { it.second != s }.takeLast(300) + (day() to s)).joinToString("\n") { "${it.first}|${it.second}" })
    }
}
