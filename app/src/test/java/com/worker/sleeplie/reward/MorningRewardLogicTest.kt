package com.worker.sleeplie.reward

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class MorningRewardLogicTest {

    private val night = "2026-11-30"
    private val armed = MorningState(pendingNightKey = night, amountKrw = 3000, totalKrw = 9000)
    private val minute = MorningRewardLogic.DEFAULT_MINUTE_OF_DAY

    private fun at(day: Int, h: Int, m: Int = 0) =
        if (day <= 30) LocalDateTime.of(2026, 11, day, h, m) else LocalDateTime.of(2026, 12, day - 30, h, m)

    // ---- schedule ------------------------------------------------------------------------

    @Test
    fun `morning date is the day after the night key and bad keys are ignored`() {
        assertEquals(LocalDate.of(2026, 12, 1), MorningRewardLogic.morningDate(night))
        assertNull(MorningRewardLogic.morningDate("garbage"))
        assertNull(MorningRewardLogic.morningDate(null))
        assertNull(MorningRewardLogic.alarmAt(armed.copy(pendingNightKey = "garbage"), minute, at(30, 23)))
    }

    @Test
    fun `alarm fires at 07 10 on the next morning by default`() {
        assertEquals(at(31, 7, 10), MorningRewardLogic.alarmAt(armed, minute, at(30, 23, 52)))
        // Achieved after midnight: same night key, same morning.
        assertEquals(at(31, 7, 10), MorningRewardLogic.alarmAt(armed, minute, at(31, 1, 20)))
    }

    @Test
    fun `alarm time is clamped into the morning window`() {
        assertEquals(LocalTime.of(5, 0), MorningRewardLogic.alarmTime(3 * 60))
        assertEquals(LocalTime.of(12, 59), MorningRewardLogic.alarmTime(15 * 60))
        assertEquals(LocalTime.of(7, 10), MorningRewardLogic.alarmTime(minute))
    }

    @Test
    fun `a missed alarm time inside the window fires now, after the window never`() {
        assertEquals(at(31, 9, 0), MorningRewardLogic.alarmAt(armed, minute, at(31, 9, 0)))
        assertNull(MorningRewardLogic.alarmAt(armed, minute, at(31, 13, 0)))
        assertNull(MorningRewardLogic.alarmAt(armed, minute, at(32, 7, 0)))
    }

    @Test
    fun `nothing is scheduled once the night was notified or celebrated`() {
        assertNull(MorningRewardLogic.alarmAt(MorningState(), minute, at(30, 23)))
        assertNull(MorningRewardLogic.alarmAt(armed.copy(notifiedNightKey = night), minute, at(30, 23)))
        assertNull(MorningRewardLogic.alarmAt(armed.copy(celebratedNightKey = night), minute, at(30, 23)))
        // Flags of an older night do not block a newer one.
        assertEquals(at(31, 7, 10), MorningRewardLogic.alarmAt(armed.copy(notifiedNightKey = "2026-11-29"), minute, at(30, 23)))
    }

    // ---- notify --------------------------------------------------------------------------

    @Test
    fun `notify only inside the morning window and only once`() {
        assertTrue(MorningRewardLogic.shouldNotify(armed, at(31, 7, 10)))
        assertFalse("same night, before morning", MorningRewardLogic.shouldNotify(armed, at(31, 2, 0)))
        assertFalse("late delivery after 13:00", MorningRewardLogic.shouldNotify(armed, at(31, 13, 5)))
        assertFalse(MorningRewardLogic.shouldNotify(armed.copy(notifiedNightKey = night), at(31, 7, 10)))
        assertFalse(MorningRewardLogic.shouldNotify(armed.copy(celebratedNightKey = night), at(31, 7, 10)))
        assertFalse(MorningRewardLogic.shouldNotify(MorningState(), at(31, 7, 10)))
    }

    // ---- celebrate -----------------------------------------------------------------------

    @Test
    fun `morning app open celebrates once per night`() {
        assertTrue(MorningRewardLogic.shouldCelebrate(armed, at(31, 5, 0)))
        assertTrue(MorningRewardLogic.shouldCelebrate(armed, at(31, 12, 59)))
        // The alarm notification already went out: the app open still replays once.
        assertTrue(MorningRewardLogic.shouldCelebrate(armed.copy(notifiedNightKey = night), at(31, 8, 0)))
        assertFalse(MorningRewardLogic.shouldCelebrate(armed.copy(celebratedNightKey = night), at(31, 8, 0)))
    }

    @Test
    fun `no replay outside the morning window`() {
        assertFalse("right after the reward", MorningRewardLogic.shouldCelebrate(armed, at(30, 23, 55)))
        assertFalse("before 05:00", MorningRewardLogic.shouldCelebrate(armed, at(31, 4, 59)))
        assertFalse("afternoon", MorningRewardLogic.shouldCelebrate(armed, at(31, 13, 0)))
        assertFalse("a day later", MorningRewardLogic.shouldCelebrate(armed, at(32, 8, 0)))
        assertFalse(MorningRewardLogic.shouldCelebrate(MorningState(), at(31, 8, 0)))
    }

    @Test
    fun `tapping the notification celebrates any time on the morning date`() {
        assertTrue(MorningRewardLogic.shouldCelebrate(armed, at(31, 15, 0), tappedNightKey = night))
        assertFalse("next day", MorningRewardLogic.shouldCelebrate(armed, at(32, 8, 0), tappedNightKey = night))
        assertFalse("stale key", MorningRewardLogic.shouldCelebrate(armed, at(31, 15, 0), tappedNightKey = "2026-11-29"))
        assertFalse(
            "already celebrated",
            MorningRewardLogic.shouldCelebrate(armed.copy(celebratedNightKey = night), at(31, 8, 0), tappedNightKey = night),
        )
    }

    @Test
    fun `arming a new night keeps old flags so the new night is unseen`() {
        val old = armed.copy(notifiedNightKey = night, celebratedNightKey = night)
        val next = MorningRewardLogic.arm(old, "2026-12-01", 3000, 12000)
        assertEquals("2026-12-01", next.pendingNightKey)
        assertEquals(12000, next.totalKrw)
        assertTrue(MorningRewardLogic.shouldNotify(next, LocalDateTime.of(2026, 12, 2, 7, 10)))
        assertTrue(MorningRewardLogic.shouldCelebrate(next, LocalDateTime.of(2026, 12, 2, 7, 30)))
    }

    @Test
    fun `texts carry amount and total`() {
        assertEquals(
            "어젯밤 일찍 눕기 성공! +3,000원 적립됨 (누적 9,000원)",
            MorningRewardLogic.notificationText(3000, 9000),
        )
        assertEquals("좋은 아침! 어젯밤 +3,000원 획득", MorningRewardLogic.bannerText(3000))
    }

    // ---- bedtime feedback ----------------------------------------------------------------

    @Test
    fun `bedtime feedback follows permission, channel and do not disturb`() {
        fun d(canPost: Boolean, blocked: Boolean = false, vibrates: Boolean = true, dnd: Boolean = false) =
            RewardFeedbackPolicy.decide(canPost, blocked, vibrates, dnd)
        assertEquals(RewardFeedback.NOTIFY, d(canPost = true))
        assertEquals(RewardFeedback.HAPTIC_ONLY, d(canPost = false))
        assertEquals(RewardFeedback.HAPTIC_ONLY, d(canPost = false, blocked = true))
        assertEquals(RewardFeedback.NONE, d(canPost = true, blocked = true))
        assertEquals(RewardFeedback.NOTIFY_AND_HAPTIC, d(canPost = true, dnd = true))
        assertEquals(RewardFeedback.NOTIFY, d(canPost = true, vibrates = false, dnd = true))
    }

    // ---- channel facts (DND exception, importance) ---------------------------------------

    @Test
    fun `a DND exception channel is not treated as silenced, so no double vibration`() {
        // INTERRUPTION_FILTER_ALL = 1, PRIORITY = 2, NONE = 3, ALARMS = 4, UNKNOWN = 0.
        assertFalse(RewardFeedbackPolicy.dndActive(1, canBypassDnd = false))
        assertFalse(RewardFeedbackPolicy.dndActive(0, canBypassDnd = false))
        assertTrue(RewardFeedbackPolicy.dndActive(2, canBypassDnd = false))
        assertTrue(RewardFeedbackPolicy.dndActive(4, canBypassDnd = false))
        assertFalse("priority exception", RewardFeedbackPolicy.dndActive(2, canBypassDnd = true))
        val bypass = RewardFeedbackPolicy.dndActive(2, canBypassDnd = true)
        assertEquals(RewardFeedback.NOTIFY, RewardFeedbackPolicy.decide(true, false, true, bypass))
    }

    @Test
    fun `a channel below default importance does not vibrate whatever its flag`() {
        // IMPORTANCE_MIN = 1, LOW = 2, DEFAULT = 3, HIGH = 4.
        assertTrue(RewardFeedbackPolicy.channelVibrates(true, 3))
        assertTrue(RewardFeedbackPolicy.channelVibrates(true, 4))
        assertFalse(RewardFeedbackPolicy.channelVibrates(true, 2))
        assertFalse(RewardFeedbackPolicy.channelVibrates(false, 4))
        // Lowered to LOW in DND: shown silently, no direct buzz on top.
        val vibrates = RewardFeedbackPolicy.channelVibrates(true, 2)
        assertEquals(RewardFeedback.NOTIFY, RewardFeedbackPolicy.decide(true, false, vibrates, dndActive = true))
    }

    @Test
    fun `the morning respects DND and never buzzes without a notification`() {
        fun m(canPost: Boolean, blocked: Boolean = false, vibrates: Boolean = true, dnd: Boolean = false) =
            RewardFeedbackPolicy.decideMorning(canPost, blocked, vibrates, dnd)
        assertEquals(RewardFeedback.NOTIFY, m(canPost = true))
        assertEquals("DND: channel only, no forced haptic", RewardFeedback.NOTIFY, m(canPost = true, dnd = true))
        assertEquals(RewardFeedback.NOTIFY, m(canPost = true, vibrates = false, dnd = true))
        assertEquals("no permission: left to the app open", RewardFeedback.NONE, m(canPost = false))
        assertEquals(RewardFeedback.NONE, m(canPost = false, dnd = true))
        assertEquals(RewardFeedback.NONE, m(canPost = true, blocked = true))
    }

    // ---- quiet period after an early-morning achievement ----------------------------------

    private val zone = ZoneId.of("Asia/Seoul")
    private fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `a 05 10 achievement is not celebrated right away, only after three hours`() {
        val early = armed.copy(armedAtEpochMs = ms(at(31, 5, 10)))
        assertFalse("right after", MorningRewardLogic.shouldCelebrate(early, at(31, 5, 12), zone = zone))
        assertFalse(MorningRewardLogic.shouldCelebrate(early, at(31, 8, 9), zone = zone))
        assertTrue(MorningRewardLogic.shouldCelebrate(early, at(31, 8, 10), zone = zone))
        assertFalse(MorningRewardLogic.shouldNotify(early, at(31, 7, 10), zone))
        assertTrue(MorningRewardLogic.shouldNotify(early, at(31, 8, 10), zone))
        // The 07:10 alarm moves to the end of the quiet period.
        assertEquals(at(31, 8, 10), MorningRewardLogic.alarmAt(early, minute, at(31, 5, 12), zone))
        assertEquals(MorningAlarmAction.RESCHEDULE, MorningRewardLogic.alarmAction(early, true, minute, at(31, 7, 10), zone))
    }

    @Test
    fun `an explicit notification tap skips the quiet period`() {
        val early = armed.copy(armedAtEpochMs = ms(at(31, 5, 10)))
        assertTrue(MorningRewardLogic.shouldCelebrate(early, at(31, 5, 30), tappedNightKey = night, zone = zone))
    }

    @Test
    fun `an evening achievement keeps the normal schedule`() {
        val evening = armed.copy(armedAtEpochMs = ms(at(30, 23, 40)))
        assertEquals(at(31, 7, 10), MorningRewardLogic.alarmAt(evening, minute, at(30, 23, 41), zone))
        assertTrue(MorningRewardLogic.shouldCelebrate(evening, at(31, 5, 0), zone = zone))
    }

    @Test
    fun `a quiet period reaching past the window schedules nothing`() {
        val late = armed.copy(armedAtEpochMs = ms(at(31, 10, 30)))
        assertNull(MorningRewardLogic.alarmAt(late, minute, at(31, 10, 31), zone))
        assertFalse(MorningRewardLogic.shouldCelebrate(late, at(31, 12, 0), zone = zone))
    }

    // ---- alarm decision with the latest settings -----------------------------------------

    @Test
    fun `alarm decision follows the latest saved toggle, not the session snapshot`() {
        // The session started with the toggle on; it was switched off before the alarm.
        assertEquals(MorningAlarmAction.CANCEL, MorningRewardLogic.alarmAction(armed, false, minute, at(31, 7, 10), zone))
        assertEquals(MorningAlarmAction.NOTIFY, MorningRewardLogic.alarmAction(armed, true, minute, at(31, 7, 10), zone))
        // Time moved later during the session: the 07:10 alarm is early for 08:30.
        assertEquals(MorningAlarmAction.RESCHEDULE, MorningRewardLogic.alarmAction(armed, true, 8 * 60 + 30, at(31, 7, 10), zone))
    }

    @Test
    fun `alarm ringing before the target after a time zone change reschedules`() {
        assertEquals(MorningAlarmAction.RESCHEDULE, MorningRewardLogic.alarmAction(armed, true, minute, at(31, 6, 10), zone))
        assertEquals(MorningAlarmAction.RESCHEDULE, MorningRewardLogic.alarmAction(armed, true, minute, at(30, 23, 0), zone))
        assertEquals(MorningAlarmAction.CANCEL, MorningRewardLogic.alarmAction(armed, true, minute, at(31, 13, 0), zone))
        assertEquals(
            MorningAlarmAction.CANCEL,
            MorningRewardLogic.alarmAction(armed.copy(notifiedNightKey = night), true, minute, at(31, 7, 10), zone),
        )
    }

    // ---- ledger recovery -----------------------------------------------------------------

    @Test
    fun `a credited night that never reached arm is recovered from the ledger`() {
        val iso = "2026-11-30T23:40:00+09:00"
        val rec = MorningRewardLogic.recoverFromLedger(MorningState(), night, 3000, 9000, iso)
        assertEquals(night, rec?.pendingNightKey)
        assertEquals(9000, rec?.totalKrw)
        assertEquals(ms(at(30, 23, 40)), rec?.armedAtEpochMs)
        // An older armed night is replaced; flags of the old night stay.
        val old = MorningState(pendingNightKey = "2026-11-29", notifiedNightKey = "2026-11-29", celebratedNightKey = "2026-11-29")
        val next = MorningRewardLogic.recoverFromLedger(old, night, 3000, 9000, iso)!!
        assertEquals(night, next.pendingNightKey)
        assertTrue(MorningRewardLogic.shouldNotify(next, at(31, 7, 10), zone))
    }

    @Test
    fun `ledger recovery never re-arms the same or an older night`() {
        val seen = armed.copy(celebratedNightKey = night)
        assertNull(MorningRewardLogic.recoverFromLedger(seen, night, 3000, 9000, null))
        assertNull(MorningRewardLogic.recoverFromLedger(armed, "2026-11-29", 3000, 9000, null))
        assertNull(MorningRewardLogic.recoverFromLedger(MorningState(), null, 3000, 9000, null))
        assertNull(MorningRewardLogic.recoverFromLedger(MorningState(), "garbage", 3000, 9000, null))
        assertEquals(0L, MorningRewardLogic.parseEpochMs("not a time"))
    }

    @Test
    fun `re-arming the same night keeps its flags and first achievement time`() {
        val first = armed.copy(notifiedNightKey = night, armedAtEpochMs = 111L)
        val again = MorningRewardLogic.arm(first, night, 3000, 9000, armedAtEpochMs = 222L)
        assertEquals(night, again.notifiedNightKey)
        assertEquals(111L, again.armedAtEpochMs)
    }
}
