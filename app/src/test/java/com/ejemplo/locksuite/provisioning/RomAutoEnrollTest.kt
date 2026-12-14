package com.ejemplo.locksuite.provisioning

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class RomAutoEnrollTest {

    @Test
    fun parsePinSeed_aceptaFormatoValidoConComentariosYEspacios() {
        val raw = """
            # Semilla de prueba
            
              sha256:MDEyMzQ1Njc4OWFiY2RlZg==:YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXowMTIzNDU=  
        """.trimIndent()
        val parsed = RomAutoEnroll.parsePinSeed(raw)
        assertNotNull(parsed)
        assertEquals("MDEyMzQ1Njc4OWFiY2RlZg==", parsed!!.first)
        assertEquals("YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXowMTIzNDU=", parsed.second)
    }

    @Test
    fun parsePinSeed_rechazaEntradasInvalidas() {
        assertNull(RomAutoEnroll.parsePinSeed(null))
        assertNull(RomAutoEnroll.parsePinSeed(""))
        assertNull(RomAutoEnroll.parsePinSeed("# solo comentario"))
        assertNull(RomAutoEnroll.parsePinSeed("md5:aaa:bbb"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:solo_dos_partes"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256::bbb"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:aaa:"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:aaa:bbb:extra"))
    }

    @Test
    fun isOfflineModeValue_detectaModoOfflineM36() {
        assertTrue(RomAutoEnroll.isOfflineModeValue("m36_kosher_offline"))
        assertTrue(RomAutoEnroll.isOfflineModeValue("  M36_KOSHER_OFFLINE \n"))
        assertFalse(RomAutoEnroll.isOfflineModeValue("kosher_estricto"))
        assertFalse(RomAutoEnroll.isOfflineModeValue(""))
        assertFalse(RomAutoEnroll.isOfflineModeValue(null))
    }

    @Test
    fun parsePinSeed_esquemaSha256CoincideConPinManager() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val samplePin = "9876"
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(salt)
            update(samplePin.toByteArray())
        }.digest()

        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val hashB64 = Base64.getEncoder().encodeToString(digest)
        val parsed = RomAutoEnroll.parsePinSeed("sha256:$saltB64:$hashB64")

        assertNotNull(parsed)
        val decodedSalt = Base64.getDecoder().decode(parsed!!.first)
        val recomputedHash = MessageDigest.getInstance("SHA-256").apply {
            update(decodedSalt)
            update(samplePin.toByteArray())
        }.digest()

        assertArrayEquals(digest, recomputedHash)
        assertEquals(hashB64, Base64.getEncoder().encodeToString(recomputedHash))
    }
}
