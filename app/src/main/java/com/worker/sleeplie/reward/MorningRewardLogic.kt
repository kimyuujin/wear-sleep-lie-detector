package com.worker.sleeplie.reward

import com.worker.sleeplie.ui.StatusText
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * Persisted morning-reward state. A real (non-test) credit for night D arms [pendingNightKey];
 * the morning of D is the calendar day D+1. [notifiedNightKey] and [celebratedNightKey]
 * remember which night's morning notification / in-app celebration already happened.
 * [armedAtEpochMs] is when the night was achieved (0 = unknown, no quiet period).
 */
data class MorningState(
    val pendingNightKey: String? = null,
    val amountKrw: Int = 0,
    val totalKrw: Int = 0,
    val notifiedNightKey: String? = null,
    val celebratedNightKey: String? = null,
    val armedAtEpochMs: Long = 0L,
)

/** What a ringing morning alarm should do, given the latest saved settings. */
enum class MorningAlarmAction {
    /** Toggle off, nothing pending or the morning is over: cancel without claiming. */
    CANCEL,

    /** The target is still ahead (clock or time zone changed): schedule again. */
    RESCHEDULE,

    /** Target reached inside the morning: claim the night and post. */
    NOTIFY,
}

/** Pure morning-reward rules (no Android), shared by the scheduler, the activity and tests. */
object MorningRewardLogic {
    const val DEFAULT_MINUTE_OF_DAY = 7 * 60 + 10

    /** Opening the app inside this span on the morning date replays the celebration. */
    val WINDOW_START: LocalTime = LocalTime.of(5, 0)
    val WINDOW_END: LocalTime = LocalTime.of(13, 0)

    /**
     * A night achieved inside the morning window (e.g. 05:10) is not "the morning after" yet:
     * neither the alarm nor a plain app open celebrates before this much time has passed.
     */
    const val MIN_QUIET_MS = 3 * 60 * 60 * 1000L

    /** The morning that follows [nightKey] (a night key is the date the night started). */
    fun morningDate(nightKey: String?): LocalDate? = try {
        nightKey?.let { LocalDate.parse(it).plusDays(1) }
    } catch (_: DateTimeParseException) {
        null
    }

    /** Alarm time of day, kept inside the morning window so the alarm is never stale on arrival. */
    fun alarmTime(minuteOfDay: Int): LocalTime {
        val first = WINDOW_START.toSecondOfDay() / 60
        val last = WINDOW_END.toSecondOfDay() / 60 - 1
        val m = minuteOfDay.coerceIn(first, last)
        return LocalTime.of(m / 60, m % 60)
    }

    fun isMorningOf(nightKey: String?, now: LocalDateTime): Boolean {
        val date = morningDate(nightKey) ?: return false
        return now.toLocalDate() == date && !now.toLocalTime().isBefore(WINDOW_START) && now.toLocalTime().isBefore(WINDOW_END)
    }

    /** Earliest local time the morning may be celebrated without an explicit tap; null = no guard. */
    fun quietUntil(s: MorningState, zone: ZoneId): LocalDateTime? =
        if (s.armedAtEpochMs <= 0L) {
            null
        } else {
            Instant.ofEpochMilli(s.armedAtEpochMs + MIN_QUIET_MS).atZone(zone).toLocalDateTime()
        }

    private fun quietOver(s: MorningState, now: LocalDateTime, zone: ZoneId): Boolean =
        quietUntil(s, zone)?.let { !now.isBefore(it) } ?: true

    /** The pending night whose morning has not been delivered in any form yet. */
    private fun unseen(s: MorningState): String? =
        s.pendingNightKey?.takeIf { it != s.notifiedNightKey && it != s.celebratedNightKey }

    /**
     * When to fire the morning alarm: the configured time on the morning date (pushed past the
     * quiet period after the achievement), or [now] when that time already passed but the
     * morning window is still open. Null when nothing is pending or the morning is over.
     */
    fun alarmAt(s: MorningState, minuteOfDay: Int, now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime? {
        val key = unseen(s) ?: return null
        val date = morningDate(key) ?: return null
        val end = date.atTime(WINDOW_END)
        if (!now.isBefore(end)) return null
        var target = date.atTime(alarmTime(minuteOfDay))
        quietUntil(s, zone)?.let { if (it.isAfter(target)) target = it }
        if (!target.isBefore(end)) return null
        return if (target.isAfter(now)) target else now
    }

    /** The alarm fired: post the morning notification only for an unseen night, inside its morning. */
    fun shouldNotify(s: MorningState, now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        isMorningOf(unseen(s), now) && quietOver(s, now, zone)

    /**
     * Decides a ringing alarm with the LATEST saved toggle and time ([enabled], [minuteOfDay]),
     * never the values captured when the night's session started.
     */
    fun alarmAction(
        s: MorningState,
        enabled: Boolean,
        minuteOfDay: Int,
        now: LocalDateTime,
        zone: ZoneId = ZoneId.systemDefault(),
    ): MorningAlarmAction {
        if (!enabled) return MorningAlarmAction.CANCEL
        val at = alarmAt(s, minuteOfDay, now, zone) ?: return MorningAlarmAction.CANCEL
        if (at.isAfter(now)) return MorningAlarmAction.RESCHEDULE
        // Unreachable in practice (a reached target is inside the morning and past the quiet
        // period); cancel rather than risk an immediate re-fire loop.
        return if (shouldNotify(s, now, zone)) MorningAlarmAction.NOTIFY else MorningAlarmAction.CANCEL
    }

    /**
     * Replay the confetti once per night: on a morning app open inside the window (after the
     * quiet period), or when the morning notification for that night is tapped any time on
     * the morning date (an explicit entry skips the quiet period).
     */
    fun shouldCelebrate(
        s: MorningState,
        now: LocalDateTime,
        tappedNightKey: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val key = s.pendingNightKey ?: return false
        if (key == s.celebratedNightKey) return false
        if (tappedNightKey == key && now.toLocalDate() == morningDate(key)) return true
        return isMorningOf(key, now) && quietOver(s, now, zone)
    }

    /** Arms a new night; a later night replaces an earlier one, the same night keeps its flags. */
    fun arm(s: MorningState, nightKey: String, amountKrw: Int, totalKrw: Int, armedAtEpochMs: Long = 0L): MorningState =
        if (s.pendingNightKey == nightKey) {
            // Same night again (recovery): keep the earliest known achievement time.
            s.copy(
                amountKrw = amountKrw,
                totalKrw = totalKrw,
                armedAtEpochMs = if (s.armedAtEpochMs > 0L) s.armedAtEpochMs else armedAtEpochMs,
            )
        } else {
            s.copy(pendingNightKey = nightKey, amountKrw = amountKrw, totalKrw = totalKrw, armedAtEpochMs = armedAtEpochMs)
        }

    /**
     * The ledger is the source of truth: when it holds a night newer than the armed one (the
     * process died between the ledger commit and [arm]), returns the state to arm it with.
     */
    fun recoverFromLedger(
        s: MorningState,
        ledgerNightKey: String?,
        amountKrw: Int,
        totalKrw: Int,
        achievedAtIso: String?,
    ): MorningState? {
        val ledgerDate = morningDate(ledgerNightKey) ?: return null
        val armedDate = morningDate(s.pendingNightKey)
        if (armedDate != null && !ledgerDate.isAfter(armedDate)) return null
        return arm(s, ledgerNightKey!!, amountKrw, totalKrw, parseEpochMs(achievedAtIso))
    }

    /** ISO-8601 offset time (the ledger's achievedAt) to epoch ms; 0 when absent or invalid. */
    fun parseEpochMs(iso: String?): Long = try {
        iso?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() } ?: 0L
    } catch (_: DateTimeParseException) {
        0L
    }

    fun notificationText(amountKrw: Int, totalKrw: Int): String =
        "어젯밤 일찍 눕기 성공! +${StatusText.won(amountKrw)} 적립됨 (누적 ${StatusText.won(totalKrw)})"

    fun bannerText(amountKrw: Int): String = "좋은 아침! 어젯밤 +${StatusText.won(amountKrw)} 획득"

    const val STATUS_BLOCKED = "아침 알림 차단됨(앱 열람 시 축하)"
}

/** How a reward is felt, given what the notification system will actually do. */
enum class RewardFeedback {
    /** Post on the reward channel; its (user-editable) vibration is the haptic. */
    NOTIFY,

    /** Post, and vibrate directly too: Do Not Disturb / bedtime mode silences the channel. */
    NOTIFY_AND_HAPTIC,

    /** Notifications are not allowed: vibrate directly, as before the channel existed. */
    HAPTIC_ONLY,

    /** The user turned the reward channel off (or, for the morning, cannot post): stay quiet. */
    NONE,
}

object RewardFeedbackPolicy {
    // NotificationManager.IMPORTANCE_DEFAULT / INTERRUPTION_FILTER_ALL, kept here so the
    // policy stays testable without Android.
    private const val IMPORTANCE_DEFAULT = 3
    private const val INTERRUPTION_FILTER_ALL = 1

    /** A channel below DEFAULT importance never vibrates, whatever its vibration flag says. */
    fun channelVibrates(shouldVibrate: Boolean, importance: Int): Boolean =
        shouldVibrate && importance >= IMPORTANCE_DEFAULT

    /** DND only silences the channel when the channel may not bypass it (priority exception). */
    fun dndActive(interruptionFilter: Int, canBypassDnd: Boolean): Boolean =
        interruptionFilter > INTERRUPTION_FILTER_ALL && !canBypassDnd

    /**
     * Bedtime reward (the user just lay down, still awake enough to feel it).
     *
     * @param canPost POST_NOTIFICATIONS granted and app notifications enabled
     * @param channelBlocked the reward channel was set to "off" in system settings
     * @param channelVibrates see [channelVibrates]
     * @param dndActive see [dndActive]
     */
    fun decide(canPost: Boolean, channelBlocked: Boolean, channelVibrates: Boolean, dndActive: Boolean): RewardFeedback =
        when {
            !canPost -> RewardFeedback.HAPTIC_ONLY
            channelBlocked -> RewardFeedback.NONE
            // The user removed the vibration on purpose: show it silently.
            !channelVibrates -> RewardFeedback.NOTIFY
            dndActive -> RewardFeedback.NOTIFY_AND_HAPTIC
            else -> RewardFeedback.NOTIFY
        }

    /**
     * Morning reward: the user may still be asleep, so Do Not Disturb is respected (no direct
     * vibration on top of a silenced channel) and a blocked post is left to the app-open
     * celebration instead of a bare buzz.
     */
    @Suppress("UNUSED_PARAMETER")
    fun decideMorning(canPost: Boolean, channelBlocked: Boolean, channelVibrates: Boolean, dndActive: Boolean): RewardFeedback =
        if (!canPost || channelBlocked) RewardFeedback.NONE else RewardFeedback.NOTIFY
}
