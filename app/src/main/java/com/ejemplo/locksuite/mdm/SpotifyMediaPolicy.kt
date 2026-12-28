package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política DNS para bloquear **imágenes, videos y Canvas de Spotify** manteniendo la **música
 * funcionando**.
 *
 * Solo bloquea los subdominios de CDN de portadas, fotos de artistas, mosaicos, videos y Canvas.
 * NUNCA bloquea la raíz `scdn.co` ni `audio-fa.scdn.co` / `audio-*.scdn.co`.
 */
object SpotifyMediaPolicy {

    const val PREF_KEY = "spotify_block_media"
    const val FIELD_NAME = "spotifyImagesBlocked"
    const val CMD_BLOCK = "BLOCK_SPOTIFY_IMAGES"
    const val CMD_UNBLOCK = "UNBLOCK_SPOTIFY_IMAGES"
    const val DEFAULT_ENABLED = false

    val BLOCK_DOMAINS: List<String> = listOf(
        "i.scdn.co",
        "mosaic.scdn.co",
        "seed-mix-image.spotifycdn.com",
        "charts-images.scdn.co",
        "lineup-images.scdn.co",
        "dailymix-images.scdn.co",
        "thisis-images.scdn.co",
        "newjams-images.scdn.co",
        "video-fa.scdn.co",
        "canvaz.scdn.co"
    )

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean,
        isRomOffline: Boolean
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isBlockedMediaDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        if (!norm.endsWith("scdn.co") && !norm.endsWith("spotifycdn.com")) return false
        return BLOCK_DOMAINS.any { norm == it || norm.endsWith(".$it") }
    }
}
