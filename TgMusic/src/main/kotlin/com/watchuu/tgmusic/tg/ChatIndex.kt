package com.watchuu.tgmusic.tg

import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.mtproto.TelegramClient
import com.watchuu.tgmusic.mtproto.Tl
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * The music files one bot has already sent, remembered (also on disk), so looking for a song takes one request for what is
 * new in the chat instead of reading the whole chat again: up to sixty requests per bot, for every song.
 */
internal class ChatIndex private constructor(private val bot: String) {
    class Entry(val file: TelegramClient.FileInfo, val caption: String, @Volatile var readAt: Long) {
        /** What the title is looked for in; an entry that lacks one of its words need not be compared further. */
        val names: String = "${file.title ?: ""} ${file.fileName?.substringBeforeLast('.') ?: ""}".lowercase()
    }

    private val files = ConcurrentHashMap<Int, Entry>()
    /** The newest message seen in the chat, of any kind. */
    private var newest = 0
    private var updatedAt = 0L
    // reading backwards through the chat: its music [0] and its plain documents [1]
    private val offset = IntArray(2)
    private val count = IntArray(2)
    private val ended = BooleanArray(2)
    private var changed = false

    val complete: Boolean get() = ended[0] && ended[1]

    /** Newest first. */
    fun entries(): List<Entry> = files.values.sortedByDescending { it.file.messageId }

    fun remove(messageId: Int) { files.remove(messageId); changed = true }

    private fun add(m: TelegramClient.BotMessage) {
        val f = m.file ?: return
        if (!TgSession.isAudio(f)) return
        files[m.id] = Entry(f, m.text.orEmpty().take(300), System.currentTimeMillis())
        changed = true
    }

    /** Reads what came into the chat since the last look. */
    @Synchronized
    fun update(c: TelegramClient, peer: Tl.Obj) {
        if (System.currentTimeMillis() - updatedAt < 2_000L) return
        val since = newest
        val page = c.newerThan(peer, since, 100, bot)
        page.forEach(::add)
        // more than a page of news: the rest through the lists of music and documents
        if (since > 0 && page.size >= 100) both { kind ->
            var from = page.minOf { it.id }
            while (true) {
                val more = c.audioPage(peer, from, bot, kind == 1, since)
                more.forEach(::add)
                if (more.size < 100) break
                from = more.minOf { it.id }
            }
        }
        page.maxOfOrNull { it.id }?.let { newest = maxOf(newest, it) }
        updatedAt = System.currentTimeMillis()
    }

    /** Reads one page (of music and of documents, side by side) further back. */
    @Synchronized
    fun readOlder(c: TelegramClient, peer: Tl.Obj) {
        both { kind ->
            if (ended[kind]) return@both
            val page = c.audioPage(peer, offset[kind], bot, kind == 1, 0)
            page.forEach(::add)
            if (page.isNotEmpty()) offset[kind] = page.minOf { it.id }
            count[kind] += page.size
            if (page.size < 100 || count[kind] >= HISTORY_FILES) ended[kind] = true
        }
    }

    private fun both(work: (Int) -> Unit) {
        val other: Future<*> = pool.submit(Callable { work(1) })
        work(0)
        try { other.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
    }

    // ------------------------------------------------------------------ on disk

    private fun place(): File? = Creds.dir?.let { File(it, "tgmusic_chat_${bot.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' }}.bin") }

    @Synchronized
    fun save() {
        if (!changed) return
        val to = place() ?: return
        changed = false
        try {
            val tmp = File(to.path + ".new")
            DataOutputStream(tmp.outputStream().buffered(65536)).use { o ->
                o.writeInt(VERSION); o.writeUTF(Creds.get("tg.user").orEmpty())
                o.writeInt(newest)
                for (k in 0..1) { o.writeInt(offset[k]); o.writeInt(count[k]); o.writeBoolean(ended[k]) }
                val all = entries()
                o.writeInt(all.size)
                for (e in all) with(e.file) {
                    o.writeInt(messageId); o.writeInt(dc); o.writeLong(id); o.writeLong(accessHash)
                    val ref = fileReference ?: ByteArray(0)
                    o.writeInt(ref.size); o.write(ref)
                    o.writeLong(size); o.writeInt(duration); o.writeLong(e.readAt)
                    for (s in listOf(mime, fileName, title, performer, e.caption)) o.writeUTF(s.orEmpty().take(1_000))
                }
            }
            if (!tmp.renameTo(to)) { to.delete(); tmp.renameTo(to) }
        } catch (e: Exception) {
            Diag.log("tg", "$bot: the list of its files could not be saved: ${e.message}")
        }
    }

    private fun load() {
        val from = place()?.takeIf { it.exists() } ?: return
        try {
            DataInputStream(from.inputStream().buffered(65536)).use { i ->
                if (i.readInt() != VERSION || i.readUTF() != Creds.get("tg.user").orEmpty()) return
                val top = i.readInt()
                val o = IntArray(2); val n = IntArray(2); val e = BooleanArray(2)
                for (k in 0..1) { o[k] = i.readInt(); n[k] = i.readInt(); e[k] = i.readBoolean() }
                val read = ArrayList<Entry>()
                repeat(i.readInt()) {
                    val f = TelegramClient.FileInfo()
                    f.botUsername = bot
                    f.messageId = i.readInt(); f.dc = i.readInt(); f.id = i.readLong(); f.accessHash = i.readLong()
                    f.fileReference = ByteArray(i.readInt()).also { b -> i.readFully(b) }
                    f.size = i.readLong(); f.duration = i.readInt()
                    val at = i.readLong()
                    val s = List(5) { i.readUTF() }
                    f.mime = s[0].ifEmpty { null }; f.fileName = s[1].ifEmpty { null }; f.title = s[2].ifEmpty { null }; f.performer = s[3].ifEmpty { null }
                    read += Entry(f, s[4], at)
                }
                read.forEach { files[it.file.messageId] = it }
                newest = top
                for (k in 0..1) { offset[k] = o[k]; count[k] = n[k]; ended[k] = e[k] }
            }
        } catch (e: Exception) {
            // cut short or damaged: the chat is read again
            Diag.log("tg", "$bot: the saved list of its files could not be read: ${e.message}")
            files.clear()
            from.delete()
        }
    }

    companion object {
        private const val VERSION = 1
        private const val HISTORY_FILES = 3000
        internal val pool = Executors.newCachedThreadPool { r -> Thread(r, "tgmusic-chat").apply { isDaemon = true } }
        private val all = HashMap<String, ChatIndex>()

        fun of(bot: String): ChatIndex = synchronized(all) { all.getOrPut(bot.lowercase()) { ChatIndex(bot).apply { load() } } }

        /** Signed out: nothing of the account's chats stays here. */
        fun forget() = synchronized(all) {
            all.clear()
            Creds.dir?.listFiles()?.filter { it.name.startsWith("tgmusic_chat_") }?.forEach { it.delete() }
            Unit
        }
    }
}
