package com.ejemplo.locksuite.security

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SosReleaseTest {

    private fun testSeed(): ByteArray = ByteArray(32) { it.toByte() }

    private fun signWithSeed(seed: ByteArray, msg: ByteArray): ByteArray {
        val priv = Ed25519PrivateKeyParameters(seed, 0)
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(msg, 0, msg.size)
        return signer.generateSignature()
    }

    private fun pubFromSeed(seed: ByteArray): ByteArray =
        Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded

    @Test
    fun challengeRoundTripAndFields() {
        val did = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val nonce = ByteArray(SosRelease.NONCE_LEN) { (it + 10).toByte() }
        val ts = 1_760_000_000L
        val ttl = SosRelease.TTL_MINUTES

        val raw = SosRelease.buildChallengeBytes(did, nonce, ts, ttl)
        assertEquals(SosRelease.CHALLENGE_LEN, raw.size)
        assertEquals(SosRelease.VERSION, raw[0])

        val parsed = SosRelease.parseChallenge(raw)
        assertNotNull(parsed)
        assertArrayEquals(did, parsed!!.did)
        assertArrayEquals(nonce, parsed.nonce)
        assertEquals(ts, parsed.tsSeconds)
        assertEquals(ttl, parsed.ttlMin)

        val b64 = SosRelease.encodeBase64Url(raw)
        assertFalse(b64.contains('+'))
        assertFalse(b64.contains('/'))
        assertFalse(b64.contains('='))
        assertArrayEquals(raw, SosRelease.decodeBase64Url(b64))
    }

    @Test
    fun parseChallengeRejectsBadLengthOrVersion() {
        assertNull(SosRelease.parseChallenge(ByteArray(10)))
        val badVer = ByteArray(SosRelease.CHALLENGE_LEN)
        badVer[0] = 0x02
        assertNull(SosRelease.parseChallenge(badVer))
    }

    @Test
    fun expiryCheckHonorsWindow() {
        val did = ByteArray(SosRelease.DID_LEN)
        val nonce = ByteArray(SosRelease.NONCE_LEN)
        val ts = 1_760_000_000L
        val parsed = SosRelease.parseChallenge(SosRelease.buildChallengeBytes(did, nonce, ts, 60))!!
        assertFalse(SosRelease.isExpired(parsed, nowSec = ts + 3600L))
        assertTrue(SosRelease.isExpired(parsed, nowSec = ts + 3601L))
    }

    @Test
    fun ed25519VerifyAndDomainSeparation() {
        val seed = testSeed()
        val pub = pubFromSeed(seed)
        val did = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)
        val nonce = ByteArray(SosRelease.NONCE_LEN) { (it * 3).toByte() }
        val challenge = SosRelease.buildChallengeBytes(did, nonce, 1_760_000_000L, 1440)
        val msg = SosRelease.buildSignedMessage(challenge)

        val sig = signWithSeed(seed, msg)
        assertTrue(SosRelease.verifyEd25519(pub, msg, sig))

        // Tampered challenge must fail
        val tampered = challenge.copyOf()
        tampered[1] = (tampered[1].toInt() xor 0xFF).toByte()
        assertFalse(SosRelease.verifyEd25519(pub, SosRelease.buildSignedMessage(tampered), sig))

        // Wrong domain (e.g., MIKUD-SOS-v1) must fail
        val wrongDomainMsg = "MIKUD-SOS-v1".toByteArray(Charsets.US_ASCII) + challenge
        val wrongDomainSig = signWithSeed(seed, wrongDomainMsg)
        assertFalse(SosRelease.verifyEd25519(pub, msg, wrongDomainSig))

        // Wrong key must fail
        val otherPub = pubFromSeed(ByteArray(32) { (it + 1).toByte() })
        assertFalse(SosRelease.verifyEd25519(otherPub, msg, sig))
    }

    @Test
    fun crockford32ProducesCleanAlphabet() {
        val raw = ByteArray(SosRelease.CHALLENGE_LEN) { (it * 7).toByte() }
        val encoded = SosRelease.crockford32(raw)
        assertEquals(50, encoded.length)
        assertTrue(encoded.all { it in "0123456789ABCDEFGHJKMNPQRSTVWXYZ" })
    }
}
