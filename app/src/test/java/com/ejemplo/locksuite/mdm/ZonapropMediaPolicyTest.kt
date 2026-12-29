package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZonapropMediaPolicyTest {

    @Test
    fun `blocks property photo CDNs, shards and external 360 tour providers`() {
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("imgar.zonapropcdn.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("img10.naventcdn.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("img2.zonapropcdn.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("video1.naventcdn.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("my.matterport.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("nodalview.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("orbix360.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("paneek.net"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("360.goterest.com"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("kuula.co"))
        assertTrue(ZonapropMediaPolicy.isBlockedMediaDomain("roundme.com"))
    }

    @Test
    fun `preserves ZonaProp site, mobile site, static assets and unrelated services`() {
        val allowed = listOf(
            "www.zonaprop.com.ar",
            "m.zonaprop.com.ar",
            "static.zonapropcdn.com",
            "static.naventcdn.com",
            "zonapropcdn.com",
            "naventcdn.com",
            "www.google.com",
            "mmg.whatsapp.net"
        )
        for (d in allowed) {
            assertFalse("ZonaProp shouldn't block $d", ZonapropMediaPolicy.isBlockedMediaDomain(d))
        }
    }

    @Test
    fun `isEffectivelyActive respects switch, suspension and offline ROM`() {
        assertTrue(ZonapropMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(ZonapropMediaPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(ZonapropMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(ZonapropMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
    }
}
