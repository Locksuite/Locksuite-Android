package com.ejemplo.locksuite.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.ejemplo.locksuite.mdm.PersistentNotificationPolicy
import com.ejemplo.locksuite.service.KosherVpnService
import com.ejemplo.locksuite.service.WatchdogForegroundService
import com.ejemplo.locksuite.service.WatermarkService

/**
 * Inicia los servicios gestionados de LockSuite (`WatchdogForegroundService`, `KosherVpnService`,
 * `WatermarkService`) respetando [PersistentNotificationPolicy].
 *
 * Con la política apagada (por defecto), intenta `startService()` para evitar mostrar las
 * notificaciones persistentes del sistema/VPN en equipos en whitelist o con Accesibilidad/VpnService
 * activos. Si Android 8+ bloquea el arranque silencioso (`IllegalStateException` / `SecurityException`),
 * hace fallback automático a `startForegroundService()` para no perder protección.
 */
object ManagedServiceStarter {

    private const val TAG = "ManagedServiceStarter"

    @JvmStatic
    fun start(context: Context, serviceIntent: Intent) {
        val policyEnabled = PersistentNotificationPolicy.isEnabled(context)
        val targetClassName = serviceIntent.component?.className

        if (PersistentNotificationPolicy.shouldUseForegroundApiInitially(policyEnabled, Build.VERSION.SDK_INT)) {
            serviceIntent.putExtra(PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND, true)
            if (targetClassName != null) {
                PersistentNotificationPolicy.markPendingForegroundStart(targetClassName)
            }
            try {
                context.startForegroundService(serviceIntent)
            } catch (e: Exception) {
                if (targetClassName != null) {
                    PersistentNotificationPolicy.clearPendingForegroundStart(targetClassName)
                }
                Log.w(TAG, "No se pudo iniciar en primer plano ${targetClassName ?: serviceIntent}: ${e.message}")
            }
            return
        }

        serviceIntent.putExtra(PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND, false)
        try {
            context.startService(serviceIntent)
        } catch (e: IllegalStateException) {
            fallbackForeground(context, serviceIntent, targetClassName, e)
        } catch (e: SecurityException) {
            fallbackForeground(context, serviceIntent, targetClassName, e)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar servicio ${targetClassName ?: serviceIntent}: ${e.message}")
        }
    }

    private fun fallbackForeground(
        context: Context,
        serviceIntent: Intent,
        targetClassName: String?,
        cause: Exception
    ) {
        if (!PersistentNotificationPolicy.shouldFallbackToForegroundApi(
                policyEnabled = PersistentNotificationPolicy.isEnabled(context),
                sdkInt = Build.VERSION.SDK_INT
            )
        ) {
            Log.w(TAG, "Fallo startService para ${targetClassName ?: serviceIntent}: ${cause.message}")
            return
        }
        Log.w(
            TAG,
            "startService rechazado para ${targetClassName ?: serviceIntent}; " +
                "usando fallback foreground: ${cause.message}"
        )
        serviceIntent.putExtra(PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND, true)
        if (targetClassName != null) {
            PersistentNotificationPolicy.markPendingForegroundStart(targetClassName)
        }
        try {
            context.startForegroundService(serviceIntent)
        } catch (fgEx: Exception) {
            if (targetClassName != null) {
                PersistentNotificationPolicy.clearPendingForegroundStart(targetClassName)
            }
            Log.w(TAG, "Fallback foreground tambien bloqueado para ${targetClassName ?: serviceIntent}: ${fgEx.message}")
        }
    }

    /**
     * Sincroniza inmediatamente el modo primer plano / silencioso en los servicios activos del
     * proceso tras un cambio de configuración, sin reiniciar el túnel ni detener el Watchdog.
     */
    @JvmStatic
    fun syncRunningServices() {
        try {
            WatchdogForegroundService.syncForegroundIfRunning()
        } catch (e: Exception) {
            Log.w(TAG, "Error sincronizando foreground de Watchdog: ${e.message}")
        }
        try {
            KosherVpnService.syncForegroundIfRunning()
        } catch (e: Exception) {
            Log.w(TAG, "Error sincronizando foreground de KosherVPN: ${e.message}")
        }
        try {
            WatermarkService.syncForegroundIfRunning()
        } catch (e: Exception) {
            Log.w(TAG, "Error sincronizando foreground de Watermark: ${e.message}")
        }
    }
}
