package com.worker.sleeplie.reward

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.DeliveryVerdict
import com.worker.sleeplie.data.MonitorRepository
import com.worker.sleeplie.data.OutboxEntry
import com.worker.sleeplie.data.OutboxPolicy
import com.worker.sleeplie.data.ProcessScope
import com.worker.sleeplie.data.RecordKind
import com.worker.sleeplie.data.RewardCommit
import com.worker.sleeplie.data.RewardStore
import com.worker.sleeplie.data.SettingsState
import com.worker.sleeplie.data.WebhookOutbox
import com.worker.sleeplie.detector.RewardEvent
import com.worker.sleeplie.schedule.NightAutoStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Soft haptics that should not wake a sleeper, plus the evening-transition waveforms. */
object Haptics {
    private const val SOFT_AMPLITUDE = 70

    /** Reward: two short, low-amplitude pulses. */
    fun softDouble(context: Context) = play(context, longArrayOf(0, 120, 250, 120), intArrayOf(0, SOFT_AMPLITUDE, 0, SOFT_AMPLITUDE))

    /** Session timeout: one short pulse. */
    fun softSingle(context: Context) = play(context, longArrayOf(0, 90), intArrayOf(0, SOFT_AMPLITUDE))

    /** Short cheerful confirmation when a transition check passed. */
    fun confirmDismiss(context: Context) = play(context, longArrayOf(0, 50, 70, 90), intArrayOf(0, 110, 0, 140))

    /**
     * Plays an arbitrary waveform. [alarmUsage] tags it as an alarm vibration so the evening
     * transition nudge is not dropped while the screen is off.
     */
    fun playWaveform(context: Context, timings: LongArray, amplitudes: IntArray, alarmUsage: Boolean = true) {
        if (timings.isEmpty() || timings.size != amplitudes.size) return
        try {
            val v = vibratorOf(context) ?: return
            if (!v.hasVibrator()) return
            val effect = if (v.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val usage = if (alarmUsage) VibrationAttributes.USAGE_ALARM else VibrationAttributes.USAGE_NOTIFICATION
                v.vibrate(effect, VibrationAttributes.createForUsage(usage))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(
                    effect,
                    AudioAttributes.Builder()
                        .setUsage(if (alarmUsage) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
            }
        } catch (t: Throwable) {
            Log.w("Haptics", "waveform failed", t)
        }
    }

    private fun vibratorOf(context: Context): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun play(context: Context, timings: LongArray, amplitudes: IntArray) =
        playWaveform(context, timings, amplitudes, alarmUsage = false)
}

/**
 * Reward side effects. Order: commit the local ledger first; only a NEW committed credit
 * triggers the reward notification (see [RewardAlerts]), the morning reward arm
 * (non-test only, see [MorningReward]) and phone sync. Normal-mode webhook payloads go through a
 * persistent, bounded outbox (see [OutboxPolicy]) and are retried on the next app launch or
 * session start; test-mode payloads are sent once and never queued.
 *
 * [scope] should outlive the service (e.g. [ProcessScope]) so stopping the service never
 * cancels a sync that is already running.
 */
class RewardNotifier(
    context: Context,
    private val store: RewardStore,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val outbox = WebhookOutbox(appContext)

    /** Returns the phone-sync job, or null when nothing was newly credited. */
    fun onAchieved(event: RewardEvent, settings: SettingsState): Job? {
        val draft = RewardPayload.from(event, settings.rewardAmountKrw, 0, ZoneId.systemDefault())
        val result = store.record(event, settings.rewardAmountKrw, draft.achievedAt)
        MonitorRepository.publishLedger(result.ledger)
        when (result.kind) {
            RecordKind.DUPLICATE -> {
                MonitorRepository.update { it.copy(rewardCommit = RewardCommit.SAVED, message = "이미 적립된 밤") }
                return null
            }
            RecordKind.COMMIT_FAILED -> {
                MonitorRepository.update { it.copy(rewardCommit = RewardCommit.FAILED, message = "적립 저장 실패: 보상 보류") }
                return null
            }
            RecordKind.NEW -> MonitorRepository.setRewardCommit(RewardCommit.SAVED)
        }

        // Reward channel notification (user-editable vibration); direct haptics only as fallback.
        try {
            RewardAlerts.bedtimeReward(appContext, event.testMode, settings.rewardAmountKrw, result.ledger.totalKrw)
        } catch (t: Throwable) {
            // Already committed: a notification failure must not look like a failed credit.
            Log.w(TAG, "reward notification failed", t)
            Haptics.softDouble(appContext)
        }
        MonitorRepository.celebrate(event.testMode)
        // Optional soft cadence (toggle off by default); the policy re-checks ringer and DND.
        RewardSoundPlayer.playIfAllowed(appContext, RewardSound.BEDTIME)
        if (!event.testMode) {
            try {
                // Arms with the credited amount; the toggle and time are re-read from the saved
                // settings inside, since they may have changed during the session.
                val achievedMs = MorningRewardLogic.parseEpochMs(draft.achievedAt).takeIf { it > 0L }
                    ?: System.currentTimeMillis()
                MorningReward.arm(appContext, event.nightKey, settings.rewardAmountKrw, result.ledger.totalKrw, achievedMs)
            } catch (t: Throwable) {
                // The morning extra must never block the phone sync below.
                Log.w(TAG, "morning reward arm failed", t)
            }
            try {
                NightAutoStart.sync(appContext)
            } catch (t: Throwable) {
                Log.w(TAG, "night auto start sync failed", t)
            }
        }
        val json = draft.copy(totalKrw = result.ledger.totalKrw).toJson()
        val url = settings.webhookUrl
        val queued = OutboxPolicy.shouldEnqueue(event.testMode, url) && outbox.enqueue(
            OutboxEntry(
                id = "${draft.achievedAt}|${event.nightKey}",
                json = json,
                attempts = 0,
                createdAtMs = System.currentTimeMillis(),
            )
        )

        return scope.launch(Dispatchers.IO) {
            val web = launch {
                when {
                    url.isBlank() -> Unit
                    queued -> flushOutbox(appContext, url)
                    else -> {
                        // Test mode (or a failed enqueue): one attempt only.
                        sendOnce(url, json)
                        if (!event.testMode) flushOutbox(appContext, url)
                    }
                }
            }
            val msg = launch { sendWearMessage(json) }
            web.join()
            msg.join()
        }
    }

    private fun sendWearMessage(json: String) {
        try {
            val nodes = Tasks.await(
                Wearable.getNodeClient(appContext).connectedNodes,
                TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS,
            )
            val client = Wearable.getMessageClient(appContext)
            val bytes = json.toByteArray(Charsets.UTF_8)
            for (node in nodes) {
                Tasks.await(
                    client.sendMessage(node.id, RewardPayload.MESSAGE_PATH, bytes),
                    TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS,
                )
            }
        } catch (t: Throwable) {
            // No paired node or no Play services: ignore quietly.
            Log.i(TAG, "wear message skipped: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "RewardNotifier"
        private const val TIMEOUT_MS = 5_000
        private val flushMutex = Mutex()

        /** Retries pending webhook payloads in the background (app launch, session start). */
        fun retryPendingAsync(context: Context) {
            val app = context.applicationContext
            ProcessScope.launch {
                val url = AppSettings(app).load().webhookUrl
                flushOutbox(app, url)
            }
        }

        /** Single attempt without the outbox (test mode). */
        private fun sendOnce(url: String, json: String) {
            val code = post(url, json)
            MonitorRepository.setWebhookStatus(
                when (OutboxPolicy.verdict(code)) {
                    DeliveryVerdict.DELIVERED -> "Webhook HTTP $code (테스트)"
                    else -> "Webhook ${code?.let { "HTTP $it" } ?: "실패"} (테스트, 재전송 없음)"
                }
            )
        }

        /**
         * Sends pending payloads oldest first. 2xx and permanent 4xx remove the entry; a
         * retryable failure counts one attempt (dropping the entry at the limit) and stops
         * this pass, since the endpoint or network is down. Entries outside the policy bounds
         * are pruned first, so no single payload can block the queue forever.
         */
        suspend fun flushOutbox(context: Context, url: String) {
            if (url.isBlank()) return
            val outbox = WebhookOutbox(context)
            flushMutex.withLock {
                val now = System.currentTimeMillis()
                val pruned = outbox.prune(now)
                if (pruned.isNotEmpty()) MonitorRepository.setWebhookStatus("Webhook 오래된 ${pruned.size}건 폐기")
                for (entry in outbox.pending(now)) {
                    currentCoroutineContext().ensureActive()
                    val code = post(url, entry.json)
                    when (OutboxPolicy.verdict(code)) {
                        DeliveryVerdict.DELIVERED -> {
                            outbox.remove(entry.id)
                            MonitorRepository.setWebhookStatus("Webhook HTTP $code")
                        }
                        DeliveryVerdict.DROP -> {
                            outbox.remove(entry.id)
                            MonitorRepository.setWebhookStatus("Webhook HTTP $code: 거부되어 폐기")
                        }
                        DeliveryVerdict.RETRY -> {
                            val next = OutboxPolicy.afterFailure(entry)
                            if (next == null) {
                                outbox.remove(entry.id)
                                MonitorRepository.setWebhookStatus("Webhook 재시도 한도 초과: 폐기")
                            } else {
                                outbox.update(next)
                                MonitorRepository.setWebhookStatus(
                                    if (code == null) "Webhook 실패: 다음 실행 때 재전송" else "Webhook HTTP $code: 재전송 대기"
                                )
                            }
                            return
                        }
                    }
                }
            }
        }

        /** Returns the HTTP status, or null on a network error. Connect and read time out at 5 s. */
        private fun post(url: String, json: String): Int? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (t: Throwable) {
                Log.w(TAG, "webhook failed", t)
                null
            } finally {
                conn?.disconnect()
            }
        }
    }
}
