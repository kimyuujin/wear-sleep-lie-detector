package com.worker.sleeplie.nudge

/** One vibration waveform with its computed duration, escalation tier and next burst delay. */
data class HapticWaveform(
    val timings: LongArray,
    val amplitudes: IntArray,
    val tier: Int,
    val nextIntervalMs: Long,
) {
    /** Total wall time covered by [timings], used for the self-vibration blanking window. */
    val durationMs: Long get() = timings.sum()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticWaveform) return false
        return tier == other.tier &&
            nextIntervalMs == other.nextIntervalMs &&
            timings.contentEquals(other.timings) &&
            amplitudes.contentEquals(other.amplitudes)
    }

    override fun hashCode(): Int {
        var result = timings.contentHashCode()
        result = 31 * result + amplitudes.contentHashCode()
        result = 31 * result + tier
        result = 31 * result + nextIntervalMs.hashCode()
        return result
    }
}

/**
 * Deterministic, aperiodic, four-tier escalating haptic patterns (pure Kotlin).
 *
 * Tier 1 (0..60 s) starts gentle, each tier raises pulse amplitudes and shortens the delay
 * between bursts, and every burst varies its pulse count, widths and gaps so the vibration
 * feels irregular rather than a mechanical loop. A seeded SplitMix64 generator keeps the
 * pattern reproducible for a given (seedKey, burstIndex) across tests and sessions.
 */
object AperiodicHapticPattern {
    private data class TierSpec(
        val tier: Int,
        val minIntervalMs: Long,
        val maxIntervalMs: Long,
        val minPulses: Int,
        val maxPulses: Int,
        val minAmp: Int,
        val maxAmp: Int,
        val minPulseMs: Long,
        val maxPulseMs: Long,
    )

    private val TIER_1 = TierSpec(1, 13_000L, 16_000L, 2, 3, 75, 115, 120L, 220L)
    private val TIER_2 = TierSpec(2, 10_000L, 13_000L, 3, 3, 115, 165, 140L, 260L)
    private val TIER_3 = TierSpec(3, 8_000L, 10_500L, 4, 4, 165, 215, 160L, 300L)
    private val TIER_4 = TierSpec(4, 6_000L, 8_500L, 4, 5, 210, 255, 180L, 340L)

    fun tierFor(elapsedActiveMs: Long): Int = when {
        elapsedActiveMs < 60_000L -> 1
        elapsedActiveMs < 150_000L -> 2
        elapsedActiveMs < 270_000L -> 3
        else -> 4
    }

    private fun specFor(elapsedActiveMs: Long): TierSpec = when (tierFor(elapsedActiveMs)) {
        1 -> TIER_1
        2 -> TIER_2
        3 -> TIER_3
        else -> TIER_4
    }

    fun generate(elapsedActiveMs: Long, seedKey: String, burstIndex: Int): HapticWaveform {
        val spec = specFor(elapsedActiveMs)
        val rng = SplitMix64(seed(seedKey, burstIndex))
        val pulseCount = rng.nextInt(spec.minPulses, spec.maxPulses)
        val intervalMs = rng.nextLongIn(spec.minIntervalMs, spec.maxIntervalMs)
        val pulseAmplitudes = amplitudesFor(spec, rng, pulseCount)

        val timings = ArrayList<Long>(pulseCount * 2)
        val amplitudes = ArrayList<Int>(pulseCount * 2)
        timings.add(0L)
        amplitudes.add(0)
        for (i in 0 until pulseCount) {
            if (i > 0) {
                // The first gap depends on burstIndex too, so consecutive bursts can never be equal.
                val gap = if (i == 1) {
                    200L + Math.floorMod(burstIndex, 600)
                } else {
                    rng.nextLongIn(80L, 220L)
                }
                timings.add(gap)
                amplitudes.add(0)
            }
            timings.add(rng.nextLongIn(spec.minPulseMs, spec.maxPulseMs))
            amplitudes.add(pulseAmplitudes[i].coerceIn(spec.minAmp, spec.maxAmp))
        }
        return HapticWaveform(
            timings = timings.toLongArray(),
            amplitudes = amplitudes.toIntArray(),
            tier = spec.tier,
            nextIntervalMs = intervalMs,
        )
    }

    private fun amplitudesFor(spec: TierSpec, rng: SplitMix64, pulseCount: Int): IntArray = when (spec.tier) {
        1 -> IntArray(pulseCount) { rng.nextInt(75, 115) }
        // Asymmetric three-pulse burst: high, low, medium.
        2 -> intArrayOf(
            rng.nextInt(145, 165),
            rng.nextInt(115, 135),
            rng.nextInt(130, 155),
        )
        // Rising four-pulse wave.
        3 -> {
            val arr = IntArray(4)
            var v = rng.nextInt(165, 178)
            for (i in arr.indices) {
                arr[i] = v.coerceIn(165, 215)
                if (i < arr.lastIndex) {
                    v = (arr[i] + rng.nextInt(5, 9)).coerceAtMost(215)
                }
            }
            arr
        }
        else -> IntArray(pulseCount) { rng.nextInt(210, 255) }
    }

    private fun seed(seedKey: String, burstIndex: Int): Long {
        var h = 0xcbf29ce484222325UL.toLong()
        for (ch in seedKey) {
            h = h xor ch.code.toLong()
            h *= 0x100000001b3L
        }
        h = h xor burstIndex.toLong()
        h *= 0x100000001b3L
        h = h xor (burstIndex.toLong() ushr 32)
        return h
    }

    private class SplitMix64(seed: Long) {
        private var state = seed

        fun nextLong(): Long {
            state += 0x9e3779b97f4a7c15UL.toLong()
            var z = state
            z = (z xor (z ushr 30)) * 0xbf58476d1ce4e5b9UL.toLong()
            z = (z xor (z ushr 27)) * 0x94d049bb133111ebUL.toLong()
            return z xor (z ushr 31)
        }

        fun nextInt(minInclusive: Int, maxInclusive: Int): Int {
            val span = (maxInclusive - minInclusive + 1).toLong()
            return minInclusive + ((nextLong() ushr 1) % span).toInt()
        }

        fun nextLongIn(minInclusive: Long, maxInclusive: Long): Long {
            val span = maxInclusive - minInclusive + 1
            return minInclusive + ((nextLong() ushr 1) % span)
        }
    }
}
