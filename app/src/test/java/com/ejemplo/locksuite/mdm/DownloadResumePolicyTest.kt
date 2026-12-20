package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.DownloadResumePolicy.ContentRangeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadResumePolicyTest {

    private val validSha = "ABCDEF0123456789".repeat(4)

    @Test
    fun partialCacheFileName_validAndInvalidSha() {
        assertEquals("store_part_abcdef0123456789abcdef01.part", DownloadResumePolicy.partialCacheFileName("  $validSha  "))
        assertNull(DownloadResumePolicy.partialCacheFileName(null))
        assertNull(DownloadResumePolicy.partialCacheFileName(""))
        assertNull(DownloadResumePolicy.partialCacheFileName("abc123"))
        assertNull(DownloadResumePolicy.partialCacheFileName("z".repeat(64)))
    }

    @Test
    fun parseContentRange_parsesValidAndRejectsMalformed() {
        assertEquals(ContentRangeInfo(1024L, 2047L, 4096L), DownloadResumePolicy.parseContentRange("bytes 1024-2047/4096"))
        assertEquals(ContentRangeInfo(0L, 99L, -1L), DownloadResumePolicy.parseContentRange("  BYTES 0-99/* "))
        assertNull(DownloadResumePolicy.parseContentRange(null))
        assertNull(DownloadResumePolicy.parseContentRange(""))
        assertNull(DownloadResumePolicy.parseContentRange("bytes */4096"))
        assertNull(DownloadResumePolicy.parseContentRange("bytes 500-400/1000"))
        assertNull(DownloadResumePolicy.parseContentRange("bytes 0-1000/1000"))
        assertNull(DownloadResumePolicy.parseContentRange("items 0-10/20"))
    }

    @Test
    fun isEtagCompatible_handlesBlankWeakAndMismatch() {
        assertTrue(DownloadResumePolicy.isEtagCompatible(null, "\"abc\""))
        assertTrue(DownloadResumePolicy.isEtagCompatible("\"abc\"", null))
        assertTrue(DownloadResumePolicy.isEtagCompatible("  \"abc\" ", "\"abc\""))
        assertTrue(DownloadResumePolicy.isEtagCompatible("W/\"abc\"", "\"abc\""))
        assertFalse(DownloadResumePolicy.isEtagCompatible("\"abc\"", "\"def\""))
    }

    @Test
    fun shouldKeepPartialOnFailure_keepsOnlyTransientNetworkFailures() {
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("SocketTimeoutException", wasCancelled = true))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure(null, wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("   ", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("Error al descargar APK: HTTP 404", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("Error al descargar APK: HTTP 403", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("La huella SHA-256 no coincide", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("Espacio insuficiente en almacenamiento interno", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("Actualización cancelada", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("La app instalada tiene otra firma digital", wasCancelled = false))
        assertFalse(DownloadResumePolicy.shouldKeepPartialOnFailure("Error al instalar Foo: INSTALL_FAILED", wasCancelled = false))

        assertTrue(DownloadResumePolicy.shouldKeepPartialOnFailure("Error al descargar APK tras 4 intentos: Read timed out", wasCancelled = false))
        assertTrue(DownloadResumePolicy.shouldKeepPartialOnFailure("Descarga incompleta (1048576/5000000)", wasCancelled = false))
        assertTrue(DownloadResumePolicy.shouldKeepPartialOnFailure("Software caused connection abort", wasCancelled = false))
    }

    @Test
    fun retryBudgetAndBackoff_behaveAsExpected() {
        assertEquals(2_000L, DownloadResumePolicy.nextRetryDelayMs(0))
        assertEquals(2_000L, DownloadResumePolicy.nextRetryDelayMs(1))
        assertEquals(4_000L, DownloadResumePolicy.nextRetryDelayMs(2))
        assertEquals(8_000L, DownloadResumePolicy.nextRetryDelayMs(3))
        assertEquals(12_000L, DownloadResumePolicy.nextRetryDelayMs(4))
        assertEquals(12_000L, DownloadResumePolicy.nextRetryDelayMs(9))

        assertTrue(DownloadResumePolicy.canContinueRetrying(0, 0))
        assertTrue(DownloadResumePolicy.canContinueRetrying(11, 3))
        assertFalse(DownloadResumePolicy.canContinueRetrying(12, 0))
        assertFalse(DownloadResumePolicy.canContinueRetrying(2, 4))
    }

    @Test
    fun remainingBytesNeeded_clampsToZero() {
        assertEquals(0L, DownloadResumePolicy.remainingBytesNeeded(-1L, 100L))
        assertEquals(900L, DownloadResumePolicy.remainingBytesNeeded(1000L, 100L))
        assertEquals(0L, DownloadResumePolicy.remainingBytesNeeded(1000L, 1500L))
        assertEquals(1000L, DownloadResumePolicy.remainingBytesNeeded(1000L, -50L))
    }

    @Test
    fun parseContentRange416Total_extractsPositiveTotalAndRejectsInvalid() {
        assertEquals(4096L, DownloadResumePolicy.parseContentRange416Total("bytes */4096"))
        assertEquals(123456L, DownloadResumePolicy.parseContentRange416Total("  BYTES */123456 "))
        assertEquals(-1L, DownloadResumePolicy.parseContentRange416Total(null))
        assertEquals(-1L, DownloadResumePolicy.parseContentRange416Total(""))
        assertEquals(-1L, DownloadResumePolicy.parseContentRange416Total("bytes */0"))
        assertEquals(-1L, DownloadResumePolicy.parseContentRange416Total("bytes */*"))
        assertEquals(-1L, DownloadResumePolicy.parseContentRange416Total("bytes 0-10/100"))
    }
}
