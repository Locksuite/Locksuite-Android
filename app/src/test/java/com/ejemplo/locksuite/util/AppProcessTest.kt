package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppProcessTest {

    @Test
    fun cadaProcesoPorSuNombre() {
        assertEquals("", AppProcess.suffixOf("com.ejemplo.locksuite"))
        assertEquals(AppProcess.SHOPPING, AppProcess.suffixOf("com.ejemplo.locksuite:shopping"))
        assertEquals(AppProcess.VERIFICATION, AppProcess.suffixOf("com.ejemplo.locksuite:verificacion"))
    }

    /** Ante la duda, el principal: es el que levanta la VPN. Quedarse sin filtro es peor que iniciar de más. */
    @Test
    fun loQueNoSeReconoceEsElPrincipal() {
        assertEquals("", AppProcess.suffixOf(""))
        assertEquals("", AppProcess.suffixOf("com.ejemplo.locksuite:otro"))
        assertEquals("", AppProcess.suffixOf("shopping"))
        assertTrue(AppProcess.isMain)
    }
}
