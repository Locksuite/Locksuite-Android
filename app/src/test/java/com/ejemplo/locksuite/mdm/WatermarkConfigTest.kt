package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkConfigTest {

    @Test
    fun parsesStylesAndDefaultsToCircle() {
        assertEquals(WatermarkConfig.Style.CIRCLE, WatermarkConfig.Style.from("CIRCLE"))
        assertEquals(WatermarkConfig.Style.LABEL, WatermarkConfig.Style.from("LABEL"))
        assertEquals(WatermarkConfig.Style.LOGO, WatermarkConfig.Style.from("LOGO"))
        assertEquals(WatermarkConfig.Style.CIRCLE, WatermarkConfig.Style.from(null))
        assertEquals(WatermarkConfig.Style.CIRCLE, WatermarkConfig.Style.from("UNKNOWN"))
    }

    @Test
    fun parsesPositionsAndDefaultsToBottomEnd() {
        assertEquals(WatermarkConfig.Position.TOP_START, WatermarkConfig.Position.from("TOP_START"))
        assertEquals(WatermarkConfig.Position.TOP_END, WatermarkConfig.Position.from("TOP_END"))
        assertEquals(WatermarkConfig.Position.BOTTOM_START, WatermarkConfig.Position.from("BOTTOM_START"))
        assertEquals(WatermarkConfig.Position.BOTTOM_END, WatermarkConfig.Position.from("BOTTOM_END"))
        assertEquals(WatermarkConfig.Position.BOTTOM_END, WatermarkConfig.Position.from(null))
        assertEquals(WatermarkConfig.Position.BOTTOM_END, WatermarkConfig.Position.from("CENTER"))
    }

    @Test
    fun parsesSizesAndScalesProperly() {
        assertEquals(WatermarkConfig.Size.SMALL, WatermarkConfig.Size.fromId("small"))
        assertEquals(WatermarkConfig.Size.MEDIUM, WatermarkConfig.Size.fromId("medium"))
        assertEquals(WatermarkConfig.Size.LARGE, WatermarkConfig.Size.fromId("LARGE"))
        assertEquals(WatermarkConfig.Size.MEDIUM, WatermarkConfig.Size.fromId(null))
        assertEquals(WatermarkConfig.Size.MEDIUM, WatermarkConfig.Size.fromId("huge"))
        assertTrue(WatermarkConfig.Size.SMALL.scale < WatermarkConfig.Size.MEDIUM.scale)
        assertTrue(WatermarkConfig.Size.MEDIUM.scale < WatermarkConfig.Size.LARGE.scale)
    }

    @Test
    fun clampsOpacityToSafeRange() {
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(-10))
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(0))
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(14))
        assertEquals(55, WatermarkConfig.clampOpacity(55))
        assertEquals(100, WatermarkConfig.clampOpacity(100))
        assertEquals(100, WatermarkConfig.clampOpacity(150))
    }

    @Test
    fun evaluatesKosherEligibilityGate() {
        assertEquals(
            WatermarkConfig.Eligibility(true, WatermarkConfig.Reason.OK),
            WatermarkConfig.evaluateEligibility(
                isDeviceOwner = true, suspended = false, browsersSuspended = true,
                tempInstallActive = false, internetBlocked = false,
                installAppsBlocked = true, unknownSourcesBlocked = true
            )
        )
        // Con internet bloqueado no exige bloqueo de instalación
        assertTrue(
            WatermarkConfig.evaluateEligibility(
                isDeviceOwner = true, suspended = false, browsersSuspended = true,
                tempInstallActive = false, internetBlocked = true,
                installAppsBlocked = false, unknownSourcesBlocked = false
            ).allowed
        )
        assertEquals(
            WatermarkConfig.Reason.NOT_DEVICE_OWNER,
            WatermarkConfig.evaluateEligibility(false, false, true, false, false, true, true).reason
        )
        assertEquals(
            WatermarkConfig.Reason.SUSPENDED,
            WatermarkConfig.evaluateEligibility(true, true, true, false, false, true, true).reason
        )
        assertEquals(
            WatermarkConfig.Reason.BROWSERS_NOT_SUSPENDED,
            WatermarkConfig.evaluateEligibility(true, false, false, false, false, true, true).reason
        )
        assertEquals(
            WatermarkConfig.Reason.TEMP_INSTALL_ACTIVE,
            WatermarkConfig.evaluateEligibility(true, false, true, true, false, true, true).reason
        )
        assertEquals(
            WatermarkConfig.Reason.INSTALL_NOT_BLOCKED,
            WatermarkConfig.evaluateEligibility(true, false, true, false, false, false, true).reason
        )
        assertEquals(
            WatermarkConfig.Reason.UNKNOWN_SOURCES_NOT_BLOCKED,
            WatermarkConfig.evaluateEligibility(true, false, true, false, false, true, false).reason
        )
        assertFalse(
            WatermarkConfig.evaluateEligibility(true, false, true, false, false, true, false).allowed
        )
    }
}
