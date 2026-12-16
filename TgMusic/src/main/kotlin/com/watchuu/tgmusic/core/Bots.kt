package com.watchuu.tgmusic.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * A Telegram bot the user added. [template] is the message sent to it; {url} is the song's page
 * on its catalogue, {title} and {artist} are the song's name. [button] is the text of an inline
 * button to press when the bot answers with a menu instead of a file (empty: press none, "*": press the first one).
 * [waitSeconds] is how long to wait for the file before the next bot in the list is tried.
 */
data class Bot(
    val username: String,
    val enabled: Boolean = true,
    val template: String = "{url}",
    val button: String = "",
    val waitSeconds: Int = 20,
    /** What the bot is given: own = the song's page on its own catalogue, spotify, apple, either = Spotify or Apple link, search = title and artist. */
    val mode: String = "own",
    /** A second message sent a moment after the first: a link of this kind (spotify, apple, tidal), or empty for none. */
    val thenLink: String = "",
) {
    val handle: String get() = "@" + username.trimStart('@')
}

object Bots {
    private const val KEY = "bots"
    private const val ACTIVE = "bots.active"
    private const val RENAMED = "bots.renamed3"
    private const val RENAMED4 = "bots.renamed4"
    private const val RENAMED5 = "bots.renamed5"
    private const val ADDED_DL = "bots.added.spotifyfree"
    private const val ADDED_V1 = "bots.added.musicv1"
    private const val MH_SEARCH = "bots.mh.search"
    private const val MH_THEN = "bots.mh.then"
    private const val WAIT20 = "bots.wait20"
    private const val FIXED_SF = "bots.fixed.sf"
    private const val FIXED_SF2 = "bots.fixed.sf2"
    private const val SEEDED = "bots.seeded"
    private const val MIGRATED = "bots.migrated2"

    /** The bots built in; added on first use and again from settings. */
    val builtIn: List<Bot> = listOf(
        Bot("applemusicdw_bot", mode = "either"),
        Bot("MusicsHuntersbot", template = "{title} {artist}", button = "*", mode = "search", thenLink = "spotify"),
        Bot("DeezLoadApp", mode = "spotify"),
        Bot("AppleMusic_DL_bot", mode = "tidal"),
        Bot("MakPlayMusicBot", mode = "spotify"),
        Bot("SpotifyFreeDownloader_bot", button = "*", mode = "tidal"),
        Bot("music_v1bot", template = "{title} {artist}", button = "*", mode = "search"),
    )

    fun all(): List<Bot> {
        if (Creds.get(KEY) == null && Creds.get(SEEDED) == null) {
            Creds.set(SEEDED, "1")
            save(builtIn)
        }
        if (Creds.get(MIGRATED) == null && Creds.get(KEY) != null) {
            Creds.set(MIGRATED, "1")
            migrate()
        }
        if (Creds.get(RENAMED) == null && Creds.get(KEY) != null) {
            Creds.set(RENAMED, "1")
            // the bot's real username is MusicsHuntersbot; v10 and v11 saved it as MusicsHunter
            Creds.set(KEY, Creds.get(KEY)!!.replace("\"u\":\"MusicsHunter\"", "\"u\":\"MusicsHuntersbot\""))
        }
        if (Creds.get(RENAMED4) == null && Creds.get(KEY) != null) {
            Creds.set(RENAMED4, "1")
            // Telegram says @DeezLoadApp is not a user or bot; DeezLoad's username is deezload2bot
            Creds.set(KEY, Creds.get(KEY)!!.replace("\"u\":\"DeezLoadApp\"", "\"u\":\"deezload2bot\""))
        }
        if (Creds.get(RENAMED5) == null && Creds.get(KEY) != null) {
            Creds.set(RENAMED5, "1")
            // DeezLoad's profile says @DeezLoadApp, also @deezload2bot
            Creds.set(KEY, Creds.get(KEY)!!.replace("\"u\":\"deezload2bot\"", "\"u\":\"DeezLoadApp\""))
        }
        if (Creds.get(ADDED_DL) == null && Creds.get(KEY) != null) {
            Creds.set(ADDED_DL, "1")
            restoreBuiltIn()
        }
        if (Creds.get(ADDED_V1) == null && Creds.get(KEY) != null) {
            Creds.set(ADDED_V1, "1")
            restoreBuiltIn()
        }
        if (Creds.get(MH_SEARCH) == null && Creds.get(KEY) != null) {
            Creds.set(MH_SEARCH, "1")
            // v23 switched MusicsHunters to Spotify links; put it back to searching by title and artist
            runCatching {
                val arr = JSONArray(Creds.get(KEY)!!)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("u").trim().trimStart('@').equals("MusicsHuntersbot", true)) {
                        o.put("m", "search").put("t", "{title} {artist}").put("b", "*").put("w", 8)
                    }
                }
                Creds.set(KEY, arr.toString())
            }
        }
        if (Creds.get(MH_THEN) == null && Creds.get(KEY) != null) {
            Creds.set(MH_THEN, "1")
            // MusicsHunters: search by name, then also send the Spotify link in another message
            runCatching {
                val arr = JSONArray(Creds.get(KEY)!!)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("u").trim().trimStart('@').equals("MusicsHuntersbot", true)) o.put("f", "spotify")
                }
                Creds.set(KEY, arr.toString())
            }
        }
        if (Creds.get(FIXED_SF) == null && Creds.get(KEY) != null) {
            Creds.set(FIXED_SF, "1")
            // a copy added by hand before it was built in has no button to press: give it the built-in settings
            val list = all().toMutableList()
            val i = list.indexOfFirst { it.username.equals("SpotifyFreeDownloader_bot", true) }
            if (i >= 0 && list[i].button.isBlank()) {
                list[i] = builtIn.first { it.username.equals("SpotifyFreeDownloader_bot", true) }.copy(enabled = list[i].enabled)
                save(list)
            }
        }
        if (Creds.get(FIXED_SF2) == null && Creds.get(KEY) != null) {
            Creds.set(FIXED_SF2, "1")
            // a copy added by hand may carry another button text or mode: use the built-in ones (first result, TIDAL link)
            val list = all().toMutableList()
            val i = list.indexOfFirst { it.username.equals("SpotifyFreeDownloader_bot", true) }
            if (i >= 0) {
                list[i] = builtIn.first { it.username.equals("SpotifyFreeDownloader_bot", true) }.copy(enabled = list[i].enabled)
                save(list)
            }
        }
        if (Creds.get(WAIT20) == null && Creds.get(KEY) != null) {
            Creds.set(WAIT20, "1")
            // the old default wait was 8 seconds; bring bots that still have it to the new 20
            runCatching {
                val arr = JSONArray(Creds.get(KEY)!!)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optInt("w", 8) == 8) o.put("w", 20)
                }
                Creds.set(KEY, arr.toString())
            }
        }
        val raw = Creds.get(KEY) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("u").trim().trimStart('@')
                if (name.isEmpty()) return@mapNotNull null
                Bot(
                    username = name,
                    enabled = o.optBoolean("on", true),
                    template = o.optString("t", "{url}").ifBlank { "{url}" },
                    button = o.optString("b", ""),
                    waitSeconds = o.optInt("w", 20).coerceIn(3, 300),
                    mode = o.optString("m", "own").ifBlank { "own" },
                    thenLink = o.optString("f", ""),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Bots saved before v2 have no input mode and a 90 s wait: give the built-in ones their new settings and add the missing ones. */
    private fun migrate() {
        val raw = Creds.get(KEY) ?: return
        val old = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }.getOrNull() ?: return
        val list = ArrayList<Bot>()
        for (o in old) {
            val name = o.optString("u").trim().trimStart('@')
            if (name.isEmpty()) continue
            val builtin = builtIn.firstOrNull { it.username.equals(name, true) }
            if (builtin != null && !o.has("m")) list.add(builtin.copy(enabled = o.optBoolean("on", true)))
            else list.add(
                Bot(name, o.optBoolean("on", true), o.optString("t", "{url}").ifBlank { "{url}" }, o.optString("b", ""),
                    o.optInt("w", 8).coerceIn(3, 300), o.optString("m", "own").ifBlank { "own" })
            )
        }
        for (b in builtIn) if (list.none { it.username.equals(b.username, true) }) list.add(b)
        save(list)
    }

    private fun save(list: List<Bot>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(
                JSONObject().put("u", b.username).put("on", b.enabled).put("t", b.template)
                    .put("b", b.button).put("w", b.waitSeconds).put("m", b.mode).put("f", b.thenLink)
            )
        }
        Creds.set(KEY, if (list.isEmpty()) null else arr.toString())
    }

    fun upsert(bot: Bot) {
        val list = all().toMutableList()
        val i = list.indexOfFirst { it.username.equals(bot.username, true) }
        if (i >= 0) list[i] = bot else list.add(bot)
        save(list)
        if (activeUsername() == null) setActive(bot.username)
    }

    fun remove(username: String) {
        save(all().filterNot { it.username.equals(username, true) })
        if (activeUsername().equals(username, true)) Creds.set(ACTIVE, null)
    }

    fun activeUsername(): String? = Creds.get(ACTIVE)

    fun setActive(username: String?) = Creds.set(ACTIVE, username)

    /** Enabled bots in the order the user arranged them: the first is tried first. */
    fun order(): List<Bot> = all().filter { it.enabled }

    /** Moves a bot one place up (delta -1) or down (+1) in the list. */
    fun move(username: String, delta: Int) {
        val list = all().toMutableList()
        val i = list.indexOfFirst { it.username.equals(username, true) }
        val j = i + delta
        if (i < 0 || j < 0 || j >= list.size) return
        val b = list.removeAt(i)
        list.add(j, b)
        save(list)
    }

    /** Adds back any built-in bot that is missing from the list. */
    fun restoreBuiltIn() {
        val list = all().toMutableList()
        for (b in builtIn) if (list.none { it.username.equals(b.username, true) }) list.add(b)
        save(list)
    }

    fun fallbackToOthers(): Boolean = Creds.get("bots.fallback") != "off"

    fun setFallback(on: Boolean) = Creds.set("bots.fallback", if (on) null else "off")

    fun message(bot: Bot, url: String?, title: String, artist: String): String =
        bot.template.replace("{url}", url ?: "$title $artist")
            .replace("{title}", title).replace("{artist}", artist).trim()
}
