package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura (sin dependencias de Android) para el bloqueo DNS de imágenes,
 * miniaturas y panorámicas de Street View en Google Maps (B.159).
 *
 * Bloquea únicamente subdominios específicos de fotos de comercios, reseñas,
 * miniaturas y panorámicas 360°, dejando intactos los servidores de mapas base,
 * calles, satélite, rutas, GPS, búsqueda y horarios (`maps.google.com`,
 * `maps.googleapis.com`, `maps.gstatic.com`, `mt*.google.com`, `mts*.google.com`,
 * `khm*.google.com`, `khms*.google.com`, `places.googleapis.com`,
 * `directions.googleapis.com`), así como `googleusercontent.com`, `ggpht.com`,
 * `play-lh.googleusercontent.com`, Drive/Docs y adjuntos/inline de Gmail.
 *
 * En `KosherVpnService.handleDnsQuery()` corre DESPUÉS de `FORCE_BLOCK` /
 * `FORCE_ALLOW` personalizados (escape manual de emergencia) y ANTES de
 * `WhitelistCatalog.INFRASTRUCTURE` (que permite `googleusercontent.com`,
 * `ggpht.com`, `googleapis.com` y `gstatic.com`).
 */
object MapsNoImagesPolicy {

    const val PREF_KEY = "maps_images_blocked"
    const val FIELD_NAME = "mapsImagesBlocked"
    const val CMD_ENABLE = "BLOCK_MAPS_IMAGES"
    const val CMD_DISABLE = "UNBLOCK_MAPS_IMAGES"
    const val DEFAULT_ENABLED = true

    val BLOCKED_IMAGE_DOMAINS: List<String> = listOf(
        // Fotos de comercios, lugares, reseñas, avatares y videos en Google Maps
        "lh1.googleusercontent.com",
        "lh2.googleusercontent.com",
        "lh3.googleusercontent.com",
        "lh4.googleusercontent.com",
        "lh5.googleusercontent.com",
        "lh6.googleusercontent.com",
        "lh1.ggpht.com",
        "lh2.ggpht.com",
        "lh3.ggpht.com",
        "lh4.ggpht.com",
        "lh5.ggpht.com",
        "lh6.ggpht.com",
        "gp3.googleusercontent.com",
        "gp4.googleusercontent.com",
        "gp5.googleusercontent.com",
        "gp6.googleusercontent.com",
        // Miniaturas de fotos y proxies de Street View
        "geo0.ggpht.com",
        "geo1.ggpht.com",
        "geo2.ggpht.com",
        "geo3.ggpht.com",
        // Miniaturas dinámicas y panorámicas 360° de Street View
        "streetviewpixels-pa.googleapis.com",
        "cbks0.google.com",
        "cbks1.google.com",
        "cbks2.google.com",
        "cbks3.google.com",
        "cbk0.google.com",
        "cbk1.google.com",
        "cbk2.google.com",
        "cbk3.google.com",
        "cbks0.googleapis.com",
        "cbks1.googleapis.com",
        "cbks2.googleapis.com",
        "cbks3.googleapis.com",
        // Miniaturas licenciadas / Knowledge Graph de fichas de lugares en Maps
        "t0.gstatic.com",
        "t1.gstatic.com",
        "t2.gstatic.com",
        "t3.gstatic.com",
        "encrypted-tbn0.gstatic.com",
        "encrypted-tbn1.gstatic.com",
        "encrypted-tbn2.gstatic.com",
        "encrypted-tbn3.gstatic.com"
    )

    private val BLOCKED_IMAGE_DOMAIN_SET: Set<String> = BLOCKED_IMAGE_DOMAINS.toHashSet()
    private val BLOCKED_IMAGE_SUBDOMAIN_SUFFIXES: List<String> = BLOCKED_IMAGE_DOMAINS.map { ".$it" }

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean = false,
        isRomOffline: Boolean = false
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isBlockedImageDomain(domain: String?): Boolean {
        if (domain.isNullOrEmpty()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        // Compuerta rápida por sufijos padre para evitar recorrer la lista en tráfico ajeno.
        if (!norm.endsWith("googleusercontent.com") &&
            !norm.endsWith("ggpht.com") &&
            !norm.endsWith("googleapis.com") &&
            !norm.endsWith("google.com") &&
            !norm.endsWith("gstatic.com")
        ) {
            return false
        }
        if (norm in BLOCKED_IMAGE_DOMAIN_SET) return true
        for (i in BLOCKED_IMAGE_SUBDOMAIN_SUFFIXES.indices) {
            if (norm.endsWith(BLOCKED_IMAGE_SUBDOMAIN_SUFFIXES[i])) return true
        }
        return false
    }
}
