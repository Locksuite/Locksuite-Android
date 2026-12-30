package com.ejemplo.locksuite.security

import com.ejemplo.locksuite.util.LocaleManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Escalera de bloqueos del PIN (30/12/2026, B.173): 5, 10, 20, 40 y 60 minutos, como en el servidor. */
class PinLockoutTest {

    private val min = 60_000L

    @Test
    fun cadaBloqueoSeguidoDuraElDobleHastaUnaHora() {
        assertEquals(
            listOf(5L, 10L, 20L, 40L, 60L, 60L),
            (1..6).map { PinManager.lockoutDurationMs(it) / min }
        )
    }

    @Test
    fun elPrimeroSigueSiendoDeCincoMinutosYUnBloqueoAnteriorALaEscaleraTambien() {
        // rounds = 0: bloqueo puesto por una versión que todavía no anotaba las rondas.
        assertEquals(5 * min, PinManager.lockoutDurationMs(0))
        assertEquals(5 * min, PinManager.lockoutDurationMs(1))
    }

    @Test
    fun unaCantidadAbsurdaDeRondasNoDesborda() {
        assertEquals(60 * min, PinManager.lockoutDurationMs(1_000_000))
        assertEquals(60 * min, PinManager.lockoutDurationMs(Int.MAX_VALUE))
        assertEquals(5 * min, PinManager.lockoutDurationMs(Int.MIN_VALUE + 1))
    }

    @Test
    fun enRegimenNoSePuedenProbarMasDeCientoVeintePinPorDia() {
        val porDia = 24 * 60 * min / PinManager.lockoutDurationMs(100) *
            com.ejemplo.locksuite.util.Constants.MAX_ATTEMPTS
        assertTrue("$porDia intentos por día", porDia <= 120)
    }

    @Test
    fun elAvisoDiceLosMinutosQueFaltanDeVerdad() {
        assertTrue(LocaleManager.lockedForMinutes(20 * min).contains("20 min"))
        assertTrue(LocaleManager.lockedForMinutes(20 * min - 1).contains("20 min"))
        assertTrue(LocaleManager.lockedForMinutes(1L).contains("1 min"))
        assertTrue(LocaleManager.lockedForMinutes(0L).contains("1 min"))
    }
}
