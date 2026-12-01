package com.worker.sleeplie.detector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import kotlin.math.sin

/** Gravity freshness and watchdog silence handling (both motion sensors or gravity alone). */
class SensorSilenceTest {

    private val bedtime = LocalDateTime.of(2026, 11, 30, 23, 40)
    private val detector = LieDownDetector(DetectorConfig())

    @Test
    fun `gravity alone stopping switches to the accelerometer instead of a frozen value`() {
        val g = GravityTracker()
        // Lying: both sensors report a horizontal forearm (|X| small).
        var t = 0L
        while (t <= 2_000L) {
            g.onGravity(t, 0.5f, 0.0f, 9.8f)
            g.onAccelerometer(t, 0.5f, 0.0f, 9.8f)
            t += 200
        }
        assertTrue(g.gravitySensorFresh(2_000L))
        // Gravity sensor goes silent; the wearer sits up (forearm vertical, |X| ~ 9.8).
        val end = 2_000L + GravityTracker.DEFAULT_STALE_MS + 1_000L
        while (t <= end) {
            g.onAccelerometer(t, 9.8f, 0.0f, 0.5f)
            t += 200
        }
        assertTrue("still fresh just under the stale limit", g.gravitySensorFresh(2_000L + GravityTracker.DEFAULT_STALE_MS - 1))
        assertFalse(g.gravitySensorFresh(end))
        val est = g.current(end)
        assertNotNull(est)
        val axis = detector.axisGravity(est!!)
        assertTrue("fallback must follow the accelerometer, got $axis", axis >= DetectorConfig().postureAxisMaxGravity)
        assertEquals(PostureClass.UPRIGHT, detector.classify(true, axis, 0.0f))
    }

    @Test
    fun `fresh gravity sensor wins and no estimate exists once both sensors are silent`() {
        val g = GravityTracker()
        g.onAccelerometer(0L, 9.0f, 0.0f, 0.0f)
        g.onGravity(0L, 0.3f, 0.0f, 9.8f)
        assertEquals(0.3f, g.current(1_000L)!![0], 1e-6f)
        assertEquals(0L, g.lastSampleMs)
        assertNull(g.current(GravityTracker.DEFAULT_STALE_MS))
        assertNull(GravityTracker().current(0L))
    }

    @Test
    fun `accelerometer filter restarts after a gap instead of blending a stale value`() {
        val g = GravityTracker()
        g.onAccelerometer(0L, 0.0f, 0.0f, 9.8f)
        g.onAccelerometer(10_000L, 9.8f, 0.0f, 0.0f)
        assertEquals(9.8f, g.current(10_000L)!![0], 1e-6f)
    }

    private fun countingMachine(seconds: Int): Pair<LieDownStateMachine, Long> {
        val m = LieDownStateMachine(DetectorConfig()).also { it.arm(true) }
        var now = 0L
        repeat(seconds) {
            now += 1_000
            m.evaluate(now, bedtime.plusSeconds(now / 1000), PostureClass.LYING_STILL)
        }
        return m to now
    }

    @Test
    fun `silence resets the streak 60 s after the last sample even with per-second watchdog calls`() {
        val (m, lastSample) = countingMachine(100)
        assertEquals(Phase.COUNTING, m.phase)
        val elapsedBefore = m.snapshot().elapsedMillis

        // The service's watchdog steps in after 5 s of silence, then calls every second.
        for (s in 5..59) {
            val now = lastSample + s * 1_000L
            m.onSensorSilence(now, bedtime.plusSeconds(now / 1000), lastSample)
            assertEquals("at +${s}s", Phase.PAUSED, m.phase)
            assertEquals(elapsedBefore, m.snapshot().elapsedMillis)
        }
        assertTrue("past the 30 s grace", m.snapshot().resetWarning)
        val resetAt = lastSample + 60_000L
        m.onSensorSilence(resetAt, bedtime.plusSeconds(resetAt / 1000), lastSample)
        assertEquals(Phase.WAITING_POSTURE, m.phase)
        assertEquals(0L, m.snapshot().elapsedMillis)
    }

    @Test
    fun `one hertz screen-off sampling still reaches lying still and the reward`() {
        val config = DetectorConfig()
        val window = MotionWindow(config.motionWindowMillis, config.minMotionSamples)
        val tracker = GravityTracker()
        val m = LieDownStateMachine(config).also { it.arm(true) }
        val gravity = floatArrayOf(-6.3f, 5.3f, 5.3f) // measured right side lying
        var rewards = 0
        var firstStillMs: Long? = null
        var t = 0L
        while (t < 11 * 60 * 1_000L) {
            t += 1_000L
            val breath = (0.03 * sin(t / 1000.0 * 0.25)).toFloat()
            window.add(t, gravity[0], gravity[1] + breath, gravity[2] + breath)
            tracker.onAccelerometer(t, gravity[0], gravity[1] + breath, gravity[2] + breath)
            tracker.onGravity(t, gravity[0], gravity[1], gravity[2])
            val axis = tracker.current(t)?.let(detector::axisGravity)
            val posture = detector.classify(true, axis, window.level(t))
            if (posture == PostureClass.LYING_STILL && firstStillMs == null) firstStillMs = t
            if (m.evaluate(t, bedtime.plusSeconds(t / 1000), posture).reward != null) rewards++
        }
        assertEquals("4 samples in the 4 s window are enough at 1 Hz", 4_000L, firstStillMs)
        assertEquals(1, rewards)

        // The previous 8-sample minimum never produced a motion level at 1 Hz (5 samples max).
        val old = MotionWindow(config.motionWindowMillis, 8)
        for (s in 1..10) old.add(s * 1_000L, 0f, 0f, 9.8f)
        assertNull(old.level(10_000L))
    }

    @Test
    fun `sensors returning after a short silence resume without crediting the silent time`() {
        val (m, lastSample) = countingMachine(100)
        val elapsedBefore = m.snapshot().elapsedMillis
        for (s in 5..9) {
            val now = lastSample + s * 1_000L
            m.onSensorSilence(now, bedtime.plusSeconds(now / 1000), lastSample)
        }
        val back = lastSample + 10_000L
        m.evaluate(back, bedtime.plusSeconds(back / 1000), PostureClass.LYING_STILL)
        assertEquals(Phase.COUNTING, m.phase)
        assertEquals(elapsedBefore, m.snapshot().elapsedMillis)
        assertEquals(10_000L, m.snapshot().pausedTotalMillis)
    }

    @Test
    fun `silence outside a streak is a plain no-data evaluation`() {
        val m = LieDownStateMachine(DetectorConfig()).also { it.arm(true) }
        m.onSensorSilence(5_000L, bedtime, 0L)
        assertEquals(Phase.WAITING_POSTURE, m.phase)
    }
}
