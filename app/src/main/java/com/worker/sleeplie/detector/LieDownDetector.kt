package com.worker.sleeplie.detector

import kotlin.math.abs
import kotlin.math.sqrt

/** Instant classification of the wearer's posture. */
enum class PostureClass {
    /** Watch is not on the wrist. */
    OFF_BODY,

    /** Not enough sensor data yet (no gravity value or too few accelerometer samples). */
    NO_DATA,

    /** Posture axis carries too much gravity: arm raised, sitting or standing. */
    UPRIGHT,

    /** Horizontal but moving (typing, mouse, tossing). */
    MOVING,

    /** Horizontal and still: the state that is counted. */
    LYING_STILL,
}

/**
 * Sliding window over raw accelerometer samples. The motion level is
 * sqrt(var(x) + var(y) + var(z)), so both translation jitter and wrist rotation
 * (gravity moving between axes) raise it, while a resting arm stays near 0.
 */
class MotionWindow(
    private val windowMillis: Long,
    private val minSamples: Int,
) {
    private class Sample(val tMs: Long, val x: Float, val y: Float, val z: Float)

    private val samples = ArrayDeque<Sample>()

    fun add(tMs: Long, x: Float, y: Float, z: Float) {
        samples.addLast(Sample(tMs, x, y, z))
        prune(tMs)
    }

    /** Returns null when the window holds fewer than [minSamples] recent samples. */
    fun level(nowMs: Long): Float? {
        prune(nowMs)
        val n = samples.size
        if (n < minSamples) return null
        var mx = 0.0
        var my = 0.0
        var mz = 0.0
        for (s in samples) {
            mx += s.x; my += s.y; mz += s.z
        }
        mx /= n; my /= n; mz /= n
        var v = 0.0
        for (s in samples) {
            val dx = s.x - mx
            val dy = s.y - my
            val dz = s.z - mz
            v += dx * dx + dy * dy + dz * dz
        }
        return sqrt(v / n).toFloat()
    }

    fun clear() = samples.clear()

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMillis
        while (samples.isNotEmpty() && samples.first().tMs < cutoff) samples.removeFirst()
    }
}

/**
 * Stateless posture classifier: wear state, posture axis gravity and motion level
 * combine into one [PostureClass].
 */
class LieDownDetector(private val config: DetectorConfig) {

    fun axisGravity(gravity: FloatArray): Float = abs(
        when (config.postureAxis) {
            PostureAxis.X -> gravity[0]
            PostureAxis.Y -> gravity[1]
            PostureAxis.Z -> gravity[2]
        }
    )

    /** [worn] null means "not confirmed yet" (no off-body event, or sensor unusable): hold counting. */
    fun classify(worn: Boolean?, absAxisGravity: Float?, motionLevel: Float?): PostureClass = when {
        worn == null -> PostureClass.NO_DATA
        !worn -> PostureClass.OFF_BODY
        absAxisGravity == null -> PostureClass.NO_DATA
        absAxisGravity >= config.postureAxisMaxGravity -> PostureClass.UPRIGHT
        motionLevel == null -> PostureClass.NO_DATA
        motionLevel >= config.motionThreshold -> PostureClass.MOVING
        else -> PostureClass.LYING_STILL
    }
}
