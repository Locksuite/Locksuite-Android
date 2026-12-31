package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSearchMatcherTest {

    @Test
    fun matches_isAccentAndSeparatorInsensitive() {
        assertTrue(AppSearchMatcher.matches("uala", "Ualá", "ar.com.bancar.uala"))
        assertTrue(AppSearchMatcher.matches("Ualá", "uala", "ar.com.bancar.uala"))
        assertTrue(AppSearchMatcher.matches("mercadopago", "Mercado Pago", "com.mercadopago.wallet"))
        assertTrue(AppSearchMatcher.matches("mercado pago", "MercadoPago", "com.mercadopago.wallet"))
        assertTrue(AppSearchMatcher.matches("ravkav", "Rav-Kav Online", "com.pcentra.ravkavonlinemobile"))
        assertTrue(AppSearchMatcher.matches("rav-kav", "RavKav", "com.pcentra.ravkavonlinemobile"))
    }

    @Test
    fun matches_supportsMultiTokenAndBlankQueries() {
        assertTrue(AppSearchMatcher.matches("ajdut kosher", "Ajdut Kosher", "com.beatmobile.ak"))
        assertTrue(AppSearchMatcher.matches("kosher ajdut", "Ajdut Kosher", "com.beatmobile.ak"))
        assertTrue(AppSearchMatcher.matches("", "Waze", "com.waze"))
        assertTrue(AppSearchMatcher.matches(null, "Waze", "com.waze"))
        assertFalse(AppSearchMatcher.matches("spotify", "Waze", "com.waze"))
        assertFalse(AppSearchMatcher.matches("waze"))
    }

    @Test
    fun extractPackageFromInput_parsesPlayUrlsAndDirectPackages() {
        assertEquals(
            "com.waze",
            AppSearchMatcher.extractPackageFromInput("https://play.google.com/store/apps/details?id=com.waze&hl=es")
        )
        assertEquals(
            "ar.com.bancar.uala",
            AppSearchMatcher.extractPackageFromInput("play.google.com/store/apps/details?id=ar.com.bancar.uala")
        )
        assertEquals(
            "com.mercadopago.wallet",
            AppSearchMatcher.extractPackageFromInput("com.mercadopago.wallet")
        )
        assertNull(AppSearchMatcher.extractPackageFromInput("mercado pago"))
        assertNull(AppSearchMatcher.extractPackageFromInput("uala"))
        assertNull(AppSearchMatcher.extractPackageFromInput("https://example.com/app"))
    }
}
