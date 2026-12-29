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
        // 1. Fotos de comercios, lugares, reseñas, avatares y videos en Google Maps (54 hosts)
        "lh0.googleusercontent.com",
        "lh1.googleusercontent.com",
        "lh2.googleusercontent.com",
        "lh3.googleusercontent.com",
        "lh4.googleusercontent.com",
        "lh5.googleusercontent.com",
        "lh6.googleusercontent.com",
        "lh7.googleusercontent.com",
        "lh8.googleusercontent.com",
        "lh9.googleusercontent.com",
        "lh1.ggpht.com",
        "lh2.ggpht.com",
        "lh3.ggpht.com",
        "lh4.ggpht.com",
        "lh5.ggpht.com",
        "lh6.ggpht.com",
        "lh1.google.com",
        "lh2.google.com",
        "lh3.google.com",
        "lh4.google.com",
        "lh5.google.com",
        "lh6.google.com",
        "gp0.googleusercontent.com",
        "gp1.googleusercontent.com",
        "gp2.googleusercontent.com",
        "gp3.googleusercontent.com",
        "gp4.googleusercontent.com",
        "gp5.googleusercontent.com",
        "gp6.googleusercontent.com",
        "gp3.ggpht.com",
        "gp4.ggpht.com",
        "gp5.ggpht.com",
        "gp6.ggpht.com",
        "gm1.ggpht.com",
        "gm2.ggpht.com",
        "gm3.ggpht.com",
        "gm4.ggpht.com",
        "gm1.googleusercontent.com",
        "gm2.googleusercontent.com",
        "gm3.googleusercontent.com",
        "gm4.googleusercontent.com",
        "geo0.ggpht.com",
        "geo1.ggpht.com",
        "geo2.ggpht.com",
        "geo3.ggpht.com",
        "geo0.googleusercontent.com",
        "geo1.googleusercontent.com",
        "geo2.googleusercontent.com",
        "geo3.googleusercontent.com",
        "gz0.googleusercontent.com",
        "gz1.googleusercontent.com",
        "gz2.googleusercontent.com",
        "photos-ugc.l.googleusercontent.com",
        "fife.usercontent.google.com",
        // 2. Street View, panorámicas 360° e Immersive View 3D (31 hosts)
        "streetviewpixels-pa.googleapis.com",
        "streetviewpixels.googleapis.com",
        "streetviewpixels-pa.clients6.google.com",
        "streetviewpixels.clients6.google.com",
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
        "cbk0.googleapis.com",
        "cbk1.googleapis.com",
        "cbk2.googleapis.com",
        "cbk3.googleapis.com",
        "cbks0.clients6.google.com",
        "cbks1.clients6.google.com",
        "cbks2.clients6.google.com",
        "cbks3.clients6.google.com",
        "cbk0.clients6.google.com",
        "cbk1.clients6.google.com",
        "cbk2.clients6.google.com",
        "cbk3.clients6.google.com",
        "mw1.google.com",
        "mw2.google.com",
        "arvr.google.com",
        // 3. Miniaturas licenciadas / Knowledge Graph / videos en Maps (12 hosts)
        "t0.gstatic.com",
        "t1.gstatic.com",
        "t2.gstatic.com",
        "t3.gstatic.com",
        "encrypted-tbn0.gstatic.com",
        "encrypted-tbn1.gstatic.com",
        "encrypted-tbn2.gstatic.com",
        "encrypted-tbn3.gstatic.com",
        "encrypted-vtbn0.gstatic.com",
        "encrypted-vtbn1.gstatic.com",
        "encrypted-vtbn2.gstatic.com",
        "encrypted-vtbn3.gstatic.com",
        // 4. CDNs partner solo-foto de hoteles devueltos en búsquedas de Google Maps (4 hosts)
        "xx.bstatic.com",
        "q-xx.bstatic.com",
        "images.trvl-media.com",
        "static.cupid.travel"
    )

    private val BLOCKED_IMAGE_DOMAIN_SET: Set<String> = BLOCKED_IMAGE_DOMAINS.toHashSet()

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean = false,
        isRomOffline: Boolean = false
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isBlockedImageDomain(domain: String?): Boolean {
        if (domain.isNullOrEmpty()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        if (norm in BLOCKED_IMAGE_DOMAIN_SET) return true
        var dot = norm.indexOf('.')
        while (dot >= 0 && dot + 1 < norm.length) {
            if (norm.substring(dot + 1) in BLOCKED_IMAGE_DOMAIN_SET) return true
            dot = norm.indexOf('.', dot + 1)
        }
        return false
    }
}
