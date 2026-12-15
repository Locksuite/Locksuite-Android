package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayStoreOpenModePolicyTest {

    @Test
    fun isEffectivelyActive_dependeDeSwitchModoYRomOffline() {
        val openModes = listOf(
            PlayStoreCatalog.MODE_KOSHER,
            PlayStoreCatalog.MODE_WORK,
            PlayStoreCatalog.MODE_LITE
        )
        for (mode in openModes) {
            assertTrue("Debe activar en modo $mode", PlayStoreOpenModePolicy.isEffectivelyActive(true, mode, isRomOffline = false))
            assertFalse("Switch apagado debe desactivar en $mode", PlayStoreOpenModePolicy.isEffectivelyActive(false, mode, isRomOffline = false))
            assertFalse("ROM offline debe desactivar en $mode", PlayStoreOpenModePolicy.isEffectivelyActive(true, mode, isRomOffline = true))
        }
        for (closedMode in listOf(PlayStoreCatalog.MODE_CLOSED, "", null, "desconocido")) {
            assertFalse("Modo cerrado/inválido ($closedMode) debe desactivar", PlayStoreOpenModePolicy.isEffectivelyActive(true, closedMode, isRomOffline = false))
        }
    }

    @Test
    fun isBlockedMediaDomain_bloqueaSoloMediaDePlayStoreYPermiteApiDescargaYMaps() {
        val blocked = listOf(
            "play-lh.googleusercontent.com",
            "lh3.play-lh.googleusercontent.com",
            "PLAY-LH.GOOGLEUSERCONTENT.COM.",
            "play-games.googleusercontent.com",
            "ytimg.com",
            "i.ytimg.com",
            "s.ytimg.com",
            "googlevideo.com",
            "rr1---sn-4g5e6ns7.googlevideo.com"
        )
        for (domain in blocked) {
            assertTrue("Debe bloquear $domain", PlayStoreOpenModePolicy.isBlockedMediaDomain(domain))
        }

        val allowed = listOf(
            "play.google.com",
            "android.clients.google.com",
            "dl.google.com",
            "gvt1.com",
            "gvt2.com",
            "googleusercontent.com",
            "lh3.googleusercontent.com",
            "gstatic.com",
            "googleapis.com",
            "",
            null
        )
        for (domain in allowed) {
            assertFalse("No debe bloquear $domain", PlayStoreOpenModePolicy.isBlockedMediaDomain(domain))
        }
    }

    @Test
    fun shouldUseDirectPlayStore_soloCuandoModoAbiertoYPlayDisponible() {
        assertTrue(PlayStoreOpenModePolicy.shouldUseDirectPlayStore(openModeEffective = true, playStoreAvailable = true))
        assertFalse(PlayStoreOpenModePolicy.shouldUseDirectPlayStore(openModeEffective = true, playStoreAvailable = false))
        assertFalse(PlayStoreOpenModePolicy.shouldUseDirectPlayStore(openModeEffective = false, playStoreAvailable = true))
        assertFalse(PlayStoreOpenModePolicy.shouldUseDirectPlayStore(openModeEffective = false, playStoreAvailable = false))
    }

    @Test
    fun shouldEnforceProgrammaticInstall_y_shouldEnforcePackageAllowlist() {
        assertTrue(PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(false, true, false))
        assertTrue(PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(true, false, true))
        assertFalse(PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(true, false, false))
        assertFalse(PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(false, false, true))

        assertTrue(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(false, false, true, false))
        assertTrue(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(true, false, false, false))
        assertTrue(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(false, true, false, false))
        assertTrue(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(false, false, false, false, surgicalActive = true))
        assertFalse(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(true, true, true, true, surgicalActive = true))
        assertFalse(PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(false, false, false, false))
    }

    @Test
    fun constantesAlineadasConConvencion() {
        assertEquals("play_store_open_no_images", PlayStoreOpenModePolicy.PREF_KEY)
        assertEquals("playStoreOpenNoImages", PlayStoreOpenModePolicy.FIELD_NAME)
        assertEquals("ENABLE_PLAY_STORE_OPEN_NO_IMAGES", PlayStoreOpenModePolicy.CMD_ENABLE)
        assertEquals("DISABLE_PLAY_STORE_OPEN_NO_IMAGES", PlayStoreOpenModePolicy.CMD_DISABLE)
    }
}
