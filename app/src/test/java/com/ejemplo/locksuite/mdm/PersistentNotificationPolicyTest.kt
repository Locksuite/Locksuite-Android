package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.ForegroundAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reglas puras de decisión para notificaciones persistentes de servicios gestionados
 * (`WatchdogForegroundService`, `KosherVpnService`, `WatermarkService`).
 *
 * Por defecto el interruptor `persistentNotificationsEnabled` está apagado: los servicios corren
 * con `startService()` sin notificación fija, salvo que el sistema rechace el arranque en segundo
 * plano (fallback obligatorio en Android 8+) o que el administrador encienda el interruptor.
 */
class PersistentNotificationPolicyTest {

    @Test
    fun apagadoYsinFallback_correSilenciosoYQuitaNotificacion() {
        assertEquals(
            ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION,
            PersistentNotificationPolicy.computeForegroundAction(
                policyEnabled = false,
                requiredByCallerFallback = false
            )
        )
    }

    @Test
    fun apagadoPeroConFallbackDeAndroid_promueveAPrimerPlanoParaNoCaer() {
        assertEquals(
            ForegroundAction.PROMOTE_FOREGROUND,
            PersistentNotificationPolicy.computeForegroundAction(
                policyEnabled = false,
                requiredByCallerFallback = true
            )
        )
    }

    @Test
    fun interruptorEncendido_siemprePromueveAPrimerPlano() {
        assertEquals(
            ForegroundAction.PROMOTE_FOREGROUND,
            PersistentNotificationPolicy.computeForegroundAction(
                policyEnabled = true,
                requiredByCallerFallback = false
            )
        )
        assertEquals(
            ForegroundAction.PROMOTE_FOREGROUND,
            PersistentNotificationPolicy.computeForegroundAction(
                policyEnabled = true,
                requiredByCallerFallback = true
            )
        )
    }

    @Test
    fun arranqueInicialUsaForegroundServiceSoloCuandoEstaEncendidoYApi26Plus() {
        assertFalse(PersistentNotificationPolicy.shouldUseForegroundApiInitially(false, 24))
        assertFalse(PersistentNotificationPolicy.shouldUseForegroundApiInitially(false, 26))
        assertFalse(PersistentNotificationPolicy.shouldUseForegroundApiInitially(false, 34))

        assertFalse(PersistentNotificationPolicy.shouldUseForegroundApiInitially(true, 25))
        assertTrue(PersistentNotificationPolicy.shouldUseForegroundApiInitially(true, 26))
        assertTrue(PersistentNotificationPolicy.shouldUseForegroundApiInitially(true, 34))
    }

    @Test
    fun fallbackSoloAplicaSiEstaApagadoYApi26Plus() {
        assertFalse(PersistentNotificationPolicy.shouldFallbackToForegroundApi(false, 25))
        assertTrue(PersistentNotificationPolicy.shouldFallbackToForegroundApi(false, 26))
        assertTrue(PersistentNotificationPolicy.shouldFallbackToForegroundApi(false, 35))

        assertFalse(PersistentNotificationPolicy.shouldFallbackToForegroundApi(true, 26))
        assertFalse(PersistentNotificationPolicy.shouldFallbackToForegroundApi(true, 34))
    }

    @Test
    fun marcaTemporalDeForegroundSeConsumeUnaSolaVezYExpira() {
        val svc = "com.ejemplo.locksuite.service.WatchdogForegroundService"
        PersistentNotificationPolicy.clearPendingForegroundStart(svc)

        PersistentNotificationPolicy.markPendingForegroundStart(svc, nowMs = 1_000L)
        assertTrue(PersistentNotificationPolicy.consumePendingForegroundStart(svc, nowMs = 2_000L))
        // Una vez consumida, la segunda lectura ya no la ve.
        assertFalse(PersistentNotificationPolicy.consumePendingForegroundStart(svc, nowMs = 2_001L))

        // Si pasan más de 15 s, expira sola.
        PersistentNotificationPolicy.markPendingForegroundStart(svc, nowMs = 1_000L)
        assertFalse(PersistentNotificationPolicy.consumePendingForegroundStart(svc, nowMs = 20_000L))
    }
}
