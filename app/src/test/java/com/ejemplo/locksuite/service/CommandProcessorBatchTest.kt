package com.ejemplo.locksuite.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Un comando del panel para varias apps se aplica a TODAS, aunque alguna falle (30/12/2026, B.173). */
class CommandProcessorBatchTest {

    @Test
    fun siUnaFallaLasDemasSeAplicanIgual() {
        val aplicadas = mutableListOf<String>()
        val fallidas = CommandProcessor.failedPackages(listOf("a.uno", "b.dos", "c.tres")) { pkg ->
            if (pkg == "b.dos") {
                false
            } else {
                aplicadas.add(pkg)
                true
            }
        }
        assertEquals(listOf("a.uno", "c.tres"), aplicadas)
        assertEquals(listOf("b.dos"), fallidas)
    }

    @Test
    fun unaExcepcionCuentaComoFallaYNoFrenaALasDemas() {
        val aplicadas = mutableListOf<String>()
        val avisadas = mutableListOf<String>()
        val fallidas = CommandProcessor.failedPackages(
            listOf("a.uno", "b.dos"),
            onError = { pkg, e -> avisadas.add("$pkg: ${e.message}") }
        ) { pkg ->
            if (pkg == "a.uno") throw SecurityException("protegida")
            aplicadas.add(pkg)
        }
        assertEquals(listOf("b.dos"), aplicadas)
        assertEquals(listOf("a.uno"), fallidas)
        assertEquals(listOf("a.uno: protegida"), avisadas)
    }

    @Test
    fun elMotivoDiceCualesNoSePudieron() {
        assertNull(CommandProcessor.failedPackagesReason(emptyList(), 3))
        val una = CommandProcessor.failedPackagesReason(listOf("a.uno"), 1)
        assertTrue(una!!.contains("a.uno"))
        val varias = CommandProcessor.failedPackagesReason(listOf("b.dos", "d.cuatro"), 5)
        assertEquals("Aplicado a 3 de 5 apps. No se pudo: b.dos, d.cuatro", varias)
    }
}
