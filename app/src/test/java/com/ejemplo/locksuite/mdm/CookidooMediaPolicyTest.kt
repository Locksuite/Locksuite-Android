package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookidooMediaPolicyTest {

    @Test
    fun `blocks dedicated Cloudinary media CDN and subdomains`() {
        assertTrue(CookidooMediaPolicy.isBlockedMediaDomain("assets.tmecosys.com"))
        assertTrue(CookidooMediaPolicy.isBlockedMediaDomain("ASSETS.TMECOSYS.COM."))
        assertTrue(CookidooMediaPolicy.isBlockedMediaDomain("cdn.assets.tmecosys.com"))
        assertTrue(CookidooMediaPolicy.isBlockedMediaDomain("media.tmecosys.com"))
        assertTrue(CookidooMediaPolicy.isBlockedMediaDomain("videos.tmecosys.com"))
    }

    @Test
    fun `preserves core Cookidoo API, UI bundles, fonts and unrelated services`() {
        val allowed = listOf(
            "cookidoo.es",
            "cookidoo.international",
            "cookidoo.thermomix.com",
            "es.tmmobile.vorwerk-digital.com",
            "patternlib-all.prod.external.eu-tm-prod.vorwerk-digital.com",
            "recipepublic-all.prod.external.eu-tm-prod.vorwerk-digital.com",
            "images.ctfassets.net",
            "www.google.com",
            "tmecosys.com"
        )
        for (d in allowed) {
            assertFalse("Cookidoo shouldn't block $d", CookidooMediaPolicy.isBlockedMediaDomain(d))
        }
        assertFalse(CookidooMediaPolicy.isBlockedMediaDomain(null))
        assertFalse(CookidooMediaPolicy.isBlockedMediaDomain(""))
    }

    @Test
    fun `isEffectivelyActive respects switch, suspension and offline ROM`() {
        assertTrue(CookidooMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(CookidooMediaPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(CookidooMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(CookidooMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
    }
}
