package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BetaUpdatePolicyTest {

    @Test
    fun `verifyCode acepta unicamente 1862`() {
        assertTrue(BetaUpdatePolicy.verifyCode("1862"))
        assertTrue(BetaUpdatePolicy.verifyCode(" 1862 "))
        assertFalse(BetaUpdatePolicy.verifyCode("1861"))
        assertFalse(BetaUpdatePolicy.verifyCode("01862"))
        assertFalse(BetaUpdatePolicy.verifyCode("18620"))
        assertFalse(BetaUpdatePolicy.verifyCode("abcd"))
        assertFalse(BetaUpdatePolicy.verifyCode(""))
        assertFalse(BetaUpdatePolicy.verifyCode(null))
    }

    @Test
    fun `normalizeChannel distingue beta y cae a stable`() {
        assertEquals(BetaUpdatePolicy.CHANNEL_BETA, BetaUpdatePolicy.normalizeChannel("beta"))
        assertEquals(BetaUpdatePolicy.CHANNEL_BETA, BetaUpdatePolicy.normalizeChannel(" BETA "))
        assertEquals(BetaUpdatePolicy.CHANNEL_STABLE, BetaUpdatePolicy.normalizeChannel("stable"))
        assertEquals(BetaUpdatePolicy.CHANNEL_STABLE, BetaUpdatePolicy.normalizeChannel(""))
        assertEquals(BetaUpdatePolicy.CHANNEL_STABLE, BetaUpdatePolicy.normalizeChannel(null))
        assertTrue(BetaUpdatePolicy.isBetaChannel("beta"))
        assertFalse(BetaUpdatePolicy.isBetaChannel("stable"))
    }
}
