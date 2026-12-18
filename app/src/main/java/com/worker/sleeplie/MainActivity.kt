package com.worker.sleeplie

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.MonitorRepository
import com.worker.sleeplie.data.RewardStore
import com.worker.sleeplie.data.SettingsState
import com.worker.sleeplie.data.WebhookUrl
import com.worker.sleeplie.reward.MorningReward
import com.worker.sleeplie.reward.MorningRewardLogic
import com.worker.sleeplie.reward.RewardAlerts
import com.worker.sleeplie.reward.RewardNotifier
import com.worker.sleeplie.reward.RewardSound
import com.worker.sleeplie.reward.RewardSoundPlayer
import com.worker.sleeplie.schedule.NightAutoStart
import com.worker.sleeplie.service.LieDownMonitorService
import com.worker.sleeplie.ui.MainScreen
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var appSettings: AppSettings
    private var settings by mutableStateOf(SettingsState())

    /** True while a start waits for the permission dialog; survives recreation. */
    private var pendingStart = false

    /** True while the next NFC tag should be stored as a registered dismiss tag. */
    private var nfcRegistering by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            // Start regardless: without BODY_SENSORS the service ends at once and says why.
            if (pendingStart) LieDownMonitorService.start(this, ready = false)
            pendingStart = false
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingStart = savedInstanceState?.getBoolean(STATE_PENDING_START, false) ?: false
        appSettings = AppSettings(this)
        settings = appSettings.load()
        MonitorRepository.publishLedger(RewardStore(this).load())
        applyIntentExtras(intent)
        RewardNotifier.retryPendingAsync(this)
        // Channels must exist before the settings chip can open one.
        RewardAlerts.ensureChannels(this)
        // Re-arm pending morning and nightly auto-start alarms (force stop/updates drop alarms).
        MorningReward.sync(this)
        NightAutoStart.sync(this)
        if (consumeAutoStart(intent) && !MonitorRepository.state.value.running) startMonitoring()

        setContent {
            val state by MonitorRepository.state.collectAsStateWithLifecycle()
            val ledger by MonitorRepository.ledger.collectAsStateWithLifecycle()
            // Collected only while resumed, so a reward earned with the screen off plays on return.
            val celebration by MonitorRepository.celebration.collectAsStateWithLifecycle(
                minActiveState = Lifecycle.State.RESUMED,
            )
            MainScreen(
                celebration = celebration,
                onCelebrationDone = MonitorRepository::consumeCelebration,
                state = state,
                ledger = ledger,
                settings = settings,
                onStart = ::startMonitoring,
                onStop = { LieDownMonitorService.stop(this) },
                onConfirmReady = { LieDownMonitorService.confirmReady(this) },
                onSettingsChange = ::updateSettings,
                onOpenRewardVibration = {
                    if (!RewardAlerts.openBedtimeChannelSettings(this)) {
                        MonitorRepository.setMessage("알림 설정 화면을 열 수 없음: 시스템 설정 > 앱 > 알림")
                    }
                },
                onPreviewMorning = {
                    // The chip is disabled while monitoring; guard the vibration anyway.
                    if (!MonitorRepository.state.value.running) {
                        MorningReward.preview(this, settings, MonitorRepository.ledger.value)
                        playMorningSound()
                    }
                },
                nfcRegistering = nfcRegistering,
                onNfcRegisterToggle = ::toggleNfcRegistering,
                onClearNfcTags = {
                    updateSettings(settings.copy(registeredNfcTagIds = emptySet()))
                    MonitorRepository.setMessage("NFC 태그 초기화")
                },
                onTestNudge = { LieDownMonitorService.triggerTestNudge(this) },
            )
        }
    }

    /**
     * Morning replay: a tap on the morning notification (night key or preview flag in the
     * extras) or any resume inside the morning window plays the confetti once per night.
     */
    override fun onResume() {
        super.onResume()
        enableNfcDispatch()
        val i = intent
        // Reopened from recents: the original intent comes back with its extras; a past tap
        // must not count as a new one.
        val fromHistory = i != null && (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val preview = !fromHistory && i?.getBooleanExtra(EXTRA_MORNING_PREVIEW, false) == true
        val tapped = if (fromHistory) null else i?.getStringExtra(EXTRA_MORNING_NIGHT_KEY)
        i?.removeExtra(EXTRA_MORNING_PREVIEW)
        i?.removeExtra(EXTRA_MORNING_NIGHT_KEY)
        if (preview) {
            MonitorRepository.celebrateMorning(MorningRewardLogic.bannerText(settings.rewardAmountKrw) + " (미리보기)")
            playMorningSound()
            return
        }
        MorningReward.claimCelebration(this, tapped)?.let { banner ->
            MonitorRepository.celebrateMorning(banner)
            playMorningSound()
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            nfcAdapter()?.disableForegroundDispatch(this)
        } catch (t: Exception) {
            Log.w(TAG, "NFC foreground dispatch disable failed", t)
        }
    }

    /** Confetti harp with the morning confetti; [RewardSoundPlayer] applies the toggle, ringer and DND. */
    private fun playMorningSound() {
        RewardSoundPlayer.playIfAllowed(this, RewardSound.MORNING)
    }

    /** The "좋은 아침!" banner is for this visit only; it must not linger until the evening. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) MonitorRepository.clearMorningBanner()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PENDING_START, pendingStart)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
        if (consumeAutoStart(intent) && !MonitorRepository.state.value.running) startMonitoring()
        handleNfcIntent(intent)
    }

    private fun consumeAutoStart(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) != true) return false
        intent.removeExtra(EXTRA_AUTO_START)
        return true
    }

    @Suppress("DEPRECATION")
    private fun nfcAdapter(): NfcAdapter? = NfcAdapter.getDefaultAdapter(this)

    @SuppressLint("UnspecifiedImmutableFlag")
    private fun enableNfcDispatch() {
        val adapter = nfcAdapter() ?: return
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        )
        val pi = PendingIntent.getActivity(
            this, REQ_NFC_DISPATCH,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        try {
            adapter.enableForegroundDispatch(this, pi, null, null)
        } catch (t: Exception) {
            Log.w(TAG, "NFC foreground dispatch failed", t)
        }
    }

    private fun handleNfcIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != NfcAdapter.ACTION_TAG_DISCOVERED &&
            action != NfcAdapter.ACTION_NDEF_DISCOVERED &&
            action != NfcAdapter.ACTION_TECH_DISCOVERED
        ) {
            return
        }
        val id = intent.getByteArrayExtra(NfcAdapter.EXTRA_ID) ?: return
        if (id.isEmpty()) return
        val tagId = id.joinToString("") { byte ->
            java.lang.String.format(Locale.ROOT, "%02X", byte.toInt() and 0xFF)
        }
        if (nfcRegistering) {
            nfcRegistering = false
            updateSettings(settings.copy(registeredNfcTagIds = settings.registeredNfcTagIds + tagId))
            MonitorRepository.setMessage("NFC 태그 등록됨: $tagId")
        } else {
            LieDownMonitorService.onNfcTag(this, tagId)
        }
    }

    private fun toggleNfcRegistering() {
        nfcRegistering = !nfcRegistering
        MonitorRepository.setMessage(
            if (nfcRegistering) "NFC 태그를 워치 뒷면에 대세요" else "NFC 태그 등록 대기 취소"
        )
    }

    /**
     * Debug builds only: `adb shell am start -n com.worker.sleeplie/.MainActivity --es webhook_url "http://..."`.
     * The extra is consumed, so a recreation does not apply it again over a later change.
     */
    private fun applyIntentExtras(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val raw = intent?.getStringExtra(EXTRA_WEBHOOK_URL) ?: return
        intent.removeExtra(EXTRA_WEBHOOK_URL)
        val url = WebhookUrl.normalize(raw)
        if (url == null) {
            MonitorRepository.setMessage("잘못된 Webhook URL(http/https만)")
            return
        }
        updateSettings(settings.copy(webhookUrl = url))
    }

    private fun updateSettings(next: SettingsState) {
        val morningChanged = next.morningRewardEnabled != settings.morningRewardEnabled ||
            next.morningMinuteOfDay != settings.morningMinuteOfDay
        val autoStartChanged = next.autoStartEnabled != settings.autoStartEnabled ||
            next.autoStartMinuteOfDay != settings.autoStartMinuteOfDay
        settings = next
        appSettings.save(next)
        // sync() reads the saved settings (SharedPreferences memory is updated synchronously).
        if (morningChanged) MorningReward.sync(this)
        if (autoStartChanged) NightAutoStart.sync(this)
    }

    /**
     * Always starts unconfirmed: with the ready check on, the session waits in WAITING_READY
     * until the "잘 준비 완료" chip is tapped; with it off, the engine ignores readiness.
     */
    private fun startMonitoring() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            LieDownMonitorService.start(this, ready = false)
        } else {
            pendingStart = true
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * BODY_SENSORS: off-body detection on Samsung and the health FGS prerequisite.
     * ACTIVITY_RECOGNITION enables the optional hardware step detector; denying it is not fatal
     * because the accelerometer walking check still works.
     */
    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.BODY_SENSORS)
        add(Manifest.permission.ACTIVITY_RECOGNITION)
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_NFC_DISPATCH = 33
        const val EXTRA_WEBHOOK_URL = "webhook_url"
        const val EXTRA_MORNING_NIGHT_KEY = "morning_night_key"
        const val EXTRA_MORNING_PREVIEW = "morning_preview"
        const val EXTRA_AUTO_START = "auto_start"
        private const val STATE_PENDING_START = "pending_start"
    }
}
