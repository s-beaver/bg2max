package com.bg2max.app

import android.content.Context

/** Вариант bot: тревожных звонков нет (они есть только в основном варианте, src/reply). */
object CallAlarm {
    @Suppress("UNUSED_PARAMETER")
    fun onReading(context: Context, reading: GlucoseReading) = Unit
}
