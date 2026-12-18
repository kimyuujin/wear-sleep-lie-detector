package com.worker.sleeplie.nudge

import com.worker.sleeplie.detector.PostureClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class EveningNudgeStateMachineTest {

    private val base = LocalDateTime.of(2026, 11, 30, 23, 0)

    private fun config(
        enabled: Boolean = true,
        awakeDebounceMs: Long = 10_000L,
        walkVerifyTargetMs: Long = 30_000L,
        lieVerifyTargetMs: Long = 15_000L,
        maxActiveDurationMs: Long = 10 * 60 * 1000L,
        registeredNfcTagIds: Set<String> = emptySet(),
    ) = EveningNudgeConfig(
        enabled = enabled,
        awakeDebounceMs = awakeDebounceMs,
        walkVerifyTargetMs = walkVerifyTargetMs,
        lieVerifyTargetMs = lieVerifyTargetMs,
        maxActiveDurationMs = maxActiveDurationMs,
        registeredNfcTagIds = registeredNfcTagIds,
    )

    private inner class Sim(
        val machine: EveningNudgeStateMachine,
        val wallBase: LocalDateTime = base,
    ) {
        var nowMs = 0L
            private set

        fun eval(
            deltaMs: Long,
            posture: PostureClass,
            motion: Float? = null,
            stepDelta: Long = 0L,
            achievedTonight: Boolean = false,
        ): NudgeUpdate {
            nowMs += deltaMs
            return machine.evaluate(
                nowMs = nowMs,
                wallTime = wallBase.plusNanos(nowMs * 1_000_000),
                posture = posture,
                motionLevel = motion,
                stepDelta = stepDelta,
                achievedTonight = achievedTonight,
            )
        }

        fun advanceTo(
            targetMs: Long,
            posture: PostureClass,
            motion: Float? = null,
            stepDelta: Long = 0L,
            achievedTonight: Boolean = false,
        ): NudgeUpdate = eval(targetMs - nowMs, posture, motion, stepDelta, achievedTonight)
    }

    @Test
    fun `config defaults and test mode durations`() {
        val c = EveningNudgeConfig()
        assertTrue(c.enabled)
        assertEquals(listOf(LocalTime.of(23, 0), LocalTime.of(23, 45)), c.checkpoints)
        assertEquals(15L, c.triggerWindowMinutes)
        assertEquals(10_000L, c.awakeDebounceMs)
        assertEquals(30_000L, c.walkVerifyTargetMs)
        assertEquals(3_000L, c.walkPauseGraceMs)
        assertEquals(0.70f, c.walkUprightMotionThreshold, 0f)
        assertEquals(1.20f, c.walkHighMotionThreshold, 0f)
        assertEquals(15_000L, c.lieVerifyTargetMs)
        assertEquals(1_500L, c.hapticBlankingMarginMs)
        assertEquals(600_000L, c.maxActiveDurationMs)
        assertEquals(6, c.nightBoundaryHour)
        assertFalse(c.testMode)

        val t = EveningNudgeConfig.forSettings(true, setOf("AA:BB"), testMode = true)
        assertEquals(3_000L, t.awakeDebounceMs)
        assertEquals(10_000L, t.walkVerifyTargetMs)
        assertEquals(5_000L, t.lieVerifyTargetMs)
        assertTrue(t.testMode)
        assertEquals(setOf("AA:BB"), t.registeredNfcTagIds)

        val normal = EveningNudgeConfig.forSettings(false, emptySet(), testMode = false)
        assertFalse(normal.enabled)
        assertEquals(10_000L, normal.awakeDebounceMs)
    }

    @Test
    fun `checkpoint requires ten seconds of upright or moving`() {
        val m = EveningNudgeStateMachine(config())
        val sim = Sim(m)
        val first = sim.eval(0, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.INACTIVE, first.snapshot.phase)
        assertNull(first.emitWaveform)

        val early = sim.eval(9_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.INACTIVE, early.snapshot.phase)
        assertNull(early.emitWaveform)

        val trigger = sim.eval(1_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.ACTIVE, trigger.snapshot.phase)
        assertEquals("23:00", trigger.snapshot.checkpointLabel)
        assertEquals(1, trigger.snapshot.tier)
        assertNotNull(trigger.emitWaveform)
        assertEquals(1, trigger.emitWaveform!!.tier)
        assertEquals(1, trigger.snapshot.tier)
        assertFalse(m.canManualStop())
    }

    @Test
    fun `moving posture also triggers and lying still does not`() {
        val movingMachine = EveningNudgeStateMachine(config())
        val moving = Sim(movingMachine)
        moving.eval(0, PostureClass.MOVING, motion = 0.5f)
        val triggered = moving.eval(10_000, PostureClass.MOVING, motion = 0.5f)
        assertEquals(NudgePhase.ACTIVE, triggered.snapshot.phase)

        val lyingMachine = EveningNudgeStateMachine(config())
        val lying = Sim(lyingMachine)
        repeat(60) { lying.eval(1_000, PostureClass.LYING_STILL) }
        assertEquals(NudgePhase.INACTIVE, lyingMachine.phase)
        assertNull(lying.machine.snapshot().dismissReason)
    }

    @Test
    fun `trigger window is half open and expired after fifteen minutes`() {
        val m = EveningNudgeStateMachine(config())
        val sim = Sim(m, LocalDateTime.of(2026, 11, 30, 23, 15, 0))
        sim.eval(0, PostureClass.UPRIGHT)
        val after = sim.eval(10_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.INACTIVE, after.snapshot.phase)
        assertNull(after.emitWaveform)
    }

    @Test
    fun `manual test works regardless of time or enabled and there is no button stop`() {
        val m = EveningNudgeStateMachine(config(enabled = false))
        val u = m.triggerManualTest(0L, LocalDateTime.of(2026, 11, 30, 14, 0))
        assertEquals(NudgePhase.ACTIVE, u.snapshot.phase)
        assertEquals("테스트 전환", u.snapshot.checkpointLabel)
        assertEquals(1, u.snapshot.tier)
        assertNotNull(u.emitWaveform)
        assertFalse(m.canManualStop())
        // Only verification dismisses it; once dismissed the stop chip is usable again.
        val dismissed = m.onNfcTag(1_000L, "ANY-TAG")
        assertEquals(NudgeDismissReason.NFC_TAG, dismissed.dismissedReason)
        assertTrue(m.canManualStop())
    }

    @Test
    fun `walking thirty seconds dismisses and a pause under three seconds is allowed`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        repeat(10) { sim.eval(1_000, PostureClass.UPRIGHT, motion = 0.5f, stepDelta = 1) }
        assertEquals(10_000L, m.snapshot().walkElapsedMs)

        sim.eval(1_000, PostureClass.LYING_STILL, motion = 0f)
        sim.eval(1_000, PostureClass.LYING_STILL, motion = 0f)
        assertEquals("two second pause stays inside the grace", 10_000L, m.snapshot().walkElapsedMs)

        var reason: NudgeDismissReason? = null
        repeat(25) {
            if (reason == null) {
                reason = sim.eval(1_000, PostureClass.UPRIGHT, motion = 0.5f, stepDelta = 1).dismissedReason
            }
        }
        assertEquals(NudgeDismissReason.WALKING_30S, reason)
        assertEquals(NudgePhase.DISMISSED, m.phase)
        assertEquals(NudgeDismissReason.WALKING_30S, m.snapshot().dismissReason)
        assertTrue(m.canManualStop())
    }

    @Test
    fun `a walking pause longer than three seconds resets the accumulated time`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        repeat(10) { sim.eval(1_000, PostureClass.UPRIGHT, stepDelta = 1) }
        assertEquals(10_000L, m.snapshot().walkElapsedMs)

        repeat(4) { sim.eval(1_000, PostureClass.MOVING, motion = 0f) }
        assertEquals("second three is not over the grace", 10_000L, m.snapshot().walkElapsedMs)
        sim.eval(1_000, PostureClass.MOVING, motion = 0f)
        assertEquals("over three seconds resets", 0L, m.snapshot().walkElapsedMs)
        assertEquals(NudgePhase.ACTIVE, m.phase)
    }

    @Test
    fun `haptic blanking ignores accelerometer walking but accepts hardware steps`() {
        val m = EveningNudgeStateMachine(config())
        val start = m.triggerManualTest(0L, base)
        val wf = start.emitWaveform!!
        m.onHapticFired(0L, wf.durationMs)
        val blankUntil = wf.durationMs + m.config.hapticBlankingMarginMs
        assertTrue(blankUntil > 0L)
        val sim = Sim(m)

        sim.eval(500, PostureClass.UPRIGHT, motion = 1.5f, stepDelta = 0)
        assertEquals("acceleration during blanking must not count", 0L, m.snapshot().walkElapsedMs)

        sim.eval(500, PostureClass.UPRIGHT, motion = 1.5f, stepDelta = 1)
        val afterStep = m.snapshot().walkElapsedMs
        assertTrue("hardware steps count even during blanking", afterStep > 0L)

        sim.advanceTo(blankUntil + 500, PostureClass.MOVING, motion = 1.5f, stepDelta = 0)
        assertTrue("after blanking acceleration counts again", m.snapshot().walkElapsedMs > afterStep)
    }

    @Test
    fun `haptic blanking blocks lying accumulation during the burst window`() {
        val m = EveningNudgeStateMachine(config(lieVerifyTargetMs = 5_000L))
        val wf = m.triggerManualTest(0L, base).emitWaveform!!
        m.onHapticFired(0L, wf.durationMs)
        val sim = Sim(m)
        sim.eval(500, PostureClass.LYING_STILL, motion = 0f)
        assertEquals(0L, m.snapshot().lieElapsedMs)
        val blankUntil = wf.durationMs + m.config.hapticBlankingMarginMs
        sim.advanceTo(blankUntil + 1_000, PostureClass.LYING_STILL, motion = 0f)
        assertTrue(m.snapshot().lieElapsedMs > 0L)
    }

    @Test
    fun `haptic blanking longer than three seconds freezes walking progress instead of resetting`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        repeat(10) { sim.eval(1_000, PostureClass.UPRIGHT, motion = 0.5f, stepDelta = 1) }
        assertEquals(10_000L, m.snapshot().walkElapsedMs)

        // 2 s burst + 1.5 s margin = 3.5 s of blanking, longer than the 3 s pause grace.
        m.onHapticFired(sim.nowMs, 2_000L)
        repeat(3) {
            sim.eval(1_000, PostureClass.LYING_STILL, motion = 0f)
            assertEquals(10_000L, m.snapshot().walkElapsedMs)
        }
        assertEquals(NudgePhase.ACTIVE, m.phase)

        var reason: NudgeDismissReason? = sim.eval(
            1_000,
            PostureClass.UPRIGHT,
            motion = 0.5f,
            stepDelta = 1,
        ).dismissedReason
        assertNull(reason)
        assertEquals(11_000L, m.snapshot().walkElapsedMs)
        repeat(19) {
            if (reason == null) {
                reason = sim.eval(1_000, PostureClass.UPRIGHT, motion = 0.5f, stepDelta = 1).dismissedReason
            }
        }
        assertEquals(NudgeDismissReason.WALKING_30S, reason)
        assertEquals(NudgePhase.DISMISSED, m.phase)
    }

    @Test
    fun `five hertz sensor ticks with a step every six hundred milliseconds complete thirty seconds`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        var reason: NudgeDismissReason? = null
        var ticks = 0
        while (reason == null && ticks < 150) {
            ticks++
            // Step on the first 200 ms tick and then every 600 ms; accel motion alone is below threshold.
            val step = if ((ticks - 1) % 3 == 0) 1L else 0L
            reason = sim.eval(200, PostureClass.UPRIGHT, motion = 0f, stepDelta = step).dismissedReason
        }
        assertEquals(150, ticks)
        assertEquals(30_000L, sim.nowMs)
        assertEquals(NudgeDismissReason.WALKING_30S, reason)
        assertEquals(30_000L, m.snapshot().walkElapsedMs)
        assertEquals(NudgePhase.DISMISSED, m.phase)
    }

    @Test
    fun `lying still for fifteen seconds dismisses as lying down`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        var reason: NudgeDismissReason? = null
        repeat(15) {
            if (reason == null) reason = sim.eval(1_000, PostureClass.LYING_STILL, motion = 0f).dismissedReason
        }
        assertEquals(NudgeDismissReason.LYING_DOWN, reason)
        assertEquals(15_000L, m.snapshot().lieElapsedMs)
        assertEquals(NudgePhase.DISMISSED, m.phase)
    }

    @Test
    fun `nfc accepts any tag when none registered and only matching tags after registration`() {
        assertNull(EveningNudgeStateMachine(config()).onNfcTag(0L, "  ").dismissedReason)

        val open = EveningNudgeStateMachine(config())
        open.triggerManualTest(0L, base)
        assertNull(open.onNfcTag(1_000L, "").dismissedReason)
        assertNull(open.onNfcTag(1_000L, "   ").dismissedReason)
        assertEquals(NudgePhase.ACTIVE, open.phase)
        val dismissed = open.onNfcTag(2_000L, "AA:BB:CC:DD")
        assertEquals(NudgeDismissReason.NFC_TAG, dismissed.dismissedReason)
        assertEquals(NudgePhase.DISMISSED, open.phase)

        val registered = EveningNudgeStateMachine(config(registeredNfcTagIds = setOf("aa-bb-cc")))
        registered.triggerManualTest(0L, base)
        assertNull("other tag is ignored", registered.onNfcTag(1_000L, "11:22:33").dismissedReason)
        assertEquals(NudgePhase.ACTIVE, registered.phase)
        val matched = registered.onNfcTag(2_000L, "AA:BB:CC")
        assertEquals(NudgeDismissReason.NFC_TAG, matched.dismissedReason)
        assertEquals("AABBCC", EveningNudgeStateMachine.normalizeTagId(" aa:bb-cc "))
    }

    @Test
    fun `off body emits no waveform and pauses verification without dismissing`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        repeat(5) { sim.eval(1_000, PostureClass.UPRIGHT, stepDelta = 1) }
        assertEquals(5_000L, m.snapshot().walkElapsedMs)

        var emitted = false
        var dismissed = false
        repeat(60) {
            val u = sim.eval(1_000, PostureClass.OFF_BODY, motion = 2.0f, stepDelta = 3)
            if (u.emitWaveform != null) emitted = true
            if (u.dismissedReason != null) dismissed = true
        }
        assertFalse(emitted)
        assertFalse(dismissed)
        assertEquals(NudgePhase.ACTIVE, m.phase)
        assertTrue(m.snapshot().offBodyPaused)
        assertEquals("walking elapsed is frozen, not reset", 5_000L, m.snapshot().walkElapsedMs)

        var reason: NudgeDismissReason? = null
        repeat(40) {
            if (reason == null) reason = sim.eval(1_000, PostureClass.UPRIGHT, stepDelta = 1).dismissedReason
        }
        assertEquals(NudgeDismissReason.WALKING_30S, reason)
    }

    @Test
    fun `safety timeout dismisses after ten minutes of active nudge`() {
        val m = EveningNudgeStateMachine(config(maxActiveDurationMs = 10_000L))
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        var reason: NudgeDismissReason? = sim.eval(9_000, PostureClass.LYING_STILL, motion = 0f).dismissedReason
        assertNull(reason)
        reason = sim.eval(1_000, PostureClass.LYING_STILL, motion = 0f).dismissedReason
        assertEquals(NudgeDismissReason.MAX_DURATION_TIMEOUT, reason)
        assertEquals(NudgePhase.DISMISSED, m.phase)
        assertEquals(600_000L, EveningNudgeConfig().maxActiveDurationMs)
    }

    @Test
    fun `dismissing the 23 00 checkpoint still allows the 23 45 checkpoint to trigger`() {
        val m = EveningNudgeStateMachine(config())
        val sim = Sim(m)
        sim.eval(0, PostureClass.UPRIGHT)
        sim.eval(10_000, PostureClass.UPRIGHT)
        assertEquals("23:00", m.snapshot().checkpointLabel)
        m.onNfcTag(11_000L, "TAG")
        assertEquals(NudgePhase.DISMISSED, m.phase)

        // 23:44:50 lying still resets the awake streak; 23:45:00 starts a fresh debounce.
        sim.advanceTo(44 * 60_000L + 50_000L, PostureClass.LYING_STILL)
        val atCheckpoint = sim.advanceTo(45 * 60_000L, PostureClass.UPRIGHT)
        assertNull(atCheckpoint.emitWaveform)
        val debouncing = sim.eval(9_000, PostureClass.UPRIGHT)
        assertNull(debouncing.emitWaveform)
        val retrigger = sim.eval(1_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.ACTIVE, retrigger.snapshot.phase)
        assertEquals("23:45", retrigger.snapshot.checkpointLabel)
        assertNotNull(retrigger.emitWaveform)
    }

    @Test
    fun `achieved tonight immediately dismisses and blocks checkpoint triggers`() {
        val m = EveningNudgeStateMachine(config())
        m.triggerManualTest(0L, base)
        val sim = Sim(m)
        val u = sim.eval(1_000, PostureClass.LYING_STILL, achievedTonight = true)
        assertEquals(NudgeDismissReason.ACHIEVED_TONIGHT, u.dismissedReason)
        assertEquals(NudgePhase.DISMISSED, m.phase)

        val done = EveningNudgeStateMachine(config(), lastRewardedNightKey = "2026-11-30")
        val doneSim = Sim(done)
        doneSim.eval(0, PostureClass.UPRIGHT)
        val r = doneSim.eval(30_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.INACTIVE, r.snapshot.phase)
        assertNull(r.emitWaveform)
    }

    @Test
    fun `disabled config never triggers at a checkpoint`() {
        val m = EveningNudgeStateMachine(config(enabled = false))
        val sim = Sim(m)
        sim.eval(0, PostureClass.UPRIGHT)
        val r = sim.eval(20_000, PostureClass.UPRIGHT)
        assertEquals(NudgePhase.INACTIVE, r.snapshot.phase)
        assertNull(r.emitWaveform)
    }
}
