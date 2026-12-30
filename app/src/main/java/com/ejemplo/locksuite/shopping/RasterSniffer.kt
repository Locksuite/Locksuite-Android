package com.ejemplo.locksuite.shopping

import java.util.Locale

/**
 * Reconoce qué es un archivo por sus primeros bytes, sin confiar en lo que declara el servidor.
 * Función pura (sin dependencias de Android).
 *
 * 30/12/2026 (B.173): el navegador muestra una imagen aunque el servidor diga que es otra cosa,
 * y reproduce todos los cuadros de una animada. Lo que el filtro no reconoce acá se entregaría
 * sin revisar, o se revisaría solo el primer cuadro.
 */
object RasterSniffer {

    private val STILL_BMFF_BRANDS = setOf("avif", "avis", "heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "miaf")

    /** Tipo de imagen según el contenido, o `null` si no es una imagen conocida. */
    fun sniffMime(bytes: ByteArray): String? {
        if (bytes.size < 12) return null
        return when {
            has(bytes, 0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
            isPng(bytes) -> "image/png"
            isGif(bytes) -> "image/gif"
            isWebP(bytes) -> "image/webp"
            has(bytes, 4, 'f', 't', 'y', 'p') && bmffBrand(bytes) in STILL_BMFF_BRANDS ->
                if (bmffBrand(bytes).startsWith("av")) "image/avif" else "image/heic"
            else -> null
        }
    }

    /** MP4/MOV o WebM/MKV, aunque vengan declarados como otra cosa. */
    fun isVideo(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (has(bytes, 0, 0x1A, 0x45, 0xDF, 0xA3)) return true
        return has(bytes, 4, 'f', 't', 'y', 'p') && bmffBrand(bytes) !in STILL_BMFF_BRANDS
    }

    fun isGif(bytes: ByteArray): Boolean = has(bytes, 0, 'G', 'I', 'F')

    /** ¿Trae más de un cuadro? Se mira el archivo entero: el segundo puede estar muy adentro. */
    fun isAnimated(bytes: ByteArray): Boolean = when {
        isGif(bytes) -> gifFrameCount(bytes, stopAt = 2) >= 2
        // Bloque VP8X con el bit de animación.
        isWebP(bytes) -> bytes.size > 20 && has(bytes, 12, 'V', 'P', '8', 'X') && (bytes[20].toInt() and 0x02) != 0
        isPng(bytes) -> isAnimatedPng(bytes)
        else -> bytes.size >= 12 && has(bytes, 4, 'f', 't', 'y', 'p') && bmffBrand(bytes) == "avis"
    }

    private fun isPng(bytes: ByteArray): Boolean = has(bytes, 0, 0x89, 0x50, 0x4E, 0x47)

    private fun isWebP(bytes: ByteArray): Boolean =
        has(bytes, 0, 'R', 'I', 'F', 'F') && has(bytes, 8, 'W', 'E', 'B', 'P')

    private fun bmffBrand(bytes: ByteArray): String =
        String(bytes, 8, 4, Charsets.ISO_8859_1).lowercase(Locale.ROOT)

    /** Cuenta los marcadores de control gráfico, uno por cuadro. */
    private fun gifFrameCount(bytes: ByteArray, stopAt: Int): Int {
        var frames = 0
        var i = 6
        while (i < bytes.size - 3) {
            if (has(bytes, i, 0x21, 0xF9, 0x04)) {
                if (++frames >= stopAt) return frames
                i += 8
            } else {
                i++
            }
        }
        return frames
    }

    /** PNG animado: el bloque `acTL` va antes del primer `IDAT`. */
    private fun isAnimatedPng(bytes: ByteArray): Boolean {
        var pos = 8
        while (pos + 8 <= bytes.size) {
            if (has(bytes, pos + 4, 'a', 'c', 'T', 'L')) return true
            if (has(bytes, pos + 4, 'I', 'D', 'A', 'T')) return false
            val length = ((bytes[pos].toLong() and 0xFF) shl 24) or ((bytes[pos + 1].toLong() and 0xFF) shl 16) or
                ((bytes[pos + 2].toLong() and 0xFF) shl 8) or (bytes[pos + 3].toLong() and 0xFF)
            val next = pos + 12L + length
            if (next > bytes.size) return false
            pos = next.toInt()
        }
        return false
    }

    private fun has(bytes: ByteArray, at: Int, vararg expected: Int): Boolean {
        if (at < 0 || bytes.size < at + expected.size) return false
        for (i in expected.indices) if (bytes[at + i] != expected[i].toByte()) return false
        return true
    }

    private fun has(bytes: ByteArray, at: Int, vararg expected: Char): Boolean {
        if (at < 0 || bytes.size < at + expected.size) return false
        for (i in expected.indices) if (bytes[at + i] != expected[i].code.toByte()) return false
        return true
    }
}
