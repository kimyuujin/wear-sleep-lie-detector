package com.worker.sleeplie.detector

import com.worker.sleeplie.service.SessionBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import kotlin.math.sin

class LieDownStateMachineTest {

    private val bedtime = LocalDateTime.of(2026, 11, 30, 23, 40)

    /** Drives the state machine with one posture per step on a fake clock. */
    private class Sim(val machine: LieDownStateMachine, var wall: LocalDateTime, val stepMs: Long = 1000) {
        var nowMs = 0L
        val rewards = mutableListOf<RewardEvent>()

        fun run(seconds: Int, posture: PostureClass): Sim {
            val steps = (seconds * 1000L / stepMs).toInt()
            repeat(steps) {
                nowMs += stepMs
                wall = wall.plusNanos(stepMs * 1_000_000)
                machine.evaluate(nowMs, wall, posture).reward?.let(rewards::add)
            }
            return this
        }

        /** One evaluation [deltaMs] after the previous one. */
        fun at(deltaMs: Long, posture: PostureClass): Sim {
            nowMs += deltaMs
            wall = wall.plusNanos(deltaMs * 1_000_000)
            machine.evaluate(nowMs, wall, posture).reward?.let(rewards::add)
            return this
        }

        /** Interruption of exactly [pauseMs] (motion samples every second), then one still sample. */
        fun interruptThenStill(pauseMs: Long): Sim {
            at(1000, PostureClass.MOVING)
            var spent = 0L
            while (pauseMs - spent > 1000) {
                at(1000, PostureClass.MOVING)
                spent += 1000
            }
            return at(pauseMs - spent, PostureClass.LYING_STILL)
        }

        val snap get() = machine.snapshot()
    }

    private fun armed(config: DetectorConfig = DetectorConfig(), ready: Boolean = true, lastKey: String? = null) =
        LieDownStateMachine(config, lastKey).also { it.arm(ready) }

    @Test
    fun `lying still for ten minutes gives exactly one reward`() {
        val sim = Sim(armed(), bedtime)
        sim.run(600, PostureClass.LYING_STILL)
        assertTrue(sim.rewards.isEmpty())
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(599, sim.snap.elapsedSeconds)

        sim.run(1, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
        assertEquals(Phase.ACHIEVED, sim.snap.phase)
        assertEquals("2026-11-30", sim.rewards[0].nightKey)
        assertFalse(sim.rewards[0].testMode)

        sim.run(600, PostureClass.LYING_STILL)
        assertEquals("no second reward in the same session", 1, sim.rewards.size)
    }

    @Test
    fun `short toss pauses but keeps the count`() {
        val sim = Sim(armed(), bedtime)
        sim.run(300, PostureClass.LYING_STILL)
        assertEquals(299, sim.snap.elapsedSeconds)

        sim.run(15, PostureClass.MOVING)
        assertEquals(Phase.PAUSED, sim.snap.phase)
        assertEquals(299, sim.snap.elapsedSeconds)
        assertFalse(sim.snap.resetWarning)

        sim.run(1, PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(299, sim.snap.elapsedSeconds)

        sim.run(301, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
    }

    @Test
    fun `defaults match the calibrated real-device tuning`() {
        val c = DetectorConfig()
        assertEquals(600, DetectorConfig.DEFAULT_TARGET_SECONDS)
        assertEquals(600, c.targetHoldSeconds)
        assertEquals(600, DetectorConfig.forSettings(false, true, false).targetHoldSeconds)
        assertEquals(7.5f, c.postureAxisMaxGravity, 0f)
        assertEquals(0.40f, c.motionThreshold, 0f)
        assertEquals(4, c.minMotionSamples)
        assertEquals(30, c.shortMotionGraceSeconds)
        assertEquals(60, c.resetAfterInterruptionSeconds)
        assertEquals(180, c.pauseBudgetSeconds)
    }

    @Test
    fun `toss up to the thirty second grace pauses without a reset warning`() {
        val sim = Sim(armed(), bedtime)
        sim.run(100, PostureClass.LYING_STILL)
        // 30 samples: the first one starts the pause, so 29 s have passed at the last one.
        sim.run(30, PostureClass.MOVING)
        assertEquals(Phase.PAUSED, sim.snap.phase)
        assertEquals(29_000L, sim.snap.interruptionMillis)
        assertFalse(sim.snap.resetWarning)
        sim.run(1, PostureClass.MOVING)
        assertTrue("30 s reaches the grace", sim.snap.resetWarning)
    }

    @Test
    fun `pause longer than grace warns but is still recoverable before sixty seconds`() {
        val sim = Sim(armed(), bedtime)
        sim.run(100, PostureClass.LYING_STILL)
        sim.run(45, PostureClass.UPRIGHT)
        assertEquals(Phase.PAUSED, sim.snap.phase)
        assertTrue(sim.snap.resetWarning)
        sim.run(1, PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(99, sim.snap.elapsedSeconds)
        assertFalse(sim.snap.resetWarning)
    }

    @Test
    fun `sustained movement of sixty seconds resets the count`() {
        val sim = Sim(armed(), bedtime)
        sim.run(300, PostureClass.LYING_STILL)
        sim.run(60, PostureClass.MOVING)
        assertEquals(Phase.PAUSED, sim.snap.phase)
        assertEquals(299, sim.snap.elapsedSeconds)
        sim.run(1, PostureClass.MOVING)
        assertEquals(Phase.WAITING_POSTURE, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)

        sim.run(400, PostureClass.LYING_STILL)
        assertTrue("old progress must not carry over", sim.rewards.isEmpty())
    }

    @Test
    fun `sustained upright posture resets the count`() {
        val sim = Sim(armed(), bedtime)
        sim.run(300, PostureClass.LYING_STILL)
        sim.run(61, PostureClass.UPRIGHT)
        assertEquals(Phase.WAITING_POSTURE, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)
    }

    @Test
    fun `taking the watch off resets immediately`() {
        val sim = Sim(armed(), bedtime)
        sim.run(300, PostureClass.LYING_STILL)
        sim.run(1, PostureClass.OFF_BODY)
        assertEquals(Phase.WAITING_POSTURE, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)

        sim.run(700, PostureClass.OFF_BODY)
        assertTrue(sim.rewards.isEmpty())
    }

    @Test
    fun `same night cannot be rewarded twice`() {
        val first = Sim(armed(), bedtime).run(601, PostureClass.LYING_STILL)
        assertEquals(1, first.rewards.size)
        val storedKey = first.machine.lastRewardedNightKey
        assertEquals("2026-11-30", storedKey)

        // Re-armed after midnight in the same night (as the service does from the ledger).
        val again = Sim(armed(lastKey = storedKey), LocalDateTime.of(2026, 12, 1, 0, 30))
        again.run(700, PostureClass.LYING_STILL)
        assertTrue(again.rewards.isEmpty())
        assertEquals(Phase.ALREADY_DONE, again.snap.phase)

        // Next night is allowed.
        val nextNight = Sim(armed(lastKey = storedKey), LocalDateTime.of(2026, 12, 1, 23, 40))
        nextNight.run(601, PostureClass.LYING_STILL)
        assertEquals(1, nextNight.rewards.size)
        assertEquals("2026-12-01", nextNight.rewards[0].nightKey)
    }

    @Test
    fun `fifteen second test mode ignores window and nightly limit`() {
        val config = DetectorConfig.forSettings(testMode = true, requireReadyCheck = true, ignoreActiveWindow = false)
        assertEquals(15, config.targetHoldSeconds)
        val afternoon = LocalDateTime.of(2026, 11, 30, 14, 0)

        val sim = Sim(armed(config), afternoon)
        sim.run(15, PostureClass.LYING_STILL)
        assertTrue(sim.rewards.isEmpty())
        sim.run(1, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
        assertTrue(sim.rewards[0].testMode)
        assertEquals("test rewards do not consume the night", null, sim.machine.lastRewardedNightKey)

        val again = Sim(armed(config, lastKey = "2026-11-30"), afternoon.plusMinutes(1))
        again.run(16, PostureClass.LYING_STILL)
        assertEquals(1, again.rewards.size)
    }

    @Test
    fun `ready gate blocks counting until confirmed`() {
        val sim = Sim(armed(ready = false), bedtime)
        sim.run(700, PostureClass.LYING_STILL)
        assertTrue(sim.rewards.isEmpty())
        assertEquals(Phase.WAITING_READY, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)

        sim.machine.confirmReady()
        sim.run(601, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
    }

    @Test
    fun `ready gate off counts without confirmation`() {
        val config = DetectorConfig(requireReadyCheck = false)
        val sim = Sim(armed(config, ready = false), bedtime)
        sim.run(601, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
    }

    @Test
    fun `outside the active window nothing counts unless overridden`() {
        val evening = LocalDateTime.of(2026, 11, 30, 21, 0)
        val sim = Sim(armed(), evening)
        sim.run(700, PostureClass.LYING_STILL)
        assertTrue(sim.rewards.isEmpty())
        assertEquals(Phase.OUTSIDE_WINDOW, sim.snap.phase)

        val manual = Sim(armed(DetectorConfig(ignoreActiveWindow = true)), evening)
        manual.run(601, PostureClass.LYING_STILL)
        assertEquals(1, manual.rewards.size)
    }

    @Test
    fun `streak started inside the window may finish after it closes`() {
        val sim = Sim(armed(), LocalDateTime.of(2026, 12, 1, 1, 25))
        sim.run(601, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
        assertEquals("2026-11-30", sim.rewards[0].nightKey)
    }

    @Test
    fun `night key groups evening and early morning`() {
        assertEquals("2026-11-30", NightKey.of(LocalDateTime.of(2026, 11, 30, 18, 0)))
        assertEquals("2026-11-30", NightKey.of(LocalDateTime.of(2026, 11, 30, 23, 59)))
        assertEquals("2026-11-30", NightKey.of(LocalDateTime.of(2026, 12, 1, 5, 59)))
        assertNotEquals("2026-11-30", NightKey.of(LocalDateTime.of(2026, 12, 1, 6, 0)))
    }

    @Test
    fun `active window wraps midnight`() {
        val w = ActiveWindow.DEFAULT
        assertTrue(w.contains(java.time.LocalTime.of(23, 0)))
        assertTrue(w.contains(java.time.LocalTime.of(0, 45)))
        assertFalse(w.contains(java.time.LocalTime.of(1, 30)))
        assertFalse(w.contains(java.time.LocalTime.of(22, 59)))
    }

    // ---- full pipeline with synthetic sensor data ---------------------------------------

    /** Feeds synthetic accelerometer/gravity at 5 Hz through MotionWindow + LieDownDetector. */
    private fun runPipeline(
        seconds: Int,
        gravity: FloatArray,
        jitter: (Int) -> FloatArray,
        start: LocalDateTime = bedtime,
    ): Pair<List<RewardEvent>, Map<PostureClass, Int>> {
        val config = DetectorConfig()
        val detector = LieDownDetector(config)
        val window = MotionWindow(config.motionWindowMillis, config.minMotionSamples)
        val machine = armed(config)
        val rewards = mutableListOf<RewardEvent>()
        val postures = mutableMapOf<PostureClass, Int>()
        val stepMs = 200L
        var wall = start
        for (i in 1..(seconds * 1000 / stepMs).toInt()) {
            val now = i * stepMs
            wall = wall.plusNanos(stepMs * 1_000_000)
            val j = jitter(i)
            window.add(now, gravity[0] + j[0], gravity[1] + j[1], gravity[2] + j[2])
            val posture = detector.classify(true, detector.axisGravity(gravity), window.level(now))
            postures[posture] = (postures[posture] ?: 0) + 1
            machine.evaluate(now, wall, posture).reward?.let(rewards::add)
        }
        return rewards to postures
    }

    @Test
    fun `desk typing with a horizontal forearm is not counted`() {
        // Palm down on a desk: gravity on Z, |Y| small -> posture passes, motion must block.
        val deskGravity = floatArrayOf(0.3f, 0.8f, 9.75f)
        val typing = { i: Int ->
            floatArrayOf(
                (0.45 * sin(i * 2.1)).toFloat(),
                (0.30 * sin(i * 1.3 + 1)).toFloat(),
                (0.60 * sin(i * 3.7 + 2)).toFloat(),
            )
        }
        val (rewards, postures) = runPipeline(15 * 60, deskGravity, typing)
        assertTrue(rewards.isEmpty())
        assertEquals(null, postures[PostureClass.LYING_STILL])
        assertTrue((postures[PostureClass.MOVING] ?: 0) > 0)
    }

    @Test
    fun `breathing-level noise while lying still is counted`() {
        val lyingGravity = floatArrayOf(0.5f, 1.2f, 9.7f)
        val breathing = { i: Int -> floatArrayOf(0f, (0.02 * sin(i * 0.25)).toFloat(), (0.03 * sin(i * 0.25)).toFloat()) }
        val (rewards, _) = runPipeline(11 * 60, lyingGravity, breathing)
        assertEquals(1, rewards.size)
    }

    @Test
    fun `forearm axis decides posture regardless of wrist rotation`() {
        val detector = LieDownDetector(DetectorConfig())
        fun classify(x: Float, y: Float, z: Float) =
            detector.classify(true, detector.axisGravity(floatArrayOf(x, y, z)), 0.01f)

        // Standing, arm hanging: gravity along the forearm.
        assertEquals(PostureClass.UPRIGHT, classify(-9.8f, 0f, 0f))
        assertEquals(PostureClass.UPRIGHT, classify(9.8f, 0f, 0f))
        // Lying, thumb up (wrist rotated 90 degrees): gravity on the strap axis, forearm level.
        assertEquals(PostureClass.LYING_STILL, classify(0f, 9.8f, 0f))
        // Lying on the back, palm down.
        assertEquals(PostureClass.LYING_STILL, classify(0.5f, 1.2f, 9.7f))
        // Forearm raised steeply (~55 degrees): |X| = 8.0 is above the 7.5 threshold.
        assertEquals(PostureClass.UPRIGHT, classify(8.0f, 0f, 5.6f))
    }

    // ---- real Galaxy Watch readings (2026-12-01) ------------------------------------------

    private val measuredStandingArmDown = floatArrayOf(-8.5f, -4.5f, 1.7f)
    private val measuredBack = floatArrayOf(0.4f, -3.8f, 9.0f)
    private val measuredLeftSide = floatArrayOf(-0.5f, 1.5f, -9.7f)
    private val measuredRightSide1 = floatArrayOf(-4.2f, 1.5f, 8.7f)
    private val measuredRightSide2 = floatArrayOf(-6.3f, 5.3f, 5.3f)

    @Test
    fun `measured right side lying at X 6_3 is horizontal while standing at X 8_5 is upright`() {
        val detector = LieDownDetector(DetectorConfig())
        fun classify(g: FloatArray) = detector.classify(true, detector.axisGravity(g), 0.05f)

        assertEquals(8.5f, detector.axisGravity(measuredStandingArmDown), 1e-6f)
        assertEquals(6.3f, detector.axisGravity(measuredRightSide2), 1e-6f)

        assertEquals(PostureClass.UPRIGHT, classify(measuredStandingArmDown))
        assertEquals(PostureClass.LYING_STILL, classify(measuredBack))
        assertEquals(PostureClass.LYING_STILL, classify(measuredLeftSide))
        assertEquals(PostureClass.LYING_STILL, classify(measuredRightSide1))
        assertEquals(PostureClass.LYING_STILL, classify(measuredRightSide2))
    }

    @Test
    fun `old 5_0 posture threshold misread the measured right side as upright`() {
        val old = LieDownDetector(DetectorConfig(postureAxisMaxGravity = 5.0f))
        assertEquals(
            PostureClass.UPRIGHT,
            old.classify(true, old.axisGravity(measuredRightSide2), 0.05f),
        )
    }

    @Test
    fun `motion threshold of 0_40 separates still from moving`() {
        val detector = LieDownDetector(DetectorConfig())
        assertEquals(PostureClass.LYING_STILL, detector.classify(true, 6.3f, 0.30f))
        assertEquals(PostureClass.LYING_STILL, detector.classify(true, 6.3f, 0.39f))
        assertEquals(PostureClass.MOVING, detector.classify(true, 6.3f, 0.40f))
        assertEquals(PostureClass.MOVING, detector.classify(true, 6.3f, 0.60f))
    }

    @Test
    fun `lying still on the measured right side earns the reward through the pipeline`() {
        val breathing = { i: Int -> floatArrayOf(0f, (0.02 * sin(i * 0.25)).toFloat(), (0.03 * sin(i * 0.25)).toFloat()) }
        val (rewards, postures) = runPipeline(11 * 60, measuredRightSide2, breathing)
        assertEquals(1, rewards.size)
        assertEquals(null, postures[PostureClass.UPRIGHT])
    }

    @Test
    fun `standing still with the arm down never counts through the pipeline`() {
        val still = { _: Int -> floatArrayOf(0f, 0f, 0f) }
        val (rewards, postures) = runPipeline(15 * 60, measuredStandingArmDown, still)
        assertTrue(rewards.isEmpty())
        assertEquals(null, postures[PostureClass.LYING_STILL])
        assertTrue((postures[PostureClass.UPRIGHT] ?: 0) > 0)
    }

    @Test
    fun `unknown or missing wear state holds counting`() {
        val detector = LieDownDetector(DetectorConfig())
        assertEquals(PostureClass.OFF_BODY, detector.classify(false, 1f, 0.01f))
        assertEquals(PostureClass.NO_DATA, detector.classify(null, 1f, 0.01f))
        assertEquals(PostureClass.NO_DATA, detector.classify(true, 1f, null))

        val sim = Sim(armed(), bedtime)
        sim.run(700, PostureClass.NO_DATA)
        assertTrue(sim.rewards.isEmpty())
        assertEquals(Phase.WAITING_POSTURE, sim.snap.phase)
    }

    // ---- interruption boundaries ---------------------------------------------------------

    @Test
    fun `interruption of 59999 ms then still resumes with progress kept`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.interruptThenStill(59_999)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(99, sim.snap.elapsedSeconds)
        assertEquals(59_999L, sim.snap.pausedTotalMillis)
    }

    @Test
    fun `interruption of exactly 60000 ms then still resets`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.interruptThenStill(60_000)
        assertEquals("a fresh streak starts on the still sample", Phase.COUNTING, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)
    }

    @Test
    fun `interruption of 60001 ms then still resets`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.interruptThenStill(60_001)
        assertEquals(0, sim.snap.elapsedSeconds)
        assertEquals(0L, sim.snap.pausedTotalMillis)
    }

    @Test
    fun `sixty second sensor gap resets the streak`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.at(60_000, PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)
    }

    @Test
    fun `sensor gap longer than grace is an uncredited interruption`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.at(35_000, PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals("gap time is not credited", 99, sim.snap.elapsedSeconds)
        assertEquals(35_000L, sim.snap.pausedTotalMillis)

        // Short gaps below grace are credited up to maxSampleGapMillis.
        sim.at(4_000, PostureClass.LYING_STILL)
        assertEquals(103, sim.snap.elapsedSeconds)
    }

    @Test
    fun `sensor gap just under sixty seconds pauses without a reset`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.at(59_000, PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(99, sim.snap.elapsedSeconds)
        assertEquals(59_000L, sim.snap.pausedTotalMillis)
    }

    @Test
    fun `tossing and turning within the 180 s pause budget still earns the reward`() {
        val sim = Sim(armed(), bedtime)
        sim.run(121, PostureClass.LYING_STILL) // first sample starts the streak: 120 s held
        assertEquals(120, sim.snap.elapsedSeconds)

        // Roll onto the side: 40 s is past the 30 s grace (warning) but under the 60 s reset.
        sim.interruptThenStill(40_000)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals("paused time is not credited", 120, sim.snap.elapsedSeconds)

        sim.run(120, PostureClass.LYING_STILL)
        assertEquals(240, sim.snap.elapsedSeconds)
        sim.interruptThenStill(50_000)
        sim.run(120, PostureClass.LYING_STILL)
        assertEquals(360, sim.snap.elapsedSeconds)
        sim.interruptThenStill(45_000)
        assertEquals(135_000L, sim.snap.pausedTotalMillis)

        sim.run(239, PostureClass.LYING_STILL)
        assertEquals(599, sim.snap.elapsedSeconds)
        assertTrue("the full 600 s of stillness is still required", sim.rewards.isEmpty())

        sim.run(1, PostureClass.LYING_STILL)
        assertEquals(1, sim.rewards.size)
        assertEquals(Phase.ACHIEVED, sim.snap.phase)
        assertEquals(135_000L, sim.snap.pausedTotalMillis)
        // 600 s held + 135 s paused + 1 s starting sample + 3 s entering PAUSED: well inside streak grace.
        assertEquals(739_000L, sim.nowMs)
        assertTrue(sim.nowMs <= SessionBudget.STREAK_GRACE_MS)
    }

    @Test
    fun `tossing past the 180 s pause budget resets the streak`() {
        val sim = Sim(armed(), bedtime).run(201, PostureClass.LYING_STILL)
        repeat(3) {
            sim.interruptThenStill(50_000)
            sim.run(10, PostureClass.LYING_STILL)
        }
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(230, sim.snap.elapsedSeconds)
        assertEquals(150_000L, sim.snap.pausedTotalMillis)

        // A fourth 50 s toss crosses 180 s after 31 s: the streak resets, the still sample restarts.
        sim.interruptThenStill(50_000)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(0, sim.snap.elapsedSeconds)
        assertEquals(0L, sim.snap.pausedTotalMillis)

        sim.run(500, PostureClass.LYING_STILL)
        assertTrue("old progress must not carry over", sim.rewards.isEmpty())
    }

    @Test
    fun `repeated 59 second movements exhaust the pause budget and reset`() {
        val sim = Sim(armed(), bedtime).run(100, PostureClass.LYING_STILL)
        sim.interruptThenStill(59_000)
        sim.interruptThenStill(59_000)
        sim.interruptThenStill(59_000)
        assertEquals(Phase.COUNTING, sim.snap.phase)
        assertEquals(99, sim.snap.elapsedSeconds)
        assertEquals(177_000L, sim.snap.pausedTotalMillis)

        sim.interruptThenStill(59_000)
        assertEquals("fourth pause pushes the total past 180 s", 0, sim.snap.elapsedSeconds)

        // Keep the 59 s / 1 sample pattern going for an hour: never rewarded.
        repeat(60) { sim.interruptThenStill(59_000) }
        assertTrue(sim.rewards.isEmpty())
    }
}
