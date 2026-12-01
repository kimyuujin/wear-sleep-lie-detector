package com.worker.sleeplie.service

import com.worker.sleeplie.detector.DetectorConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionBudgetTest {

    private val min = 60_000L
    private fun budget() = SessionBudget(activeLimitMs = 45 * min, hardCapMs = 180 * min)

    /** Ticks once a second; returns the first end and the elapsed time when it happened. */
    private fun SessionBudget.run(
        fromMs: Long,
        seconds: Int,
        inWindow: Boolean,
        streak: Boolean = false,
    ): Pair<SessionEnd?, Long> {
        var elapsed = fromMs
        repeat(seconds) {
            elapsed += 1_000
            tick(1_000, elapsed, inWindow, streak)?.let { return it to elapsed }
        }
        return null to elapsed
    }

    @Test
    fun `waiting outside the window does not use the active budget`() {
        val b = budget()
        val (end, at) = b.run(0, 60 * 60, inWindow = false) // one hour before the window opens
        assertNull(end)
        assertEquals(0L, b.activeMs)
        val (end2, at2) = b.run(at, 45 * 60, inWindow = true)
        assertEquals(SessionEnd.ACTIVE_LIMIT, end2)
        assertEquals(at + 45 * min, at2)
    }

    @Test
    fun `leaving the window after time inside it ends at once`() {
        val b = budget()
        val (_, at) = b.run(0, 10 * 60, inWindow = true)
        assertEquals(SessionEnd.WINDOW_CLOSED, b.tick(1_000, at + 1_000, inWindow = false, streak = false))
    }

    @Test
    fun `a streak may run past the limit but only up to the grace`() {
        val b = budget()
        val (_, at) = b.run(0, 45 * 60 - 1, inWindow = true)
        val (end, endAt) = b.run(at, 60 * 60, inWindow = true, streak = true)
        assertEquals(SessionEnd.ACTIVE_LIMIT, end)
        assertEquals(45 * min + SessionBudget.STREAK_GRACE_MS, endAt)
    }

    @Test
    fun `streak grace covers the 10 minute target plus the 3 minute pause budget`() {
        assertEquals(14 * min, SessionBudget.STREAK_GRACE_MS)
        val c = DetectorConfig()
        val worstStreakMs = (c.targetHoldSeconds + c.pauseBudgetSeconds) * 1_000L
        assertEquals(13 * min, worstStreakMs)
        assertTrue(SessionBudget.STREAK_GRACE_MS >= worstStreakMs + min)
    }

    @Test
    fun `worst case streak started just before the limit is not cut off`() {
        val b = budget()
        val (_, at) = b.run(0, 45 * 60 - 1, inWindow = true)
        // 600 s held + 180 s paused, all spent in a streak past the 45 minute limit.
        val (end, at2) = b.run(at, 13 * 60, inWindow = true, streak = true)
        assertNull(end)
        // Streak over (achieved or reset): the limit applies again at once.
        assertEquals(SessionEnd.ACTIVE_LIMIT, b.tick(1_000, at2 + 1_000, inWindow = true, streak = false))
    }

    @Test
    fun `hard cap applies to a streak after the grace and at once otherwise`() {
        val outside = budget()
        val (end, at) = outside.run(0, 4 * 60 * 60, inWindow = false)
        assertEquals(SessionEnd.HARD_CAP, end)
        assertEquals(180 * min, at)

        // Large active budget so only the hard cap can fire: a streak gets the grace, no more.
        val streak = SessionBudget(activeLimitMs = 1_000 * min, hardCapMs = 180 * min)
        val (end2, at2) = streak.run(0, 4 * 60 * 60, inWindow = true, streak = true)
        assertEquals(SessionEnd.HARD_CAP, end2)
        assertEquals(180 * min + SessionBudget.STREAK_GRACE_MS, at2)
    }

    @Test
    fun `streak ending outside the window closes the session`() {
        val b = budget()
        val (_, at) = b.run(0, 5 * 60, inWindow = true)
        val (_, at2) = b.run(at, 5 * 60, inWindow = false, streak = true)
        assertEquals(SessionEnd.WINDOW_CLOSED, b.tick(1_000, at2 + 1_000, inWindow = false, streak = false))
    }
}
