package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyHeritageMediaPolicyTest {

    @Test
    fun `blocks user photo, historical record and AI gallery CDNs`() {
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("sites-cf.mhcache.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("www.myheritageimages.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("cf.myheritageimages.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("records.myheritageimages.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("media.myheritage.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("photos.myheritage.com"))
        assertTrue(MyHeritageMediaPolicy.isBlockedMediaDomain("mh-site-files-5c53d6a9947c.s3.amazonaws.com"))
    }

    @Test
    fun `explicitly preserves cf mhcache com, mhcache root and core MyHeritage API`() {
        val allowed = listOf(
            "cf.mhcache.com",
            "sub.cf.mhcache.com",
            "mhcache.com",
            "www.myheritage.com",
            "familytree.myheritage.com",
            "fonts.googleapis.com",
            "www.google.com"
        )
        for (d in allowed) {
            assertFalse("MyHeritage shouldn't block $d", MyHeritageMediaPolicy.isBlockedMediaDomain(d))
        }
    }

    @Test
    fun `isEffectivelyActive respects switch, suspension and offline ROM`() {
        assertTrue(MyHeritageMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(MyHeritageMediaPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(MyHeritageMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(MyHeritageMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
    }
}
