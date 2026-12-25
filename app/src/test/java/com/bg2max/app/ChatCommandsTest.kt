package com.bg2max.app

import com.bg2max.app.ChatCommands.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatCommandsTest {

    private fun check(expected: Command?, vararg texts: String) =
        texts.forEach { assertEquals(it, expected, ChatCommands.parse(it)) }

    @Test
    fun onWithAnySeparatorAndCase() =
        check(Command.On, "#тревоги-вкл", " #Тревоги-Вкл ", "#тревоги вкл", "#тревоги—вкл", "#тревога-включить", "#тревоги_вкл.")

    @Test
    fun offWithoutTime() = check(Command.Off(null), "#тревоги-выкл", "#тревоги откл", "#Тревоги – выкл")

    @Test
    fun offWithTime() {
        check(Command.Off(120), "#тревоги-выкл 2ч", "#тревоги-выкл 2 часа", "#тревоги-выкл на 2 ч")
        check(Command.Off(90), "#тревоги-выкл 1,5ч", "#тревоги-выкл 90 мин")
        check(Command.Off(30), "#тревоги-выкл 30м")
    }

    @Test
    fun unclearTimeDoesNotTurnOff() =
        check(Command.Invalid, "#тревоги-выкл 2", "#тревоги-выкл завтра", "#тревоги-выкл 48ч", "#тревоги-выкл 0ч", "#тревоги-вык", "#тревоги")

    @Test
    fun statusAndHelp() {
        check(Command.Status, "#статус", "#Статус?")
        check(Command.Help, "#помощь")
    }

    @Test
    fun ordinaryMessagesAreNotCommands() {
        check(null, "тревоги-вкл", "напиши #тревоги-вкл", "#школа", "привет", "", "#", "#статус дома")
        assertNull(ChatCommands.parse(null))
    }

    @Test
    fun offlineMinutesDefaultAndLimits() {
        assertEquals(15, AlarmRules.parseOfflineMinutes(""))
        assertEquals(5, AlarmRules.parseOfflineMinutes("1"))
        assertEquals(30, AlarmRules.parseOfflineMinutes("30"))
        assertEquals(120, AlarmRules.parseOfflineMinutes("999"))
    }
}
