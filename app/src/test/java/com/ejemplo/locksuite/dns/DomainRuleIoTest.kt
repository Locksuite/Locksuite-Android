package com.ejemplo.locksuite.dns

import com.ejemplo.locksuite.mdm.WebViewPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainRuleIoTest {

    @Test
    fun exportAndParse_roundTripSortsAndResolvesConflictsFailClosed() {
        val exported = DomainRuleIo.export(
            allowed = setOf("www.google.com", "example.com", "both.example.org"),
            blocked = setOf("blocked.example.net", "both.example.org")
        )
        assertTrue(exported.startsWith(DomainRuleIo.HEADER))
        assertTrue(exported.contains("[ALLOW]"))
        assertTrue(exported.contains("[BLOCK]"))

        val parsed = DomainRuleIo.parse(exported)
        assertEquals(setOf("example.com", "www.google.com"), parsed.allowed)
        assertEquals(setOf("blocked.example.net", "both.example.org"), parsed.blocked)
        assertEquals(0, parsed.skippedLines)
    }

    @Test
    fun parse_supportsBomCommentsInlinePrefixesAndUrls() {
        val input = """
            |﻿ # comentario inicial
            |; otro comentario
            |// tercer comentario
            |allow: https://WWW.GOOGLE.COM/maps?foo=1
            |+example.com # inline
            |block: bad.example.org:443/path
            |-evil.example.net
            |sin-seccion.com
            |*.wildcard.com
            |cloudfront.net
        """.trimMargin()

        val parsed = DomainRuleIo.parse(input)
        assertEquals(setOf("www.google.com", "example.com"), parsed.allowed)
        assertEquals(setOf("bad.example.org", "evil.example.net"), parsed.blocked)
        // sin-seccion.com, *.wildcard.com, cloudfront.net (allow no tiene sección -> skipped)
        assertEquals(3, parsed.skippedLines)
    }

    @Test
    fun parse_rejectsMultiTenantHostingAndPortalSubdomainsInAllow() {
        val input = """
            |[ALLOW]
            |google.com
            |www.google.com
            |sites.google.com
            |script.google.com
            |amazonaws.com
            |web.app
            |*.google.com
            |safe.example.com
        """.trimMargin()

        val parsed = DomainRuleIo.parse(input)
        assertEquals(setOf("google.com", "www.google.com", "safe.example.com"), parsed.allowed)
        assertEquals(5, parsed.skippedLines)
    }

    @Test
    fun engine_exactGoogleAllowDoesNotLeakToSubdomains() {
        val engine = DomainRuleEngine()
        engine.updateRules(
            mapOf(
                "google.com" to RuleType.ALLOW,
                "www.google.com" to RuleType.ALLOW,
                "news.google.com" to RuleType.BLOCK
            )
        )
        assertEquals(RuleType.ALLOW, engine.effectiveRule("google.com"))
        assertEquals(RuleType.ALLOW, engine.effectiveRule("www.google.com"))
        assertEquals(RuleType.BLOCK, engine.effectiveRule("news.google.com"))
        assertNull(engine.effectiveRule("images.google.com"))
        assertNull(engine.effectiveRule("sites.google.com"))

        // Exact allow + WebViewPolicy consistency
        assertFalse(WebViewPolicy.isGloballyBlacklisted("google.com"))
        assertFalse(WebViewPolicy.isGloballyBlacklisted("www.google.com"))
        assertTrue(WebViewPolicy.isGloballyBlacklisted("images.google.com"))
        assertTrue(WebViewPolicy.isGloballyBlacklisted("news.google.com"))
        assertTrue(WebViewPolicy.isGloballyBlacklisted("translate.google.com"))
        assertNotNull(DomainSafety.rejectReason("google.com")) // suffix Trie safety untouched
        assertNull(DomainSafety.cleanAndValidateExactOrSafeAllow("google.com").second)
        assertNull(DomainSafety.cleanAndValidateExactOrSafeAllow("www.google.com").second)
    }
}
