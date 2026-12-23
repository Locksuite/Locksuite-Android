package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura (sin dependencias de Android) para el bloqueo DNS de imágenes y videos
 * en las apps nativas de **SHEIN** y **AliExpress**.
 *
 * Bloquea únicamente subdominios dedicados exclusivamente a medios (fotos y videos),
 * dejando intactos todos los servidores de HTML, JS, CSS, fuentes y APIs para que las
 * apps sigan abriendo, buscando y comprando sin romper nada en el resto del equipo.
 *
 * Nota: No afecta a las Tiendas Seguras con IA (`:shopping`), porque LockSuite se
 * excluye de su propio túnel VPN en `KosherVpnService`.
 *
 * Mercado Libre NO se incluye aquí porque `http2.mlstatic.com` sirve fotos + JS/CSS/fuentes
 * de Mercado Libre y Mercado Pago en el mismo host (ya cubierto por la Tienda Segura IA y
 * por `MercadoLibreClipsPolicy` para los videos/clips).
 */
object ShopAppsNoImagesPolicy {

    const val PREF_SHEIN = "shein_images_blocked"
    const val FIELD_SHEIN = "sheinImagesBlocked"
    const val CMD_BLOCK_SHEIN = "BLOCK_SHEIN_IMAGES"
    const val CMD_UNBLOCK_SHEIN = "UNBLOCK_SHEIN_IMAGES"
    const val DEFAULT_SHEIN = false

    const val PREF_ALIEXPRESS = "aliexpress_images_blocked"
    const val FIELD_ALIEXPRESS = "aliExpressImagesBlocked"
    const val CMD_BLOCK_ALIEXPRESS = "BLOCK_ALIEXPRESS_IMAGES"
    const val CMD_UNBLOCK_ALIEXPRESS = "UNBLOCK_ALIEXPRESS_IMAGES"
    const val DEFAULT_ALIEXPRESS = false

    /**
     * Subdominios de SHEIN exclusivos de imágenes y videos.
     * NO incluye `m/ar/us/www/api-service.shein.com` ni `common/cjs/sheinm/sheinh5/shein/sheinsz/sc/armor.ltwebstatic.com`.
     */
    val SHEIN_BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "img.ltwebstatic.com",
        "video.ltwebstatic.com",
        "imgholder.ltwebstatic.com",
        "img.shein.com",
        "video.shein.com"
    )

    /**
     * Subdominios de AliExpress exclusivos de imágenes y videos.
     * NO incluye `assets.aliexpress-media.com`, `pdp.aliexpress-media.com`,
     * `assets/g/at.alicdn.com` ni dominios raíz (`aliexpress-media.com`, `alicdn.com`).
     */
    val ALIEXPRESS_BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "ae-pic-a1.aliexpress-media.com",
        "ae-pic-a2.aliexpress-media.com",
        "ae-pic-a3.aliexpress-media.com",
        "ae-pic-a4.aliexpress-media.com",
        "video.aliexpress-media.com",
        "ae01.alicdn.com",
        "ae02.alicdn.com",
        "ae03.alicdn.com",
        "ae04.alicdn.com",
        "ae05.alicdn.com",
        "img.alicdn.com",
        "gw.alicdn.com",
        "sc01.alicdn.com",
        "sc02.alicdn.com",
        "sc03.alicdn.com",
        "sc04.alicdn.com",
        "cbu01.alicdn.com",
        "cloud.video.taobao.com",
        "video.alibaba.com"
    )

    private val SHEIN_SET: Set<String> = SHEIN_BLOCKED_MEDIA_DOMAINS.toHashSet()
    private val SHEIN_SUFFIXES: List<String> = SHEIN_BLOCKED_MEDIA_DOMAINS.map { ".$it" }

    private val ALIEXPRESS_SET: Set<String> = ALIEXPRESS_BLOCKED_MEDIA_DOMAINS.toHashSet()
    private val ALIEXPRESS_SUFFIXES: List<String> = ALIEXPRESS_BLOCKED_MEDIA_DOMAINS.map { ".$it" }

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean = false,
        isRomOffline: Boolean = false
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isSheinBlockedMediaDomain(domain: String?): Boolean {
        if (domain.isNullOrEmpty()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        if (!norm.endsWith("ltwebstatic.com") && !norm.endsWith("shein.com")) return false
        if (norm in SHEIN_SET) return true
        for (i in SHEIN_SUFFIXES.indices) {
            if (norm.endsWith(SHEIN_SUFFIXES[i])) return true
        }
        // Guard para shards dinámicos img*.ltwebstatic.com / video*.ltwebstatic.com
        if (norm.endsWith(".ltwebstatic.com")) {
            val sub = norm.removeSuffix(".ltwebstatic.com").substringAfterLast('.')
            if (sub.startsWith("video") || sub.startsWith("img")) return true
        }
        return false
    }

    fun isAliExpressBlockedMediaDomain(domain: String?): Boolean {
        if (domain.isNullOrEmpty()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        if (!norm.endsWith("aliexpress-media.com") &&
            !norm.endsWith("alicdn.com") &&
            !norm.endsWith("taobao.com") &&
            !norm.endsWith("alibaba.com")
        ) {
            return false
        }
        if (norm in ALIEXPRESS_SET) return true
        for (i in ALIEXPRESS_SUFFIXES.indices) {
            if (norm.endsWith(ALIEXPRESS_SUFFIXES[i])) return true
        }
        // Guard para shards dinámicos ae-pic-*.aliexpress-media.com / video*.aliexpress-media.com
        if (norm.endsWith(".aliexpress-media.com")) {
            val sub = norm.removeSuffix(".aliexpress-media.com").substringAfterLast('.')
            if (sub.startsWith("ae-pic-") || sub.startsWith("video")) return true
        }
        return false
    }
}
