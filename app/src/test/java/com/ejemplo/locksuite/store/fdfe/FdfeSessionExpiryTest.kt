package com.ejemplo.locksuite.store.fdfe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El vencimiento de la sesión de Google Play no depende de que el reloj del celular esté bien (B.173). */
class FdfeSessionExpiryTest {

    private val servidor = 1_800_000_000_000L
    private val min = 60_000L

    private fun sesion(vence: Long) = FdfeSession(
        authToken = "ya29.test", gsfId = "1234abcd", consistencyToken = "", deviceConfigToken = "",
        dfeCookie = "", userAgent = "Android-Finsky/45.8", locale = "es-AR", expiresAtMs = vence, accountSlot = "a1"
    )

    @Test
    fun conElRelojBienDuraLoQueDiceElServidor() {
        assertEquals(servidor + 40 * min, FdfeSession.localExpiry(servidor + 40 * min, servidor, servidor))
    }

    @Test
    fun conElCelularAdelantadoLaSesionNoNaceVencida() {
        val local = servidor + 3 * 60 * min
        val vence = FdfeSession.localExpiry(servidor + 40 * min, servidor, local)
        assertEquals(local + 40 * min, vence)
        assertTrue(sesion(vence).isValid(local))
    }

    @Test
    fun conElCelularAtrasadoNoSeUsaUnaSesionYaVencida() {
        val local = servidor - 5 * 60 * min
        val vence = FdfeSession.localExpiry(servidor + 40 * min, servidor, local)
        assertTrue(sesion(vence).isValid(local))
        assertFalse(sesion(vence).isValid(local + 41 * min))
    }

    @Test
    fun sinHoraDelServidorODatoAbsurdoSeUsaElPlazoPorDefecto() {
        // Servidor anterior (no manda su hora) y reloj del equipo muy corrido, para los dos lados.
        val adelantado = servidor + 3 * 60 * min
        assertEquals(adelantado + FdfeSession.DEFAULT_TTL_MS, FdfeSession.localExpiry(servidor + 40 * min, 0L, adelantado))
        val atrasado = servidor - 3 * 60 * min
        assertEquals(atrasado + FdfeSession.DEFAULT_TTL_MS, FdfeSession.localExpiry(servidor + 40 * min, 0L, atrasado))
        // Respuesta sin vencimiento.
        assertEquals(servidor + FdfeSession.DEFAULT_TTL_MS, FdfeSession.localExpiry(0L, servidor, servidor))
        // Con el reloj bien y un servidor anterior, vale lo que dijo el servidor.
        assertEquals(servidor + 40 * min, FdfeSession.localExpiry(servidor + 40 * min, 0L, servidor))
    }
}
