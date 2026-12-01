package com.worker.sleeplie.reward

import com.worker.sleeplie.data.LedgerLogic
import com.worker.sleeplie.data.LedgerState
import com.worker.sleeplie.data.RecordKind
import com.worker.sleeplie.data.RewardCommit
import com.worker.sleeplie.data.WebhookUrl
import com.worker.sleeplie.detector.DetectorSnapshot
import com.worker.sleeplie.detector.Phase
import com.worker.sleeplie.detector.RewardEvent
import com.worker.sleeplie.ui.StatusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class RewardPayloadTest {

    private val tonight = "2026-11-30"
    private val counting = DetectorSnapshot(Phase.COUNTING, 260_000, 600_000, 0, null, tonight, false)

    @Test
    fun `payload json matches the documented shape`() {
        val event = RewardEvent(tonight, LocalDateTime.of(2026, 11, 30, 23, 52, 10, 123_000_000), false)
        val json = RewardPayload.from(event, 3000, 9000, ZoneId.of("Asia/Seoul")).toJson()
        assertEquals(
            "{\"event\":\"sleep_lie_reward\",\"nightKey\":\"2026-11-30\"," +
                "\"achievedAt\":\"2026-11-30T23:52:10+09:00\",\"amountKrw\":3000,\"totalKrw\":9000,\"test\":false}",
            json,
        )
    }

    @Test
    fun `status line shows progress and success`() {
        assertEquals("감지 중 04:20 / 10:00", StatusText.statusLine(counting, true, false, 3000, tonight))
        val done = counting.copy(phase = Phase.ACHIEVED)
        assertEquals("오늘 성공! +3,000원", StatusText.statusLine(done, false, true, 3000, tonight))
        assertEquals("오늘 성공! +3,000원", StatusText.statusLine(null, false, true, 3000, tonight))
        assertEquals("대기", StatusText.statusLine(null, false, false, 3000, tonight))
    }

    @Test
    fun `test mode success is shown without money`() {
        val testDone = counting.copy(phase = Phase.ACHIEVED, testMode = true)
        assertEquals(
            StatusText.TEST_SUCCESS,
            StatusText.statusLine(testDone, false, false, 3000, tonight, RewardCommit.SAVED),
        )
        assertEquals(StatusText.TEST_SUCCESS, StatusText.notificationLine(testDone))
    }

    @Test
    fun `success is shown only after the ledger commit succeeded`() {
        val done = counting.copy(phase = Phase.ACHIEVED)
        // Commit failed: never "오늘 성공", even with a stale ledger flag.
        assertEquals(StatusText.COMMIT_FAILED, StatusText.statusLine(done, false, false, 3000, tonight, RewardCommit.FAILED))
        assertEquals(StatusText.COMMIT_FAILED, StatusText.statusLine(done, false, true, 3000, tonight, RewardCommit.FAILED))
        // Still pending and the ledger does not have tonight yet.
        assertEquals(StatusText.SAVING, StatusText.statusLine(done, false, false, 3000, tonight, RewardCommit.PENDING))
        val testDone = done.copy(testMode = true)
        assertEquals(StatusText.SAVING, StatusText.statusLine(testDone, false, false, 3000, tonight, RewardCommit.PENDING))
        assertEquals(StatusText.COMMIT_FAILED, StatusText.statusLine(testDone, false, false, 3000, tonight, RewardCommit.FAILED))
        // Saved.
        assertEquals("오늘 성공! +3,000원", StatusText.statusLine(done, false, true, 3000, tonight, RewardCommit.SAVED))
    }

    @Test
    fun `achieved snapshot from a past night is not shown as tonight`() {
        val lastNight = counting.copy(phase = Phase.ACHIEVED, nightKey = "2026-11-29")
        assertEquals("대기", StatusText.statusLine(lastNight, false, false, 3000, tonight))
    }

    @Test
    fun `notification text is coarse so it rarely changes`() {
        assertEquals("감지 중 4/10분", StatusText.notificationLine(counting))
        assertEquals("감지 중 4/10분", StatusText.notificationLine(counting.copy(elapsedMillis = 299_000)))
    }

    @Test
    fun `ledger credits a night once and keeps test rewards out of the total`() {
        val event = RewardEvent(tonight, LocalDateTime.of(2026, 11, 30, 23, 52), false)
        val (k1, l1) = LedgerLogic.apply(LedgerState(), event, 3000, "t1")
        assertEquals(RecordKind.NEW, k1)
        assertEquals(3000, l1.totalKrw)
        assertEquals(1, l1.rewardCount)

        val (k2, l2) = LedgerLogic.apply(l1, event, 3000, "t2")
        assertEquals(RecordKind.DUPLICATE, k2)
        assertEquals(l1, l2)

        val (k3, l3) = LedgerLogic.apply(l1, event.copy(testMode = true), 3000, "t3")
        assertEquals(RecordKind.NEW, k3)
        assertEquals(3000, l3.totalKrw)
        assertEquals(1, l3.testRewardCount)
    }

    @Test
    fun `webhook url accepts only http and https with a host`() {
        assertEquals("http://192.168.0.10:8765/reward", WebhookUrl.normalize(" http://192.168.0.10:8765/reward "))
        assertEquals("https://example.org/x", WebhookUrl.normalize("https://example.org/x"))
        assertEquals("", WebhookUrl.normalize("  "))
        assertNull(WebhookUrl.normalize("file:///sdcard/x"))
        assertNull(WebhookUrl.normalize("javascript:alert(1)"))
        assertNull(WebhookUrl.normalize("http:///nohost"))
        assertNull(WebhookUrl.normalize("not a url"))
    }
}
