package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityDebounceTest {

    private val d = AccessibilityDebounce()

    @Test
    fun alArrancarEnUnCelularLento_noSeLaDaPorCaida() {
        // Habilitada en Ajustes, y Android tarda 12 s en enlazarla: nunca llega a figurar como caída.
        for (t in 0L..11_500L step 1_500L) assertNull(d.read(running = false, enabled = true, now = 1_000 + t))
        assertTrue(d.unconfirmed)
        d.certain(running = true, enabled = true, now = 13_000)
        assertEquals(true, d.confirmed)
        assertFalse(d.unconfirmed)
    }

    @Test
    fun siNoSeEnlazaNunca_seSabeALos30Segundos() {
        d.read(running = false, enabled = true, now = 0)
        assertNull(d.read(running = false, enabled = true, now = AccessibilityDebounce.START_GRACE_MS - 1))
        assertEquals(false, d.read(running = false, enabled = true, now = AccessibilityDebounce.START_GRACE_MS))
    }

    @Test
    fun siLaApagaronEnAjustes_noHayPaciencia() {
        d.read(running = false, enabled = false, now = 0)
        assertNull(d.read(running = false, enabled = false, now = AccessibilityDebounce.CONFIRM_MS - 1))
        assertEquals(false, d.read(running = false, enabled = false, now = AccessibilityDebounce.CONFIRM_MS))
    }

    @Test
    fun siYaAndabaYSeCae_seSabeEnseguida() {
        d.read(running = true, enabled = true, now = 0)
        assertEquals(true, d.read(running = true, enabled = true, now = 1_200))
        assertEquals(true, d.read(running = false, enabled = true, now = 5_000))
        assertTrue(d.unconfirmed)
        assertEquals(false, d.read(running = false, enabled = true, now = 6_200))
    }

    @Test
    fun unAvisoCerteroSeCreeEnElActo_salvoQueRecienArranque() {
        // El arranque protegido se libera antes de que Android la enlace: eso no la da por caída.
        d.certain(running = false, enabled = true, now = 0)
        assertNull(d.confirmed)
        assertNull(d.read(running = false, enabled = true, now = 5_000))
        d.certain(running = false, enabled = true, now = 20_000)
        assertNull(d.confirmed)
        // Y tampoco le reinicia la cuenta: a los 30 s de la primera lectura ya se sabe.
        assertEquals(false, d.read(running = false, enabled = true, now = 30_000))

        val otro = AccessibilityDebounce()
        otro.certain(running = true, enabled = true, now = 0)
        assertEquals(true, otro.confirmed)
        otro.certain(running = false, enabled = true, now = 100)
        assertEquals(false, otro.confirmed)
    }

    @Test
    fun reiniciarElAntirrebote_noOlvidaLoQueYaSeSabia() {
        d.certain(running = true, enabled = true, now = 0)
        d.reset()
        assertFalse(d.unconfirmed)
        assertEquals(true, d.read(running = false, enabled = true, now = 100))
        assertEquals(false, d.read(running = false, enabled = true, now = 1_300))
    }
}
