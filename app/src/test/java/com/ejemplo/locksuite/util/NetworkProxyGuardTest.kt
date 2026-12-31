package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.NetworkProxyGuard.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProxyGuardTest {

    private fun decide(wanted: Boolean, cut: Boolean = false, present: Boolean) =
        NetworkProxyGuard.decide(wanted, cut, present)

    @Test
    fun seAnulaSoloMientrasLaRedTieneProxy() {
        assertEquals(Action.PUT, decide(wanted = true, present = false))
        assertEquals(Action.NONE, decide(wanted = true, present = true))
        assertEquals(Action.REMOVE, decide(wanted = false, present = true))
        assertEquals(Action.NONE, decide(wanted = false, present = false))
    }

    @Test
    fun conInternetCortadoNoSeTocaElProxyQueLoCorta() {
        for (wanted in listOf(true, false)) for (present in listOf(true, false)) {
            assertEquals(Action.NONE, decide(wanted, cut = true, present = present))
        }
    }

    @Test
    fun enUnWifiCualquierProxySalteaElFiltro() {
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = false, host = "203.0.113.7", hasScript = false))
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = false, host = "192.168.43.1", hasScript = false))
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = false, host = "mi-proxy.example", hasScript = false))
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = false, host = "", hasScript = true))
        assertFalse(NetworkProxyGuard.skipsFilter(cellular = false, host = null, hasScript = false))
        assertFalse(NetworkProxyGuard.skipsFilter(cellular = false, host = " ", hasScript = false))
    }

    @Test
    fun enDatosMovilesNoSeTocaElProxyDeLaTelefonica() {
        for (propio in listOf("10.0.0.172", "172.16.1.1", "192.168.1.1", "100.64.3.3", "proxy.telefonica.example", null, "")) {
            assertFalse("$propio", NetworkProxyGuard.skipsFilter(cellular = true, host = propio, hasScript = false))
        }
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = true, host = "203.0.113.7", hasScript = false))
        assertTrue(NetworkProxyGuard.skipsFilter(cellular = true, host = "172.32.0.1", hasScript = false))
    }

    @Test
    fun soloCuentanComoPublicasLasDireccionesBienEscritas() {
        for (mal in listOf("1.2.3", "1.2.3.4.5", "1.2.3.256", "1.2.3.x", "1.2.3.", "0001.2.3.4", "-1.2.3.4", "224.0.0.1", "127.0.0.1", "169.254.1.1")) {
            assertFalse(mal, NetworkProxyGuard.isPublicIpv4(mal))
        }
    }
}
