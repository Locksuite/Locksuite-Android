package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política DNS pura (sin dependencias de Android) para bloquear fotos de árboles,
 * registros históricos, galerías IA (LiveMemory) y archivos multimedia de usuarios
 * en **MyHeritage** (`air.com.myheritage.mobile`).
 *
 * ⚠️ NO incluir `cf.mhcache.com`, `mhcache.com` raíz ni `www.myheritage.com`:
 * `cf.mhcache.com` sirve JS/CSS web junto con banners promocionales y bloquearlo
 * rompería WebViews/login/pagos.
 */
object MyHeritageMediaPolicy {

    const val PREF_KEY = "myheritage_images_blocked"
    const val FIELD_NAME = "myheritageImagesBlocked"
    const val CMD_ENABLE = "BLOCK_MYHERITAGE_IMAGES"
    const val CMD_DISABLE = "UNBLOCK_MYHERITAGE_IMAGES"
    const val DEFAULT_ENABLED = false

    val BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "sites-cf.mhcache.com",
        "myheritageimages.com",
        "media.myheritage.com",
        "photos.myheritage.com",
        "mh-site-files-5c53d6a9947c.s3.amazonaws.com"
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
        // Nunca bloquear cf.mhcache.com ni mhcache.com raíz (sirven JS/CSS web).
        if (norm == "cf.mhcache.com" || norm.endsWith(".cf.mhcache.com") || norm == "mhcache.com") {
            return false
        }
        if (norm in BLOCKED_SET) return true
        for (i in BLOCKED_SUFFIXES.indices) {
            if (norm.endsWith(BLOCKED_SUFFIXES[i])) return true
        }
        return false
    }
}
