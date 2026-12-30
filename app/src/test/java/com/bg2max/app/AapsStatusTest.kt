package com.bg2max.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AapsStatusTest {

    @Test
    fun zeroWithoutPumpConnectionIsUnknown() {
        assertNull(AapsStatus.knownPumpValue(0.0, null))
        assertNull(AapsStatus.knownPumpValue(null, null))
    }

    @Test
    fun zeroAfterPumpConnectionIsReal() {
        assertEquals(0.0, AapsStatus.knownPumpValue(0.0, 1_000L)!!, 0.0)
    }

    /** Помпа, драйвер которой не сообщает время связи: ненулевые значения не теряем. */
    @Test
    fun nonZeroIsKeptWithoutPumpTime() {
        assertEquals(25.0, AapsStatus.knownPumpValue(25.0, null)!!, 0.0)
    }
}
