package com.ejemplo.locksuite.store.fdfe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayDirectUrlPolicyTest {

    @Test
    fun acceptsOnlyGooglePlayHttpsHosts() {
        assertNotNull(PlayDirectUrlPolicy.validateDownloadUrl("https://redirector.gvt1.com/edgedl/android/base.apk"))
        assertNotNull(PlayDirectUrlPolicy.validateDownloadUrl("https://r3---sn-ab.gvt2.com/apk"))
        assertNotNull(PlayDirectUrlPolicy.validateDownloadUrl("https://play.googleapis.com/download/by-token/download"))
        assertNotNull(PlayDirectUrlPolicy.validateDownloadUrl("https://dl.google.com/android/x.apk"))
        assertTrue(PlayDirectUrlPolicy.isCookieSafeHost("https://android.clients.google.com/dl"))
    }

    @Test
    fun rejectsHttpUserinfoNon443IpLiteralsAndForeignDomains() {
        val bad = listOf(
            "http://redirector.gvt1.com/base.apk",
            "https://evil.example.com/base.apk",
            "https://gvt1.com.evil.com/base.apk",
            "https://user:pass@redirector.gvt1.com/base.apk",
            "https://redirector.gvt1.com:8443/base.apk",
            "https://127.0.0.1/base.apk",
            "https://[::1]/base.apk",
            "https://redirector.gvt1.com/../secret"
        )
        for (u in bad) {
            assertNull(u, PlayDirectUrlPolicy.validateDownloadUrl(u))
            assertFalse(u, PlayDirectUrlPolicy.isCookieSafeHost(u))
        }
    }

    @Test
    fun fdfeHeadersIncludesSessionFields() {
        val s = FdfeSession(
            authToken = "ya29.test",
            gsfId = "1234abcd",
            consistencyToken = "cons-1",
            deviceConfigToken = "udc-1",
            dfeCookie = "cook-1",
            userAgent = "Android-Finsky/45.8",
            locale = "es-AR",
            expiresAtMs = 999999L,
            accountSlot = "a1"
        )
        val h = FdfeHeaders.buildFdfeHeaders(s, "application/x-protobuf")
        assertEquals("Bearer ya29.test", h["Authorization"])
        assertEquals("Android-Finsky/45.8", h["User-Agent"])
        assertEquals("1234abcd", h["X-DFE-Device-Id"])
        assertEquals("cons-1", h["X-DFE-Device-Checkin-Consistency-Token"])
        assertEquals("udc-1", h["X-DFE-Device-Config-Token"])
        assertEquals("cook-1", h["X-DFE-Cookie"])
        assertEquals("application/x-protobuf", h["Content-Type"])
    }
}
