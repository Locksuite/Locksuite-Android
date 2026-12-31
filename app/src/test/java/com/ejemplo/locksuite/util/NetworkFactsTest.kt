package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.NetworkFacts.Transport
import org.junit.Assert.assertEquals
import org.junit.Test

/** Los números son los de `ConnectivityManager.TYPE_*`, que es lo que contesta la consulta vieja. */
class NetworkFactsTest {

    @Test
    fun elTipoViejoDiceElMismoTransporte() {
        assertEquals(Transport.CELLULAR, NetworkFacts.transportOfType(0))
        assertEquals(Transport.WIFI, NetworkFacts.transportOfType(1))
        assertEquals(Transport.ETHERNET, NetworkFacts.transportOfType(9))
        assertEquals(Transport.VPN, NetworkFacts.transportOfType(17))
        assertEquals(Transport.OTHER, NetworkFacts.transportOfType(7))   // Bluetooth
    }
}
