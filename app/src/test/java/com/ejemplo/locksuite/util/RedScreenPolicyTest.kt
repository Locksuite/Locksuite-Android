package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.RedScreenPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class RedScreenPolicyTest {

    private fun decide(
        adminSession: Boolean = false,
        paused: Boolean = false,
        sinceLastMs: Long = 5_000L,
        screenOn: Boolean = true,
        ringingForMs: Long? = null,
        visible: Boolean = false,
    ) = RedScreenPolicy.decide(adminSession, paused, sinceLastMs, screenOn, ringingForMs, visible)

    @Test
    fun conElCelularEnUso_seAbreYSeQuedaAdelante() {
        assertEquals(Action.OPEN, decide())
        // Ya a la vista también se la pide, pero sin armarla de cero: puede haber una ventana flotante encima.
        assertEquals(Action.BRING_FORWARD, decide(visible = true))
    }

    @Test
    fun conLaPantallaApagada_noLaEnciende() {
        assertEquals(Action.NONE, decide(screenOn = false))
        assertEquals(Action.NONE, decide(screenOn = false, visible = true))
    }

    @Test
    fun mientrasSuenaUnaLlamada_noTapaElBotonDeAtender() {
        assertEquals(Action.NONE, decide(ringingForMs = 0))
        assertEquals(Action.NONE, decide(ringingForMs = 60_000))
        assertEquals(Action.OPEN, decide())
    }

    @Test
    fun siElAvisoDeLlamadaQuedaTrabado_vuelveIgual() {
        assertEquals(Action.OPEN, decide(ringingForMs = RedScreenPolicy.MAX_RING_MS))
    }

    @Test
    fun conSesionDeAdministradorOEnPausa_noAparece() {
        assertEquals(Action.NONE, decide(adminSession = true))
        assertEquals(Action.NONE, decide(paused = true))
    }

    @Test
    fun nuncaDosVecesPegadas() {
        assertEquals(Action.NONE, decide(sinceLastMs = RedScreenPolicy.MIN_GAP_MS))
        assertEquals(Action.OPEN, decide(sinceLastMs = RedScreenPolicy.MIN_GAP_MS + 1))
    }
}
