package com.worker.sleeplie.nudge

import com.worker.sleeplie.detector.NightKey
import com.worker.sleeplie.detector.PostureClass
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class NudgePhase { INACTIVE, ACTIVE, DISMISSED }

enum class NudgeDismissReason {
    WALKING_30S,
    LYING_DOWN,
    NFC_TAG,
    ACHIEVED_TONIGHT,
    MAX_DURATION_TIMEOUT,
}

data class EveningNudgeConfig(
    val enabled: Boolean = true,
    val checkpoints: List<LocalTime> = listOf(LocalTime.of(23, 0), LocalTime.of(23, 45)),
    val triggerWindowMinutes: Long = 15L,
    val awakeDebounceMs: Long = 10_000L,
    val walkVerifyTargetMs: Long = 30_000L,
    val walkPauseGraceMs: Long = 3_000L,
    val walkUprightMotionThreshold: Float = 0.70f,
    val walkHighMotionThreshold: Float = 1.20f,
    val lieVerifyTargetMs: Long = 15_000L,
    val hapticBlankingMarginMs: Long = 1_500L,
    val maxActiveDurationMs: Long = 10 * 60 * 1000L,
    val registeredNfcTagIds: Set<String> = emptySet(),
    val nightBoundaryHour: Int = 6,
    val testMode: Boolean = false,
) {
    companion object {
        fun forSettings(enabled: Boolean, registeredNfcTagIds: Set<String>, testMode: Boolean): EveningNudgeConfig =
            if (testMode) {
                EveningNudgeConfig(
                    enabled = enabled,
                    awakeDebounceMs = 3_000L,
                    walkVerifyTargetMs = 10_000L,
                    lieVerifyTargetMs = 5_000L,
                    registeredNfcTagIds = registeredNfcTagIds,
                    testMode = true,
                )
            } else {
                EveningNudgeConfig(
                    enabled = enabled,
                    registeredNfcTagIds = registeredNfcTagIds,
                    testMode = false,
                )
            }
    }
}

data class NudgeSnapshot(
    val phase: NudgePhase,
    val checkpointLabel: String?,
    val tier: Int,
    val walkElapsedMs: Long,
    val walkTargetMs: Long,
    val lieElapsedMs: Long,
    val lieTargetMs: Long,
    val dismissReason: NudgeDismissReason?,
    val offBodyPaused: Boolean,
)

data class NudgeUpdate(
    val snapshot: NudgeSnapshot,
    val emitWaveform: HapticWaveform?,
    val dismissedReason: NudgeDismissReason?,
)

/**
 * Pure evening-transition state machine (no Android types).
 *
 * At each checkpoint (23:00, 23:45) an upright/moving wearer is nudged with an escalating
 * aperiodic haptic pattern. The button alone cannot dismiss an active nudge: only 30 s of
 * verified walking, an NFC tag, 15 s of horizontal stillness, tonight's reward, or the
 * 10 minute safety timeout ends it. An off-body watch neither vibrates nor dismisses and
 * pauses the verification timers. Haptic bursts blank accelerometer-based validation for
 * their duration plus a margin, while hardware steps and NFC tags are accepted immediately.
 * Not thread-safe: call from a single thread.
 */
class EveningNudgeStateMachine(
    val config: EveningNudgeConfig = EveningNudgeConfig(),
    private val lastRewardedNightKey: String? = null,
) {
    var phase: NudgePhase = NudgePhase.INACTIVE
        private set

    private var dismissReason: NudgeDismissReason? = null
    private var checkpointLabel: String? = null
    private var activeSeedKey: String = ""
    private var activeStartMs = 0L
    private var lastEvalMs: Long? = null
    private var currentTier = 0
    private var walkElapsedMs = 0L
    private var walkPauseStartMs: Long? = null
    private var lastStepAtMs: Long? = null
    private var lieElapsedMs = 0L
    private var blankingUntilMs = 0L
    private var nextBurstAtMs = 0L
    private var burstIndex = 0
    private var offBodyPaused = false
    private var awakeStreakStartMs: Long? = null
    private val handledCheckpoints = mutableSetOf<String>()

    fun snapshot(): NudgeSnapshot = NudgeSnapshot(
        phase = phase,
        checkpointLabel = checkpointLabel,
        tier = currentTier,
        walkElapsedMs = walkElapsedMs,
        walkTargetMs = config.walkVerifyTargetMs,
        lieElapsedMs = lieElapsedMs,
        lieTargetMs = config.lieVerifyTargetMs,
        dismissReason = dismissReason,
        offBodyPaused = offBodyPaused,
    )

    /** No button-only stop exists: the UI and service use this to gray out the stop chip. */
    fun canManualStop(): Boolean = phase != NudgePhase.ACTIVE

    fun onHapticFired(nowMs: Long, burstDurationMs: Long) {
        val until = nowMs + burstDurationMs.coerceAtLeast(0L) + config.hapticBlankingMarginMs
        if (until > blankingUntilMs) blankingUntilMs = until
    }

    fun onNfcTag(nowMs: Long, tagId: String): NudgeUpdate {
        if (phase != NudgePhase.ACTIVE) return NudgeUpdate(snapshot(), null, null)
        if (tagId.isBlank()) return NudgeUpdate(snapshot(), null, null)
        val normalized = normalizeTagId(tagId)
        if (normalized.isEmpty()) return NudgeUpdate(snapshot(), null, null)
        val registered = config.registeredNfcTagIds
            .map(::normalizeTagId)
            .filter { it.isNotEmpty() }
            .toSet()
        val allowed = config.registeredNfcTagIds.isEmpty() || normalized in registered
        return if (allowed) {
            finish(NudgeDismissReason.NFC_TAG)
        } else {
            NudgeUpdate(snapshot(), null, null)
        }
    }

    /** Test chip: enter ACTIVE immediately at any wall time and emit Tier 1 once. */
    fun triggerManualTest(nowMs: Long, wallTime: LocalDateTime): NudgeUpdate {
        val nightKey = NightKey.of(wallTime, config.nightBoundaryHour)
        beginActive(nowMs, MANUAL_TEST_LABEL, "$nightKey:test")
        val waveform = AperiodicHapticPattern.generate(0L, activeSeedKey, 0)
        burstIndex = 1
        nextBurstAtMs = nowMs + waveform.nextIntervalMs
        return NudgeUpdate(snapshot(), waveform, null)
    }

    fun evaluate(
        nowMs: Long,
        wallTime: LocalDateTime,
        posture: PostureClass,
        motionLevel: Float? = null,
        stepDelta: Long = 0L,
        achievedTonight: Boolean = false,
    ): NudgeUpdate {
        val nightKey = NightKey.of(wallTime, config.nightBoundaryHour)
        val achieved = achievedTonight || (lastRewardedNightKey != null && lastRewardedNightKey == nightKey)
        if (phase == NudgePhase.ACTIVE) {
            return evaluateActive(nowMs, posture, motionLevel ?: 0f, stepDelta, achieved)
        }
        val awake = posture == PostureClass.UPRIGHT || posture == PostureClass.MOVING
        if (!config.enabled || achieved || !awake) {
            awakeStreakStartMs = null
        } else if (awakeStreakStartMs == null) {
            awakeStreakStartMs = nowMs
        }
        if (config.enabled && !achieved && awake) {
            val streakStart = awakeStreakStartMs
            val debounced = streakStart != null && nowMs - streakStart >= config.awakeDebounceMs
            if (debounced) {
                val index = pendingCheckpointIndex(wallTime.toLocalTime(), nightKey)
                if (index != null) {
                    handledCheckpoints.add("$nightKey:$index")
                    val cp = config.checkpoints[index]
                    val label = cp.format(LABEL_FORMAT)
                    beginActive(nowMs, label, "$nightKey:$index")
                    val waveform = AperiodicHapticPattern.generate(0L, activeSeedKey, 0)
                    burstIndex = 1
                    nextBurstAtMs = nowMs + waveform.nextIntervalMs
                    return NudgeUpdate(snapshot(), waveform, null)
                }
            }
        }
        return NudgeUpdate(snapshot(), null, null)
    }

    private fun evaluateActive(
        nowMs: Long,
        posture: PostureClass,
        motion: Float,
        stepDelta: Long,
        achieved: Boolean,
    ): NudgeUpdate {
        val activeElapsed = (nowMs - activeStartMs).coerceAtLeast(0L)
        currentTier = AperiodicHapticPattern.tierFor(activeElapsed)
        val previousEval = lastEvalMs
        val delta = if (previousEval == null) 0L else (nowMs - previousEval).coerceIn(0L, MAX_DELTA_MS)
        lastEvalMs = nowMs

        if (achieved) return finish(NudgeDismissReason.ACHIEVED_TONIGHT)
        if (activeElapsed >= config.maxActiveDurationMs) return finish(NudgeDismissReason.MAX_DURATION_TIMEOUT)

        if (posture == PostureClass.OFF_BODY) {
            offBodyPaused = true
            lastStepAtMs = null
            return NudgeUpdate(snapshot(), null, null)
        }
        offBodyPaused = false

        if (stepDelta > 0L) lastStepAtMs = nowMs
        val blanking = nowMs < blankingUntilMs
        val worn = posture != PostureClass.NO_DATA
        val stepActive = stepDelta > 0L ||
            (lastStepAtMs != null && nowMs - lastStepAtMs!! <= STEP_ACTIVE_WINDOW_MS)

        val movingByAccel = !blanking && (
            (posture == PostureClass.UPRIGHT && motion >= config.walkUprightMotionThreshold) ||
                motion >= config.walkHighMotionThreshold
            )
        val walking = worn && (stepActive || movingByAccel)
        when {
            // Self-vibration: freeze walking progress and its pause clock.
            blanking && !stepActive -> Unit
            walking -> {
                walkElapsedMs += delta
                walkPauseStartMs = null
            }
            else -> {
                val pauseStart = walkPauseStartMs
                if (pauseStart == null) {
                    walkPauseStartMs = nowMs
                } else if (nowMs - pauseStart > config.walkPauseGraceMs) {
                    walkElapsedMs = 0L
                }
            }
        }
        if (walkElapsedMs >= config.walkVerifyTargetMs) {
            return finish(NudgeDismissReason.WALKING_30S)
        }

        when {
            blanking -> Unit // self-vibration: ignore accelerometer-based lying accumulation
            posture == PostureClass.LYING_STILL -> {
                lieElapsedMs += delta
                if (lieElapsedMs >= config.lieVerifyTargetMs) {
                    return finish(NudgeDismissReason.LYING_DOWN)
                }
            }
            else -> lieElapsedMs = 0L
        }

        if (worn && nowMs >= nextBurstAtMs) {
            val waveform = AperiodicHapticPattern.generate(activeElapsed, activeSeedKey, burstIndex)
            burstIndex++
            nextBurstAtMs = nowMs + waveform.nextIntervalMs
            return NudgeUpdate(snapshot(), waveform, null)
        }
        return NudgeUpdate(snapshot(), null, null)
    }

    private fun pendingCheckpointIndex(nowTime: LocalTime, nightKey: String): Int? {
        for (i in config.checkpoints.indices) {
            if ("$nightKey:$i" in handledCheckpoints) continue
            if (withinTriggerWindow(nowTime, config.checkpoints[i])) return i
        }
        return null
    }

    private fun withinTriggerWindow(nowTime: LocalTime, checkpoint: LocalTime): Boolean {
        val windowSec = config.triggerWindowMinutes * 60L
        if (windowSec <= 0L) return false
        val diff = Math.floorMod(nowTime.toSecondOfDay() - checkpoint.toSecondOfDay(), 24 * 60 * 60)
        return diff.toLong() < windowSec
    }

    private fun beginActive(nowMs: Long, label: String, seedKey: String) {
        phase = NudgePhase.ACTIVE
        dismissReason = null
        checkpointLabel = label
        activeSeedKey = seedKey
        activeStartMs = nowMs
        lastEvalMs = nowMs
        currentTier = 1
        walkElapsedMs = 0L
        walkPauseStartMs = null
        lastStepAtMs = null
        lieElapsedMs = 0L
        offBodyPaused = false
        burstIndex = 0
        awakeStreakStartMs = null
    }

    private fun finish(reason: NudgeDismissReason): NudgeUpdate {
        phase = NudgePhase.DISMISSED
        dismissReason = reason
        offBodyPaused = false
        return NudgeUpdate(snapshot(), null, reason)
    }

    companion object {
        private const val MANUAL_TEST_LABEL = "테스트 전환"
        private const val MAX_DELTA_MS = 2_000L
        private const val STEP_ACTIVE_WINDOW_MS = 900L
        private val LABEL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun normalizeTagId(tagId: String): String =
            tagId.trim().uppercase().replace(":", "").replace("-", "").replace(" ", "")
    }
}
