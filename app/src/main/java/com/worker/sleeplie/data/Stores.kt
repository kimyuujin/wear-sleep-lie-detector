package com.worker.sleeplie.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import com.worker.sleeplie.detector.DetectorSnapshot
import com.worker.sleeplie.detector.RewardEvent
import com.worker.sleeplie.nudge.NudgeSnapshot
import com.worker.sleeplie.reward.MorningRewardLogic
import com.worker.sleeplie.reward.MorningState
import com.worker.sleeplie.schedule.NightAutoStartLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SettingsState(
    val testMode: Boolean = false,
    val requireReadyCheck: Boolean = true,
    val ignoreActiveWindow: Boolean = false,
    val webhookUrl: String = "",
    val rewardAmountKrw: Int = DEFAULT_REWARD_KRW,
    /** Morning alarm notification after a credited night (the in-app replay always works). */
    val morningRewardEnabled: Boolean = true,
    val morningMinuteOfDay: Int = MorningRewardLogic.DEFAULT_MINUTE_OF_DAY,
    /** Confetti harp when the morning celebration plays (app open, tap, preview). */
    val morningSoundEnabled: Boolean = true,
    /** Soft piano cadence on the night achievement; off by default so it never wakes anyone. */
    val bedtimeSoundEnabled: Boolean = false,
    /** 23:00 nightly automatic monitor start via AlarmManager. */
    val autoStartEnabled: Boolean = true,
    val autoStartMinuteOfDay: Int = NightAutoStartLogic.DEFAULT_MINUTE_OF_DAY,
    /** Escalating evening transition haptic checkpoints at 23:00 and 23:45. */
    val eveningNudgeEnabled: Boolean = true,
    /** Registered NFC tag UIDs (normalized uppercase hex); empty accepts any tag. */
    val registeredNfcTagIds: Set<String> = emptySet(),
) {
    companion object {
        const val DEFAULT_REWARD_KRW = 3000
    }
}

/** How the wear state is known in the current session. */
enum class WearMode {
    /** Off-body sensor registered; worn is unknown until its first event. */
    SENSOR,

    /** Device has no off-body sensor: assumed worn (shown in the debug line). */
    NO_SENSOR_FALLBACK,

    /** Sensor unusable (permission denied or registration failed): counting is held. */
    BLOCKED,
}

data class SensorDebug(
    val gravityX: Float?,
    val gravityY: Float?,
    val gravityZ: Float?,
    val motionLevel: Float?,
    /** null = not confirmed yet. */
    val worn: Boolean?,
    val wearMode: WearMode,
    val hasGravitySensor: Boolean,
)

/** Local ledger outcome of the reward just achieved; success UI follows [SAVED] only. */
enum class RewardCommit {
    /** Achieved; the ledger write has not answered yet. */
    PENDING,

    /** Committed (or this night was already committed earlier). */
    SAVED,

    /** The ledger write failed: no reward is announced. */
    FAILED,
}

data class MonitorUiState(
    val running: Boolean = false,
    val snapshot: DetectorSnapshot? = null,
    val debug: SensorDebug? = null,
    /** Session messages: wear warnings, errors, timeouts. */
    val message: String? = null,
    val rewardCommit: RewardCommit? = null,
    /** Webhook delivery status, kept apart so retries never hide a session message. */
    val webhookStatus: String? = null,
    /** "좋은 아침!" banner shown above the status after a morning replay. */
    val morningBanner: String? = null,
    /** Morning alarm schedule / delivery line for the debug area. */
    val morningStatus: String? = null,
    /** Evening transition nudge snapshot while active (or its last dismissal). */
    val nudge: NudgeSnapshot? = null,
    /** Nightly auto-start schedule line for the debug area. */
    val autoStartStatus: String? = null,
)

/** Process-wide state shared between the service and the activity. */
object MonitorRepository {
    private val _state = MutableStateFlow(MonitorUiState())
    val state: StateFlow<MonitorUiState> = _state.asStateFlow()

    private val _ledger = MutableStateFlow(LedgerState())
    val ledger: StateFlow<LedgerState> = _ledger.asStateFlow()

    fun update(transform: (MonitorUiState) -> MonitorUiState) = _state.update(transform)

    fun setMessage(message: String?) = _state.update { it.copy(message = message) }

    fun setWebhookStatus(status: String?) = _state.update { it.copy(webhookStatus = status) }

    fun setRewardCommit(commit: RewardCommit?) = _state.update { it.copy(rewardCommit = commit) }

    fun publishLedger(ledger: LedgerState) {
        _ledger.value = ledger
    }

    private val _celebration = MutableStateFlow<Celebration?>(null)

    /** Pending one-shot reward animation; the UI plays it once and consumes it. */
    val celebration: StateFlow<Celebration?> = _celebration.asStateFlow()

    fun celebrate(testMode: Boolean) {
        _celebration.value = Celebration(
            id = System.nanoTime(),
            testMode = testMode,
            atElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    /** Morning replay: the same confetti plus the "좋은 아침!" banner. */
    fun celebrateMorning(banner: String) {
        _state.update { it.copy(morningBanner = banner) }
        celebrate(testMode = false)
    }

    fun setMorningStatus(status: String?) = _state.update { it.copy(morningStatus = status) }

    fun setAutoStartStatus(status: String?) = _state.update { it.copy(autoStartStatus = status) }

    /** The banner belongs to the moment of the replay: cleared when the screen goes away. */
    fun clearMorningBanner() = _state.update { if (it.morningBanner == null) it else it.copy(morningBanner = null) }

    fun consumeCelebration(id: Long) {
        _celebration.update { if (it?.id == id) null else it }
    }
}

/** A reward moment to celebrate on screen. Stale ones (see [isFresh]) are dropped unplayed. */
data class Celebration(val id: Long, val testMode: Boolean, val atElapsedMs: Long) {
    fun isFresh(nowElapsedMs: Long): Boolean = nowElapsedMs - atElapsedMs < MAX_AGE_MS

    companion object {
        /** Opening the app later than this after the reward skips the animation. */
        const val MAX_AGE_MS = 10 * 60 * 1000L
    }
}

/** Process-lifetime scope for best-effort background work (outbox retries). */
object ProcessScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.IO)

class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(): SettingsState = SettingsState(
        testMode = prefs.getBoolean(K_TEST, false),
        requireReadyCheck = prefs.getBoolean(K_READY, true),
        ignoreActiveWindow = prefs.getBoolean(K_WINDOW, false),
        webhookUrl = prefs.getString(K_URL, "") ?: "",
        rewardAmountKrw = prefs.getInt(K_AMOUNT, SettingsState.DEFAULT_REWARD_KRW),
        morningRewardEnabled = prefs.getBoolean(K_MORNING, true),
        morningMinuteOfDay = prefs.getInt(K_MORNING_MINUTE, MorningRewardLogic.DEFAULT_MINUTE_OF_DAY),
        morningSoundEnabled = prefs.getBoolean(K_MORNING_SOUND, true),
        bedtimeSoundEnabled = prefs.getBoolean(K_BEDTIME_SOUND, false),
        autoStartEnabled = prefs.getBoolean(K_AUTO_START, true),
        autoStartMinuteOfDay = prefs.getInt(K_AUTO_START_MINUTE, NightAutoStartLogic.DEFAULT_MINUTE_OF_DAY),
        eveningNudgeEnabled = prefs.getBoolean(K_EVENING_NUDGE, true),
        registeredNfcTagIds = prefs.getStringSet(K_NFC_TAGS, null)?.toSet() ?: emptySet(),
    )

    fun save(s: SettingsState) {
        prefs.edit()
            .putBoolean(K_TEST, s.testMode)
            .putBoolean(K_READY, s.requireReadyCheck)
            .putBoolean(K_WINDOW, s.ignoreActiveWindow)
            .putString(K_URL, s.webhookUrl.trim())
            .putInt(K_AMOUNT, s.rewardAmountKrw)
            .putBoolean(K_MORNING, s.morningRewardEnabled)
            .putInt(K_MORNING_MINUTE, s.morningMinuteOfDay)
            .putBoolean(K_MORNING_SOUND, s.morningSoundEnabled)
            .putBoolean(K_BEDTIME_SOUND, s.bedtimeSoundEnabled)
            .putBoolean(K_AUTO_START, s.autoStartEnabled)
            .putInt(K_AUTO_START_MINUTE, s.autoStartMinuteOfDay)
            .putBoolean(K_EVENING_NUDGE, s.eveningNudgeEnabled)
            .putStringSet(K_NFC_TAGS, s.registeredNfcTagIds.toSet())
            .apply()
    }

    private companion object {
        const val K_TEST = "test_mode"
        const val K_READY = "require_ready"
        const val K_WINDOW = "ignore_window"
        const val K_URL = "webhook_url"
        const val K_AMOUNT = "reward_amount_krw"
        const val K_MORNING = "morning_reward_enabled"
        const val K_MORNING_MINUTE = "morning_reward_minute"
        const val K_MORNING_SOUND = "morning_sound_enabled"
        const val K_BEDTIME_SOUND = "bedtime_sound_enabled"
        const val K_AUTO_START = "auto_start_enabled"
        const val K_AUTO_START_MINUTE = "auto_start_minute"
        const val K_EVENING_NUDGE = "evening_nudge_enabled"
        const val K_NFC_TAGS = "registered_nfc_tags"
    }
}

class RewardStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rewards", Context.MODE_PRIVATE)

    fun load(): LedgerState = synchronized(LOCK) { read() }

    /**
     * Credits the event once and commits synchronously. Serialized across all instances
     * by a process-wide lock so two callers cannot both see "not yet credited".
     */
    @SuppressLint("ApplySharedPref")
    fun record(event: RewardEvent, amountKrw: Int, achievedAtIso: String): RecordResult = synchronized(LOCK) {
        val cur = read()
        val (kind, next) = LedgerLogic.apply(cur, event, amountKrw, achievedAtIso)
        if (kind == RecordKind.DUPLICATE) return RecordResult(RecordKind.DUPLICATE, cur)
        val committed = prefs.edit()
            .putString(K_NIGHT, next.lastRewardNightKey)
            .putInt(K_COUNT, next.rewardCount)
            .putInt(K_TOTAL, next.totalKrw)
            .putString(K_AT, next.lastAchievedAt)
            .putInt(K_TEST_COUNT, next.testRewardCount)
            .commit()
        if (committed) RecordResult(RecordKind.NEW, next) else RecordResult(RecordKind.COMMIT_FAILED, read())
    }

    private fun read(): LedgerState = LedgerState(
        lastRewardNightKey = prefs.getString(K_NIGHT, null),
        rewardCount = prefs.getInt(K_COUNT, 0),
        totalKrw = prefs.getInt(K_TOTAL, 0),
        lastAchievedAt = prefs.getString(K_AT, null),
        testRewardCount = prefs.getInt(K_TEST_COUNT, 0),
    )

    private companion object {
        val LOCK = Any()
        const val K_NIGHT = "last_reward_night"
        const val K_COUNT = "reward_count"
        const val K_TOTAL = "total_krw"
        const val K_AT = "last_achieved_at"
        const val K_TEST_COUNT = "test_reward_count"
    }
}

/**
 * Morning reward state ([MorningState]). Like [RewardStore], every read-modify-write runs
 * under one process-wide lock and commits synchronously, so the alarm receiver and the
 * activity cannot both claim the same night's notification or celebration.
 */
class MorningRewardStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("morning_reward", Context.MODE_PRIVATE)

    fun load(): MorningState = synchronized(LOCK) { read() }

    /**
     * Applies [transform] when [accept] holds for the current state. Returns the state it
     * accepted (before the change), or null when rejected or the commit failed.
     */
    @SuppressLint("ApplySharedPref")
    fun claim(accept: (MorningState) -> Boolean, transform: (MorningState) -> MorningState): MorningState? =
        synchronized(LOCK) {
            val cur = read()
            if (!accept(cur)) return null
            val next = transform(cur)
            val ok = prefs.edit()
                .putString(K_PENDING, next.pendingNightKey)
                .putInt(K_AMOUNT, next.amountKrw)
                .putInt(K_TOTAL, next.totalKrw)
                .putString(K_NOTIFIED, next.notifiedNightKey)
                .putString(K_CELEBRATED, next.celebratedNightKey)
                .putLong(K_ARMED_AT, next.armedAtEpochMs)
                .commit()
            if (ok) cur else null
        }

    private fun read() = MorningState(
        pendingNightKey = prefs.getString(K_PENDING, null),
        amountKrw = prefs.getInt(K_AMOUNT, 0),
        totalKrw = prefs.getInt(K_TOTAL, 0),
        notifiedNightKey = prefs.getString(K_NOTIFIED, null),
        celebratedNightKey = prefs.getString(K_CELEBRATED, null),
        armedAtEpochMs = prefs.getLong(K_ARMED_AT, 0L),
    )

    private companion object {
        val LOCK = Any()
        const val K_ARMED_AT = "morning_armed_at_ms"
        const val K_PENDING = "pending_morning_night"
        const val K_AMOUNT = "pending_amount_krw"
        const val K_TOTAL = "pending_total_krw"
        const val K_NOTIFIED = "morning_notified_night"
        const val K_CELEBRATED = "morning_celebrated_night"
    }
}

/**
 * Pending webhook payloads, kept until delivered, permanently rejected, or dropped by the
 * [OutboxPolicy] bounds (attempts, age, queue size).
 */
class WebhookOutbox(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("webhook_outbox", Context.MODE_PRIVATE)

    /** Adds [entry] and drops the oldest entries beyond the queue cap in the same commit. */
    @SuppressLint("ApplySharedPref")
    fun enqueue(entry: OutboxEntry): Boolean = synchronized(LOCK) {
        val others = readAll(entry.createdAtMs).filter { it.id != entry.id }
        val (_, dropped) = OutboxPolicy.prune(others + entry, entry.createdAtMs)
        val editor = prefs.edit()
        dropped.filter { it.id != entry.id }.forEach { editor.remove(it.id) }
        editor.putString(entry.id, entry.encode()).commit()
    }

    /** Entries to try now, oldest first (already within the policy bounds). */
    fun pending(nowMs: Long): List<OutboxEntry> = synchronized(LOCK) {
        OutboxPolicy.prune(readAll(nowMs), nowMs).first
    }

    /** Removes entries outside the policy bounds and returns them. */
    @SuppressLint("ApplySharedPref")
    fun prune(nowMs: Long): List<OutboxEntry> = synchronized(LOCK) {
        val all = readAll(nowMs)
        val (_, dropped) = OutboxPolicy.prune(all, nowMs)
        val unreadable = prefs.all.keys - all.map { it.id }.toSet()
        if (dropped.isNotEmpty() || unreadable.isNotEmpty()) {
            val editor = prefs.edit()
            dropped.forEach { editor.remove(it.id) }
            unreadable.forEach { editor.remove(it) }
            editor.commit()
        }
        dropped
    }

    @SuppressLint("ApplySharedPref")
    fun update(entry: OutboxEntry) = synchronized(LOCK) {
        prefs.edit().putString(entry.id, entry.encode()).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun remove(id: String) = synchronized(LOCK) {
        prefs.edit().remove(id).commit()
    }

    private fun readAll(nowMs: Long): List<OutboxEntry> =
        prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { OutboxEntry.decode(k, it, nowMs) } }

    private companion object {
        val LOCK = Any()
    }
}
