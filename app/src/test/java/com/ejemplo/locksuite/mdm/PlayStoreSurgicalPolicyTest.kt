package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.ScreenDecision
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.ScreenSignals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayStoreSurgicalPolicyTest {

    @Test
    fun computeCurtainsExposesTargetButtonWithinSafeBounds() {
        val rect = PlayStoreSurgicalPolicy.computeCurtains(
            screenHeightPx = 1920,
            density = 3.0f,
            targetTopPx = 700,
            targetBottomPx = 820,
            isDialogWindow = false
        )
        assertFalse(rect.fallbackBarMode)
        // Toolbar (~86dp * 3 = 258px) stays fully covered above targetTopPx - 10dp
        assertEquals(670, rect.topCurtainBottomPx)
        assertEquals(856, rect.bottomCurtainTopPx)
        assertTrue(rect.slotHeightPx >= 150)
    }

    @Test
    fun computeCurtainsClampsToSafeToolbarFloorAndReturnsFallbackWhenNull() {
        val clamped = PlayStoreSurgicalPolicy.computeCurtains(
            screenHeightPx = 1000,
            density = 2.0f,
            targetTopPx = 40,
            targetBottomPx = 100,
            isDialogWindow = false
        )
        assertTrue(clamped.topCurtainBottomPx >= (86f * 2.0f).toInt())
        assertTrue(clamped.slotHeightPx >= (54f * 2.0f).toInt())

        val fallback = PlayStoreSurgicalPolicy.computeCurtains(
            screenHeightPx = 1600,
            density = 2.0f,
            targetTopPx = null,
            targetBottomPx = null
        )
        assertTrue(fallback.fallbackBarMode)
        assertTrue(fallback.bottomCurtainTopPx > fallback.topCurtainBottomPx)
    }

    @Test
    fun classifyScreenHandlesAuthWithoutFalsePositiveOnAppListing() {
        val gmsAuth = ScreenSignals(
            packageName = "com.google.android.gms",
            allTexts = listOf("Google Account", "Sign in to continue"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.classifyScreen(gmsAuth))

        // App listing for a password manager containing "Password" & "Sign in" alongside an Install button
        val passwordAppListing = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Bitwarden Password Manager", "Sign in faster", "Install", "4.8★"),
            hasTargetActionButton = true,
            hasProgressOrCancel = false,
            targetAppLabel = "Bitwarden",
            topTitleText = "Bitwarden Password Manager"
        )
        assertEquals(ScreenDecision.CURTAIN_TARGET, PlayStoreSurgicalPolicy.classifyScreen(passwordAppListing))

        // Bare Play Store sign-in prompt with no install button
        val playSignInPrompt = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Sign in", "Google Play", "Add your account to install apps"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.classifyScreen(playSignInPrompt))
    }

    @Test
    fun classifyScreenRejectsEscapesAndNoFalseDialogMatchOnNowSubstring() {
        // Contains "Play Now" / "Disponible ahora" inside home/feed with nav tabs -> MUST redirect, not match "now"/"ahora"
        val homeFeed = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Games", "Apps", "Offers", "Books", "Play Now", "Disponible ahora", "For you"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.ESCAPE_REDIRECT, PlayStoreSurgicalPolicy.classifyScreen(homeFeed))

        val hebrewHome = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("משחקים", "אפליקציות", "ספרים", "הצעות", "חיפוש"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.ESCAPE_REDIRECT, PlayStoreSurgicalPolicy.classifyScreen(hebrewHome))

        val wifiDialog = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Download over Wi-Fi?", "Now", "Wait for Wi-Fi"),
            hasTargetActionButton = true,
            hasProgressOrCancel = false,
            isDialogWindow = true
        )
        assertEquals(ScreenDecision.CURTAIN_TARGET, PlayStoreSurgicalPolicy.classifyScreen(wifiDialog))
    }

    @Test
    fun classifyScreenDetectsPromoAndTitleMismatch() {
        val promo = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Try Play Pass free", "No thanks"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.PROMO_DISMISSABLE, PlayStoreSurgicalPolicy.classifyScreen(promo))

        val wrongApp = ScreenSignals(
            packageName = "com.android.vending",
            allTexts = listOf("Candy Crush Saga", "Install", "Ratings and reviews"),
            hasTargetActionButton = true,
            hasProgressOrCancel = false,
            targetAppLabel = "WhatsApp Messenger",
            topTitleText = "Candy Crush Saga"
        )
        assertEquals(ScreenDecision.ESCAPE_REDIRECT, PlayStoreSurgicalPolicy.classifyScreen(wrongApp))

        assertTrue(PlayStoreSurgicalPolicy.titlesLikelyMatch("WhatsApp Messenger", "WhatsApp Messenger"))
        assertTrue(PlayStoreSurgicalPolicy.titlesLikelyMatch("Waze", "Waze Navigation & Live Traffic"))
        assertFalse(PlayStoreSurgicalPolicy.titlesLikelyMatch("WhatsApp Messenger", "Roblox"))
    }

    @Test
    fun titlesLikelyMatch_allowsDisjointScriptsAndHebrewKeywordsRecognized() {
        assertTrue(PlayStoreSurgicalPolicy.titlesLikelyMatch("WhatsApp", "וואטסאפ"))
        assertFalse(PlayStoreSurgicalPolicy.titlesLikelyMatch("WhatsApp", "Telegram"))
        assertTrue(PlayStoreSurgicalPolicy.isPromoDismissButton("לא תודה"))
        assertTrue(PlayStoreSurgicalPolicy.isPromoDismissButton("לא עכשיו"))
        val heAuth = ScreenSignals(
            packageName = "com.google.android.gms",
            allTexts = listOf("חשבון Google", "הזן את הסיסמה"),
            hasTargetActionButton = false,
            hasProgressOrCancel = false
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.classifyScreen(heAuth))
    }
}
