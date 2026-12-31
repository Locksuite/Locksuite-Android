package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreCategoryCatalogTest {

    @Test
    fun argentinaApps_containsAllNineExpectedPackages() {
        val expected = setOf(
            "com.beatmobile.ak",
            "ar.vaad.catalogo.app",
            "com.didiglobal.passenger",
            "com.mercadopago.wallet",
            "ar.com.bancar.uala",
            "ar.com.personalpay",
            "com.brubank",
            "com.mosync.app_Banco_Galicia",
            "ar.com.santander.rio.mbanking"
        )
        assertEquals(expected, StoreCategoryCatalog.ARGENTINA_APPS.map { it.packageName }.toSet())
        assertEquals(9, StoreCategoryCatalog.ARGENTINA_APPS.size)
        val didi = StoreCategoryCatalog.metaOf("com.didiglobal.passenger")
        assertEquals(PlayStoreCatalog.ACCESS_NO_WEB, didi?.defaultAccess)
    }

    @Test
    fun categoryOf_resolvesKnownAndDefaultsUnknownToOther() {
        assertEquals(StoreCategoryCatalog.StoreCategory.TRANSPORT, StoreCategoryCatalog.categoryOf("com.waze"))
        assertEquals(StoreCategoryCatalog.StoreCategory.ARGENTINA, StoreCategoryCatalog.categoryOf("ar.com.bancar.uala"))
        assertEquals(StoreCategoryCatalog.StoreCategory.JEWISH, StoreCategoryCatalog.categoryOf("tfilon.tfilon"))
        assertEquals(StoreCategoryCatalog.StoreCategory.OTHER, StoreCategoryCatalog.categoryOf("com.unknown.example"))
    }

    @Test
    fun packagesInCategory_excludesNeverOfferedAndInvalidPackages() {
        val extra = listOf(
            PlayStoreCatalog.StoreApp(
                packageName = "com.android.settings",
                label = "Settings",
                tier = 1,
                access = PlayStoreCatalog.ACCESS_FULL,
                allow = emptyList(),
                block = emptyList(),
                iconUrl = null,
                extra = false
            ),
            PlayStoreCatalog.StoreApp(
                packageName = "com.custom.sampleapp",
                label = "Sample",
                tier = 1,
                access = PlayStoreCatalog.ACCESS_FULL,
                allow = emptyList(),
                block = emptyList(),
                iconUrl = null,
                extra = false
            )
        )
        val other = StoreCategoryCatalog.packagesInCategory(StoreCategoryCatalog.StoreCategory.OTHER, extra)
        assertFalse(other.contains("com.android.settings"))
        assertTrue(other.contains("com.custom.sampleapp"))
    }

    @Test
    fun labelFor_supportsSpanishEnglishAndHebrew() {
        val cat = StoreCategoryCatalog.StoreCategory.BANKING
        assertEquals("Bancos y pagos", StoreCategoryCatalog.labelFor(cat, "es"))
        assertEquals("Banking & Payments", StoreCategoryCatalog.labelFor(cat, "en-US"))
        assertEquals("בנקים ותשלומים", StoreCategoryCatalog.labelFor(cat, "he"))
        assertEquals("בנקים ותשלומים", StoreCategoryCatalog.labelFor(cat, "iw"))
    }
}
