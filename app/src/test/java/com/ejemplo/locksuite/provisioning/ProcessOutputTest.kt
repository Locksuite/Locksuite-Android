package com.ejemplo.locksuite.provisioning

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessOutputTest {

    /** Un proceso de Android 7: sin las dos funciones que recién llegaron con Android 8. */
    private class OldProcess(private val output: String, private val exitsAfterMs: Long) : Process() {
        private val start = System.nanoTime()
        var destroyed = false

        override fun getInputStream() = output.byteInputStream()
        override fun getErrorStream() = "".byteInputStream()
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("no se usa: podría esperar para siempre")
        override fun destroy() { destroyed = true }
        override fun exitValue(): Int {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (destroyed || elapsedMs >= exitsAfterMs) return 0
            throw IllegalThreadStateException()
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw NoSuchMethodError("waitFor")
        override fun destroyForcibly(): Process = throw NoSuchMethodError("destroyForcibly")
    }

    @Test
    fun enAndroid7_leeLaSalidaSinCerrarse() {
        assertEquals("5555\n", LocalProvisioningProbe.readProcessOutputBounded(OldProcess("5555\n", 60), 5_000))
    }

    @Test
    fun enAndroid7_siSeCuelgaLoCortaATiempo() {
        val proc = OldProcess("a medias", Long.MAX_VALUE)
        val start = System.nanoTime()
        assertNull(LocalProvisioningProbe.readProcessOutputBounded(proc, 100))
        assertTrue(proc.destroyed)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 4_000)
    }

    @Test
    fun laSalidaLargaSeRecorta() {
        val out = LocalProvisioningProbe.readProcessOutputBounded(OldProcess("x".repeat(10_000), 0), 5_000, maxBytes = 5_000)
        assertEquals(5_000, out?.length)
    }
}
