package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantBlockPolicyTest {

    @Test
    fun `bloquea apps standalone de Gemini Assistant y Bixby`() {
        assertTrue(AssistantBlockPolicy.shouldBlock("com.google.android.apps.bard", null))
        assertTrue(AssistantBlockPolicy.shouldBlock("com.google.android.apps.googleassistant", "Main"))
        assertTrue(AssistantBlockPolicy.shouldBlock("com.samsung.android.bixby.agent", "BixbyHome"))
        assertTrue(AssistantBlockPolicy.shouldBlock("com.samsung.android.visionintelligence", "Vision"))
    }

    @Test
    fun `bloquea overlays de Circle to Search Assistant Gemini y Lens en googlequicksearchbox`() {
        val pkg = AssistantBlockPolicy.PKG_GOOGLE_SEARCH
        assertTrue(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.search.omnient.host.OmnientActivity"))
        assertTrue(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.gsa.staticplugins.opa.OpaActivity"))
        assertTrue(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity"))
        assertTrue(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.lens.LensActivity"))
        assertTrue(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.search.googleapp.activity.GoogleAppActivity"))
    }

    @Test
    fun `permite login permisos y apps ajenas`() {
        val pkg = AssistantBlockPolicy.PKG_GOOGLE_SEARCH
        assertFalse(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.gsa.account.AccountPickerActivity"))
        assertFalse(AssistantBlockPolicy.shouldBlock(pkg, "com.google.android.apps.gsa.permissions.GrantPermissionsActivity"))
        assertFalse(AssistantBlockPolicy.shouldBlock(pkg, "android.widget.FrameLayout"))
        assertFalse(AssistantBlockPolicy.shouldBlock(pkg, ""))
        assertFalse(AssistantBlockPolicy.shouldBlock("com.whatsapp", "com.whatsapp.HomeActivity"))
    }
}
