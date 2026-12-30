package com.ejemplo.locksuite.util

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsWireTest {

    companion object {
        /** Consulta estándar con recursión pedida. [edns] agrega un registro OPT con ese tamaño. */
        fun query(name: String, type: Int = DnsWire.TYPE_A, id: Int = 0x1234, edns: Int? = null): ByteArray {
            val out = ByteArrayOutputStream()
            fun u16(v: Int) { out.write(v shr 8); out.write(v and 0xFF) }
            u16(id); u16(0x0100); u16(1); u16(0); u16(0); u16(if (edns != null) 1 else 0)
            name.split('.').forEach { label -> out.write(label.length); out.write(label.toByteArray()) }
            out.write(0)
            u16(type); u16(1)
            if (edns != null) {
                out.write(0); u16(41); u16(edns); u16(0); u16(0); u16(0)
            }
            return out.toByteArray()
        }

        /** Respuesta a [query] con [count] registros A (nombre comprimido, 16 bytes cada uno). */
        fun addressResponse(query: ByteArray, count: Int, flagsLow: Int = 0x80): ByteArray {
            val question = query.copyOf(DnsWire.questionEnd(query))
            val out = ByteArrayOutputStream()
            out.write(question)
            repeat(count) { i ->
                out.write(byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 203.toByte(), 0, 113, (i + 1).toByte()))
            }
            return out.toByteArray().also {
                it[2] = 0x81.toByte(); it[3] = flagsLow.toByte()
                it[6] = (count shr 8).toByte(); it[7] = count.toByte()
                it[8] = 0; it[9] = 0; it[10] = 0; it[11] = 0
            }
        }
    }

    @Test
    fun aceptaLaRespuestaDeLaMismaPreguntaAunqueCambieLaCaja() {
        val q = query("WhatsApp.net")
        val r = addressResponse(query("whatsapp.NET"), 1)
        assertTrue(DnsWire.isResponseTo(q, r))
    }

    @Test
    fun rechazaRespuestasAjenas() {
        val q = query("whatsapp.net")
        assertFalse("otro identificador", DnsWire.isResponseTo(q, addressResponse(query("whatsapp.net", id = 0x1235), 1)))
        assertFalse("otro dominio", DnsWire.isResponseTo(q, addressResponse(query("whatsapq.net"), 1)))
        assertFalse("otro tipo", DnsWire.isResponseTo(q, addressResponse(query("whatsapp.net", DnsWire.TYPE_AAAA), 1)))
        assertFalse("una consulta no es una respuesta", DnsWire.isResponseTo(q, q))
        assertFalse("cortada", DnsWire.isResponseTo(q, addressResponse(q, 1), 11))
        assertFalse("largo mentido", DnsWire.isResponseTo(q, addressResponse(q, 1), 9_999))
    }

    @Test
    fun aceptaErroresSinPregunta() {
        val q = query("whatsapp.net")
        val formErr = ByteArray(12).also { it[0] = 0x12; it[1] = 0x34; it[2] = 0x81.toByte(); it[3] = 0x81.toByte() }
        assertTrue(DnsWire.isResponseTo(q, formErr))
        formErr[3] = 0x80.toByte() // sin error y sin pregunta: no dice nada
        assertFalse(DnsWire.isResponseTo(q, formErr))
    }

    @Test
    fun leeElTamanoQueAnunciaElCliente() {
        assertNull(DnsWire.ednsPayloadSize(query("a.com")))
        assertEquals(1232, DnsWire.ednsPayloadSize(query("a.com", edns = 1232)))
        assertEquals("menos de 512 no existe", 512, DnsWire.ednsPayloadSize(query("a.com", edns = 100)))
    }

    @Test
    fun recortaConservandoDireccionesUtilizables() {
        val q = query("muchas-direcciones.com")
        val grande = addressResponse(q, 100, flagsLow = 0x80).also { it[2] = 0x83.toByte() } // TC=1
        val chica = DnsWire.shrinkAddressResponse(grande, 512)!!
        assertTrue(chica.size <= 512)
        assertFalse(DnsWire.isTruncated(chica))
        val kept = DnsWire.u16(chica, 6)
        assertEquals((512 - q.size) / 16, kept)
        assertEquals(q.size + kept * 16, chica.size)
        assertTrue(DnsWire.isResponseTo(q, chica))
    }

    @Test
    fun noRecortaLoQueQuedariaSinSentido() {
        val txt = query("a.com", type = 16)
        assertNull("un TXT incompleto engaña", DnsWire.shrinkAddressResponse(addressResponse(txt, 100), 512))
        val q = query("a.com")
        assertNull("sin direcciones no sirve", DnsWire.shrinkAddressResponse(addressResponse(q, 0), 512))
        assertNull("no entra ni una", DnsWire.shrinkAddressResponse(addressResponse(q, 3), q.size + 10))
    }

    @Test
    fun soportaBasuraSinExcepciones() {
        val random = java.util.Random(7)
        repeat(20_000) {
            val junk = ByteArray(random.nextInt(80)).also { random.nextBytes(it) }
            DnsWire.questionEnd(junk)
            if (junk.size >= 12) DnsWire.shrinkAddressResponse(junk, 512)
            DnsWire.ednsPayloadSize(junk)
            DnsWire.buildErrorResponse(junk, 2)
            DnsWire.isResponseTo(junk, junk.copyOf().also { if (it.size > 2) it[2] = 0x80.toByte() })
        }
    }

    @Test
    fun armaUnErrorQueContestaLaPregunta() {
        val q = query("a.com", edns = 1232)
        val e = DnsWire.buildErrorResponse(q, DnsWire.RCODE_SERVFAIL)
        assertNotNull(e)
        assertTrue(DnsWire.isResponseTo(q, e!!))
        assertEquals(2, DnsWire.rcode(e))
        assertEquals("el OPT de la consulta no se devuelve", DnsWire.questionEnd(q), e.size)
        assertArrayEquals(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0), e.copyOfRange(4, 12))
    }
}
