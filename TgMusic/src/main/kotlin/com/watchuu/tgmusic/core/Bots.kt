package com.watchuu.tgmusic.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * A Telegram bot the user added. [template] is the message sent to it; {url} is the song's page
 * on its catalogue, {title} and {artist} are the song's name. [button] is the text of an inline
 * button to press when the bot answers with a menu instead of a file (empty: press none).
 */
data class Bot(
    val username: String,
    val enabled: Boolean = true,
    val template: String = "{url}",
    val button: String = "",
    val waitSeconds: Int = 90,
) {
    val handle: String get() = "@" + username.trimStart('@')
}

object Bots {
    private const val KEY = "bots"
    private const val ACTIVE = "bots.active"

    fun all(): List<Bot> {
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
                    waitSeconds = o.optInt("w", 90).coerceIn(10, 300),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<Bot>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(
                JSONObject().put("u", b.username).put("on", b.enabled).put("t", b.template)
                    .put("b", b.button).put("w", b.waitSeconds)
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

    /** The bot to try first, then every other enabled bot. */
    fun order(): List<Bot> {
        val enabled = all().filter { it.enabled }
        val active = activeUsername()
        return enabled.sortedByDescending { it.username.equals(active, true) }
    }

    fun fallbackToOthers(): Boolean = Creds.get("bots.fallback") != "off"

    fun setFallback(on: Boolean) = Creds.set("bots.fallback", if (on) null else "off")

    fun message(bot: Bot, url: String?, title: String, artist: String): String =
        bot.template.replace("{url}", url ?: "$title $artist")
            .replace("{title}", title).replace("{artist}", artist).trim()
}
