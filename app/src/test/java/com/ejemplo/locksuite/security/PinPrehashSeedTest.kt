package com.ejemplo.locksuite.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinPrehashSeedTest {

    @Test
    fun isValidPrehashedSha256_acceptsValidAndRejectsInvalid() {
        val saltBytes = ByteArray(16) { (it + 1).toByte() }
        val saltB64 = PinManager.base64EncodeNoWrap(saltBytes)
        val hashB64 = PinManager.hashPinLegacy("482910", saltBytes)

        assertTrue(PinManager.isValidPrehashedSha256(hashB64, saltB64))
        assertTrue(PinManager.constantTimeEquals(hashB64, PinManager.hashPinLegacy("482910", saltBytes)))
        assertFalse(PinManager.constantTimeEquals(hashB64, PinManager.hashPinLegacy("482911", saltBytes)))

        // Rechaza PBKDF2 en el campo SHA-256
        val pbkdf2 = PinManager.hashPinPbkdf2("482910", saltBytes)
        assertFalse(PinManager.isValidPrehashedSha256(pbkdf2, saltB64))

        // Rechaza sal corta (< 8 bytes), hash de largo inválido, vacío y Base64 corrupto
        val shortSalt = PinManager.base64EncodeNoWrap(ByteArray(7))
        assertFalse(PinManager.isValidPrehashedSha256(hashB64, shortSalt))
        val badHash = PinManager.base64EncodeNoWrap(ByteArray(16))
        assertFalse(PinManager.isValidPrehashedSha256(badHash, saltB64))
        assertFalse(PinManager.isValidPrehashedSha256("", saltB64))
        assertFalse(PinManager.isValidPrehashedSha256("!!!notbase64!!!", saltB64))
    }

    @Test
    fun isValidPrehashedPbkdf2_validatesFormatIterationsAndLengths() {
        val saltBytes = ByteArray(16) { (it + 10).toByte() }
        val saltB64 = PinManager.base64EncodeNoWrap(saltBytes)
        val sha256Pbkdf2 = PinManager.hashPinPbkdf2("735912", saltBytes)

        assertTrue(PinManager.isValidPrehashedPbkdf2(sha256Pbkdf2, saltB64))
        assertTrue(PinManager.matchesPbkdf2("735912", saltBytes, sha256Pbkdf2))
        assertFalse(PinManager.matchesPbkdf2("735913", saltBytes, sha256Pbkdf2))

        // PBKDF2-HMAC-SHA1 válido (20 bytes)
        val sha1Derived = PinManager.pbkdf2("1234", saltBytes, 120_000, PinManager.PBKDF2_SHA1, 160)
        val sha1Hash = "pbkdf2:sha1:120000:" + PinManager.base64EncodeNoWrap(sha1Derived)
        assertTrue(PinManager.isValidPrehashedPbkdf2(sha1Hash, saltB64))
        assertTrue(PinManager.matchesPbkdf2("1234", saltBytes, sha1Hash))

        // Rechaza iteraciones < 10_000
        val lowIter = "pbkdf2:sha256:5000:" + PinManager.base64EncodeNoWrap(ByteArray(32))
        assertFalse(PinManager.isValidPrehashedPbkdf2(lowIter, saltB64))

        // Rechaza largo incorrecto
        val wrongLenSha256 = "pbkdf2:sha256:120000:" + PinManager.base64EncodeNoWrap(ByteArray(20))
        assertFalse(PinManager.isValidPrehashedPbkdf2(wrongLenSha256, saltB64))
        val wrongLenSha1 = "pbkdf2:sha1:120000:" + PinManager.base64EncodeNoWrap(ByteArray(32))
        assertFalse(PinManager.isValidPrehashedPbkdf2(wrongLenSha1, saltB64))

        // Rechaza sal corta, algoritmo desconocido, string sin prefijo
        val shortSalt = PinManager.base64EncodeNoWrap(ByteArray(4))
        assertFalse(PinManager.isValidPrehashedPbkdf2(sha256Pbkdf2, shortSalt))
        assertFalse(PinManager.isValidPrehashedPbkdf2("pbkdf2:md5:120000:" + PinManager.base64EncodeNoWrap(ByteArray(32)), saltB64))
        assertFalse(PinManager.isValidPrehashedPbkdf2(PinManager.hashPinLegacy("735912", saltBytes), saltB64))
    }
}
