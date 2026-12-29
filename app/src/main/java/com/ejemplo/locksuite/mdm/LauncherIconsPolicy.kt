package com.ejemplo.locksuite.mdm

/**
 * Reglas puras (sin dependencias de Android) para los íconos independientes del lanzador:
 *  - Verificación Google (`.GoogleVerifyLauncherAlias`, habilitado por defecto en Manifest).
 *  - Tienda (`.PlayStoreLauncherAlias`, deshabilitado por defecto en Manifest; se habilita
 *    automáticamente cuando la Tienda está abierta y el usuario no decidió ocultarlo).
 */
object LauncherIconsPolicy {

    const val PREF_GOOGLE_VERIFY_ICON_VISIBLE = "user_google_verify_icon_visible"
    const val PREF_PLAY_STORE_ICON_VISIBLE = "user_play_store_icon_visible"

    const val DEFAULT_GOOGLE_VERIFY_ICON_VISIBLE = true
    const val DEFAULT_PLAY_STORE_ICON_VISIBLE = true

    const val GOOGLE_VERIFY_ALIAS = "com.ejemplo.locksuite.GoogleVerifyLauncherAlias"
    const val PLAY_STORE_ALIAS = "com.ejemplo.locksuite.PlayStoreLauncherAlias"

    // Equivalentes exactos a PackageManager.COMPONENT_ENABLED_STATE_*
    const val STATE_DEFAULT = 0
    const val STATE_ENABLED = 1
    const val STATE_DISABLED = 2

    fun shouldEnableGoogleVerifyIcon(
        userVisible: Boolean,
        purged: Boolean,
        offlineRom: Boolean
    ): Boolean = !purged && !offlineRom && userVisible

    fun shouldEnablePlayStoreIcon(
        storeOpen: Boolean,
        userVisible: Boolean,
        purged: Boolean,
        offlineRom: Boolean
    ): Boolean = !purged && !offlineRom && storeOpen && userVisible

    fun isComponentCurrentlyEnabled(
        currentSetting: Int,
        manifestDefaultEnabled: Boolean
    ): Boolean = when (currentSetting) {
        STATE_ENABLED -> true
        STATE_DISABLED -> false
        else -> manifestDefaultEnabled
    }

    fun needsComponentStateChange(
        currentSetting: Int,
        targetEnabled: Boolean,
        manifestDefaultEnabled: Boolean
    ): Boolean = isComponentCurrentlyEnabled(currentSetting, manifestDefaultEnabled) != targetEnabled
}
