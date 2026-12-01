package com.worker.sleeplie

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import com.worker.sleeplie.service.LieDownMonitorService
import com.worker.sleeplie.ui.MainScreen

class MainActivity : ComponentActivity() {

    private lateinit var appSettings: AppSettings
    private var settings by mutableStateOf(SettingsState())

    /** True while a start waits for the permission dialog; survives recreation. */
    private var pendingStart = false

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
        // Re-arm a pending morning alarm (force stop and some updates drop alarms).
        MorningReward.sync(this)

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
            )
        }
    }

    /**
     * Morning replay: a tap on the morning notification (night key or preview flag in the
     * extras) or any resume inside the morning window plays the confetti once per night.
     */
    override fun onResume() {
        super.onResume()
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
        settings = next
        appSettings.save(next)
        // sync() reads the saved settings (SharedPreferences memory is updated synchronously).
        if (morningChanged) MorningReward.sync(this)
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

    /** BODY_SENSORS: off-body detection on Samsung and the health FGS prerequisite. */
    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.BODY_SENSORS)
    }

    companion object {
        const val EXTRA_WEBHOOK_URL = "webhook_url"
        const val EXTRA_MORNING_NIGHT_KEY = "morning_night_key"
        const val EXTRA_MORNING_PREVIEW = "morning_preview"
        private const val STATE_PENDING_START = "pending_start"
    }
}
