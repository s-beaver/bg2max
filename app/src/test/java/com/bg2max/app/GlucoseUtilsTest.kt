package com.bg2max.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlucoseUtilsTest {

    @Test
    fun percentIsShownOnlyBelowThreshold() {
        assertTrue(GlucoseUtils.isLowPercent(29, 30))
        assertFalse(GlucoseUtils.isLowPercent(30, 30))
        assertFalse(GlucoseUtils.isLowPercent(100, 99))
    }

    @Test
    fun emptyOrHundredMeansAlways() {
        assertTrue(GlucoseUtils.isLowPercent(100, null))
        assertTrue(GlucoseUtils.isLowPercent(100, 100))
        assertTrue(GlucoseUtils.isLowPercent(0, 100))
    }
}
