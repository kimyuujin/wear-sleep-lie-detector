package com.worker.sleeplie.schedule

import com.worker.sleeplie.detector.ActiveWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class NightAutoStartLogicTest {

    @Test
    fun `alarm time clamps into a day and defaults to 23 00`() {
        assertEquals(23 * 60, NightAutoStartLogic.DEFAULT_MINUTE_OF_DAY)
        assertEquals(LocalTime.of(23, 0), NightAutoStartLogic.alarmTime(NightAutoStartLogic.DEFAULT_MINUTE_OF_DAY))
        assertEquals(LocalTime.of(0, 0), NightAutoStartLogic.alarmTime(-10))
        assertEquals(LocalTime.of(23, 59), NightAutoStartLogic.alarmTime(2000))
    }

    @Test
    fun `next trigger is today before 23 00 and tomorrow after it`() {
        val before = LocalDateTime.of(2026, 11, 30, 22, 0)
        assertEquals(
            LocalDateTime.of(2026, 11, 30, 23, 0),
            NightAutoStartLogic.nextTriggerAt(true, 23 * 60, before, null),
        )
        val after = LocalDateTime.of(2026, 11, 30, 23, 30)
        assertEquals(
            LocalDateTime.of(2026, 12, 1, 23, 0),
            NightAutoStartLogic.nextTriggerAt(true, 23 * 60, after, null),
        )
        val exact = LocalDateTime.of(2026, 11, 30, 23, 0)
        assertEquals(
            "exactly at 23:00 already moved to the next day",
            LocalDateTime.of(2026, 12, 1, 23, 0),
            NightAutoStartLogic.nextTriggerAt(true, 23 * 60, exact, null),
        )
    }

    @Test
    fun `after midnight the next trigger is still today 23 00`() {
        val now = LocalDateTime.of(2026, 12, 1, 0, 30)
        // The rewarded night key of 2026-11-30 covers 00:30 on Dec 1.
        assertEquals(
            LocalDateTime.of(2026, 12, 1, 23, 0),
            NightAutoStartLogic.nextTriggerAt(true, 23 * 60, now, "2026-11-30"),
        )
    }

    @Test
    fun `already rewarded tonight skips to tomorrow and disabled returns null`() {
        val evening = LocalDateTime.of(2026, 11, 30, 22, 0)
        assertEquals(
            LocalDateTime.of(2026, 12, 1, 23, 0),
            NightAutoStartLogic.nextTriggerAt(true, 23 * 60, evening, "2026-11-30"),
        )
        assertNull(NightAutoStartLogic.nextTriggerAt(false, 23 * 60, evening, null))
    }

    @Test
    fun `should start on alarm accepts the active window and doze delays but rejects late or done nights`() {
        val now = LocalDateTime.of(2026, 11, 30, 23, 0)
        assertTrue(NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, now, null, alreadyRunning = false))
        assertFalse("disabled", NightAutoStartLogic.shouldStartOnAlarm(false, 23 * 60, now, null, false))
        assertFalse("already running", NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, now, null, true))
        assertFalse(
            "tonight already rewarded",
            NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, now, "2026-11-30", false),
        )
        assertTrue(
            "doze delay inside active window",
            NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, now.plusMinutes(50), null, false),
        )
        assertFalse(
            "after the active window closed",
            NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, LocalDateTime.of(2026, 12, 1, 2, 0), null, false),
        )
        assertFalse(
            "well before 23:00",
            NightAutoStartLogic.shouldStartOnAlarm(true, 23 * 60, LocalDateTime.of(2026, 11, 30, 22, 59), null, false),
        )
    }

    @Test
    fun `late window wraps across midnight outside the active window`() {
        val window = ActiveWindow(LocalTime.of(12, 0), LocalTime.of(13, 0))
        val minute = 23 * 60 + 50
        val justAfterMidnight = LocalDateTime.of(2026, 12, 1, 0, 0)
        assertTrue(NightAutoStartLogic.shouldStartOnAlarm(true, minute, justAfterMidnight, null, false, window))
        val tooLate = LocalDateTime.of(2026, 12, 1, 0, 6)
        assertFalse(NightAutoStartLogic.shouldStartOnAlarm(true, minute, tooLate, null, false, window))
    }
}
