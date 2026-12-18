package com.worker.sleeplie.nudge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AperiodicHapticPatternTest {

    private fun pulseCount(w: HapticWaveform): Int = w.amplitudes.count { it > 0 }

    private fun assertInvariants(w: HapticWaveform) {
        assertEquals(w.timings.size, w.amplitudes.size)
        assertEquals(0L, w.timings[0])
        assertEquals(0, w.amplitudes[0])
        assertTrue("must have wait and vibration entries", w.timings.size >= 4)
        for (i in w.timings.indices) {
            if (i > 0) assertTrue("timings[$i] must be positive", w.timings[i] > 0L)
            if (i % 2 == 0) {
                assertEquals("wait slot amplitude", 0, w.amplitudes[i])
            } else {
                assertTrue("vibration amplitude in 1..255", w.amplitudes[i] in 1..255)
            }
        }
        assertEquals(w.timings.sum(), w.durationMs)
        assertTrue("waveform must not overlap the next burst", w.durationMs < w.nextIntervalMs)
    }

    @Test
    fun `tier boundaries map elapsed time to the four stages`() {
        assertEquals(1, AperiodicHapticPattern.tierFor(0L))
        assertEquals(1, AperiodicHapticPattern.tierFor(59_999L))
        assertEquals(2, AperiodicHapticPattern.tierFor(60_000L))
        assertEquals(2, AperiodicHapticPattern.tierFor(149_999L))
        assertEquals(3, AperiodicHapticPattern.tierFor(150_000L))
        assertEquals(3, AperiodicHapticPattern.tierFor(269_999L))
        assertEquals(4, AperiodicHapticPattern.tierFor(270_000L))
        assertEquals(4, AperiodicHapticPattern.tierFor(900_000L))
    }

    @Test
    fun `each tier keeps its amplitude, pulse count and interval bounds`() {
        val elapsed = listOf(0L, 60_000L, 150_000L, 270_000L)
        val expectedTier = listOf(1, 2, 3, 4)
        val ranges = listOf(
            Triple(75, 115, 13_000L..16_000L),
            Triple(115, 165, 10_000L..13_000L),
            Triple(165, 215, 8_000L..10_500L),
            Triple(210, 255, 6_000L..8_500L),
        )
        for (seed in listOf("2026-11-30:0", "2026-11-30:1", "2026-12-01:test")) {
            for (sim in 0 until 12) {
                val w = AperiodicHapticPattern.generate(elapsed[sim % 4], seed, sim)
                val tier = expectedTier[sim % 4]
                assertEquals(tier, w.tier)
                assertTrue(w.nextIntervalMs in ranges[tier - 1].third)
                val count = pulseCount(w)
                when (tier) {
                    1 -> assertTrue(count in 2..3)
                    2 -> assertEquals(3, count)
                    3 -> assertEquals(4, count)
                    else -> assertTrue(count in 4..5)
                }
                val amps = ranges[tier - 1]
                w.amplitudes.filter { it > 0 }.forEach { a ->
                    assertTrue("tier $tier amp $a", a in amps.first..amps.second)
                }
                assertInvariants(w)
            }
        }
    }

    @Test
    fun `amplitudes and intervals escalate across tiers`() {
        val w1 = AperiodicHapticPattern.generate(0L, "seed", 0)
        val w2 = AperiodicHapticPattern.generate(60_000L, "seed", 0)
        val w3 = AperiodicHapticPattern.generate(150_000L, "seed", 0)
        val w4 = AperiodicHapticPattern.generate(270_000L, "seed", 0)

        fun maxAmp(w: HapticWaveform) = w.amplitudes.max()
        assertTrue(maxAmp(w1) <= 115)
        assertTrue(maxAmp(w2) <= 165 && maxAmp(w2) >= 115)
        assertTrue(maxAmp(w3) <= 215 && maxAmp(w3) >= 165)
        assertTrue(maxAmp(w4) <= 255 && maxAmp(w4) >= 210)
        assertTrue(w1.nextIntervalMs >= 13_000L)
        assertTrue(w2.nextIntervalMs <= 13_000L && w2.nextIntervalMs >= 10_000L)
        assertTrue(w3.nextIntervalMs <= 10_500L && w3.nextIntervalMs >= 8_000L)
        assertTrue(w4.nextIntervalMs <= 8_500L)
    }

    @Test
    fun `same inputs are deterministic and consecutive bursts differ`() {
        val a = AperiodicHapticPattern.generate(61_000L, "2026-11-30:1", 4)
        val b = AperiodicHapticPattern.generate(61_000L, "2026-11-30:1", 4)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())

        var previous = AperiodicHapticPattern.generate(0L, "2026-11-30:0", 0)
        for (i in 1..10) {
            val next = AperiodicHapticPattern.generate(0L, "2026-11-30:0", i)
            assertFalse("burst $i must not repeat the previous timings", previous.timings.contentEquals(next.timings))
            assertInvariants(next)
            previous = next
        }
    }
}
