package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política DNS pura (sin dependencias de Android) para bloquear fotos, banners
 * y recorridos 360° externos en **ZonaProp** (`com.zonaprop.android`).
 *
 *  - Fotos de avisos: `imgar.zonapropcdn.com` (y shards `img*`/`video*.zonapropcdn.com`).
 *  - Banners de portada: `img10.naventcdn.com` (y shards `img*`/`video*.naventcdn.com`).
 *  - Tours 360° externos embebidos en avisos: Matterport, Nodalview, Orbix360, etc.
 *  - NO toca `zonaprop.com.ar`, `m.zonaprop.com.ar` ni `static.*`.
 */
object ZonapropMediaPolicy {

    const val PREF_KEY = "zonaprop_images_blocked"
    const val FIELD_NAME = "zonapropImagesBlocked"
    const val CMD_ENABLE = "BLOCK_ZONAPROP_IMAGES"
    const val CMD_DISABLE = "UNBLOCK_ZONAPROP_IMAGES"
    const val DEFAULT_ENABLED = false

    val BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "imgar.zonapropcdn.com",
        "img10.naventcdn.com",
        "matterport.com",
        "nodalview.com",
        "orbix360.com",
        "paneek.net",
        "360.goterest.com",
        "kuula.co",
        "roundme.com"
    )

    private val BLOCKED_SET: Set<String> = BLOCKED_MEDIA_DOMAINS.toHashSet()
    private val BLOCKED_SUFFIXES: List<String> = BLOCKED_MEDIA_DOMAINS.map { ".$it" }

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean = false,
        isRomOffline: Boolean = false
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isBlockedMediaDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        if (norm in BLOCKED_SET) return true
        for (i in BLOCKED_SUFFIXES.indices) {
            if (norm.endsWith(BLOCKED_SUFFIXES[i])) return true
        }
        // Guard para shards dinámicos img*/video* en zonapropcdn.com y naventcdn.com
        if (norm.endsWith(".zonapropcdn.com")) {
            val sub = norm.removeSuffix(".zonapropcdn.com").substringAfterLast('.')
            if (sub.startsWith("img") || sub.startsWith("video")) return true
        }
        if (norm.endsWith(".naventcdn.com")) {
            val sub = norm.removeSuffix(".naventcdn.com").substringAfterLast('.')
            if (sub.startsWith("img") || sub.startsWith("video")) return true
        }
        return false
    }
}
