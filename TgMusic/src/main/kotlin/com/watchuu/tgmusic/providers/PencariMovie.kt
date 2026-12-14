package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.Diag
import com.watchuu.tgmusic.core.Http
import com.watchuu.tgmusic.tg.TgSession
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Last-resort source: a self-hosted pencarimovie-server, which indexes music files from Telegram and speaks the
 * Eclipse music addon protocol. Its address (with the access token if it has one) is pasted in the settings, e.g.
 * http://192.168.1.5:8088/TOKEN/music/manifest.json or the tunnel URL. Used only when no bot gave a lossless file.
 */
object PencariMovie {
    private const val KEY = "pencarimovie.base"
    private const val MIN_MATCH = 0.85

    /** Built in, so the fallback works out of the box; a saved address replaces it, "off" turns it off. */
    const val DEFAULT = "https://stream.pencarimovie.com"

    fun base(): String? = when (val v = Creds.get(KEY)?.trim()) {
        null, "" -> DEFAULT
        "off" -> null
        else -> v
    }

    fun setBase(raw: String?) {
        val v = raw?.trim().orEmpty()
        Creds.set(KEY, if (v.isEmpty()) null else if (v.equals("off", true)) "off" else normalize(v))
    }

    /** Strip the manifest file and the /music or /eclipse suffix, leaving the server (and token) root. */
    fun normalize(raw: String): String {
        var b = raw.trim().substringBefore('?').substringBefore('#').removePrefix("stremio://").let {
            if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it"
        }
        b = b.trimEnd('/').removeSuffix("manifest.json").trimEnd('/')
        for (s in listOf("/music", "/eclipse")) if (b.endsWith(s)) b = b.removeSuffix(s)
        return b.trimEnd('/')
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** A playable URL for this song from the server, lossless rows first. Null when none matches at 70%. */
    fun find(title: String, artist: String, durationMs: Long): Pair<String, String>? {
        val base = base() ?: return null
        val res = Http.get("$base/eclipse/search?q=${enc("$title $artist".trim())}", timeoutMs = 25000)
        if (!res.ok) { Diag.log("pencari", "search: HTTP ${res.code}"); return null }
        val json = res.json() ?: return null
        val rows = json.optJSONArray("tracks") ?: json.optJSONArray("items") ?: return null
        var best: JSONObject? = null
        var bestKey = -1L
        for (i in 0 until rows.length()) {
            val r = rows.optJSONObject(i) ?: continue
            val t = r.optString("title")
            val a = r.optString("artist")
            if (TgSession.titleShare(title, t) < MIN_MATCH) continue
            if (artist.isNotBlank() && TgSession.artistMatch(artist, "$a $t") < MIN_MATCH) continue
            val ms = r.optLong("durationMs", 0L)
            if (durationMs > 0 && ms > 0 && Math.abs(ms - durationMs) > maxOf(8000.0, durationMs * 0.06)) continue
            val lossless = r.optString("audioQuality").equals("LOSSLESS", true)
            val key = (if (lossless) 1L shl 40 else 0L) + r.optLong("size", 0L)
            if (key > bestKey) { bestKey = key; best = r }
        }
        val row = best ?: run { Diag.log("pencari", "no row matches \"$title\" by \"$artist\" among ${rows.length()}"); return null }
        val id = row.optString("id").ifBlank { return null }
        val s = Http.get("$base/eclipse/stream/${enc(id)}", timeoutMs = 40000)
        if (!s.ok) { Diag.log("pencari", "stream $id: HTTP ${s.code}"); return null }
        val url = s.json()?.optString("url").orEmpty().ifBlank { return null }
        val full = if (url.startsWith("http")) url else base + (if (url.startsWith("/")) "" else "/") + url
        val fmt = row.optString("format").uppercase().ifBlank { "FILE" }
        Diag.log("pencari", "found \"${row.optString("title")}\" $fmt (${row.optString("audioQuality")})")
        return full to fmt
    }
}
