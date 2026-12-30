package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud
import com.ejemplo.locksuite.mdm.AppRequestManager.Veredicto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AppRequestManagerTest {

    private val amazon = "com.amazon.mShop.android.shopping"
    private val ahora = 1_800_000_000_000L

    /**
     * 30/12/2026 (B.173): en Android las mayúsculas cuentan. Pasar el paquete a minúsculas pedía una app que
     * no existe, y aprobarla en el panel no habilitaba nada.
     */
    @Test
    fun elPaqueteSeGuardaConSusMayusculas() {
        assertEquals(amazon, AppRequestManager.normalizarPaquete("  $amazon "))
        assertEquals("com_amazon_mShop_android_shopping", AppRequestManager.claveFirebase(amazon))
        assertEquals("com.UCMobile.intl", AppRequestManager.normalizarPaquete("com.UCMobile.intl"))
    }

    @Test
    fun loQueYaEstaPermitidoOPedidoSeReconoceAunqueTengaMayusculas() {
        assertEquals(Veredicto.YA_PERMITIDA, AppRequestManager.decidir(amazon, setOf(amazon), emptyList(), ahora))
        val pedida = Solicitud(packageName = amazon, estado = AppRequestManager.PENDIENTE, pedidaEnMs = ahora)
        assertEquals(Veredicto.YA_PEDIDA, AppRequestManager.decidir(amazon, emptySet(), listOf(pedida), ahora))
        assertEquals(Veredicto.OK, AppRequestManager.decidir(amazon, emptySet(), emptyList(), ahora))
    }

    @Test
    fun unTextoQueNoEsUnPaqueteSeRechazaYLaClaveNuncaRompeFirebase() {
        for (malo in listOf(null, "", "whatsapp", "com..x", "com.1abc", "com.a\$b", "com.a/b", "com.a[b]", "com.a#b", "com.ñandu.app", "com.a b")) {
            assertNull("$malo", AppRequestManager.normalizarPaquete(malo))
        }
        val clave = AppRequestManager.claveFirebase(amazon)
        for (c in listOf('.', '#', '$', '[', ']', '/')) assertFalse(clave.contains(c))
    }
}
