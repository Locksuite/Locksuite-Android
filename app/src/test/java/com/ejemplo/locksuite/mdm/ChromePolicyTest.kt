package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromePolicyTest {

    @Test
    fun `apagado devuelve spec inactivo`() {
        val spec = ChromePolicy.buildPolicySpec(
            enabled = false,
            whitelistOnly = false,
            blockMercadoLibreClips = true
        )
        assertFalse(spec.active)
        assertTrue(spec.urlBlocklist.isEmpty())
        assertTrue(spec.urlAllowlist.isEmpty())
        assertEquals("[]", spec.urlBlocklistJson)
        assertEquals("[]", spec.urlAllowlistJson)
    }

    @Test
    fun `modo seguro activa SafeSearch YouTube estricto sin incognito DoH off y bloquea clips sin mlstatic`() {
        val spec = ChromePolicy.buildPolicySpec(
            enabled = true,
            whitelistOnly = false,
            blockMercadoLibreClips = true,
            blockedDomains = listOf("evil.example", "http2.mlstatic.com"),
            forceAllowedDomains = listOf("afip.gob.ar")
        )
        assertTrue(spec.active)
        assertTrue(spec.forceGoogleSafeSearch)
        assertEquals(2, spec.forceYouTubeRestrict)
        assertTrue(spec.disableSafeBrowsingProceedAnyway)
        assertEquals(1, spec.safeBrowsingProtectionLevel)
        assertEquals(1, spec.incognitoModeAvailability)
        assertEquals("off", spec.dnsOverHttpsMode)

        assertTrue(spec.urlBlocklist.contains("mercadolibre.com.ar/clips*"))
        assertTrue(spec.urlBlocklist.contains("mercadolibre.com.ar/mercado-play*"))
        assertTrue(spec.urlBlocklist.contains("evil.example"))
        assertFalse(spec.urlBlocklist.any { it.contains("mlstatic.com") })

        val blockJson = spec.urlBlocklistJson
        assertTrue(blockJson.startsWith("[") && blockJson.endsWith("]"))
        assertTrue(blockJson.contains("\"mercadolibre.com.ar/clips*\""))
        assertTrue(blockJson.contains("\"evil.example\""))
        assertFalse(blockJson.contains("mlstatic.com"))

        assertTrue(spec.urlAllowlist.contains("afip.gob.ar"))
        assertEquals("[\"afip.gob.ar\"]", spec.urlAllowlistJson)
    }

    @Test
    fun `modo solo lista blanca bloquea todo y permite dominios autorizados`() {
        val spec = ChromePolicy.buildPolicySpec(
            enabled = true,
            whitelistOnly = true,
            blockMercadoLibreClips = true,
            allowedDomains = listOf("banco.com.ar"),
            whitelistAllowedDomains = listOf("afip.gob.ar")
        )
        assertEquals("*", spec.urlBlocklist.first())
        assertTrue(spec.urlAllowlist.contains("banco.com.ar"))
        assertTrue(spec.urlAllowlist.contains("afip.gob.ar"))
    }

    @Test
    fun `sanitizePattern rechaza mlstatic y traversal`() {
        assertNull(ChromePolicy.sanitizePattern("http2.mlstatic.com"))
        assertNull(ChromePolicy.sanitizePattern("mlstatic.com/img"))
        assertNull(ChromePolicy.sanitizePattern("example.com/../x"))
        assertEquals("mercadolibre.com.ar/clips*", ChromePolicy.sanitizePattern("https://mercadolibre.com.ar/clips*"))
    }

    @Test
    fun `configFingerprint cambia cuando cambian las reglas`() {
        val a = ChromePolicy.configFingerprint(ChromePolicy.buildPolicySpec(true, false, true))
        val b = ChromePolicy.configFingerprint(ChromePolicy.buildPolicySpec(true, true, true))
        assertNotEquals(a, b)
        assertTrue(ChromePolicy.shouldSuspendSamsungBrowser(true, false, false))
        assertFalse(ChromePolicy.shouldSuspendSamsungBrowser(true, false, true))
    }
}
