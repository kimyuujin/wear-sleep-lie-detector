package com.worker.sleeplie.detector

import java.time.LocalDateTime
import java.time.LocalTime

/** Which gravity axis is compared against [DetectorConfig.postureAxisMaxGravity]. */
enum class PostureAxis { X, Y, Z }

/**
 * Time-of-day window in which a new hold streak may start.
 * A window whose end is earlier than its start wraps past midnight (e.g. 23:30 ~ 01:30).
 * A streak that already started inside the window may finish after the window ends.
 */
data class ActiveWindow(val start: LocalTime, val end: LocalTime) {
    fun contains(time: LocalTime): Boolean =
        if (start <= end) {
            time >= start && time < end
        } else {
            time >= start || time < end
        }

    companion object {
        val DEFAULT = ActiveWindow(LocalTime.of(23, 30), LocalTime.of(1, 30))
    }
}

/**
 * Pure configuration of the lie-down detector. No Android types.
 */
data class DetectorConfig(
    /** Continuous lying-still time needed for a reward. */
    val targetHoldSeconds: Int = DEFAULT_TARGET_SECONDS,
    /**
     * Axis whose gravity component must stay small. Wear OS wrist frame: X runs along the
     * forearm (3 o'clock -> hand), Y along the strap (12-6), Z out of the screen.
     * Forearm axis X: arm hanging while standing gives a large |X| (upright); lying down keeps
     * the forearm roughly horizontal so |X| stays smaller regardless of wrist rotation.
     */
    val postureAxis: PostureAxis = PostureAxis.X,
    /**
     * |gravity on postureAxis| below this value (m/s^2) counts as horizontal.
     *
     * Calibrated on a Galaxy Watch (2026-12-01): standing with the arm hanging measured
     * |X| = 8.5, lying on the back 0.4, on the left side 0.5 and on the right side 4.2 / 6.3
     * (the forearm tilts when the wrist rests on the body). 7.5 separates 6.3 from 8.5.
     */
    val postureAxisMaxGravity: Float = 7.5f,
    /**
     * Motion level (combined per-axis accelerometer std dev, m/s^2) below this counts as still.
     * 0.40 tolerates breathing and micro-twitches; typing, scrolling and walking stay above it.
     */
    val motionThreshold: Float = 0.40f,
    /** Length of the sliding accelerometer window used for the motion level. */
    val motionWindowMillis: Long = 4_000L,
    /**
     * Minimum samples inside the window before a motion level is reported. 4 samples in the
     * 4 s window still work at ~1 Hz, the rate Wear OS may throttle to while the screen is off.
     */
    val minMotionSamples: Int = 4,
    /** Interruptions shorter than this are a "short toss": count is only paused. */
    val shortMotionGraceSeconds: Int = 30,
    /** A continuous interruption (motion, upright or sensor gap) of this length resets the count. */
    val resetAfterInterruptionSeconds: Int = 60,
    /**
     * Total interruption time allowed within one streak; exceeding it resets the count.
     * Paused time is never credited, so the full target must still be spent lying still.
     */
    val pauseBudgetSeconds: Int = 180,
    /**
     * Largest gap between two evaluations that is credited as held time. Gaps of
     * [shortMotionGraceSeconds] or more are treated as an interruption, gaps of
     * [resetAfterInterruptionSeconds] or more reset the streak.
     */
    val maxSampleGapMillis: Long = 5_000L,
    /** When true, counting starts only after the user confirms "ready for bed". */
    val requireReadyCheck: Boolean = true,
    val activeWindow: ActiveWindow = ActiveWindow.DEFAULT,
    /** Manual override: ignore the active window. */
    val ignoreActiveWindow: Boolean = false,
    /** Test mode: short target, active window ignored, no once-per-night limit. */
    val testMode: Boolean = false,
    /** Night key boundary: a night runs from this hour to the same hour next day (06:00). */
    val nightBoundaryHour: Int = 6,
) {
    val effectiveIgnoreWindow: Boolean get() = ignoreActiveWindow || testMode

    companion object {
        const val DEFAULT_TARGET_SECONDS = 600
        const val TEST_TARGET_SECONDS = 15

        fun forSettings(testMode: Boolean, requireReadyCheck: Boolean, ignoreActiveWindow: Boolean) =
            DetectorConfig(
                targetHoldSeconds = if (testMode) TEST_TARGET_SECONDS else DEFAULT_TARGET_SECONDS,
                requireReadyCheck = requireReadyCheck,
                ignoreActiveWindow = ignoreActiveWindow,
                testMode = testMode,
            )
    }
}

object NightKey {
    /**
     * One night key per 06:00 ~ next 06:00 span (so 18:00 ~ next 06:00 is always one night):
     * the key is the calendar date of (time - boundaryHour).
     */
    fun of(time: LocalDateTime, boundaryHour: Int = 6): String =
        time.minusHours(boundaryHour.toLong()).toLocalDate().toString()
}
