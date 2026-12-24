package com.watchuu.tgmusic.tg

import com.watchuu.tgmusic.core.Bot
import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.mtproto.MtSession
import com.watchuu.tgmusic.mtproto.TelegramClient
import java.util.concurrent.ConcurrentHashMap

/** The one Telegram login this extension keeps, plus the bot conversation that turns a link into a file. */
object TgSession {
    private var client: TelegramClient? = null
    private var builtFor: String = ""

    private val store = object : TelegramClient.Store {
        override fun get(key: String): String? = Creds.get(key)
        override fun put(key: String, value: String?) = Creds.set(key, value)
    }

    fun apiId(): Int = Creds.get("tg.api_id")?.trim()?.toIntOrNull() ?: 0
    fun apiHash(): String = Creds.get("tg.api_hash")?.trim() ?: ""
    fun hasApiKeys(): Boolean = apiId() > 0 && apiHash().length >= 16

    fun isLoggedIn(): Boolean = Creds.has("tg.user")
    fun userLabel(): String = Creds.get("tg.user_label") ?: ""

    @Synchronized
    fun client(): TelegramClient {
        val sig = "${apiId()}:${apiHash()}"
        var c = client
        if (c == null || builtFor != sig) {
            c?.close()
            c = TelegramClient(apiId(), apiHash(), store, MtSession.Log { Diag.log("tg", it) })
            client = c
            builtFor = sig
        }
        return c
    }

    /**
     * Checks which Telegram addresses and ports this network lets through, so a sign-in that cannot
     * connect can be told apart from one that is refused. Blocking; run it off the main thread.
     */
    fun probe(): String {
        val targets = listOf("DC2" to "149.154.167.51", "DC4" to "149.154.167.91", "DC5" to "91.108.56.130", "web" to "149.154.167.99")
        val ports = intArrayOf(443, 80, 88, 5222)
        val lines = java.util.concurrent.ConcurrentHashMap<String, String>()
        val threads = ArrayList<Thread>()
        for ((name, host) in targets) for (port in ports) {
            val t = Thread {
                val t0 = System.currentTimeMillis()
                val verdict = try {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 4000) }
                    "open"
                } catch (e: Throwable) {
                    "blocked (${e.javaClass.simpleName})"
                }
                lines["$name $host:$port"] = "$verdict ${System.currentTimeMillis() - t0}ms"
            }
            threads.add(t); t.start()
        }
        threads.forEach { it.join(6000) }
        val out = lines.toSortedMap().entries.joinToString("\n") { "${it.key}  ${it.value}" }
        Diag.log("tg", "connection test:\n$out")
        val open = lines.values.count { it.startsWith("open") }
        val head = if (open == 0) "Telegram looks blocked on this network (no address answered). Try another network, Wi-Fi or a VPN."
        else "$open of ${lines.size} Telegram addresses answered."
        return "$head\n\n$out"
    }

    private val cache = ConcurrentHashMap<String, Pair<Long, TelegramClient.FileInfo>>()
    private const val CACHE_MS = 20 * 60 * 1000L

    internal fun isAudio(f: TelegramClient.FileInfo): Boolean {
        val mime = (f.mime ?: "").lowercase()
        if (mime.startsWith("audio/")) return true
        val name = (f.fileName ?: "").lowercase()
        val ext = name.substringAfterLast('.', "")
        return ext in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "alac", "wma")
    }

    /**
     * Gets everything ready for the next song while the search results are still being looked at: the connection, and the
     * lists of what the bots have already sent. Nothing is sent to a bot. Returns at once.
     */
    fun warmUp(bots: List<Bot>) {
        if (!isLoggedIn() || !hasApiKeys() || bots.isEmpty()) return
        ChatIndex.pool.execute {
            try {
                val c = client()
                c.warmUp()
                val now = System.currentTimeMillis()
                synchronized(this) { if (now - warmedAt < 30_000L) return@execute; warmedAt = now }
                // two chats at a time, so a first reading of long chats never gets in the way of a song being asked for
                val left = java.util.concurrent.ConcurrentLinkedQueue(bots)
                repeat(2) {
                    ChatIndex.pool.execute {
                        while (true) {
                            val bot = left.poll() ?: break
                            try {
                                val peer = c.resolvePeer(bot.username)
                                val chat = ChatIndex.of(bot.username)
                                chat.update(c, peer)
                                while (!chat.complete) chat.readOlder(c, peer)
                                chat.save()
                            } catch (e: Throwable) {
                                Diag.log("tg", "${bot.handle}: reading the chat stopped: ${e.message}")
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Diag.log("tg", "warm up: ${e.message}")
            }
        }
    }

    private var warmedAt = 0L

    /** Signed out: the lists of what the bots have sent go as well. */
    fun forgetChats() { cache.clear(); ChatIndex.forget() }

    /** A second message for a bot, worked out while the first one is already on its way. Null: not known yet, "": there is none. */
    class Later { @Volatile var text: String? = null }

    /**
     * Sends [text] to [bot] and waits for the audio file it answers with. Blocking; call it off the main thread.
     * Throws with a readable message when the bot stays silent or Telegram refuses.
     */
    fun fetchFile(
        bot: Bot,
        text: String,
        artist: String = "",
        title: String = "",
        durationMs: Long = 0L,
        stop: java.util.concurrent.atomic.AtomicBoolean? = null,
        then: Later? = null,
    ): TelegramClient.FileInfo {
        val key = bot.username.lowercase() + "|" + text + "|" + artist.lowercase()
        cache[key]?.let { (at, f) -> if (System.currentTimeMillis() - at < CACHE_MS && !FileServer.isBroken(f)) return f }

        val c = client()
        val peer = c.resolvePeer(bot.username)
        val known = "tg.started." + bot.username.lowercase()
        if (!Creds.has(known)) {
            if (c.latestMessageId(peer) == 0) {
                // a bot that has never been spoken to usually wants /start first
                c.sendText(peer, "/start")
                Thread.sleep(2500)
            }
            Creds.set(known, "1")
        }
        Diag.log("tg", "-> ${bot.handle}: $text")
        var mark = c.newsMark(peer)
        // everything after our own message is the bot's answer to it
        val before = c.sendText(peer, text).let { if (it > 0) it else c.newestOwnMessageId(peer) }
        val asked = System.currentTimeMillis()

        var deadline = asked + bot.waitSeconds * 1000L
        // a bot that keeps working ("Searching…", then a result list) gets more time, up to this cap
        val hardStop = asked + maxOf(150, bot.waitSeconds) * 1000L
        val signatures = HashMap<Int, String>()
        val pressed = HashSet<Int>()
        var second = then
        var lastText = ""
        var matchedArtist = ""
        var lastNoButtons = -1
        while (true) {
            if (stop?.get() == true) throw TelegramClient.TgError("${bot.handle} stopped: another bot already delivered")
            val now = System.currentTimeMillis()
            if (now >= deadline) break
            // a second message after the search, e.g. the Spotify link
            second?.text?.let { more ->
                if (more.isBlank()) second = null
                else if (now - asked >= SECOND_MESSAGE_MS) {
                    Diag.log("tg", "-> ${bot.handle}: $more")
                    c.sendText(peer, more)
                    second = null
                    deadline = minOf(maxOf(deadline, now + bot.waitSeconds * 1000L), hardStop)
                }
            }
            // Telegram says when a message comes; looking anyway is the safety net (and the way until it has said so once)
            val pause = if (c.hearsNews()) 1_500L else if (now - asked < 20_000L) 700L else 1_000L
            c.awaitNews(peer, mark, if (second != null) minOf(pause, 700L) else pause)
            mark = c.newsMark(peer)
            if (stop?.get() == true) continue
            val messages = c.incomingSince(peer, before, bot.username)
            // a picture that gets its buttons edited in a moment later: read those messages again by id
            val bare = if (bot.button.isBlank()) emptyList() else messages.filter { it.id !in pressed && it.buttons.isEmpty() && it.file == null }.map { it.id }
            val again = if (bare.isEmpty()) emptyMap() else try { c.refetch(bare, bot.username) } catch (e: Throwable) { emptyMap<Int, TelegramClient.BotMessage>() }
            for (listed in messages) {
                val m = again[listed.id] ?: listed
                val file = m.file
                val mt = m.text ?: ""
                // a message that appears or is edited (e.g. "Searching…" turning into a list of results) shows the bot is alive
                val sig = mt + "|" + m.buttons.joinToString("|") + "|" + (file != null) + "|" + m.markup + "|" + m.media
                if (signatures.put(m.id, sig) != sig) {
                    if (signatures.size > 1 || sig.length > 3) {
                        Diag.log("tg", "${bot.handle}: message ${m.id} now: \"${mt.take(80).replace('\n', ' ')}\" markup=${m.markup} media=${m.media} buttons=${m.buttons.take(8)} kinds=${m.kinds.take(8)}")
                    }
                    deadline = minOf(maxOf(deadline, System.currentTimeMillis() + bot.waitSeconds * 1000L), hardStop)
                }
                if (mt.contains("Matched on", ignoreCase = true) && mt.contains("—")) {
                    matchedArtist = mt.substringAfter("—").lineSequence().first().trim()
                }
                if (file != null && isAudio(file)) {
                    val tagged = file.performer?.takeIf { it.isNotBlank() && !it.contains("unknown", true) }
                    // no artist tag: "FLAC • Hello — Sohyang" in the caption, or the bot's "Matched on" line
                    val captioned = mt.substringAfterLast("—", "").lineSequence().firstOrNull()?.trim().orEmpty()
                    val got = tagged ?: captioned.ifBlank { matchedArtist }
                        .ifBlank { "${file.title ?: ""} ${file.fileName?.substringBeforeLast('.') ?: ""}" }
                    val score = artistMatch(artist, got)
                    if (score < MIN_ARTIST_MATCH) {
                        Diag.log("tg", "<- ${bot.handle}: rejected, artist \"$got\" does not match \"$artist\" (${(score * 100).toInt()}%)")
                        throw TelegramClient.TgError("${bot.handle} sent a different artist: $got")
                    }
                    wrongSong(title, durationMs, file)?.let { why ->
                        Diag.log("tg", "<- ${bot.handle}: rejected, $why")
                        throw TelegramClient.TgError("${bot.handle} sent a different song: $why")
                    }
                    Diag.log("tg", "<- ${bot.handle}: ${file.fileName ?: "file"} ${file.mime} ${file.size / 1024} KiB after ${System.currentTimeMillis() - asked} ms")
                    if (cache.size > 300) cache.clear()
                    cache[key] = System.currentTimeMillis() to file
                    return file
                }
                if (!m.text.isNullOrBlank()) lastText = m.text!!
                if (bot.button.isNotBlank() && m.id !in pressed && m.buttons.isEmpty() && m.text != null && lastNoButtons != m.id) {
                    lastNoButtons = m.id
                    Diag.log("tg", "${bot.handle}: message ${m.id} has no buttons to press yet")
                    // the result list often arrives as a bare picture and gets its buttons a while later:
                    // keep the wait open for it, once per message (the overall cap still applies)
                    deadline = minOf(maxOf(deadline, System.currentTimeMillis() + 60_000L), hardStop)
                }
                if (bot.button.isNotBlank() && m.id !in pressed && m.buttons.isNotEmpty()) {
                    val i = if (bot.button.trim() == "*") m.buttons.indexOfFirst { !isTab(it) } else m.buttons.indexOfFirst { it.contains(bot.button, ignoreCase = true) }
                    if (i < 0) Diag.log("tg", "${bot.handle}: no button to press among ${m.buttons} (setting \"${bot.button}\")")
                    if (i >= 0) {
                        pressed.add(m.id)
                        Diag.log("tg", "pressing \"${m.buttons[i]}\"")
                        c.pressButton(peer, m.id, m.buttonData[i])
                        deadline = minOf(System.currentTimeMillis() + bot.waitSeconds * 1000L, hardStop)
                    }
                }
            }
        }
        val hint = if (lastText.isNotBlank()) " Its last message: ${lastText.take(160)}" else ""
        throw TelegramClient.TgError("${bot.handle} did not send a file within ${bot.waitSeconds}s.$hint")
    }

    /** How long after the first message a bot gets its second one. */
    private const val SECOND_MESSAGE_MS = 3_000L

    private val TABS = setOf("tracks", "track", "albums", "album", "artists", "artist", "playlists", "playlist", "songs")

    /** Result lists often start with Tracks | Albums tabs; "*" skips those and presses the first real result. */
    private fun isTab(text: String): Boolean = text.lowercase().filter { it.isLetter() } in TABS

    private const val MIN_ARTIST_MATCH = 0.95

    /**
     * A file this bot already sent earlier that is this song (same title, artist and length rules as a fresh
     * delivery, but with the title and an artist actually present in the file's tags or name). Lossless first,
     * then the biggest. Null when the chat holds nothing that matches.
     */
    fun findInHistory(bot: Bot, title: String, artist: String, durationMs: Long, stop: java.util.concurrent.atomic.AtomicBoolean? = null): TelegramClient.FileInfo? {
        val c = client()
        val peer = c.resolvePeer(bot.username)
        val chat = ChatIndex.of(bot.username)
        chat.update(c, peer)
        var best: ChatIndex.Entry? = null
        val done = HashSet<Int>()
        val skipped = IntArray(1)
        // a title of ordinary length must be there word for word: a look at the plain text rules out nearly every file
        val words = tokens(title.replace(Regex("[(\\[].*?[)\\]]"), " ")).takeIf { it.size in 1..19 }.orEmpty()
        // what is known first, newest first; then page by page further back, for as far as that has not been read yet.
        // A lossless match ends it at once
        while (true) {
            for (e in chat.entries()) {
                if (!done.add(e.file.messageId) || FileServer.isBroken(e.file) || words.any { it !in e.names } || !isSong(e, bot, title, artist, durationMs, skipped)) continue
                if (isLossless(e.file, durationMs)) {
                    val f = stillThere(c, chat, e) ?: continue
                    Diag.log("tg", "<- ${bot.handle}: already has \"${f.title ?: f.fileName}\" in the chat (lossless, looked through ${done.size})")
                    return f
                }
                if (best == null || e.file.size > best.file.size) best = e
            }
            if (chat.complete || stop?.get() == true) break
            chat.readOlder(c, peer)
            if (chat.complete) ChatIndex.pool.execute { chat.save() }
        }
        val f = best?.let { stillThere(c, chat, it) } ?: return null
        Diag.log("tg", "<- ${bot.handle}: already has \"${f.title ?: f.fileName}\" in the chat (${f.size / 1024} KiB, looked through ${done.size})")
        return f
    }

    /** The file of [e], read again when it was last seen a while ago: the message may be gone, and Telegram's pass for the file runs out. */
    private fun stillThere(c: TelegramClient, chat: ChatIndex, e: ChatIndex.Entry): TelegramClient.FileInfo? {
        if (System.currentTimeMillis() - e.readAt < 30 * 60_000L) return e.file
        val now = try { c.refetch(listOf(e.file.messageId), e.file.botUsername)[e.file.messageId]?.file } catch (x: Exception) { return e.file }
        if (now == null) { chat.remove(e.file.messageId); return null }
        e.file.fileReference = now.fileReference
        e.readAt = System.currentTimeMillis()
        return e.file
    }

    private fun isSong(e: ChatIndex.Entry, bot: Bot, title: String, artist: String, durationMs: Long, skipped: IntArray): Boolean {
        val f = e.file
        val named = tokens(e.names)
        if (named.isEmpty() && title.isNotBlank()) return false // nothing to recognise it by
        // a tag like "Unknown artist" says nothing: read the artist from the caption and file name instead
        val tagged = f.performer?.takeIf { it.isNotBlank() && !it.contains("unknown", true) }
        val who = tagged ?: "${e.caption} ${f.title ?: ""} ${f.fileName?.substringBeforeLast('.') ?: ""}"
        if (artist.isNotBlank() && artistMatch(artist, who) < MIN_ARTIST_MATCH) {
            if (skipped[0]++ < 3) Diag.log("tg", "${bot.handle} history: skipped \"${f.fileName}\", artist \"$who\" vs \"$artist\"")
            return false
        }
        val wrong = wrongSong(title, durationMs, f) ?: return true
        if (skipped[0]++ < 3) Diag.log("tg", "${bot.handle} history: skipped \"${f.fileName}\", $wrong")
        return false
    }

    /** Why [f] is not the requested song, or null when title and length fit (or cannot be compared). */
    private fun wrongSong(title: String, durationMs: Long, f: TelegramClient.FileInfo): String? {
        val wanted = tokens(title.replace(Regex("[(\\[].*?[)\\]]"), " "))
        val got = tokens("${f.title ?: ""} ${f.fileName?.substringBeforeLast('.') ?: ""}")
        if (wanted.isNotEmpty() && got.isNotEmpty()) {
            val share = wanted.intersect(got).size.toDouble() / wanted.size
            if (share < MIN_ARTIST_MATCH) return "title \"${f.title ?: f.fileName}\" does not match \"$title\""
        }
        if (durationMs > 0 && f.duration > 0) {
            val diff = Math.abs(f.duration - durationMs / 1000.0)
            if (diff > maxOf(8.0, durationMs / 1000.0 * 0.06)) return "length ${f.duration}s vs ${durationMs / 1000}s"
        }
        return null
    }

    /** FLAC / WAV / AIFF / ALAC. An .m4a is told apart by its bitrate: ALAC runs far above any AAC. */
    fun isLossless(f: TelegramClient.FileInfo, durationMs: Long = 0L): Boolean {
        val mime = (f.mime ?: "").lowercase()
        val ext = (f.fileName ?: "").lowercase().substringAfterLast('.', "")
        if (ext in setOf("flac", "wav", "aiff", "aif", "alac", "ape", "wv") || mime.contains("flac") || mime.contains("wav")) return true
        if (ext in setOf("mp3", "ogg", "opus", "aac", "wma") || mime == "audio/mpeg" || mime.contains("ogg")) return false
        val secs = if (f.duration > 0) f.duration.toDouble() else durationMs / 1000.0
        return if (secs > 0) f.size * 8.0 / secs / 1000.0 > 600.0 else f.size > 12L * 1024 * 1024
    }

    /** Share of the wanted title's words (brackets ignored) found in [got], 0..1; 1 when not comparable. */
    fun titleShare(wanted: String, got: String): Double {
        val w = tokens(wanted.replace(Regex("[(\\[].*?[)\\]]"), " "))
        val g = tokens(got)
        if (w.isEmpty() || g.isEmpty()) return 1.0
        return w.intersect(g).size.toDouble() / w.size
    }

    private val STOP = setOf("feat", "ft", "featuring", "and", "the", "with", "x", "vs")

    private fun tokens(s: String): Set<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in STOP }.toSet()

    /**
     * How much of the requested artists the delivered artist covers, 0..1: shared words over the shorter
     * of the two lists. 1 when nothing can be compared (no artist known). Another script counts as no match.
     */
    fun artistMatch(wanted: String, got: String): Double {
        val b = tokens(got)
        if (tokens(wanted).isEmpty() || b.isEmpty()) return 1.0
        // several artists may be wanted but a file names one of them: score each name, keep the best
        val names = wanted.split(Regex("[,;&/]|\\b(?:feat|ft|featuring|and|x|vs|with)\\b\\.?", RegexOption.IGNORE_CASE))
            .map { tokens(it) }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return 1.0
        return names.maxOf { n -> n.intersect(b).size.toDouble() / n.size }
    }
}
