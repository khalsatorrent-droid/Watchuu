package com.watchuu.tgmusic.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Small settings store shared by the catalogues and the Telegram session. */
object Creds {
    private const val FILE = "tgmusic_settings"
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    fun ready(): Boolean = prefs != null

    fun get(key: String, fallback: String? = null): String? =
        prefs?.getString(key, null)?.takeIf { it.isNotBlank() } ?: fallback

    fun set(key: String, value: String?) {
        val editor = prefs?.edit() ?: return
        if (value.isNullOrBlank()) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    fun has(key: String): Boolean = !get(key).isNullOrBlank()

    fun getJson(key: String): JSONObject? = get(key)?.let { jsonOrNull(it) }

    fun setJson(key: String, value: JSONObject?) = set(key, value?.toString())
}
