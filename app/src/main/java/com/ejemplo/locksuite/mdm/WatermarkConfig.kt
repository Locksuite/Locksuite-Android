package com.ejemplo.locksuite.mdm

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * Configuración de la marca de agua ("סימן מים") y sus reglas.
 *
 * - Estilos: `CIRCLE` (sello circular "מוגן"), `LABEL` (etiqueta con perfil), `LOGO` (ícono + texto).
 * - Posición: 4 esquinas (`TOP_START`, `TOP_END`, `BOTTOM_START`, `BOTTOM_END`, respeta RTL).
 * - Opacidad: `15..100%` (por defecto `70%`).
 * - Aviso visual: si la marca está encendida y LockSuite está suspendido (o perdió Device Owner),
 *   el sello vira a rojo mostrando advertencia.
 */
object WatermarkConfig {

    const val PREF_ENABLED = "watermark_enabled"
    const val PREF_STYLE = "watermark_style"
    const val PREF_OPACITY = "watermark_opacity"
    const val PREF_POSITION = "watermark_position"
    const val PREF_SIZE = "watermark_size"

    const val FIELD_ENABLED = "watermarkEnabled"
    const val CMD_ENABLE = "ENABLE_WATERMARK"
    const val CMD_DISABLE = "DISABLE_WATERMARK"

    const val DEFAULT_ENABLED = false
    const val DEFAULT_OPACITY = 70
    const val MIN_OPACITY = 15

    enum class Style {
        CIRCLE,
        LABEL,
        LOGO;

        companion object {
            fun from(raw: String?): Style = entries.firstOrNull { it.name == raw } ?: CIRCLE
        }
    }

    enum class Position {
        TOP_START, TOP_END, BOTTOM_START, BOTTOM_END;

        companion object {
            fun from(raw: String?): Position = entries.firstOrNull { it.name == raw } ?: BOTTOM_END
        }
    }

    /** Escalas de tamaño del sello. */
    enum class Size(val scale: Float, val id: String) {
        SMALL(0.80f, "small"),
        MEDIUM(1.0f, "medium"),
        LARGE(1.30f, "large");

        companion object {
            fun fromId(raw: String?): Size {
                if (raw.isNullOrBlank()) return MEDIUM
                val normalized = raw.trim()
                return entries.firstOrNull {
                    it.id.equals(normalized, ignoreCase = true) ||
                        it.name.equals(normalized, ignoreCase = true)
                } ?: MEDIUM
            }
        }
    }

    /** Motivos de la evaluación pura de elegibilidad kosher del sello. */
    enum class Reason {
        OK,
        NOT_DEVICE_OWNER,
        SUSPENDED,
        BROWSERS_NOT_SUSPENDED,
        TEMP_INSTALL_ACTIVE,
        INSTALL_NOT_BLOCKED,
        UNKNOWN_SOURCES_NOT_BLOCKED
    }

    data class Eligibility(val allowed: Boolean, val reason: Reason)

    /**
     * Puerta de elegibilidad kosher pura (portada de Mikud v1.4/v1.5).
     *
     * Regla: `isDeviceOwner && !suspended && browsersSuspended && !tempInstallActive &&
     * (internetBlocked || (installAppsBlocked && unknownSourcesBlocked))`.
     */
    fun evaluateEligibility(
        isDeviceOwner: Boolean,
        suspended: Boolean,
        browsersSuspended: Boolean,
        tempInstallActive: Boolean,
        internetBlocked: Boolean,
        installAppsBlocked: Boolean,
        unknownSourcesBlocked: Boolean
    ): Eligibility = when {
        !isDeviceOwner -> Eligibility(false, Reason.NOT_DEVICE_OWNER)
        suspended -> Eligibility(false, Reason.SUSPENDED)
        !browsersSuspended -> Eligibility(false, Reason.BROWSERS_NOT_SUSPENDED)
        tempInstallActive -> Eligibility(false, Reason.TEMP_INSTALL_ACTIVE)
        !internetBlocked && !installAppsBlocked -> Eligibility(false, Reason.INSTALL_NOT_BLOCKED)
        !internetBlocked && !unknownSourcesBlocked -> Eligibility(false, Reason.UNKNOWN_SOURCES_NOT_BLOCKED)
        else -> Eligibility(true, Reason.OK)
    }

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context)

    fun isEnabled(context: Context): Boolean = try {
        LockSuiteApplication.isStorageUnlocked(context) &&
            prefs(context).getBoolean(PREF_ENABLED, DEFAULT_ENABLED)
    } catch (_: Throwable) {
        false
    }

    fun setEnabled(context: Context, value: Boolean) {
        try { prefs(context).edit().putBoolean(PREF_ENABLED, value).apply() } catch (_: Throwable) {}
    }

    fun getStyle(context: Context): Style =
        Style.from(try { prefs(context).getString(PREF_STYLE, null) } catch (_: Throwable) { null })

    fun setStyle(context: Context, style: Style) {
        try { prefs(context).edit().putString(PREF_STYLE, style.name).apply() } catch (_: Throwable) {}
    }

    fun getPosition(context: Context): Position =
        Position.from(try { prefs(context).getString(PREF_POSITION, null) } catch (_: Throwable) { null })

    fun setPosition(context: Context, position: Position) {
        try { prefs(context).edit().putString(PREF_POSITION, position.name).apply() } catch (_: Throwable) {}
    }

    fun getSize(context: Context): Size =
        Size.fromId(try { prefs(context).getString(PREF_SIZE, null) } catch (_: Throwable) { null })

    fun setSize(context: Context, size: Size) {
        try { prefs(context).edit().putString(PREF_SIZE, size.id).apply() } catch (_: Throwable) {}
    }

    fun getOpacity(context: Context): Int = try {
        clampOpacity(prefs(context).getInt(PREF_OPACITY, DEFAULT_OPACITY))
    } catch (_: Throwable) {
        DEFAULT_OPACITY
    }

    fun setOpacity(context: Context, pct: Int) {
        try { prefs(context).edit().putInt(PREF_OPACITY, clampOpacity(pct)).apply() } catch (_: Throwable) {}
    }

    fun clampOpacity(pct: Int): Int = pct.coerceIn(MIN_OPACITY, 100)

    fun checkEligibility(context: Context): Eligibility = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val p = prefs(context)
        val pm = PolicyManager(context)
        evaluateEligibility(
            isDeviceOwner = dpm.isDeviceOwnerApp(context.packageName),
            suspended = p.getBoolean("locksuite_suspended", false),
            browsersSuspended = pm.areBrowsersSuspended(),
            tempInstallActive = TempInstallWindowManager.isActive(context),
            internetBlocked = pm.isInternetBlocked(),
            installAppsBlocked = pm.isInstallAppsBlocked(),
            unknownSourcesBlocked = pm.isRestrictionEnabled(android.os.UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        )
    } catch (_: Throwable) {
        Eligibility(false, Reason.NOT_DEVICE_OWNER)
    }

    fun isProtectionActive(context: Context): Boolean = checkEligibility(context).allowed

    fun getProfileLabel(context: Context): String = try {
        val id = PolicyManager(context).getAppliedMasterProfileId()
        EnrollmentProfiles.byId(id)?.label ?: ""
    } catch (_: Throwable) {
        ""
    }
}
