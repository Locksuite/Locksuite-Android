package com.ejemplo.locksuite.shopping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RasterSnifferTest {

    private fun ascii(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun raw(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val gce = raw(0x21, 0xF9, 0x04, 0, 0, 0, 0, 0)
    private fun gif(frames: Int, bytesPerFrame: Int = 32): ByteArray {
        var out = ascii("GIF89a") + ByteArray(7)
        repeat(frames) { out = out + gce + ByteArray(bytesPerFrame) { 1 } }
        return out + ByteArray(16)
    }

    private fun chunk(type: String, size: Int) =
        raw((size ushr 24) and 0xFF, (size ushr 16) and 0xFF, (size ushr 8) and 0xFF, size and 0xFF) +
            ascii(type) + ByteArray(size) + ByteArray(4)

    private val pngHeader = raw(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + chunk("IHDR", 13)

    /** El segundo cuadro puede estar pasados los 256 KB: antes ya no se miraba y pasaba animado. */
    @Test
    fun unGifAnimadoSeReconoceAunqueElPrimerCuadroSeaEnorme() {
        assertFalse(RasterSniffer.isAnimated(gif(1)))
        assertTrue(RasterSniffer.isAnimated(gif(2)))
        assertTrue(RasterSniffer.isAnimated(gif(2, bytesPerFrame = 700 * 1024)))
    }

    @Test
    fun pngYWebpAnimadosSeReconocen() {
        assertFalse(RasterSniffer.isAnimated(pngHeader + chunk("IDAT", 40)))
        assertTrue(RasterSniffer.isAnimated(pngHeader + chunk("acTL", 8) + chunk("IDAT", 40)))
        val webp = ascii("RIFF") + ByteArray(4) + ascii("WEBPVP8X") + raw(10, 0, 0, 0)
        assertTrue(RasterSniffer.isAnimated(webp + raw(0x02) + ByteArray(12)))
        assertFalse(RasterSniffer.isAnimated(webp + raw(0x10) + ByteArray(12)))
    }

    @Test
    fun elContenidoMandaSobreLoQueDeclaraElServidor() {
        val pad = ByteArray(16)
        assertEquals("image/jpeg", RasterSniffer.sniffMime(raw(0xFF, 0xD8, 0xFF, 0xE0) + pad))
        assertEquals("image/avif", RasterSniffer.sniffMime(ByteArray(4) + ascii("ftypavif") + pad))
        assertEquals("image/heic", RasterSniffer.sniffMime(ByteArray(4) + ascii("ftypheic") + pad))
        assertNull(RasterSniffer.sniffMime(ascii("{\"ok\":true,\"x\":1}")))

        assertTrue(RasterSniffer.isVideo(ByteArray(4) + ascii("ftypisom") + pad))
        assertTrue(RasterSniffer.isVideo(raw(0x1A, 0x45, 0xDF, 0xA3) + pad))
        assertFalse(RasterSniffer.isVideo(ByteArray(4) + ascii("ftypavif") + pad))
        assertFalse(RasterSniffer.isVideo(ascii("{\"ok\":true,\"x\":1}")))
    }

    @Test
    fun unArchivoCortadoNoRompeNada() {
        val samples = listOf(gif(2), pngHeader + chunk("acTL", 8), ByteArray(4) + ascii("ftypavis"), raw(0x89, 0x50, 0x4E, 0x47))
        for (s in samples) for (n in 0..minOf(s.size, 64)) {
            val cut = s.copyOf(n)
            RasterSniffer.isAnimated(cut)
            RasterSniffer.sniffMime(cut)
            RasterSniffer.isVideo(cut)
        }
    }
}
