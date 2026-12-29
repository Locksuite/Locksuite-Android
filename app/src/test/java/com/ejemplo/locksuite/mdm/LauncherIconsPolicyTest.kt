package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconsPolicyTest {

    @Test
    fun googleVerifyIcon_respectsUserPurgeAndOfflineRom() {
        assertTrue(
            LauncherIconsPolicy.shouldEnableGoogleVerifyIcon(
                userVisible = true,
                purged = false,
                offlineRom = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.shouldEnableGoogleVerifyIcon(
                userVisible = false,
                purged = false,
                offlineRom = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.shouldEnableGoogleVerifyIcon(
                userVisible = true,
                purged = true,
                offlineRom = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.shouldEnableGoogleVerifyIcon(
                userVisible = true,
                purged = false,
                offlineRom = true
            )
        )
    }

    @Test
    fun playStoreIcon_requiresOpenStoreAndUserVisible() {
        // Store open + default userVisible=true -> visible
        assertTrue(
            LauncherIconsPolicy.shouldEnablePlayStoreIcon(
                storeOpen = true,
                userVisible = LauncherIconsPolicy.DEFAULT_PLAY_STORE_ICON_VISIBLE,
                purged = false,
                offlineRom = false
            )
        )
        // Store closed ALWAYS hides icon even when userVisible=true
        assertFalse(
            LauncherIconsPolicy.shouldEnablePlayStoreIcon(
                storeOpen = false,
                userVisible = true,
                purged = false,
                offlineRom = false
            )
        )
        // User opted to hide icon
        assertFalse(
            LauncherIconsPolicy.shouldEnablePlayStoreIcon(
                storeOpen = true,
                userVisible = false,
                purged = false,
                offlineRom = false
            )
        )
        // Purged or offline ROM hides icon
        assertFalse(
            LauncherIconsPolicy.shouldEnablePlayStoreIcon(
                storeOpen = true,
                userVisible = true,
                purged = true,
                offlineRom = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.shouldEnablePlayStoreIcon(
                storeOpen = true,
                userVisible = true,
                purged = false,
                offlineRom = true
            )
        )
    }

    @Test
    fun componentState_respectsManifestDefaultForBothAliases() {
        // GoogleVerifyLauncherAlias: manifestDefaultEnabled = true
        assertTrue(
            LauncherIconsPolicy.isComponentCurrentlyEnabled(
                LauncherIconsPolicy.STATE_DEFAULT,
                manifestDefaultEnabled = true
            )
        )
        assertFalse(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_DEFAULT,
                targetEnabled = true,
                manifestDefaultEnabled = true
            )
        )
        assertTrue(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_DEFAULT,
                targetEnabled = false,
                manifestDefaultEnabled = true
            )
        )
        assertTrue(
            LauncherIconsPolicy.isComponentCurrentlyEnabled(
                LauncherIconsPolicy.STATE_ENABLED,
                manifestDefaultEnabled = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.isComponentCurrentlyEnabled(
                LauncherIconsPolicy.STATE_DISABLED,
                manifestDefaultEnabled = true
            )
        )

        // PlayStoreLauncherAlias: manifestDefaultEnabled = false
        assertFalse(
            LauncherIconsPolicy.isComponentCurrentlyEnabled(
                LauncherIconsPolicy.STATE_DEFAULT,
                manifestDefaultEnabled = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_DEFAULT,
                targetEnabled = false,
                manifestDefaultEnabled = false
            )
        )
        assertTrue(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_DEFAULT,
                targetEnabled = true,
                manifestDefaultEnabled = false
            )
        )
        assertFalse(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_ENABLED,
                targetEnabled = true,
                manifestDefaultEnabled = false
            )
        )
        assertTrue(
            LauncherIconsPolicy.needsComponentStateChange(
                LauncherIconsPolicy.STATE_DISABLED,
                targetEnabled = true,
                manifestDefaultEnabled = false
            )
        )
    }
}
