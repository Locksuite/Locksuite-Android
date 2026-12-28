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

    fun getOpacity(context: Context): Int = try {
        clampOpacity(prefs(context).getInt(PREF_OPACITY, DEFAULT_OPACITY))
    } catch (_: Throwable) {
        DEFAULT_OPACITY
    }

    fun setOpacity(context: Context, pct: Int) {
        try { prefs(context).edit().putInt(PREF_OPACITY, clampOpacity(pct)).apply() } catch (_: Throwable) {}
    }

    fun clampOpacity(pct: Int): Int = pct.coerceIn(MIN_OPACITY, 100)

    fun isProtectionActive(context: Context): Boolean = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isDeviceOwnerApp(context.packageName) &&
            !prefs(context).getBoolean("locksuite_suspended", false)
    } catch (_: Throwable) {
        false
    }

    fun getProfileLabel(context: Context): String = try {
        val id = PolicyManager(context).getAppliedMasterProfileId()
        EnrollmentProfiles.byId(id)?.label ?: ""
    } catch (_: Throwable) {
        ""
    }
}
