package com.watchuu.unitystream

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/** The user's choices, kept in the same preference file as the TMDB key. */
object UnityPrefs {
    /** What the settings dialog offers for [parallel]. */
    val PARALLEL_CHOICES = listOf(2, 4, 6, 8, 12, 16)
    private const val DEFAULT_PARALLEL = 8
    private const val MARKED_TTL_MS = 24 * 3600_000L

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null

    fun init(context: Context) {
        if (prefs != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences("unitystream", Context.MODE_PRIVATE)
    }

    /** How many extensions are searched at the same time. */
    var parallel: Int
        get() = (prefs?.getInt("parallel", DEFAULT_PARALLEL) ?: DEFAULT_PARALLEL).coerceIn(1, 32)
        set(v) {
            prefs?.edit()?.putInt("parallel", v)?.apply()
        }

    private fun names(raw: String?): List<String>? = raw?.let {
        runCatching {
            val a = JSONArray(it)
            (0 until a.length()).map { i -> a.optString(i) }.filter { n -> n.isNotBlank() }
        }.getOrNull()
    }

    /**
     * The extensions Unity Stream searches, in the order the user put them in the settings: the ones
     * at the top are asked first. null until the user changes the list, then every extension that can
     * hold the title is asked. Names not in this list (newly installed ones) are not searched.
     */
    var searchOrder: List<String>?
        get() = names(prefs?.getString("search_order", null))
        set(v) {
            val e = prefs?.edit() ?: return
            if (v == null) e.remove("search_order") else e.putString("search_order", JSONArray(v).toString())
            e.apply()
        }

    /** The ones in [searchOrder] that the user unticked. */
    var searchOff: Set<String>
        get() = names(prefs?.getString("search_off", null))?.toSet() ?: emptySet()
        set(v) {
            val e = prefs?.edit() ?: return
            if (v.isEmpty()) e.remove("search_off") else e.putString("search_off", JSONArray(v.toList()).toString())
            e.apply()
        }

    /** Close windows that other extensions open over a video. */
    var blockPopups: Boolean
        get() = prefs?.getBoolean("block_popups", true) ?: true
        set(v) {
            prefs?.edit()?.putBoolean("block_popups", v)?.apply()
        }

    /** CloudStream's own "sync watched episodes" switch, so turning it off also covers movies. */
    val appSyncEnabled: Boolean
        get() {
            val ctx = appContext ?: return true
            return runCatching {
                val name = "episode_sync_enabled_key"
                val id = ctx.resources.getIdentifier(name, "string", ctx.packageName)
                val key = if (id != 0) ctx.getString(id) else name
                ctx.getSharedPreferences(ctx.packageName + "_preferences", Context.MODE_PRIVATE).getBoolean(key, true)
            }.getOrDefault(true)
        }

    /** Whether this movie was already reported in the last day (pausing near the end must not report it twice). */
    fun recentlyMarked(movie: String): Boolean =
        System.currentTimeMillis() - (prefs?.getLong("simkl_marked_$movie", 0L) ?: 0L) < MARKED_TTL_MS

    fun setMarked(movie: String) {
        val p = prefs ?: return
        val now = System.currentTimeMillis()
        val edit = p.edit()
        p.all.forEach { (k, v) ->
            if (k.startsWith("simkl_marked_") && (v as? Long ?: 0L) < now - MARKED_TTL_MS) edit.remove(k)
        }
        edit.putLong("simkl_marked_$movie", now).apply()
    }
}