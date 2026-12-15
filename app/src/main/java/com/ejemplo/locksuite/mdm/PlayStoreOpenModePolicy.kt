package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura (sin dependencias de Android) para el modo:
 * «Play Store abierta sin imágenes (solo apps autorizadas)» (B.156).
 *
 * Cuando está activo:
 *  - Google Play Store (`com.android.vending`) permanece visible y utilizable.
 *  - La Capa 2 (DNS) bloquea los CDN de imágenes/videos de Play Store antes de `INFRASTRUCTURE`.
 *  - `DISALLOW_INSTALL_APPS` se mantiene en `false` para que Play Store pueda instalar/actualizar,
 *    pero `PackageReceiver` exige lista blanca de paquetes (catálogo de Tienda + `allowed_packages`
 *    + lista blanca `STATE_ALLOW`) y suspende, oculta y desinstala al instante cualquier app no
 *    autorizada.
 *  - La Tienda de LockSuite (`PlayStoreActivity`) funciona como índice de apps autorizadas y abre
 *    directamente `market://details?id=<pkg>` en Play Store (sin pantalla negra) cuando Play Store
 *    está disponible en el equipo.
 */
object PlayStoreOpenModePolicy {

    const val PREF_KEY = "play_store_open_no_images"
    const val FIELD_NAME = "playStoreOpenNoImages"
    const val CMD_ENABLE = "ENABLE_PLAY_STORE_OPEN_NO_IMAGES"
    const val CMD_DISABLE = "DISABLE_PLAY_STORE_OPEN_NO_IMAGES"

    val BLOCKED_MEDIA_DOMAINS: List<String> = listOf(
        "play-lh.googleusercontent.com",
        "play-games.googleusercontent.com",
        "ytimg.com",
        "googlevideo.com"
    )

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        storeMode: String?,
        isRomOffline: Boolean = false
    ): Boolean = switchEnabled && !isRomOffline && PlayStoreCatalog.isOpen(storeMode)

    fun isBlockedMediaDomain(domain: String?): Boolean {
        val norm = domain?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        if (norm.isEmpty()) return false
        return BLOCKED_MEDIA_DOMAINS.any { d ->
            norm == d || norm.endsWith(".$d")
        }
    }

    fun shouldUseDirectPlayStore(
        openModeEffective: Boolean,
        playStoreAvailable: Boolean
    ): Boolean = openModeEffective && playStoreAvailable

    fun shouldEnforceProgrammaticInstall(
        installAppsBlockedAdmin: Boolean,
        openModeEffective: Boolean,
        hasLegacyAllowedApps: Boolean
    ): Boolean = openModeEffective || (installAppsBlockedAdmin && hasLegacyAllowedApps)

    fun shouldEnforcePackageAllowlist(
        installAppsBlockedAdmin: Boolean,
        installBlockedProgrammatic: Boolean,
        openModeEffective: Boolean,
        tempInstallActive: Boolean,
        surgicalActive: Boolean = false
    ): Boolean = !tempInstallActive &&
        (installAppsBlockedAdmin || installBlockedProgrammatic || openModeEffective || surgicalActive)
}
