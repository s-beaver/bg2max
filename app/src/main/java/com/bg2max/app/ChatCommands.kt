package com.bg2max.app

/**
 * Команды из чата MAX, без Android — чтобы проверять юнит-тестами. Командой считается только
 * сообщение целиком, начинающееся с «#»; прочие сообщения и хэштеги — null.
 */
object ChatCommands {

    sealed class Command {
        object On : Command()

        /** [minutes] null — выключить, пока не включат снова. */
        data class Off(val minutes: Int?) : Command()
        object Status : Command()
        object Help : Command()

        /** Похоже на команду тревог, но с ошибкой: лучше ответить, чем промолчать. */
        object Invalid : Command()
    }

    /** Пауза от 5 минут до суток. */
    private val PAUSE_MINUTES = 5..24 * 60

    /** Телефон сам меняет дефис на тире, а кто-то поставит пробел — всё это одно и то же. */
    private val SEPARATORS = Regex("[-‐‑‒–—−_\\s]+")
    private val ON = Regex("тревог[аи] ?вкл(ючить|ючи)?")
    private val OFF = Regex("тревог[аи] ?(?:выкл|откл)(?:ючить|ючи)?(?: (.+))?")
    private val DURATION = Regex("(?:на )?(\\d{1,4}(?:[.,]\\d)?) ?(ч|час|часа|часов|м|мин|минут|минуты|минуту)")

    fun parse(text: String?): Command? {
        val raw = text?.trim()?.lowercase() ?: return null
        if (!raw.startsWith("#")) return null
        val words = raw.drop(1).replace(SEPARATORS, " ").trim().trimEnd('.', '!', '?')
        if (words == "статус") return Command.Status
        if (words == "помощь") return Command.Help
        if (ON.matches(words)) return Command.On
        OFF.matchEntire(words)?.let { match ->
            val duration = match.groupValues[1]
            if (duration.isEmpty()) return Command.Off(null)
            // Непонятное время — не повод выключить звонки насовсем.
            return parseMinutes(duration)?.let { Command.Off(it) } ?: Command.Invalid
        }
        return if (words.startsWith("тревог")) Command.Invalid else null
    }

    private fun parseMinutes(text: String): Int? {
        val match = DURATION.matchEntire(text) ?: return null
        val value = match.groupValues[1].replace(',', '.').toDouble()
        val minutes = if (match.groupValues[2].startsWith("ч")) value * 60 else value
        return Math.round(minutes).toInt().takeIf { it in PAUSE_MINUTES }
    }
}
