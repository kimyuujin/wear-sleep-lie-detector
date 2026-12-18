package com.worker.sleeplie.schedule

import com.worker.sleeplie.detector.ActiveWindow
import com.worker.sleeplie.detector.NightKey
import java.time.LocalDateTime
import java.time.LocalTime

/** Pure scheduling rules for the nightly automatic monitor start (no Android types). */
object NightAutoStartLogic {
    const val DEFAULT_MINUTE_OF_DAY = 23 * 60

    /** How late after the target minute an alarm is still accepted (Doze delay, midnight wrap). */
    const val LATE_START_WINDOW_MINUTES = 15L

    fun alarmTime(minuteOfDay: Int): LocalTime {
        val m = minuteOfDay.coerceIn(0, 24 * 60 - 1)
        return LocalTime.of(m / 60, m % 60)
    }

    /**
     * Next trigger instant. Null when auto start is disabled. Today's target is used only
     * while it is still ahead and tonight was not rewarded yet; otherwise tomorrow's target.
     */
    fun nextTriggerAt(
        enabled: Boolean,
        minuteOfDay: Int,
        now: LocalDateTime,
        lastRewardNightKey: String?,
        nightBoundaryHour: Int = 6,
    ): LocalDateTime? {
        if (!enabled) return null
        val todayTarget = now.toLocalDate().atTime(alarmTime(minuteOfDay))
        val todayKey = NightKey.of(todayTarget, nightBoundaryHour)
        return if (todayTarget.isAfter(now) && todayKey != lastRewardNightKey) {
            todayTarget
        } else {
            todayTarget.plusDays(1)
        }
    }

    /**
     * Whether a ringing alarm should start monitoring now: enabled, not already running,
     * tonight not rewarded yet, and either inside the active window or within a short late
     * window after the configured alarm time (covers Doze delay and the midnight wrap).
     */
    fun shouldStartOnAlarm(
        enabled: Boolean,
        minuteOfDay: Int,
        now: LocalDateTime,
        lastRewardNightKey: String?,
        alreadyRunning: Boolean,
        activeWindow: ActiveWindow = ActiveWindow.DEFAULT,
        nightBoundaryHour: Int = 6,
    ): Boolean {
        if (!enabled || alreadyRunning) return false
        val nightKey = NightKey.of(now, nightBoundaryHour)
        if (nightKey == lastRewardNightKey) return false
        if (activeWindow.contains(now.toLocalTime())) return true
        val alarmSec = alarmTime(minuteOfDay).toSecondOfDay()
        val nowSec = now.toLocalTime().toSecondOfDay()
        val lateSec = Math.floorMod(nowSec - alarmSec, 24 * 60 * 60)
        return lateSec.toLong() <= LATE_START_WINDOW_MINUTES * 60L
    }
}
