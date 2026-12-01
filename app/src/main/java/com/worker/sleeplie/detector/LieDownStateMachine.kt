package com.worker.sleeplie.detector

import java.time.LocalDateTime

enum class Phase {
    /** Monitoring is off. */
    IDLE,

    /** Ready check is required and the user has not confirmed it yet. */
    WAITING_READY,

    /** Outside the active window and no streak in progress. */
    OUTSIDE_WINDOW,

    /** Armed, waiting for the first lying-still sample. */
    WAITING_POSTURE,

    /** Lying still: held time accumulates. */
    COUNTING,

    /** Short interruption: held time is kept but does not grow. */
    PAUSED,

    /** Target reached in this session. */
    ACHIEVED,

    /** Tonight's reward was already given (normal mode only). */
    ALREADY_DONE,
}

data class DetectorSnapshot(
    val phase: Phase,
    val elapsedMillis: Long,
    val targetMillis: Long,
    val interruptionMillis: Long,
    val posture: PostureClass?,
    val nightKey: String?,
    /** True while a pause has lasted longer than the short-toss grace; a reset is near. */
    val resetWarning: Boolean,
    val testMode: Boolean = false,
    /** Interruption time already spent in this streak (pause budget usage). */
    val pausedTotalMillis: Long = 0L,
) {
    val elapsedSeconds: Int get() = (elapsedMillis / 1000).toInt()
    val targetSeconds: Int get() = (targetMillis / 1000).toInt()
    val streakActive: Boolean get() = phase == Phase.COUNTING || phase == Phase.PAUSED
}

data class RewardEvent(
    val nightKey: String,
    val achievedAt: LocalDateTime,
    val testMode: Boolean,
)

data class DetectorUpdate(val snapshot: DetectorSnapshot, val reward: RewardEvent?)

/**
 * Pure state machine for "lie still for N minutes". The caller feeds one
 * [PostureClass] per evaluation together with a monotonic clock (ms) and the
 * local wall time. Not thread-safe: call from a single thread.
 *
 * Streak rules:
 * - Any non-still posture pauses the streak; time while paused is never credited.
 * - A pause of [DetectorConfig.resetAfterInterruptionSeconds] or more resets the streak,
 *   checked both while the pause continues and at the moment stillness returns.
 * - A gap between evaluations of [DetectorConfig.shortMotionGraceSeconds] or more is an
 *   interruption; a gap of [DetectorConfig.resetAfterInterruptionSeconds] or more resets.
 * - Total interruption time in one streak above [DetectorConfig.pauseBudgetSeconds] resets,
 *   so repeated just-under-reset movements with single still samples cannot keep a streak
 *   alive (with the defaults: 59 s pauses exhaust the 180 s budget on the fourth one).
 * - Taking the watch off resets immediately.
 */
class LieDownStateMachine(
    val config: DetectorConfig,
    lastRewardedNightKey: String? = null,
) {
    var lastRewardedNightKey: String? = lastRewardedNightKey
        private set

    var phase: Phase = Phase.IDLE
        private set

    private var ready = false
    private var elapsedMs = 0L
    private var lastEvalMs: Long? = null
    private var interruptionStartMs: Long? = null
    private var pausedTotalMs = 0L
    private var lastPosture: PostureClass? = null
    private var lastNightKey: String? = null
    private var lastNowMs = 0L

    private val targetMs = config.targetHoldSeconds * 1000L
    private val resetMs = config.resetAfterInterruptionSeconds * 1000L
    private val graceMs = config.shortMotionGraceSeconds * 1000L
    private val budgetMs = config.pauseBudgetSeconds * 1000L

    fun arm(readyConfirmed: Boolean) {
        ready = readyConfirmed
        resetStreak()
        phase = Phase.WAITING_POSTURE
    }

    fun confirmReady() {
        ready = true
    }

    fun disarm() {
        resetStreak()
        phase = Phase.IDLE
    }

    fun snapshot(): DetectorSnapshot {
        val currentPause = interruptionStartMs?.let { (lastNowMs - it).coerceAtLeast(0) } ?: 0L
        return DetectorSnapshot(
            phase = phase,
            elapsedMillis = elapsedMs,
            targetMillis = targetMs,
            interruptionMillis = currentPause,
            posture = lastPosture,
            nightKey = lastNightKey,
            resetWarning = phase == Phase.PAUSED && currentPause >= graceMs,
            testMode = config.testMode,
            pausedTotalMillis = pausedTotalMs + currentPause,
        )
    }

    fun evaluate(nowMs: Long, wallTime: LocalDateTime, posture: PostureClass): DetectorUpdate {
        lastNowMs = nowMs
        lastPosture = posture
        if (phase == Phase.IDLE || phase == Phase.ACHIEVED) return DetectorUpdate(snapshot(), null)

        val key = NightKey.of(wallTime, config.nightBoundaryHour)
        lastNightKey = key

        if (!config.testMode && key == lastRewardedNightKey) {
            resetStreak()
            phase = Phase.ALREADY_DONE
            return DetectorUpdate(snapshot(), null)
        }
        if (config.requireReadyCheck && !ready) {
            resetStreak()
            phase = Phase.WAITING_READY
            return DetectorUpdate(snapshot(), null)
        }

        val still = posture == PostureClass.LYING_STILL

        if (phase == Phase.COUNTING || phase == Phase.PAUSED) {
            if (posture == PostureClass.OFF_BODY) {
                // Watch taken off: no grace.
                resetStreak()
                phase = Phase.WAITING_POSTURE
                lastEvalMs = nowMs
                return DetectorUpdate(snapshot(), null)
            }
            if (continueStreak(nowMs, still)) {
                lastEvalMs = nowMs
                if (phase == Phase.COUNTING && elapsedMs >= targetMs) {
                    phase = Phase.ACHIEVED
                    if (!config.testMode) lastRewardedNightKey = key
                    return DetectorUpdate(snapshot(), RewardEvent(key, wallTime, config.testMode))
                }
                return DetectorUpdate(snapshot(), null)
            }
            resetStreak()
            if (!still) {
                phase = Phase.WAITING_POSTURE
                lastEvalMs = nowMs
                return DetectorUpdate(snapshot(), null)
            }
            // Still again after an expired interruption: fall through and start a fresh streak.
        }

        phase = when {
            !config.effectiveIgnoreWindow && !config.activeWindow.contains(wallTime.toLocalTime()) ->
                Phase.OUTSIDE_WINDOW
            still -> Phase.COUNTING
            else -> Phase.WAITING_POSTURE
        }
        resetStreak()
        lastEvalMs = nowMs
        return DetectorUpdate(snapshot(), null)
    }

    /**
     * Watchdog path for "no accelerometer or gravity sample since [lastSampleMs]".
     *
     * A running streak is paused from the last real sample (not from "now"), and the time of
     * the last evaluation is left untouched, so a silence of
     * [DetectorConfig.resetAfterInterruptionSeconds] resets the streak on time even though the
     * watchdog calls this every second. Outside a streak this is a plain NO_DATA evaluation.
     */
    fun onSensorSilence(nowMs: Long, wallTime: LocalDateTime, lastSampleMs: Long): DetectorUpdate {
        if (phase != Phase.COUNTING && phase != Phase.PAUSED) {
            return evaluate(nowMs, wallTime, PostureClass.NO_DATA)
        }
        lastNowMs = nowMs
        lastPosture = PostureClass.NO_DATA
        if (phase == Phase.COUNTING) {
            phase = Phase.PAUSED
            interruptionStartMs = maxOf(lastSampleMs, lastEvalMs ?: lastSampleMs).coerceAtMost(nowMs)
        }
        val pauseMs = nowMs - (interruptionStartMs ?: nowMs)
        if (pauseMs >= resetMs || pausedTotalMs + pauseMs > budgetMs) {
            resetStreak()
            phase = Phase.WAITING_POSTURE
        }
        return DetectorUpdate(snapshot(), null)
    }

    /** Advances an active streak. Returns false when the streak must be reset. */
    private fun continueStreak(nowMs: Long, still: Boolean): Boolean {
        val gap = (nowMs - (lastEvalMs ?: nowMs)).coerceAtLeast(0L)
        if (gap >= resetMs) return false // sensor silence as long as a reset-worthy interruption

        if (phase == Phase.COUNTING && gap >= graceMs) {
            // Long sensor gap: treat the silent span as an interruption, credit nothing.
            phase = Phase.PAUSED
            interruptionStartMs = lastEvalMs ?: nowMs
        }

        if (phase == Phase.COUNTING) {
            if (still) {
                elapsedMs += gap.coerceAtMost(config.maxSampleGapMillis)
            } else {
                phase = Phase.PAUSED
                interruptionStartMs = nowMs
            }
            return true
        }

        // PAUSED
        val pauseMs = nowMs - (interruptionStartMs ?: nowMs)
        if (pauseMs >= resetMs) return false
        if (pausedTotalMs + pauseMs > budgetMs) return false
        if (still) {
            // Resume after a short toss: the interrupted time is not credited.
            pausedTotalMs += pauseMs
            interruptionStartMs = null
            phase = Phase.COUNTING
        }
        return true
    }

    private fun resetStreak() {
        elapsedMs = 0L
        lastEvalMs = null
        interruptionStartMs = null
        pausedTotalMs = 0L
    }
}
