package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 30/12/2026 (B.173): una app instalada mientras LockSuite no corría no puede quedar sin revisar. */
class MissedInstallSweepTest {

    private val guardadaEn = 1_800_000_000_000L
    private val conocidas = setOf("com.whatsapp", "com.waze")

    @Test
    fun encuentraSoloLoQueAparecioEnElMedio() {
        val ahora = mapOf(
            "com.whatsapp" to guardadaEn - 86_400_000L,
            "com.waze" to guardadaEn + 5_000L,
            "com.nueva" to guardadaEn + 60_000L
        )
        assertEquals(listOf("com.nueva"), MissedInstallSweep.missed(conocidas, guardadaEn, ahora))
    }

    @Test
    fun sinUnaListaAnteriorNoSeTocaNada() {
        val ahora = mapOf("com.nueva" to guardadaEn + 60_000L)
        assertTrue(MissedInstallSweep.missed(null, guardadaEn, ahora).isEmpty())
        assertTrue(MissedInstallSweep.missed(conocidas, 0L, ahora).isEmpty())
    }

    @Test
    fun unaAppQueYaEstabaDesdeAntesNoSeTomaPorNueva() {
        val ahora = mapOf("com.vieja" to guardadaEn - 86_400_000L)
        assertTrue(MissedInstallSweep.missed(conocidas, guardadaEn, ahora).isEmpty())
        // Una corrección de hora de unos minutos no la esconde.
        val casi = mapOf("com.nueva" to guardadaEn - 60_000L)
        assertEquals(listOf("com.nueva"), MissedInstallSweep.missed(conocidas, guardadaEn, casi))
    }
}
