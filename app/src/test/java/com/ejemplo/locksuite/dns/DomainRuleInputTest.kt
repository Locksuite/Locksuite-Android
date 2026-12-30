package com.ejemplo.locksuite.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 30/12/2026 (B.173): lo que se pega en el casillero de reglas DNS tiene que terminar siendo un dominio. */
class DomainRuleInputTest {

    private fun limpio(raw: String, rule: RuleType = RuleType.FORCE_BLOCK, aMano: Boolean = true): String? =
        DomainRuleInput.clean(raw, rule, aMano).domain

    private fun motivo(raw: String?, rule: RuleType = RuleType.FORCE_BLOCK, aMano: Boolean = true): String? =
        DomainRuleInput.clean(raw, rule, aMano).error

    @Test
    fun unaDireccionEnteraSeReduceASuDominio() {
        for (pegado in listOf(
            "ejemplo.com",
            "  Ejemplo.COM ",
            "https://ejemplo.com",
            "https://ejemplo.com/pagina?x=1#abajo",
            "http://usuario:clave@ejemplo.com:8080/a",
            "ejemplo.com:443",
            "*.ejemplo.com",
            "ejemplo.com."
        )) {
            assertEquals("ejemplo.com", limpio(pegado))
            assertNull(pegado, motivo(pegado))
        }
        assertEquals("cdn.ejemplo.com", limpio("//cdn.ejemplo.com/x.js".removePrefix("//")))
    }

    @Test
    fun unDominioConAcentosQuedaComoViajaEnLaRed() {
        assertEquals("xn--espaa-rta.com", limpio("España.com"))
        assertEquals(java.net.IDN.toASCII("דוגמה.co.il"), limpio("https://דוגמה.co.il/דף"))
    }

    @Test
    fun loQueNoEsUnDominioSeRechazaDiciendoPorQue() {
        for (malo in listOf(null, "", "   ", "https://", "ejemplo com", "a.com, b.com", "ej_emplo..com",
            "-ejemplo.com", "ejemplo-.com", "ejemplo.c%m", "192.168.0.1", "http://10.0.0.1/x", "a".repeat(64) + ".com")) {
            assertNull("$malo", DomainRuleInput.clean(malo, RuleType.FORCE_BLOCK, true).domain)
            assertNotNull("$malo", motivo(malo))
        }
    }

    @Test
    fun unaPalabraSolaNoAlcanzaPeroUnaTerminacionConPuntoSi() {
        assertNull(limpio("ejemplo"))
        assertEquals("xyz", limpio(".xyz"))
        assertEquals("xyz", limpio("*.xyz"))
        // Así queda guardada una terminación entera: al importar un perfil no se puede perder.
        assertEquals("xyz", limpio("xyz", aMano = false))
    }

    @Test
    fun noSePuedePermitirUnaTerminacionEntera() {
        for (allow in RuleType.values().filter { it.isAllowRule }) {
            for (amplio in listOf(".com", "*.xyz", "xyz", "com.ar", "*.co.il")) {
                assertNull("$amplio con $allow", limpio(amplio, allow, aMano = false))
            }
            assertEquals("banco.com.ar", limpio("https://banco.com.ar/login", allow))
        }
        // Bloquearla sí: es una decisión válida.
        assertEquals("com.ar", limpio("com.ar"))
    }
}
