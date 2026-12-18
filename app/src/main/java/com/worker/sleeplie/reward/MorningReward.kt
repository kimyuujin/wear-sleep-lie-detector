package com.worker.sleeplie.reward

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.LedgerState
import com.worker.sleeplie.data.MonitorRepository
import com.worker.sleeplie.data.MorningRewardStore
import com.worker.sleeplie.data.RewardStore
import com.worker.sleeplie.data.SettingsState
import com.worker.sleeplie.schedule.NightAutoStart
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Morning reward glue: arms the morning after a real credit, schedules an inexact
 * `setAndAllowWhileIdle` alarm (no SCHEDULE_EXACT_ALARM needed; it still fires in Doze),
 * posts the morning notification when it rings, and claims the in-app confetti replay.
 * All decisions come from [MorningRewardLogic]; all state changes go through
 * [MorningRewardStore.claim], so each night's notification and replay happen at most once.
 *
 * Settings are always re-read from [AppSettings] here: a monitoring session captures its
 * settings at start, and the morning toggle may change while it runs.
 */
object MorningReward {
    private const val TAG = "MorningReward"
    const val ACTION_ALARM = "com.worker.sleeplie.action.MORNING_REWARD"
    private const val REQ_ALARM = 20
    private val STATUS_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    /** Called after a NEW, non-test credit for [nightKey] achieved at [armedAtEpochMs]. */
    fun arm(context: Context, nightKey: String, amountKrw: Int, totalKrw: Int, armedAtEpochMs: Long) {
        val store = MorningRewardStore(context)
        store.claim({ true }) { MorningRewardLogic.arm(it, nightKey, amountKrw, totalKrw, armedAtEpochMs) }
        sync(context)
    }

    /**
     * Schedules or cancels the alarm to match the stored state and the latest saved settings.
     * First re-arms from the ledger when a credited night never reached [arm].
     */
    fun sync(context: Context) {
        val app = context.applicationContext
        val settings = AppSettings(app).load()
        recoverFromLedger(app, settings)
        val state = MorningRewardStore(app).load()
        val at = if (settings.morningRewardEnabled) {
            MorningRewardLogic.alarmAt(state, settings.morningMinuteOfDay, LocalDateTime.now())
        } else {
            null
        }
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmIntent(app)
        if (at == null) {
            am.cancel(pi)
            MonitorRepository.setMorningStatus(
                if (!settings.morningRewardEnabled && state.pendingNightKey != null) "아침 보상 알림 꺼짐" else null
            )
            return
        }
        val triggerMs = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            MonitorRepository.setMorningStatus("아침 보상 예약 ${at.format(STATUS_TIME)}")
        } catch (t: Throwable) {
            Log.w(TAG, "alarm schedule failed", t)
            MonitorRepository.setMorningStatus("아침 보상 예약 실패: 앱을 열면 축하")
        }
    }

    /** The process may die between the ledger commit and [arm]: the ledger wins. */
    private fun recoverFromLedger(app: Context, settings: SettingsState) {
        val ledger = RewardStore(app).load()
        val recovered = MorningRewardStore(app).claim({
            MorningRewardLogic.recoverFromLedger(it, ledger.lastRewardNightKey, settings.rewardAmountKrw, ledger.totalKrw, ledger.lastAchievedAt) != null
        }) {
            MorningRewardLogic.recoverFromLedger(it, ledger.lastRewardNightKey, settings.rewardAmountKrw, ledger.totalKrw, ledger.lastAchievedAt)!!
        }
        if (recovered != null) Log.i(TAG, "morning re-armed from ledger: ${ledger.lastRewardNightKey}")
    }

    /**
     * Alarm rang: decide with the latest saved settings first, so a toggle turned off during
     * the session (or a clock / time zone change) never consumes the night.
     */
    fun onAlarm(context: Context) {
        val app = context.applicationContext
        val settings = AppSettings(app).load()
        val store = MorningRewardStore(app)
        val now = LocalDateTime.now()
        when (MorningRewardLogic.alarmAction(store.load(), settings.morningRewardEnabled, settings.morningMinuteOfDay, now)) {
            // sync() cancels (toggle off / morning over) or re-schedules (target still ahead).
            MorningAlarmAction.CANCEL, MorningAlarmAction.RESCHEDULE -> {
                sync(app)
                return
            }
            MorningAlarmAction.NOTIFY -> Unit
        }
        if (RewardAlerts.morningFeedback(app) == RewardFeedback.NONE) {
            // Cannot post: keep the night unconsumed for the app-open celebration.
            blocked(app)
            return
        }
        val claimed = store.claim({ MorningRewardLogic.shouldNotify(it, now) }) {
            it.copy(notifiedNightKey = it.pendingNightKey)
        }
        if (claimed == null) {
            // Already seen (the app celebrated meanwhile): make sure nothing stays scheduled.
            sync(app)
            return
        }
        val posted = RewardAlerts.morningReward(app, claimed.pendingNightKey, claimed.amountKrw, claimed.totalKrw, preview = false)
        if (!posted) {
            // Permission revoked between the check and the post: give the night back.
            store.claim({ it.notifiedNightKey == claimed.pendingNightKey }) { it.copy(notifiedNightKey = claimed.notifiedNightKey) }
            blocked(app)
            return
        }
        MonitorRepository.setMorningStatus("아침 보상 알림 보냄")
    }

    /** No re-schedule here: an unconsumed night inside the window would ring again at once. */
    private fun blocked(app: Context) {
        app.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(app))
        MonitorRepository.setMorningStatus(MorningRewardLogic.STATUS_BLOCKED)
    }

    /**
     * Activity resumed (or the morning notification was tapped with [tappedNightKey]).
     * Returns the banner to show when this call claimed the night's one replay.
     */
    fun claimCelebration(context: Context, tappedNightKey: String?): String? {
        val app = context.applicationContext
        val now = LocalDateTime.now()
        val claimed = MorningRewardStore(app).claim({ MorningRewardLogic.shouldCelebrate(it, now, tappedNightKey) }) {
            it.copy(celebratedNightKey = it.pendingNightKey)
        } ?: return null
        // Seen in the app: the unread morning notification has nothing left to say.
        RewardAlerts.cancelMorning(app)
        // A later alarm for the same night would be skipped anyway.
        sync(app)
        return MorningRewardLogic.bannerText(claimed.amountKrw)
    }

    /** Test helper: notification and banner now, without touching the stored state. */
    fun preview(context: Context, settings: SettingsState, ledger: LedgerState) {
        val posted = RewardAlerts.morningReward(context, null, settings.rewardAmountKrw, ledger.totalKrw, preview = true)
        if (!posted) MonitorRepository.setMessage("아침 알림 차단됨: 미리보기는 화면만")
        MonitorRepository.celebrateMorning(MorningRewardLogic.bannerText(settings.rewardAmountKrw) + " (미리보기)")
    }

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQ_ALARM,
            Intent(context, MorningAlarmReceiver::class.java).setAction(ACTION_ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** Explicit, non-exported target of the morning alarm. */
class MorningAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == MorningReward.ACTION_ALARM) MorningReward.onAlarm(context)
    }
}

/**
 * Alarms do not survive a reboot (or an app update on some builds), and an RTC alarm keeps
 * its absolute instant across a clock or time zone change: re-sync on all of them. Only an
 * unseen morning that is still pending is re-armed; [MorningReward.sync] cancels otherwise.
 */
class MorningBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            -> {
                MorningReward.sync(context)
                NightAutoStart.sync(context)
            }
        }
    }
}
