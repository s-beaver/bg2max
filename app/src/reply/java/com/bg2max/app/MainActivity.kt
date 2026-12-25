package com.bg2max.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.bg2max.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Экран варианта reply: доступ к уведомлениям, выбор чата, работа в фоне, журнал. */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    /** Переключатель ставим сами по сохранённому состоянию — это не нажатие пользователя. */
    private var syncingCallSwitch = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            startForwardService()
        }

    private val callPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (!CallAlarm.hasPermissions(this)) {
                Toast.makeText(this, "Без разрешения на звонки тревожный звонок не сработает", Toast.LENGTH_LONG).show()
            }
            refresh()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DisclaimerActivity.isAccepted(this)) {
            startActivity(Intent(this, DisclaimerActivity::class.java))
            finish()
            return
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.textVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.switchEnabled.isChecked = Prefs.isEnabled(this)
        MessageOptionsView.show(binding.messageOptions, Prefs.getMessageOptions(this))
        showCallSettings(CallAlarm.getSettings(this))

        binding.btnAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        binding.btnPickChat.setOnClickListener { pickChat() }
        binding.btnBattery.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.btnAppSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        binding.btnSave.setOnClickListener { saveOptions(showToast = true) }
        binding.btnTestMessage.setOnClickListener { sendTestMessage() }
        binding.btnSimulateReading.setOnClickListener { simulateReading() }
        binding.btnShareLog.setOnClickListener { shareLog() }
        binding.btnClearLog.setOnClickListener { confirmClearLog() }
        binding.btnDisclaimer.setOnClickListener { startActivity(DisclaimerActivity.viewIntent(this)) }
        binding.btnPrivacy.setOnClickListener { startActivity(DataWipe.privacyIntent()) }
        binding.btnWipe.setOnClickListener { confirmWipe() }
        binding.switchEnabled.setOnCheckedChangeListener { _, checked -> onToggleEnabled(checked) }

        binding.callAlarm.btnCallPermissions.setOnClickListener {
            callPermissionLauncher.launch(CallAlarm.requiredPermissions)
        }
        binding.callAlarm.btnSim.setOnClickListener { pickSim() }
        binding.callAlarm.btnTestCall.setOnClickListener { confirmTestCall() }
        binding.callAlarm.switchCallEnabled.setOnCheckedChangeListener { _, checked ->
            if (!syncingCallSwitch) onToggleCallAlarm(checked)
        }
    }

    override fun onResume() {
        super.onResume()
        ReplyState.onChange = { runOnUiThread { refresh() } }
        GlucoseForwardService.ensureRunning(this, "открыт экран приложения")
        // После выдачи доступа или перезапуска процесса система не всегда сразу подключает слушателя.
        if (hasListenerAccess() && !ReplyState.listenerConnected) {
            NotificationListenerService.requestRebind(ComponentName(this, ReplyListenerService::class.java))
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        ReplyState.onChange = null
    }

    private fun refresh() {
        binding.textAccess.text = when {
            !hasListenerAccess() -> "❌ Нет доступа — без него приложение не видит уведомления MAX"
            !ReplyState.listenerConnected -> "⏳ Доступ есть, слушатель ещё не подключился"
            else -> "✅ Доступ есть"
        }

        val wanted = ReplyPrefs.getTarget(this)
        val button = ReplyState.target
        binding.textTarget.text = when {
            wanted == null -> "Чат не выбран"
            ReplyState.blockedBy != null ->
                "«${wanted.chatName}» — ⚠ отправка остановлена: у «${ReplyState.blockedBy}» та же кнопка ответа. " +
                    "Нужно новое сообщение из «${wanted.chatName}»"
            button == null ->
                "«${wanted.chatName}» — ⚠ кнопки ответа нет. Нужно новое сообщение из этого чата в MAX"
            else -> "«${wanted.chatName}» (${button.kind}) — ✅ кнопка ответа получена в " +
                android.text.format.DateFormat.format("HH:mm", button.capturedAt)
        }

        val pm = getSystemService(PowerManager::class.java)
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        binding.textBattery.text =
            if (ignoring) "✅ Оптимизация батареи отключена" else "⚠ Оптимизация батареи включена — Android может усыплять приложение"
        binding.btnBattery.isEnabled = !ignoring

        binding.textLastReading.text = Prefs.getLastReadingText(this)
        binding.textLog.text = Prefs.getLog(this)
        binding.textAapsDump.text = Prefs.getLastAapsDumpText(this)
        MessageOptionsView.refreshAaps(binding.messageOptions, this)

        val call = binding.callAlarm
        val hasCallPermissions = CallAlarm.hasPermissions(this)
        call.textCallPermissions.text =
            if (hasCallPermissions) "✅ Звонки разрешены" else "❌ Нет разрешения на звонки"
        call.btnCallPermissions.isEnabled = !hasCallPermissions
        call.textSim.text = CallAlarm.simStatus(this)
        call.btnSim.isEnabled = hasCallPermissions
        call.textCallState.text = CallAlarm.callState(this)
        // Звонки могли включить или выключить командой из чата: иначе «Сохранить» вернуло бы старое.
        syncingCallSwitch = true
        call.switchCallEnabled.isChecked = CallAlarm.getSettings(this).enabled
        syncingCallSwitch = false
    }

    private fun showCallSettings(s: CallAlarm.Settings) {
        fun num(v: Double?) = v?.let { it.toString().removeSuffix(".0").replace('.', ',') }.orEmpty()
        with(binding.callAlarm) {
            switchCallEnabled.isChecked = s.enabled
            inputPhone1.setText(s.phone1)
            inputPhone2.setText(s.phone2)
            inputHighLevel.setText(num(s.high.levelMmol))
            inputHighRate.setText(num(s.high.rateMmolPer5Min))
            inputLowLevel.setText(num(s.low.levelMmol))
            inputLowRate.setText(num(s.low.rateMmolPer5Min))
            checkboxConfirmSecond.isChecked = s.confirmSecond
            checkboxSpeakerphone.isChecked = s.speakerphone
            inputRingSeconds.setText(s.ringSeconds.toString())
            checkboxCommands.isChecked = s.commands
            checkboxOfflineCalls.isChecked = s.offlineCalls
            inputOfflineMinutes.setText(s.offlineMinutes.toString())
        }
    }

    private fun readCallSettings(): CallAlarm.Settings = with(binding.callAlarm) {
        fun num(input: android.widget.EditText) = AlarmRules.parseNumber(input.text.toString())
        CallAlarm.Settings(
            enabled = switchCallEnabled.isChecked,
            phone1 = CallAlarm.normalizePhone(inputPhone1.text.toString()),
            phone2 = CallAlarm.normalizePhone(inputPhone2.text.toString()),
            high = AlarmRules.Threshold(num(inputHighLevel), num(inputHighRate)),
            low = AlarmRules.Threshold(num(inputLowLevel), num(inputLowRate)),
            confirmSecond = checkboxConfirmSecond.isChecked,
            speakerphone = checkboxSpeakerphone.isChecked,
            ringSeconds = AlarmRules.parseRingSeconds(inputRingSeconds.text.toString()),
            commands = checkboxCommands.isChecked,
            offlineCalls = checkboxOfflineCalls.isChecked,
            offlineMinutes = AlarmRules.parseOfflineMinutes(inputOfflineMinutes.text.toString())
        )
    }

    private fun onToggleCallAlarm(checked: Boolean) {
        val s = readCallSettings()
        if (checked) {
            val problem = CallAlarm.problem(this, s)
            if (problem != null) {
                Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                binding.callAlarm.switchCallEnabled.isChecked = false
                if (!CallAlarm.hasPermissions(this)) callPermissionLauncher.launch(CallAlarm.requiredPermissions)
                return
            }
        } else if (!CallAlarm.getSettings(this).enabled) {
            return // Выключили программно после неудачной проверки — сохранять и писать в журнал нечего.
        }
        CallAlarm.setSettings(this, s)
        binding.callAlarm.inputRingSeconds.setText(s.ringSeconds.toString())
        binding.callAlarm.inputOfflineMinutes.setText(s.offlineMinutes.toString())
        Prefs.appendLog(this, "Звонок при тревоге " + if (checked) "включён: ${describeRules(s)}" else "выключен")
        refresh()
    }

    private fun describeRules(s: CallAlarm.Settings): String = CallAlarm.describeThresholds(s) +
        "; номеров: ${s.phones.size}; второе показание: " + if (s.confirmSecond) "да" else "нет"

    private fun pickSim() {
        val sims = CallAlarm.availableSims(this) {
            Prefs.appendLog(this, "Не удалось получить список SIM: ${it.javaClass.simpleName}: ${it.message}")
        }
        if (sims.isEmpty()) {
            Toast.makeText(this, "Нет SIM-карты, с которой можно звонить", Toast.LENGTH_LONG).show()
            return
        }
        val labels = (listOf("Как в настройках телефона") + sims.map { it.label }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("С какой SIM звонить?")
            .setItems(labels) { _, index ->
                CallAlarm.setSim(this, if (index == 0) null else sims[index - 1])
                refresh()
            }
            .show()
    }

    private fun confirmTestCall() {
        saveOptions(showToast = false)
        AlertDialog.Builder(this)
            .setTitle("Проверить звонок?")
            .setMessage("Телефон сейчас позвонит на номера из настроек по очереди, каждый звонок сбросится через " +
                "${CallAlarm.getSettings(this).ringSeconds} с. " +
                "Проверьте на телефоне получателя, что звонок слышен в режиме «Не беспокоить».")
            .setPositiveButton("Позвонить") { _, _ ->
                CallAlarm.testCall(this)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                refresh()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun hasListenerAccess() =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun pickChat() {
        val candidates = ReplyState.candidates()
        if (candidates.isEmpty()) {
            Toast.makeText(
                this,
                if (hasListenerAccess()) "Пока не было уведомлений MAX с кнопкой «Ответить». " +
                    "Попросите получателя написать на этот телефон и попробуйте снова"
                else "Сначала дайте доступ к уведомлениям (шаг 1)",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = candidates.map {
            "${it.chatName} (${it.kind}, " + android.text.format.DateFormat.format("HH:mm", it.capturedAt) + ")"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Куда отправлять показания?")
            .setItems(labels) { _, index -> confirmChat(candidates[index]) }
            .show()
    }

    private fun confirmChat(button: ReplyButton) {
        AlertDialog.Builder(this)
            .setTitle("Отправлять в «${button.chatName}»?")
            .setMessage(
                "Показания глюкозы будут уходить в этот чат (${button.kind}) от имени вашего аккаунта MAX " +
                    "каждые 5 минут. Их увидят все участники чата."
            )
            .setPositiveButton("Да") { _, _ ->
                ReplyPrefs.setTarget(this, button)
                ReplyState.target = button
                ReplyBackup.save(this, button)
                ReplyState.blockedBy = null
                Prefs.appendLog(this, "Выбран чат «${button.chatName}» (${button.kind}, канал ${button.channelId}, id=${button.notificationId})")
                ReadingSender.updateStatus(this)
                refresh()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun saveOptions(showToast: Boolean) {
        Prefs.setMessageOptions(this, MessageOptionsView.read(binding.messageOptions))
        val call = readCallSettings()
        val problem = if (call.enabled || call.offlineCalls) CallAlarm.problem(this, call) else null
        if (problem != null) {
            // Номера или пороги стёрли при включённом звонке — выключаем, чтобы не было иллюзии защиты.
            binding.callAlarm.checkboxOfflineCalls.isChecked = false
            binding.callAlarm.switchCallEnabled.isChecked = false
            CallAlarm.setSettings(this, readCallSettings())
            Toast.makeText(this, "Звонок при тревоге выключен: $problem", Toast.LENGTH_LONG).show()
            return
        }
        CallAlarm.setSettings(this, call)
        // Пустое или слишком большое значение заменено — показываем то, что действует.
        binding.callAlarm.inputRingSeconds.setText(call.ringSeconds.toString())
        binding.callAlarm.inputOfflineMinutes.setText(call.offlineMinutes.toString())
        if (showToast) Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
    }

    private fun onToggleEnabled(checked: Boolean) {
        saveOptions(showToast = false)
        if (checked) {
            val problem = when {
                !hasListenerAccess() -> "Сначала дайте доступ к уведомлениям (шаг 1)"
                ReplyPrefs.getTarget(this) == null -> "Сначала выберите чат (шаг 2)"
                else -> null
            }
            if (problem != null) {
                Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                binding.switchEnabled.isChecked = false
                return
            }
            Prefs.setEnabled(this, true)
            requestNotificationPermissionThenStart()
        } else if (Prefs.isEnabled(this)) {
            Prefs.setEnabled(this, false)
            stopService(Intent(this, GlucoseForwardService::class.java))
            Prefs.appendLog(this, "Трансляция выключена пользователем")
            refresh()
        }
    }

    private fun requestNotificationPermissionThenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startForwardService()
        }
    }

    private fun startForwardService() {
        ContextCompat.startForegroundService(this, Intent(this, GlucoseForwardService::class.java))
        ReadingSender.updateStatus(this)
        refresh()
    }

    private fun sendTestMessage() {
        val ok = ReadingSender.sendTest(this, "✅ BG2MAX подключён и готов пересылать показания глюкозы")
        Toast.makeText(
            this,
            if (ok) "Передано в MAX — проверьте, появилось ли сообщение в чате" else "Не отправлено — причина в журнале",
            Toast.LENGTH_LONG
        ).show()
        refresh()
    }

    /** То же, что делает приёмник xDrip+, но со случайным показанием — проверка всей цепочки. */
    private fun simulateReading() {
        saveOptions(showToast = false)
        val trends = listOf("Flat", "SingleUp", "FortyFiveUp", "DoubleUp", "SingleDown", "FortyFiveDown", "DoubleDown")
        val timestamp = System.currentTimeMillis()
        val reading = GlucoseReading(
            mgdl = (70..220).random().toDouble(),
            trendName = trends.random(),
            timestampMs = timestamp,
            rateMgdlPerMin = (-30..30).random() / 10.0,
            sensorBatteryPercent = (40..100).random(),
            noiseWarning = listOf(0, 0, 0, 1, 2).random(),
            sourceDescription = "Симуляция (без xDrip+)",
            sensorStartedAtMs = timestamp - (0..9).random() * 86_400_000L
        )
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { GlucoseEventHandler.handle(this@MainActivity, reading) }
            refresh()
        }
    }

    /** Полный журнал файлом: за несколько дней он не влезает в текст сообщения. */
    private fun shareLog() {
        val dir = File(cacheDir, "logs").apply { mkdirs() }
        val stamp = android.text.format.DateFormat.format("yyyy-MM-dd_HH-mm", System.currentTimeMillis())
        val file = File(dir, "bg2max-reply-log_$stamp.txt")
        file.writeText(
            "BG2MAX v${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\n" +
                Prefs.getFullLog(this)
        )
        val uri = FileProvider.getUriForFile(this, "$packageName.logs", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Журнал BG2MAX"))
    }

    private fun confirmClearLog() {
        AlertDialog.Builder(this)
            .setTitle("Очистить журнал?")
            .setMessage("Если идёт проверка, сначала перешлите журнал — после очистки его не вернуть.")
            .setPositiveButton("Очистить") { _, _ ->
                Prefs.clearLog(this)
                refresh()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmWipe() {
        AlertDialog.Builder(this)
            .setTitle("Удалить все данные?")
            .setMessage(
                "Трансляция остановится. Будут удалены выбранный чат, настройки сообщения, журнал, " +
                    "последнее показание и данные AndroidAPS. Вернуть их нельзя.\n\n" +
                    "Доступ к уведомлениям — настройка Android: чтобы приложение перестало видеть " +
                    "уведомления MAX, отключите его в настройках или удалите приложение."
            )
            .setPositiveButton("Удалить") { _, _ ->
                DataWipe.wipeAll(this)
                ReplyState.target = null
                ReplyState.blockedBy = null
                ReplyState.clearCandidates()
                Toast.makeText(this, "Данные удалены", Toast.LENGTH_LONG).show()
                // Согласие с отказом от ответственности тоже удалено — экран начнётся с него.
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
