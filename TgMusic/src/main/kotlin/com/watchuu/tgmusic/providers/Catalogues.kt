package com.watchuu.tgmusic.providers

import com.watchuu.tgmusic.core.Creds
import com.watchuu.tgmusic.core.MusicProvider

/** The catalogues songs can be searched in. Each can be switched on or off in settings. */
object Catalogues {
    val all: List<MusicProvider> = listOf(JioSaavn, Deezer, AppleMusic, SoundCloud, YtMusic)

    private fun key(id: String) = "catalogue.$id"

    fun isEnabled(id: String): Boolean = Creds.get(key(id)) != "off"

    fun setEnabled(id: String, on: Boolean) = Creds.set(key(id), if (on) null else "off")

    fun enabled(): List<MusicProvider> = all.filter { isEnabled(it.id) }

    fun byId(id: String): MusicProvider? = all.firstOrNull { it.id == id }
}
