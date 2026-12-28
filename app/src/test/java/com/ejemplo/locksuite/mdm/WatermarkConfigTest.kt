package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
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
    fun clampsOpacityToSafeRange() {
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(-10))
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(0))
        assertEquals(WatermarkConfig.MIN_OPACITY, WatermarkConfig.clampOpacity(14))
        assertEquals(55, WatermarkConfig.clampOpacity(55))
        assertEquals(100, WatermarkConfig.clampOpacity(100))
        assertEquals(100, WatermarkConfig.clampOpacity(150))
    }
}
