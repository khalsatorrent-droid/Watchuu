package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.MusicProvider

/** The catalogues songs can be searched in. Each can be switched on or off in settings. */
object Catalogues {
    val all: List<MusicProvider> = listOf(JioSaavn, Deezer, AppleMusic, Spotify, SoundCloud, YtMusic)

    private fun key(id: String) = "catalogue.$id"

    /** Apple Music is the metadata catalogue and is on unless switched off; the others are opt-in. */
    fun isEnabled(id: String): Boolean = when (Creds.get(key(id))) {
        "on" -> true
        "off" -> false
        else -> id == "apple"
    }

    fun setEnabled(id: String, on: Boolean) = Creds.set(key(id), if (on) "on" else "off")

    fun enabled(): List<MusicProvider> =
        all.filter { isEnabled(it.id) }.ifEmpty { listOf(AppleMusic) }

    fun byId(id: String): MusicProvider? = all.firstOrNull { it.id == id }
}
