package com.bg2max.app

import com.bg2max.app.AlarmRules.Kind
import com.bg2max.app.AlarmRules.Threshold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmRulesTest {

    private val off = Threshold(null, null)
    private val min = 60_000L

    @Test
    fun levelOnly() {
        val high = Threshold(13.0, null)
        assertEquals(Kind.HIGH, AlarmRules.evaluate(high, off, 13.0, null))
        assertEquals(Kind.HIGH, AlarmRules.evaluate(high, off, 15.0, -2.0))
        assertNull(AlarmRules.evaluate(high, off, 12.9, 3.0))
    }

    @Test
    fun rateOnlyFiresAtAnyLevel() {
        val high = Threshold(null, 1.0)
        assertEquals(Kind.HIGH, AlarmRules.evaluate(high, off, 5.0, 1.2))
        assertNull(AlarmRules.evaluate(high, off, 20.0, 0.5))
        // Нет дельты — условие по скорости не выполнено.
        assertNull(AlarmRules.evaluate(high, off, 20.0, null))
    }

    @Test
    fun bothConditionsRequired() {
        val high = Threshold(10.0, 1.0)
        assertEquals(Kind.HIGH, AlarmRules.evaluate(high, off, 11.0, 1.0))
        assertNull(AlarmRules.evaluate(high, off, 9.0, 2.0))
        assertNull(AlarmRules.evaluate(high, off, 11.0, 0.9))
    }

    @Test
    fun lowUsesFallAsPositiveNumber() {
        val low = Threshold(4.0, 0.5)
        assertEquals(Kind.LOW, AlarmRules.evaluate(off, low, 3.9, -0.6))
        assertNull(AlarmRules.evaluate(off, low, 3.9, 0.6))
        assertEquals(Kind.LOW, AlarmRules.evaluate(off, Threshold(null, 0.5), 8.0, -0.5))
    }

    @Test
    fun disabledThresholdNeverFires() {
        assertNull(AlarmRules.evaluate(off, off, 30.0, 5.0))
        assertNull(AlarmRules.evaluate(off, off, 1.0, -5.0))
    }

    @Test
    fun changeIsNormalizedToFiveMinutes() {
        // +18,0182 мг/дл за 1 минуту = +1 ммоль/л/мин = +5 за 5 минут.
        val r = GlucoseReading(180.0, null, 0L, deltaMgdl = 18.0182, deltaMinutes = 1)
        assertEquals(5.0, AlarmRules.changePer5Min(r)!!, 1e-9)
        assertNull(AlarmRules.changePer5Min(r.copy(deltaMinutes = 0)))
        assertNull(AlarmRules.changePer5Min(r.copy(deltaMgdl = null)))
    }

    @Test
    fun secondReadingConfirmsAfterFiveMinutes() {
        var s = AlarmRules.nextStreak(null, Kind.HIGH, 0L)!!
        assertFalse(AlarmRules.isConfirmed(s, true))
        assertTrue(AlarmRules.isConfirmed(s, false))
        s = AlarmRules.nextStreak(s, Kind.HIGH, 5 * min)!!
        assertTrue(AlarmRules.isConfirmed(s, true))
    }

    @Test
    fun oneMinuteReadingsNeedFiveMinutes() {
        var s: AlarmRules.Streak? = null
        for (i in 0..3) s = AlarmRules.nextStreak(s, Kind.HIGH, i * min)
        assertFalse(AlarmRules.isConfirmed(s!!, true))
        s = AlarmRules.nextStreak(s, Kind.HIGH, 4 * min)
        assertTrue(AlarmRules.isConfirmed(s!!, true))
    }

    @Test
    fun streakBreaksOnFalseKindChangeOrGap() {
        val s = AlarmRules.nextStreak(null, Kind.HIGH, 0L)
        assertNull(AlarmRules.nextStreak(s, null, 5 * min))
        assertEquals(5 * min, AlarmRules.nextStreak(s, Kind.LOW, 5 * min)!!.sinceMs)
        assertEquals(20 * min, AlarmRules.nextStreak(s, Kind.HIGH, 20 * min)!!.sinceMs)
        // Повтор того же показания серию не меняет.
        assertEquals(s, AlarmRules.nextStreak(s, Kind.HIGH, 0L))
    }

    @Test
    fun parsesCommaAndRejectsEmptyOrZero() {
        assertEquals(13.5, AlarmRules.parseNumber(" 13,5 ")!!, 1e-9)
        assertEquals(1.0, AlarmRules.parseNumber("1")!!, 1e-9)
        assertNull(AlarmRules.parseNumber(""))
        assertNull(AlarmRules.parseNumber("0"))
        assertNull(AlarmRules.parseNumber("abc"))
    }

    @Test
    fun ringSecondsDefaultAndLimits() {
        org.junit.Assert.assertEquals(40, AlarmRules.parseRingSeconds(""))
        org.junit.Assert.assertEquals(40, AlarmRules.parseRingSeconds("abc"))
        org.junit.Assert.assertEquals(120, AlarmRules.parseRingSeconds(" 120 "))
        org.junit.Assert.assertEquals(15, AlarmRules.parseRingSeconds("0"))
        org.junit.Assert.assertEquals(300, AlarmRules.parseRingSeconds("999"))
    }
}
