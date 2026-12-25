package com.bg2max.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bg2max.app.AlarmRules.Kind
import com.bg2max.app.ChatCommands.Command
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Тревожный звонок по сотовой связи: когда показание попадает под порог (AlarmRules),
 * телефон звонит по очереди на один-два номера и пишет в чат MAX, почему звонит.
 *
 * Звонки повторяются кругами, пока условие выполняется, но не чаще [REPEAT_MS] и не больше
 * [MAX_ROUNDS] кругов. Любое сообщение получателя в выбранном чате MAX подтверждает тревогу:
 * звонки прекращаются, и этот порог молчит [SNOOZE_MS]. Ответил ли человек на звонок,
 * приложение узнать не может — Android сообщает это только приложению-звонилке.
 */
object CallAlarm {

    private const val REPEAT_MS = 15 * 60_000L
    private const val MAX_ROUNDS = 3
    private const val SNOOZE_MS = 60 * 60_000L

    /**
     * Звонок сбрасываем сами: иначе неотвеченный вызов уходит в голосовую почту оператора,
     * а это соединение — платное, и следующий номер ждёт, пока почта не договорит.
     * Время до сброса — [Settings.ringSeconds]; здесь запас на начало вызова, сброс и паузу.
     */
    private const val CALL_OVERHEAD_MS = 60_000L
    private const val CALL_START_TIMEOUT_MS = 15_000L
    private const val PAUSE_BETWEEN_CALLS_MS = 5_000L

    /** Показание старше этого (догрузка истории после перерыва) звонка не вызывает. */
    private const val MAX_READING_AGE_MS = 10 * 60_000L

    /**
     * Если по уведомлению нельзя понять, кто написал, сообщением получателя считаем только
     * уведомление, пришедшее позже этого после нашей отправки: MAX обновляет уведомление
     * чата и тогда, когда в него уходит наш ответ.
     */
    private const val OWN_ECHO_MS = 30_000L

    // ---------- Настройки ----------

    data class Settings(
        val enabled: Boolean,
        val phone1: String,
        val phone2: String,
        val high: AlarmRules.Threshold,
        val low: AlarmRules.Threshold,
        val confirmSecond: Boolean,
        val speakerphone: Boolean,
        val ringSeconds: Int,
        /** Принимать команды из выбранного чата (ChatCommands). */
        val commands: Boolean,
        /** Включать звонки самим, если интернета нет дольше [offlineMinutes]. */
        val offlineCalls: Boolean,
        val offlineMinutes: Int
    ) {
        val phones: List<String> get() = listOf(phone1, phone2).filter { it.isNotEmpty() }
    }

    private const val FILE = "bg2max_alarm"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PHONE1 = "phone1"
    private const val KEY_PHONE2 = "phone2"
    private const val KEY_HIGH_LEVEL = "high_level"
    private const val KEY_HIGH_RATE = "high_rate"
    private const val KEY_LOW_LEVEL = "low_level"
    private const val KEY_LOW_RATE = "low_rate"
    private const val KEY_CONFIRM_SECOND = "confirm_second"
    private const val KEY_SPEAKERPHONE = "speakerphone"
    private const val KEY_RING_SECONDS = "ring_seconds"
    private const val KEY_COMMANDS = "commands"
    private const val KEY_OFFLINE_CALLS = "offline_calls"
    private const val KEY_OFFLINE_MINUTES = "offline_minutes"
    private const val KEY_PAUSE_UNTIL = "pause_until"
    private const val KEY_LAST_COMMAND_TIME = "last_command_time"
    private const val KEY_OFFLINE_SINCE = "offline_since"
    private const val KEY_OFFLINE_CHECKED = "offline_checked"
    private const val KEY_OFFLINE_ACTIVE = "offline_active"
    private const val KEY_OFFLINE_SUPPRESSED = "offline_suppressed"
    private const val KEY_SIM_COMPONENT = "sim_component"
    private const val KEY_SIM_ID = "sim_id"
    private const val KEY_SIM_LABEL = "sim_label"
    private const val KEY_STREAK_KIND = "streak_kind"
    private const val KEY_STREAK_SINCE = "streak_since"
    private const val KEY_STREAK_LAST = "streak_last"
    private const val KEY_ALARM_KIND = "alarm_kind"
    private const val KEY_ALARM_SINCE = "alarm_since"
    private const val KEY_ALARM_ROUNDS = "alarm_rounds"
    private const val KEY_ALARM_LAST_ROUND = "alarm_last_round"
    private const val KEY_SNOOZE_PREFIX = "snooze_until_"
    private const val KEY_LAST_READING = "last_reading"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getSettings(context: Context): Settings {
        val p = prefs(context)
        fun num(key: String) = p.getString(key, null)?.let { AlarmRules.parseNumber(it) }
        return Settings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            phone1 = p.getString(KEY_PHONE1, "").orEmpty(),
            phone2 = p.getString(KEY_PHONE2, "").orEmpty(),
            high = AlarmRules.Threshold(num(KEY_HIGH_LEVEL), num(KEY_HIGH_RATE)),
            low = AlarmRules.Threshold(num(KEY_LOW_LEVEL), num(KEY_LOW_RATE)),
            confirmSecond = p.getBoolean(KEY_CONFIRM_SECOND, true),
            speakerphone = p.getBoolean(KEY_SPEAKERPHONE, false),
            ringSeconds = p.getInt(KEY_RING_SECONDS, AlarmRules.DEFAULT_RING_SECONDS),
            commands = p.getBoolean(KEY_COMMANDS, false),
            offlineCalls = p.getBoolean(KEY_OFFLINE_CALLS, false),
            offlineMinutes = p.getInt(KEY_OFFLINE_MINUTES, AlarmRules.DEFAULT_OFFLINE_MINUTES)
        )
    }

    @Synchronized
    fun setSettings(context: Context, s: Settings) {
        fun str(v: Double?) = v?.toString()
        val old = getSettings(context)
        if (old.enabled != s.enabled) {
            // Незаконченная тревога с прошлого включения не должна съесть круги звонков новой.
            saveActive(context, null)
            saveStreak(context, null)
            prefs(context).edit().remove(KEY_PAUSE_UNTIL).apply()
        }
        // Команды, написанные до разрешения, не выполняем.
        if (s.commands && !old.commands) {
            prefs(context).edit().putLong(KEY_LAST_COMMAND_TIME, System.currentTimeMillis()).apply()
        }
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, s.enabled)
            .putString(KEY_PHONE1, s.phone1)
            .putString(KEY_PHONE2, s.phone2)
            .putString(KEY_HIGH_LEVEL, str(s.high.levelMmol))
            .putString(KEY_HIGH_RATE, str(s.high.rateMmolPer5Min))
            .putString(KEY_LOW_LEVEL, str(s.low.levelMmol))
            .putString(KEY_LOW_RATE, str(s.low.rateMmolPer5Min))
            .putBoolean(KEY_CONFIRM_SECOND, s.confirmSecond)
            .putBoolean(KEY_SPEAKERPHONE, s.speakerphone)
            .putInt(KEY_RING_SECONDS, s.ringSeconds)
            .putBoolean(KEY_COMMANDS, s.commands)
            .putBoolean(KEY_OFFLINE_CALLS, s.offlineCalls)
            .putInt(KEY_OFFLINE_MINUTES, s.offlineMinutes)
            .apply()
    }

    /** Что мешает звонить; null — можно. */
    fun problem(context: Context, s: Settings): String? = when {
        !hasPermissions(context) -> "Сначала разрешите звонки"
        s.phones.isEmpty() -> "Укажите хотя бы один номер"
        !s.high.isSet && !s.low.isSet -> "Задайте хотя бы один порог: уровень или скорость"
        else -> null
    }

    fun describeThresholds(s: Settings): String {
        fun rule(t: AlarmRules.Threshold, sign: String, rate: String) = listOfNotNull(
            t.levelMmol?.let { "$sign %.1f".format(it) },
            t.rateMmolPer5Min?.let { "$rate %.1f за 5 мин".format(it) }
        ).joinToString(" и ").ifEmpty { "выкл" }
        return "высокий: ${rule(s.high, "≥", "рост ≥")}; низкий: ${rule(s.low, "≤", "падение ≥")}"
    }

    /** Оставляет в номере только «+» в начале и цифры: «+7 (900) 123-45-67» → «+79001234567». */
    fun normalizePhone(text: String): String {
        val trimmed = text.trim()
        val digits = trimmed.filter { it.isDigit() }
        return if (digits.isEmpty()) "" else (if (trimmed.startsWith("+")) "+" else "") + digits
    }

    // ---------- Разрешения и SIM ----------

    val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= 28) add(Manifest.permission.ANSWER_PHONE_CALLS)
        }.toTypedArray()

    fun hasPermissions(context: Context): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    class Sim(val handle: PhoneAccountHandle, val label: String)

    /** SIM-карты, с которых можно звонить; пусто — нет разрешения или SIM (или ошибка — тогда [onError]). */
    @SuppressLint("MissingPermission")
    fun availableSims(context: Context, onError: (Throwable) -> Unit = {}): List<Sim> {
        if (!hasPermissions(context)) return emptyList()
        val tm = context.getSystemService(TelecomManager::class.java)
        return runCatching {
            tm.callCapablePhoneAccounts.mapIndexed { i, handle ->
                Sim(handle, simLabel(context, tm, handle) ?: "SIM ${i + 1}")
            }
        }.onFailure(onError).getOrDefault(emptyList())
    }

    /**
     * Название SIM; null — узнать не удалось, но звонить с неё всё равно можно.
     * С Android 12 getPhoneAccount требует READ_PHONE_NUMBERS (доступ к номеру телефона) и без него
     * бросает SecurityException, поэтому там берём название из SubscriptionManager.
     */
    @SuppressLint("MissingPermission")
    private fun simLabel(context: Context, tm: TelecomManager, handle: PhoneAccountHandle): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            val subId = context.getSystemService(TelephonyManager::class.java).getSubscriptionId(handle)
            context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(subId)?.let { info ->
                val name = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.carrierName?.toString().orEmpty()
                "SIM ${info.simSlotIndex + 1} $name".trim()
            }
        } else {
            tm.getPhoneAccount(handle)?.label?.toString()?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    fun setSim(context: Context, sim: Sim?) {
        prefs(context).edit().apply {
            if (sim == null) {
                remove(KEY_SIM_COMPONENT); remove(KEY_SIM_ID); remove(KEY_SIM_LABEL)
            } else {
                putString(KEY_SIM_COMPONENT, sim.handle.componentName.flattenToString())
                putString(KEY_SIM_ID, sim.handle.id)
                putString(KEY_SIM_LABEL, sim.label)
            }
        }.apply()
    }

    private fun savedSim(context: Context): PhoneAccountHandle? {
        val p = prefs(context)
        val component = p.getString(KEY_SIM_COMPONENT, null)?.let { ComponentName.unflattenFromString(it) } ?: return null
        val id = p.getString(KEY_SIM_ID, null) ?: return null
        return PhoneAccountHandle(component, id)
    }

    /** Текст для экрана: с какой SIM пойдёт звонок и не спросит ли Android её ночью. */
    @SuppressLint("MissingPermission")
    fun simStatus(context: Context): String {
        if (!hasPermissions(context)) return "SIM: сначала разрешите звонки"
        val sims = availableSims(context)
        val label = prefs(context).getString(KEY_SIM_LABEL, null)
        return when {
            sims.isEmpty() -> "⚠ Нет SIM-карты, с которой можно звонить"
            label != null -> "SIM для звонков: $label"
            sims.size == 1 -> "SIM для звонков: ${sims[0].label}"
            runCatching {
                context.getSystemService(TelecomManager::class.java).getDefaultOutgoingPhoneAccount("tel")
            }.getOrNull() != null -> "SIM для звонков: как в настройках телефона"
            else -> "⚠ SIM не выбрана — Android спросит, с какой звонить, и ночной звонок не пройдёт. Выберите SIM"
        }
    }

    // ---------- Состояние тревоги ----------

    private class Active(val kind: Kind, val sinceMs: Long, val rounds: Int, val lastRoundMs: Long)

    private fun loadStreak(context: Context): AlarmRules.Streak? {
        val p = prefs(context)
        val kind = p.getString(KEY_STREAK_KIND, null)?.let { runCatching { Kind.valueOf(it) }.getOrNull() } ?: return null
        return AlarmRules.Streak(kind, p.getLong(KEY_STREAK_SINCE, 0L), p.getLong(KEY_STREAK_LAST, 0L))
    }

    private fun saveStreak(context: Context, streak: AlarmRules.Streak?) {
        prefs(context).edit().apply {
            if (streak == null) {
                remove(KEY_STREAK_KIND); remove(KEY_STREAK_SINCE); remove(KEY_STREAK_LAST)
            } else {
                putString(KEY_STREAK_KIND, streak.kind.name)
                putLong(KEY_STREAK_SINCE, streak.sinceMs)
                putLong(KEY_STREAK_LAST, streak.lastMs)
            }
        }.apply()
    }

    private fun loadActive(context: Context): Active? {
        val p = prefs(context)
        val kind = p.getString(KEY_ALARM_KIND, null)?.let { runCatching { Kind.valueOf(it) }.getOrNull() } ?: return null
        return Active(kind, p.getLong(KEY_ALARM_SINCE, 0L), p.getInt(KEY_ALARM_ROUNDS, 0), p.getLong(KEY_ALARM_LAST_ROUND, 0L))
    }

    private fun saveActive(context: Context, a: Active?) {
        prefs(context).edit().apply {
            if (a == null) {
                remove(KEY_ALARM_KIND); remove(KEY_ALARM_SINCE); remove(KEY_ALARM_ROUNDS); remove(KEY_ALARM_LAST_ROUND)
            } else {
                putString(KEY_ALARM_KIND, a.kind.name)
                putLong(KEY_ALARM_SINCE, a.sinceMs)
                putInt(KEY_ALARM_ROUNDS, a.rounds)
                putLong(KEY_ALARM_LAST_ROUND, a.lastRoundMs)
            }
        }.commit()
    }

    private fun snoozeUntil(context: Context, kind: Kind) = prefs(context).getLong(KEY_SNOOZE_PREFIX + kind.name, 0L)

    /** Строка для экрана: идёт ли сейчас тревога. */
    fun alarmStatus(context: Context): String {
        val now = System.currentTimeMillis()
        loadActive(context)?.let {
            return "🔔 Тревога: ${it.kind.title} с ${hhmm(it.sinceMs)}, кругов звонков: ${it.rounds} из $MAX_ROUNDS"
        }
        Kind.values().forEach { kind ->
            val until = snoozeUntil(context, kind)
            if (until > now) return "Тревога «${kind.title}» подтверждена, звонков не будет до ${hhmm(until)}"
        }
        return "Тревоги нет"
    }

    // ---------- Пауза и работа без интернета ----------

    /** До какого времени звонки на паузе (команда «#тревоги-выкл 2ч»); 0 — паузы нет. */
    private fun pauseUntil(context: Context) = prefs(context).getLong(KEY_PAUSE_UNTIL, 0L)

    private fun offlineActive(context: Context, s: Settings): Boolean = s.offlineCalls &&
        prefs(context).getBoolean(KEY_OFFLINE_ACTIVE, false) &&
        !prefs(context).getBoolean(KEY_OFFLINE_SUPPRESSED, false)

    /** Проверяет сеть на каждом показании: отдельного таймера нет, точность — около 5 минут. */
    private fun updateOffline(context: Context, s: Settings, now: Long) {
        val p = prefs(context)
        val wasActive = p.getBoolean(KEY_OFFLINE_ACTIVE, false)
        if (!s.offlineCalls || ReadingSender.hasInternet(context)) {
            if (wasActive) Prefs.appendLog(context, "Режим «звонки без интернета» закончился")
            p.edit().remove(KEY_OFFLINE_SINCE).remove(KEY_OFFLINE_CHECKED)
                .remove(KEY_OFFLINE_ACTIVE).remove(KEY_OFFLINE_SUPPRESSED).apply()
            return
        }
        // Был перерыв в показаниях — что тогда было с сетью, неизвестно, отсчёт сначала.
        val gap = now - p.getLong(KEY_OFFLINE_CHECKED, 0L) > AlarmRules.MAX_GAP_MS
        val since = if (wasActive || !gap) p.getLong(KEY_OFFLINE_SINCE, now) else now
        val active = wasActive || now - since >= s.offlineMinutes * 60_000L
        p.edit().putLong(KEY_OFFLINE_SINCE, since).putLong(KEY_OFFLINE_CHECKED, now)
            .putBoolean(KEY_OFFLINE_ACTIVE, active).apply()
        if (active && !wasActive) {
            Prefs.appendLog(context, "Интернета нет с ${hhmm(since)} (${ReadingSender.networkState(context)}) — " +
                "звонки при тревоге работают, даже если выключены")
        }
    }

    /** Можно ли сейчас звонить. Пауза главнее режима без интернета: её попросили явно. */
    private fun callsAllowed(context: Context, s: Settings, now: Long): Boolean {
        val until = pauseUntil(context)
        if (until > now) return false
        if (until > 0L) {
            prefs(context).edit().remove(KEY_PAUSE_UNTIL).apply()
            Prefs.appendLog(context, "Пауза звонков закончилась")
            // Пауза могла быть только у звонков без интернета, а он уже вернулся — тогда они выключены.
            if (s.enabled) {
                ReadingSender.sendAlarm(context, "🔔 Пауза закончилась, звонки при тревоге снова включены.", "конец паузы")
            }
        }
        return s.enabled || offlineActive(context, s)
    }

    /** Строка для экрана и «#статус»; пусто — звонки выключены. */
    fun callState(context: Context): String {
        val s = getSettings(context)
        val until = pauseUntil(context)
        return when {
            until > System.currentTimeMillis() -> "⏸ Звонки на паузе до ${hhmm(until)}"
            s.enabled -> alarmStatus(context)
            offlineActive(context, s) -> "📵 Интернета нет — звонки временно включены. ${alarmStatus(context)}"
            else -> ""
        }
    }

    // ---------- Команды из чата ----------

    /** «Выключить», пришедшее позже этого, не выполняем: обстановка могла измениться. */
    private const val MAX_OFF_COMMAND_AGE_MS = 10 * 60_000L

    /**
     * Та же команда так скоро — это MAX обновил своё уведомление после нашего ответа,
     * а не новая просьба. Без этого ответ мог бы вызывать сам себя по кругу.
     */
    private const val SAME_COMMAND_MS = 30_000L

    private var lastCommand: Command? = null
    private var lastCommandHandledAt = 0L

    private class ChatMessage(val text: String?, val timeMs: Long)

    /** Чужие сообщения из уведомления; свои ответы начинаются не с «#» и командой не станут. */
    private fun messagesFromOthers(sbn: StatusBarNotification): List<ChatMessage> {
        val n = sbn.notification
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        if (style != null && style.messages.isNotEmpty()) {
            return style.messages.filter { !isFromMe(style, it) }.map { ChatMessage(it.text?.toString(), it.timestamp) }
        }
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        return listOf(ChatMessage(text, if (n.`when` > 0) n.`when` else sbn.postTime))
    }

    private fun handleCommands(context: Context, sbn: StatusBarNotification) {
        messagesFromOthers(sbn).sortedBy { it.timeMs }.forEach { message ->
            val command = ChatCommands.parse(message.text) ?: return@forEach
            if (message.timeMs <= prefs(context).getLong(KEY_LAST_COMMAND_TIME, 0L)) return@forEach
            prefs(context).edit().putLong(KEY_LAST_COMMAND_TIME, message.timeMs).commit()
            val now = System.currentTimeMillis()
            if (command == lastCommand && now - lastCommandHandledAt < SAME_COMMAND_MS) return@forEach
            lastCommand = command
            lastCommandHandledAt = now
            val name = when (command) {
                Command.On -> "включить звонки"
                is Command.Off -> "выключить звонки" + (command.minutes?.let { " на $it мин" } ?: "")
                Command.Status -> "статус"
                Command.Help -> "помощь"
                Command.Invalid -> "не распознана"
            }
            Prefs.appendLog(context, "Команда из чата: $name (отправлена в ${hhmm(message.timeMs)})")
            ReadingSender.sendAlarm(context, execute(context, command, message.timeMs, now), "ответ на команду «$name»")
        }
    }

    /** Выполняет команду и возвращает ответ в чат. */
    private fun execute(context: Context, command: Command, sentAtMs: Long, now: Long): String = when (command) {
        Command.On -> turnOn(context)
        is Command.Off -> if (now - sentAtMs > MAX_OFF_COMMAND_AGE_MS) {
            "⚠ Команда выключить звонки от ${hhmm(sentAtMs)} дошла с опозданием и не выполнена. Если нужно, отправьте её ещё раз."
        } else {
            turnOff(context, command.minutes, now)
        }
        Command.Status -> statusText(context, now)
        Command.Help -> HELP
        Command.Invalid -> "⚠ Не понял команду, ничего не изменилось.\n$HELP"
    }

    private val HELP = """
        ℹ Команды BG2MAX:
        #тревоги-вкл — включить звонки при тревоге
        #тревоги-выкл — выключить
        #тревоги-выкл 2ч — выключить на время (от 5 мин до 24 ч)
        #статус — сахар, звонки, пороги, заряд и связь
        #помощь — этот список
    """.trimIndent()

    private fun turnOn(context: Context): String {
        val s = getSettings(context)
        problem(context, s)?.let { return "❌ Звонки не включены. На телефоне в BG2MAX: ${it.lowercase()}." }
        if (!Prefs.isEnabled(context)) {
            return "❌ Звонки не включены: на телефоне выключена трансляция показаний, без неё тревога не сработает."
        }
        setSettings(context, s.copy(enabled = true))
        prefs(context).edit().apply {
            remove(KEY_PAUSE_UNTIL)
            // Просят включить — значит, и молчание после подтверждённой тревоги больше не нужно.
            Kind.values().forEach { remove(KEY_SNOOZE_PREFIX + it.name) }
        }.apply()
        return "✅ Звонки при тревоге включены. Пороги — ${describeThresholds(s)}." + simWarning(context)
    }

    private fun turnOff(context: Context, minutes: Int?, now: Long): String {
        val s = getSettings(context)
        val offline = offlineActive(context, s)
        val paused = pauseUntil(context) > now
        if (!s.enabled && !offline) return "ℹ Звонки при тревоге и так выключены." + offlineNote(s)
        abortCalls = true
        saveActive(context, null)
        saveStreak(context, null)
        if (minutes != null) {
            val until = now + minutes * 60_000L
            prefs(context).edit().putLong(KEY_PAUSE_UNTIL, until).apply()
            return "⏸ Звонки при тревоге выключены до ${hhmm(until)}, потом включатся сами" +
                if (s.enabled) "." else ", если интернета всё ещё не будет."
        }
        if (s.enabled) setSettings(context, s.copy(enabled = false))
        if (paused) prefs(context).edit().remove(KEY_PAUSE_UNTIL).apply()
        if (offline) {
            prefs(context).edit().putBoolean(KEY_OFFLINE_SUPPRESSED, true).apply()
            return "🔕 Звонки при тревоге выключены. Сами включатся, только если интернет вернётся и снова пропадёт."
        }
        return "🔕 Звонки при тревоге выключены. Включить: #тревоги-вкл" + offlineNote(s)
    }

    private fun offlineNote(s: Settings) =
        if (s.offlineCalls) "\nЕсли интернета не будет дольше ${s.offlineMinutes} мин, звонки включатся сами." else ""

    private fun simWarning(context: Context) = simStatus(context).takeIf { it.startsWith("⚠") }?.let { "\n$it" }.orEmpty()

    private fun statusText(context: Context, now: Long): String {
        val s = getSettings(context)
        val battery = context.getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val sugar = Prefs.getLastMgdl(context)?.let { (mgdl, time) ->
            "%.1f ммоль/л, %d мин назад".format(GlucoseUtils.mgdlToMmol(mgdl), (now - time) / 60_000)
        } ?: "показаний ещё не было"
        val calls = callState(context).let { if (s.enabled && !it.startsWith("⏸")) "включены. $it" else it }
        return listOfNotNull(
            "ℹ Статус BG2MAX",
            "Сахар: $sugar",
            if (Prefs.isEnabled(context)) null else "⚠ Трансляция показаний выключена",
            "Звонки: " + calls.ifEmpty { "выключены" },
            "Пороги — ${describeThresholds(s)}",
            problem(context, s)?.let { "⚠ Звонить не получится: ${it.lowercase()}" },
            if (s.offlineCalls) "Без интернета дольше ${s.offlineMinutes} мин звонки включаются сами" else null,
            "Телефон: заряд $battery %, ${ReadingSender.networkState(context)}"
        ).joinToString("\n") + simWarning(context)
    }

    // ---------- Обработка показаний ----------

    /** Вызывается на каждое показание (из фонового потока), после отправки его в MAX. */
    @Synchronized
    fun onReading(context: Context, reading: GlucoseReading) {
        val s = getSettings(context)
        val now = System.currentTimeMillis()
        updateOffline(context, s, now)
        if (!callsAllowed(context, s, now)) {
            if (loadActive(context) != null) saveActive(context, null)
            return
        }
        if (now - reading.timestampMs > MAX_READING_AGE_MS) return
        // Повтор того же показания приходит без дельты и снял бы тревогу по скорости.
        if (reading.timestampMs <= prefs(context).getLong(KEY_LAST_READING, 0L)) return
        prefs(context).edit().putLong(KEY_LAST_READING, reading.timestampMs).apply()

        val mmol = GlucoseUtils.mgdlToMmol(reading.mgdl)
        val change = AlarmRules.changePer5Min(reading)
        val kind = AlarmRules.evaluate(s.high, s.low, mmol, change)
        val streak = AlarmRules.nextStreak(loadStreak(context), kind, reading.timestampMs)
        saveStreak(context, streak)

        val active = loadActive(context)
        if (active != null && streak?.kind != active.kind) {
            Prefs.appendLog(context, "Тревога «${active.kind.title}» снята: условие больше не выполняется " +
                "(${describe(mmol, change)})")
            saveActive(context, null)
        }
        if (streak == null) return

        if (!AlarmRules.isConfirmed(streak, s.confirmSecond)) {
            Prefs.appendLog(context, "Условие «${streak.kind.title}» выполнено (${describe(mmol, change)}) — " +
                "жду подтверждения следующим показанием")
            return
        }
        val snooze = snoozeUntil(context, streak.kind)
        if (snooze > now) {
            Prefs.appendLog(context, "Условие «${streak.kind.title}» выполнено, но тревога подтверждена — " +
                "звонков нет до ${hhmm(snooze)}")
            return
        }

        val current = loadActive(context)?.takeIf { it.kind == streak.kind } ?: Active(streak.kind, now, 0, 0L)
        if (current.rounds >= MAX_ROUNDS) {
            Prefs.appendLog(context, "Тревога «${current.kind.title}» продолжается, но все $MAX_ROUNDS круга звонков " +
                "уже были — больше не звоню, пока сахар не вернётся в норму")
            saveActive(context, current)
            return
        }
        if (current.rounds > 0 && now - current.lastRoundMs < REPEAT_MS) return

        if (s.phones.isEmpty()) {
            Prefs.appendLog(context, "Тревога «${current.kind.title}», но номера для звонка не заданы")
            return
        }
        val round = current.rounds + 1
        saveActive(context, Active(current.kind, current.sinceMs, round, now))

        val head = if (round == 1) "📞 Тревога: ${current.kind.title}" else "📞 Повторный звонок ($round из $MAX_ROUNDS): ${current.kind.title}"
        val text = "$head — ${describe(mmol, change)}, ${GlucoseUtils.trendArrow(reading.trendName)}".trimEnd(',', ' ') +
            ".\nЗвоню на номера из настроек. Чтобы остановить звонки, напишите сюда любое сообщение."
        ReadingSender.sendAlarm(context, text, "тревога, круг $round")
        startCalls(context, s.phones, "тревога «${current.kind.title}», круг $round из $MAX_ROUNDS")
    }

    private fun describe(mmol: Double, change: Double?): String =
        "%.1f ммоль/л".format(mmol) + (change?.let { ", %+.1f за 5 мин".format(it) } ?: "")

    /**
     * Уведомление выбранного чата MAX: если в нём сообщение получателя, пришедшее после начала
     * тревоги, — тревога подтверждена. Вызывается слушателем уведомлений.
     */
    @Synchronized
    fun onChatNotification(context: Context, sbn: StatusBarNotification, isNew: Boolean) {
        if (getSettings(context).commands) {
            handleCommands(context, sbn)
            // Команда — не подтверждение: «#статус» во время тревоги не должен её заглушить.
            if (ChatCommands.parse(messagesFromOthers(sbn).lastOrNull()?.text) != null) return
        }
        if (!isNew) return
        val active = loadActive(context)
        if (active == null && !callsRunning.get()) return
        val since = active?.sinceMs ?: roundStartedAt
        if (!isMessageFromOthers(sbn, since, ReadingSender.lastSentAtMs)) return

        val now = System.currentTimeMillis()
        abortCalls = true
        val kind = active?.kind
        if (kind != null) {
            prefs(context).edit().putLong(KEY_SNOOZE_PREFIX + kind.name, now + SNOOZE_MS).apply()
            saveActive(context, null)
        }
        Prefs.appendLog(context, "Получено сообщение из чата — тревога подтверждена, звонки остановлены" +
            if (kind != null) "; «${kind.title}» молчит до ${hhmm(now + SNOOZE_MS)}" else "")
        ReadingSender.sendAlarm(
            context,
            "✅ Сообщение получено, звонки остановлены" +
                if (kind != null) ". До ${hhmm(now + SNOOZE_MS)} по этому порогу звонить не буду." else ".",
            "подтверждение тревоги"
        )
    }

    private fun isMessageFromOthers(sbn: StatusBarNotification, sinceMs: Long, ownLastSentMs: Long): Boolean {
        val n: Notification = sbn.notification
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val last = style?.messages?.lastOrNull()
        if (style != null && last != null) {
            return !isFromMe(style, last) && last.timestamp >= sinceMs
        }
        return sbn.postTime >= sinceMs && sbn.postTime >= ownLastSentMs + OWN_ECHO_MS
    }

    /** В MessagingStyle сообщения владельца телефона идут без отправителя или от style.user. */
    private fun isFromMe(
        style: NotificationCompat.MessagingStyle,
        message: NotificationCompat.MessagingStyle.Message
    ): Boolean {
        val sender = message.person ?: return true
        return (sender.key != null && sender.key == style.user.key) ||
            (sender.name != null && sender.name.toString() == style.user.name?.toString())
    }

    // ---------- Звонки ----------

    private val callsRunning = AtomicBoolean(false)

    @Volatile
    private var abortCalls = false

    @Volatile
    private var roundStartedAt = 0L

    /** Проверка из настроек: один круг звонков без тревоги. */
    fun testCall(context: Context): String? {
        val s = getSettings(context)
        return when {
            !hasPermissions(context) -> "Сначала разрешите звонки"
            s.phones.isEmpty() -> "Укажите хотя бы один номер и сохраните настройки"
            callsRunning.get() -> "Звонки уже идут"
            else -> {
                startCalls(context, s.phones, "проверка из настроек")
                null
            }
        }
    }

    private fun startCalls(context: Context, phones: List<String>, reason: String) {
        if (!callsRunning.compareAndSet(false, true)) {
            Prefs.appendLog(context, "Звонки ($reason) не начаты: ещё идёт предыдущий круг")
            return
        }
        abortCalls = false
        roundStartedAt = System.currentTimeMillis()
        val app = context.applicationContext
        Prefs.appendLog(app, "Начинаю звонки: $reason, номеров: ${phones.size}")
        thread(name = "bg2max-call") {
            val wakeLock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bg2max:call")
            wakeLock.acquire(phones.size * (getSettings(app).ringSeconds * 1000L + CALL_OVERHEAD_MS))
            try {
                phones.forEachIndexed { i, phone ->
                    if (abortCalls) return@thread
                    if (i > 0) Thread.sleep(PAUSE_BETWEEN_CALLS_MS)
                    if (abortCalls) return@thread
                    callOnce(app, phone, "номер ${i + 1}")
                }
            } catch (e: Exception) {
                Prefs.appendLog(app, "Ошибка при звонке: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                callsRunning.set(false)
            }
        }
    }

    /** Номер в журнал не пишем — журнал пересылают разработчику; только «номер 1/2». */
    @SuppressLint("MissingPermission")
    private fun callOnce(context: Context, phone: String, label: String) {
        if (!hasPermissions(context)) {
            Prefs.appendLog(context, "Не звоню на $label: нет разрешения на звонки")
            return
        }
        val tm = context.getSystemService(TelecomManager::class.java)
        if (tm.isInCall) {
            Prefs.appendLog(context, "Не звоню на $label: телефон уже в разговоре")
            return
        }
        val extras = Bundle()
        savedSim(context)?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        // Только просьба к системной звонилке: отдельные прошивки могут её не выполнить.
        val settings = getSettings(context)
        val speakerphone = settings.speakerphone
        if (speakerphone) extras.putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
        tm.placeCall(Uri.fromParts("tel", phone, null), extras)
        val startedAt = System.currentTimeMillis()

        if (!waitFor(CALL_START_TIMEOUT_MS) { tm.isInCall }) {
            Prefs.appendLog(context, "Звонок на $label не начался за ${CALL_START_TIMEOUT_MS / 1000} с — " +
                "проверьте, что Android (на Xiaomi — «Совершать звонки» без запроса) разрешает звонить из фона")
            return
        }
        Prefs.appendLog(context, "Звоню на $label" + if (speakerphone) ", запрошена громкая связь" else "")
        val ended = waitFor(settings.ringSeconds * 1000L) { !tm.isInCall || abortCalls }
        val seconds = (System.currentTimeMillis() - startedAt) / 1000
        if (ended && !tm.isInCall) {
            Prefs.appendLog(context, "Звонок на $label завершён через $seconds с (сброшен, отвечен или нет связи)")
            return
        }
        if (Build.VERSION.SDK_INT >= 28) {
            @Suppress("DEPRECATION")
            val ok = runCatching { tm.endCall() }.getOrDefault(false)
            Prefs.appendLog(context, "Звонок на $label сброшен через $seconds с" +
                (if (abortCalls) " (тревога подтверждена)" else "") + if (ok) "" else " — не удалось, Android не дал")
        } else {
            Prefs.appendLog(context, "Звонок на $label идёт $seconds с, сбросить сам не могу (Android 8)")
        }
        waitFor(10_000L) { !tm.isInCall }
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(500)
        }
        return condition()
    }

    private fun hhmm(ms: Long) = android.text.format.DateFormat.format("HH:mm", ms).toString()
}
