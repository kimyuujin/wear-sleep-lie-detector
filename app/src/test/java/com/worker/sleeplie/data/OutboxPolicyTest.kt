package com.worker.sleeplie.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxPolicyTest {

    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private fun entry(id: String, attempts: Int = 0, createdAt: Long = now) =
        OutboxEntry(id, "{\"id\":\"$id\"}", attempts, createdAt)

    @Test
    fun `2xx delivers, permanent 4xx drops, 408 429 5xx and network errors retry`() {
        assertEquals(DeliveryVerdict.DELIVERED, OutboxPolicy.verdict(200))
        assertEquals(DeliveryVerdict.DELIVERED, OutboxPolicy.verdict(204))
        for (code in listOf(400, 401, 403, 404, 410, 422)) {
            assertEquals("HTTP $code", DeliveryVerdict.DROP, OutboxPolicy.verdict(code))
        }
        for (code in listOf(408, 429, 500, 502, 503)) {
            assertEquals("HTTP $code", DeliveryVerdict.RETRY, OutboxPolicy.verdict(code))
        }
        assertEquals(DeliveryVerdict.RETRY, OutboxPolicy.verdict(null))
    }

    @Test
    fun `test mode and a missing url never enqueue`() {
        assertFalse(OutboxPolicy.shouldEnqueue(testMode = true, url = "http://192.168.0.10:8765/reward"))
        assertFalse(OutboxPolicy.shouldEnqueue(testMode = false, url = ""))
        assertFalse(OutboxPolicy.shouldEnqueue(testMode = false, url = "  "))
        assertTrue(OutboxPolicy.shouldEnqueue(testMode = false, url = "http://192.168.0.10:8765/reward"))
    }

    @Test
    fun `an entry is dropped when its attempts are used up`() {
        var e: OutboxEntry? = entry("a")
        repeat(OutboxPolicy.MAX_ATTEMPTS - 1) {
            e = OutboxPolicy.afterFailure(e!!)
            assertNotNull(e)
        }
        assertEquals(OutboxPolicy.MAX_ATTEMPTS - 1, e!!.attempts)
        assertNull(OutboxPolicy.afterFailure(e!!))
    }

    @Test
    fun `prune drops expired and exhausted entries and keeps oldest first`() {
        val fresh = entry("fresh", createdAt = now - day)
        val older = entry("older", createdAt = now - 2 * day)
        val expired = entry("expired", createdAt = now - 8 * day)
        val exhausted = entry("exhausted", attempts = OutboxPolicy.MAX_ATTEMPTS, createdAt = now - day)
        val (keep, drop) = OutboxPolicy.prune(listOf(fresh, expired, older, exhausted), now)
        assertEquals(listOf("older", "fresh"), keep.map { it.id })
        assertEquals(setOf("expired", "exhausted"), drop.map { it.id }.toSet())
    }

    @Test
    fun `queue is capped and the oldest entries go first`() {
        val entries = (0 until OutboxPolicy.MAX_ENTRIES + 3).map { i -> entry("e%02d".format(i), createdAt = now - 1000L * (100 - i)) }
        val (keep, drop) = OutboxPolicy.prune(entries.shuffled(), now)
        assertEquals(OutboxPolicy.MAX_ENTRIES, keep.size)
        assertEquals(listOf("e00", "e01", "e02"), drop.map { it.id })
        assertEquals("e03", keep.first().id)
        assertEquals("e22", keep.last().id)
    }

    @Test
    fun `a permanently rejected first entry does not block later ones`() {
        // Simulates one flush pass: 400 for the first entry, 200 for the second.
        val queue = mutableListOf(entry("bad", createdAt = now - 2000), entry("good", createdAt = now - 1000))
        val answers = mapOf("bad" to 400, "good" to 200)
        for (e in OutboxPolicy.prune(queue.toList(), now).first) {
            when (OutboxPolicy.verdict(answers[e.id])) {
                DeliveryVerdict.DELIVERED, DeliveryVerdict.DROP -> queue.remove(e)
                DeliveryVerdict.RETRY -> break
            }
        }
        assertTrue(queue.isEmpty())
    }

    @Test
    fun `entries round trip and legacy bare json still decodes`() {
        val e = OutboxEntry("2026-11-30T23:52:10+09:00|2026-11-30", "{\"a\":\"x|y\"}", 3, now)
        assertEquals(e, OutboxEntry.decode(e.id, e.encode(), now + 5))

        val legacy = OutboxEntry.decode("old", "{\"event\":\"sleep_lie_reward\"}", now)
        assertEquals(OutboxEntry("old", "{\"event\":\"sleep_lie_reward\"}", 0, now), legacy)

        assertNull(OutboxEntry.decode("broken", "v2|x|y|{}", now))
        assertNull(OutboxEntry.decode("empty", "", now))
    }
}
