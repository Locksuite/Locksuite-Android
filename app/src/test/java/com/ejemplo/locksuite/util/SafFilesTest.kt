package com.ejemplo.locksuite.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** 30/12/2026 (B.173): elegir por error un video de 2 GB no puede agotar la memoria. */
class SafFilesTest {

    @Test
    fun leeEnteroUnArchivoNormalYUnoJustoEnElTope() {
        val datos = ByteArray(40_000) { (it % 251).toByte() }
        assertArrayEquals(datos, SafFiles.readBounded(ByteArrayInputStream(datos), 1_000_000))
        assertEquals(40_000, SafFiles.readBounded(ByteArrayInputStream(datos), 40_000).size)
        assertEquals(0, SafFiles.readBounded(ByteArrayInputStream(ByteArray(0))).size)
    }

    @Test
    fun unArchivoSinFinSeCortaEnElTope() {
        var pedidos = 0L
        val infinito = object : InputStream() {
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                pedidos += len
                return len
            }
        }
        try {
            SafFiles.readBounded(infinito, 2 * 1024 * 1024)
            fail("tenía que cortar")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("2 MB"))
        }
        assertTrue("leyó $pedidos", pedidos <= 2L * 1024 * 1024 + 16 * 1024)
    }
}
