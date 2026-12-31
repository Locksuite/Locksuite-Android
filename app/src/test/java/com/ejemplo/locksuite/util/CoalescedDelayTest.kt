package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 30/12/2026 (B.173): una ráfaga que no termina nunca no puede postergar la revisión para siempre. */
class CoalescedDelayTest {

    /** Simula el Handler: cada aviso reagenda; devuelve en qué momentos corrió la revisión. */
    private fun simular(avisos: List<Long>, quiet: Long, max: Long): List<Long> {
        val reloj = CoalescedDelay(quiet, max)
        val corridas = ArrayList<Long>()
        var vence: Long? = null
        for (t in avisos) {
            vence?.let { if (it <= t) { corridas.add(it); reloj.reset(); vence = null } }
            vence = t + reloj.onEvent(t)
        }
        vence?.let { corridas.add(it) }
        return corridas
    }

    @Test
    fun pantallaQueSeQuedaQuietaEsperaLoDeSiempre() {
        assertEquals(listOf(550L), simular(listOf(0L, 100L, 200L), quiet = 350L, max = 1_200L))
    }

    @Test
    fun conUnVideoEnPantallaSeRevisaIgual() {
        // Un aviso cada 100 ms durante 10 s: antes, cero revisiones hasta que el video parara.
        val corridas = simular((0L..10_000L step 100L).toList(), quiet = 300L, max = 1_200L)
        assertTrue("revisó ${corridas.size} veces", corridas.size in 7..10)
        corridas.zipWithNext().forEach { (a, b) -> assertTrue(b - a <= 1_400L) }
        assertTrue(corridas.first() <= 1_200L)
    }

    @Test
    fun despuesDeRevisarEmpiezaUnaRafagaNueva() {
        val reloj = CoalescedDelay(300L, 1_200L)
        assertEquals(300L, reloj.onEvent(1_000L))
        assertEquals(100L, reloj.onEvent(2_100L))
        assertEquals(0L, reloj.onEvent(2_500L))
        reloj.reset()
        assertEquals(300L, reloj.onEvent(2_600L))
    }

    @Test
    fun relojQueRetrocedeNoRompeNada() {
        val reloj = CoalescedDelay(300L, 1_200L)
        reloj.onEvent(5_000L)
        assertEquals(300L, reloj.onEvent(10L))
    }
}
