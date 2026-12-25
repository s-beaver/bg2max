package com.bg2max.app

/**
 * Условия тревожного звонка, без Android — чтобы проверять юнит-тестами.
 *
 * У каждого порога (высокий и низкий сахар) два необязательных условия: уровень и скорость.
 * Задано одно — проверяется оно, заданы оба — должны выполниться оба, не задано ни одного —
 * порог выключен. Скорость — ммоль/л за 5 минут, как дельта в xDrip+, всегда положительное
 * число: для высокого порога это рост, для низкого — падение.
 */
object AlarmRules {

    enum class Kind(val title: String) { HIGH("высокий сахар"), LOW("низкий сахар") }

    /** null — условие не задано. */
    data class Threshold(val levelMmol: Double?, val rateMmolPer5Min: Double?) {
        val isSet: Boolean get() = levelMmol != null || rateMmolPer5Min != null
    }

    /**
     * Сколько условие должно продержаться, чтобы считаться подтверждённым вторым показанием:
     * при показаниях раз в 5 минут это ровно два подряд, при поминутных — пять минут подряд.
     */
    const val CONFIRM_MS = 4 * 60_000L

    /** Перерыв между показаниями больше этого обрывает серию (был пропуск данных). */
    const val MAX_GAP_MS = 15 * 60_000L

    /** Изменение за 5 минут в ммоль/л по дельте с прошлым показанием; null — дельты нет. */
    fun changePer5Min(reading: GlucoseReading): Double? {
        val delta = reading.deltaMgdl ?: return null
        val minutes = reading.deltaMinutes ?: return null
        if (minutes <= 0) return null
        return GlucoseUtils.mgdlToMmol(delta) / minutes * 5
    }

    fun matches(kind: Kind, threshold: Threshold, mmol: Double, changePer5Min: Double?): Boolean {
        if (!threshold.isSet) return false
        val levelOk = threshold.levelMmol?.let { if (kind == Kind.HIGH) mmol >= it else mmol <= it } ?: true
        // Скорость задана, а дельты нет (первое показание после перерыва) — условие не выполнено.
        val rateOk = threshold.rateMmolPer5Min?.let { rate ->
            changePer5Min != null && (if (kind == Kind.HIGH) changePer5Min >= rate else -changePer5Min >= rate)
        } ?: true
        return levelOk && rateOk
    }

    /** Какой порог сработал на этом показании; null — никакой. */
    fun evaluate(high: Threshold, low: Threshold, mmol: Double, changePer5Min: Double?): Kind? = when {
        matches(Kind.HIGH, high, mmol, changePer5Min) -> Kind.HIGH
        matches(Kind.LOW, low, mmol, changePer5Min) -> Kind.LOW
        else -> null
    }

    /** Серия показаний подряд, на которых выполнялось одно и то же условие. */
    data class Streak(val kind: Kind, val sinceMs: Long, val lastMs: Long)

    /** Серия после очередного показания со временем [timeMs], на котором сработал [kind]. */
    fun nextStreak(previous: Streak?, kind: Kind?, timeMs: Long): Streak? {
        if (kind == null) return null
        if (previous == null || previous.kind != kind) return Streak(kind, timeMs, timeMs)
        // То же показание повторно (xDrip+ иногда шлёт его дважды) — серия не меняется.
        if (timeMs <= previous.lastMs) return previous
        if (timeMs - previous.lastMs > MAX_GAP_MS) return Streak(kind, timeMs, timeMs)
        return previous.copy(lastMs = timeMs)
    }

    fun isConfirmed(streak: Streak, requireSecondReading: Boolean): Boolean =
        !requireSecondReading || streak.lastMs - streak.sinceMs >= CONFIRM_MS

    /** «14,2», «+1,3»; запятая — как в остальных сообщениях. */
    fun parseNumber(text: String): Double? =
        text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }

    const val DEFAULT_OFFLINE_MINUTES = 15

    /** Сколько минут без интернета ждать, прежде чем включить звонки: пусто — 15, в пределах 5–120. */
    fun parseOfflineMinutes(text: String): Int =
        text.trim().toIntOrNull()?.coerceIn(5, 120) ?: DEFAULT_OFFLINE_MINUTES

    const val DEFAULT_RING_SECONDS = 40

    /** Верхняя граница — чтобы круг на два номера уложился в 15 минут между кругами. */
    private val RING_SECONDS_RANGE = 15..300

    /** Через сколько секунд сбрасывать звонок: пусто или не число — 40, остальное — в пределах 15–300. */
    fun parseRingSeconds(text: String): Int =
        text.trim().toIntOrNull()?.coerceIn(RING_SECONDS_RANGE) ?: DEFAULT_RING_SECONDS
}
