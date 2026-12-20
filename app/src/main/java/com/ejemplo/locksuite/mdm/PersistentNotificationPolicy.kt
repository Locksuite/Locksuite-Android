package com.ejemplo.locksuite.mdm

import android.content.Context
import android.content.Intent
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.util.PrefsHelper
import java.util.concurrent.ConcurrentHashMap

/**
 * Política de notificaciones persistentes de servicios gestionados (Watchdog, VPN y marca de agua).
 *
 * Por defecto está **desactivada (`false`)** para evitar que queden notificaciones fijas en la
 * barra de estado ("Filtro de Contenido LockSuite", "Protección del Sistema LockSuite"). Se puede
 * habilitar explícitamente desde la app o el panel web cuando se necesite modo clásico en primer
 * plano. Los avisos críticos puntuales (p. ej. accesibilidad caída o actualizaciones) siguen
 * funcionando aparte sin depender de este interruptor.
 */
object PersistentNotificationPolicy {

    const val KEY_PREF_PERSISTENT_NOTIFICATIONS = "persistent_notifications_enabled"
    const val KEY_POLICY_PERSISTENT_NOTIFICATIONS = "persistentNotificationsEnabled"
    const val EXTRA_REQUIRE_FOREGROUND = "com.ejemplo.locksuite.extra.REQUIRE_FOREGROUND"
    const val ACTION_SYNC_FOREGROUND = "com.ejemplo.locksuite.action.SYNC_FOREGROUND"

    private const val PENDING_FG_TTL_MS = 15_000L
    private val pendingForegroundStarts = ConcurrentHashMap<String, Long>()

    enum class ForegroundAction {
        PROMOTE_FOREGROUND,
        RUN_BACKGROUND_REMOVE_NOTIFICATION
    }

    /**
     * Decide qué debe hacer el servicio respecto al modo primer plano.
     */
    @JvmStatic
    fun computeForegroundAction(
        policyEnabled: Boolean,
        requiredByCallerFallback: Boolean
    ): ForegroundAction {
        return if (policyEnabled || requiredByCallerFallback) {
            ForegroundAction.PROMOTE_FOREGROUND
        } else {
            ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION
        }
    }

    /**
     * Si el interruptor está encendido en Android 8+, arrancamos directo con `startForegroundService()`.
     * Con el interruptor apagado intentamos `startService()` silencioso.
     */
    @JvmStatic
    fun shouldUseForegroundApiInitially(
        policyEnabled: Boolean,
        sdkInt: Int
    ): Boolean = policyEnabled && sdkInt >= 26

    /**
     * Cuando el interruptor está apagado pero Android 8+ rechaza `startService()` (equipo sin
     * whitelist de batería o restricción de fondo), caemos al arranque en primer plano como red
     * de seguridad para que el servicio no muera ni lance excepción fatal.
     */
    @JvmStatic
    fun shouldFallbackToForegroundApi(
        policyEnabled: Boolean,
        sdkInt: Int
    ): Boolean = !policyEnabled && sdkInt >= 26

    private fun monotonicNowMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    /**
     * Marca temporalmente que [className] fue lanzado con `startForegroundService()` para que su
     * `onCreate()` promueva inmediatamente incluso antes de llegar a `onStartCommand()`.
     */
    @JvmStatic
    fun markPendingForegroundStart(className: String, nowMs: Long = monotonicNowMs()) {
        pendingForegroundStarts[className] = nowMs
    }

    @JvmStatic
    fun clearPendingForegroundStart(className: String) {
        pendingForegroundStarts.remove(className)
    }

    @JvmStatic
    fun consumePendingForegroundStart(className: String, nowMs: Long = monotonicNowMs()): Boolean {
        val ts = pendingForegroundStarts.remove(className) ?: return false
        return nowMs - ts in 0L..PENDING_FG_TTL_MS
    }

    @JvmStatic
    fun isEnabled(context: Context): Boolean {
        return try {
            if (!LockSuiteApplication.isStorageUnlocked(context)) {
                false
            } else {
                PrefsHelper.getMdmPrefs(context)
                    .getBoolean(KEY_PREF_PERSISTENT_NOTIFICATIONS, false)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun shouldPromoteOnCreate(context: Context, serviceClassName: String): Boolean {
        return isEnabled(context) || consumePendingForegroundStart(serviceClassName)
    }

    @JvmStatic
    fun isActionSync(intent: Intent?): Boolean {
        return intent?.action == ACTION_SYNC_FOREGROUND
    }
}
