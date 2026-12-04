package com.watchuu.fantastic

data class FantasticSong(
    val id: String? = null,
    val name: String? = null,
    val artistName: String? = null,
    val albumName: String? = null,
    val durationMs: Long? = null,
    val artworkTemplate: String? = null,
    val isAlbum: Boolean = false
)
