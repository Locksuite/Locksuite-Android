package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política DNS pura (sin dependencias de Android) para bloquear fotos y videos
 * en **Cookidoo / Thermomix** (`com.vorwerk.cookidoo`).
 *
 * Verificado en vivo (Chrome headless + simulación CDP):
 *  - Todas las fotos de recetas/ingredientes y los videos paso a paso / editoriales
 *    salen exclusivamente del CDN Cloudinary `assets.tmecosys.com`.
 *  - Dejar intactos `cookidoo.*`, `*.tmmobile.vorwerk-digital.com`,
 *    `patternlib-all.prod.external.eu-tm-prod.vorwerk-digital.com`,
 *    `recipepublic-all.prod.external.eu-tm-prod.vorwerk-digital.com` y
 *    `images.ctfassets.net` conserva el 100 % de texto, ingredientes, pasos, JS/CSS/fuentes y API.
 */
object CookidooMediaPolicy {

    const val PREF_KEY = "cookidoo_images_blocked"
    const val FIELD_NAME = "cookidooImagesBlocked"
    const val CMD_ENABLE = "BLOCK_COOKIDOO_IMAGES"
    const val CMD_DISABLE = "UNBLOCK_COOKIDOO_IMAGES"
    const val DEFAULT_ENABLED = false

    val BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "assets.tmecosys.com",
        "media.tmecosys.com",
        "videos.tmecosys.com"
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
        if (norm.isEmpty() || !norm.endsWith("tmecosys.com")) return false
        if (norm in BLOCKED_SET) return true
        for (i in BLOCKED_SUFFIXES.indices) {
            if (norm.endsWith(BLOCKED_SUFFIXES[i])) return true
        }
        return false
    }
}
