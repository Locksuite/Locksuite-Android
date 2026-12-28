package com.ejemplo.locksuite.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinManagerCryptoTest {

    // Exact test vector shared with admin-backend/functions/pin_security.js and tools/test_pin_security.js
    private val saltB64 = "AAECAwQFBgcICQoLDA0ODw=="
    private val pin = "493817"
    private val expectedLegacyHash = "dTPzBbVQSGugCPTukSejxWbLzDJXoCaos96J1CxmH9o="

    @Test
    fun base64MatchesKnownVector() {
        val bytes = ByteArray(16) { it.toByte() }
        assertEquals(saltB64, PinManager.base64EncodeNoWrap(bytes))
        assertArrayEquals(bytes, PinManager.base64Decode(saltB64))
    }

    @Test
    fun legacySha256MatchesPinSecurityJsVector() {
        val salt = PinManager.base64Decode(saltB64)
        assertEquals(expectedLegacyHash, PinManager.hashPinLegacy(pin, salt))
        assertTrue(PinManager.matchesStored(pin, salt, expectedLegacyHash))
        assertFalse(PinManager.matchesStored("493818", salt, expectedLegacyHash))
    }

    @Test
    fun pbkdf2Sha256RoundTripAndRejection() {
        val salt = PinManager.base64Decode(saltB64)
        val stored = PinManager.hashPinPbkdf2(pin, salt)
        assertTrue(PinManager.isPbkdf2Format(stored))
        assertTrue(stored.startsWith("pbkdf2:sha256:120000:"))
        assertTrue(PinManager.matchesPbkdf2(pin, salt, stored))
        assertTrue(PinManager.matchesStored(pin, salt, stored))
        assertFalse(PinManager.matchesPbkdf2("493818", salt, stored))
        assertFalse(PinManager.matchesPbkdf2("", salt, stored))
    }

    @Test
    fun pbkdf2Sha1FallbackFormatVerifies() {
        val salt = PinManager.base64Decode(saltB64)
        val derived = PinManager.pbkdf2(pin, salt, 120_000, PinManager.PBKDF2_SHA1, 160)
        val stored = "pbkdf2:sha1:120000:" + PinManager.base64EncodeNoWrap(derived)
        assertTrue(PinManager.matchesPbkdf2(pin, salt, stored))
        assertFalse(PinManager.matchesPbkdf2("000000", salt, stored))
    }

    @Test
    fun malformedPbkdf2StringsFailClosed() {
        val salt = PinManager.base64Decode(saltB64)
        assertFalse(PinManager.matchesPbkdf2(pin, salt, "pbkdf2:"))
        assertFalse(PinManager.matchesPbkdf2(pin, salt, "pbkdf2:md5:120000:AAAA"))
        assertFalse(PinManager.matchesPbkdf2(pin, salt, "pbkdf2:sha256:10:AAAA"))
        assertFalse(PinManager.matchesPbkdf2(pin, salt, "pbkdf2:sha256:99999999:AAAA"))
        assertFalse(PinManager.matchesPbkdf2(pin, salt, "pbkdf2:sha256:notanint:AAAA"))
        assertFalse(PinManager.matchesPbkdf2(pin, salt, expectedLegacyHash))
    }

    @Test
    fun constantTimeEqualsEdgeCases() {
        assertTrue(PinManager.constantTimeEquals("abc", "abc"))
        assertTrue(PinManager.constantTimeEquals("", ""))
        assertFalse(PinManager.constantTimeEquals("abc", "abd"))
        assertFalse(PinManager.constantTimeEquals("abc", "abcd"))
    }
}
