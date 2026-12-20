package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapsNoImagesPolicyTest {

    @Test
    fun isEffectivelyActive_dependeDeSwitchSuspensionYRomOffline() {
        assertTrue(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
        assertFalse(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = true))
        assertFalse(MapsNoImagesPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = true, isRomOffline = true))
    }

    @Test
    fun blockedImageDomains_tiene41HostsExactosSinDuplicados() {
        assertEquals(41, MapsNoImagesPolicy.BLOCKED_IMAGE_DOMAINS.size)
        assertEquals(
            MapsNoImagesPolicy.BLOCKED_IMAGE_DOMAINS.size,
            MapsNoImagesPolicy.BLOCKED_IMAGE_DOMAINS.toSet().size
        )
    }

    @Test
    fun isBlockedImageDomain_bloqueaTodosLos41DominiosMayusculasPuntoFinalYSubdominios() {
        for (domain in MapsNoImagesPolicy.BLOCKED_IMAGE_DOMAINS) {
            assertTrue("Debe bloquear $domain", MapsNoImagesPolicy.isBlockedImageDomain(domain))
            assertTrue("Debe bloquear en mayúsculas con punto final $domain", MapsNoImagesPolicy.isBlockedImageDomain("${domain.uppercase()}."))
            assertTrue("Debe bloquear con espacios $domain", MapsNoImagesPolicy.isBlockedImageDomain("  $domain  "))
            assertTrue("Debe bloquear subdominio de $domain", MapsNoImagesPolicy.isBlockedImageDomain("sub.deep.$domain"))
        }
    }

    @Test
    fun isBlockedImageDomain_dejaIntactosMapasCallesRutasGpsPlayDriveDocsGmailYPortalCautivo() {
        val allowed = listOf(
            // Mapas base, calles, satélite, rutas, GPS, búsqueda y horarios
            "maps.google.com",
            "maps.googleapis.com",
            "maps.gstatic.com",
            "mt.google.com",
            "mt0.google.com",
            "mt1.google.com",
            "mt2.google.com",
            "mt3.google.com",
            "mts.google.com",
            "mts0.google.com",
            "mts1.google.com",
            "mts2.google.com",
            "mts3.google.com",
            "khm.google.com",
            "khm0.google.com",
            "khm1.google.com",
            "khm2.google.com",
            "khm3.google.com",
            "khms.google.com",
            "khms0.google.com",
            "khms1.google.com",
            "khms2.google.com",
            "khms3.google.com",
            "places.googleapis.com",
            "directions.googleapis.com",
            "mobilemaps-pa.googleapis.com",
            "geomobileservices-pa.googleapis.com",
            "clients3.google.com",
            "clients4.google.com",
            // Play Store y Tienda LockSuite
            "play-lh.googleusercontent.com",
            "play-games.googleusercontent.com",
            // Drive y Docs
            "drive.usercontent.google.com",
            "doc-04-8k-docs.googleusercontent.com",
            "lh7-rt.googleusercontent.com",
            // Gmail
            "mail-attachment.googleusercontent.com",
            "ci3.googleusercontent.com",
            "ci6.googleusercontent.com",
            // Bases de infraestructura y portal cautivo
            "googleusercontent.com",
            "ggpht.com",
            "gstatic.com",
            "googleapis.com",
            "connectivitycheck.gstatic.com",
            // Dominios parecidos que NO deben matchear
            "fakelh3.googleusercontent.com",
            "mygeo0.ggpht.com",
            "cbks0.google.com.evil.example",
            // Vacíos y nulos
            "",
            "   ",
            null
        )
        for (domain in allowed) {
            assertFalse("NO debe bloquear $domain", MapsNoImagesPolicy.isBlockedImageDomain(domain))
        }
    }

    @Test
    fun constantesAlineadasConConvencion() {
        assertEquals("maps_images_blocked", MapsNoImagesPolicy.PREF_KEY)
        assertEquals("mapsImagesBlocked", MapsNoImagesPolicy.FIELD_NAME)
        assertEquals("BLOCK_MAPS_IMAGES", MapsNoImagesPolicy.CMD_ENABLE)
        assertEquals("UNBLOCK_MAPS_IMAGES", MapsNoImagesPolicy.CMD_DISABLE)
        assertTrue(MapsNoImagesPolicy.DEFAULT_ENABLED)
    }
}
