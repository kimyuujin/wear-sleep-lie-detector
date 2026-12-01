package com.worker.sleeplie.detector

/**
 * Picks the gravity estimate that is trustworthy right now (pure, single thread).
 *
 * - The gravity sensor is used while its events are fresh (newer than [staleMillis]).
 * - When it goes quiet (or does not exist), a low-pass filtered accelerometer takes over.
 *   The filter runs on every accelerometer sample, so it is already settled at the switch.
 * - When both are quiet there is no estimate at all: a frozen old value can never keep a
 *   streak counting.
 */
class GravityTracker(
    private val staleMillis: Long = DEFAULT_STALE_MS,
    private val alpha: Float = DEFAULT_ALPHA,
) {
    private var sensorGravity: FloatArray? = null
    private var lastGravityMs: Long? = null
    private var lowPass: FloatArray? = null
    private var lastAccelMs: Long? = null

    /** Time of the newest accelerometer or gravity sample, or null before the first one. */
    val lastSampleMs: Long?
        get() = listOfNotNull(lastGravityMs, lastAccelMs).maxOrNull()

    fun onGravity(nowMs: Long, x: Float, y: Float, z: Float) {
        sensorGravity = floatArrayOf(x, y, z)
        lastGravityMs = nowMs
    }

    fun onAccelerometer(nowMs: Long, x: Float, y: Float, z: Float) {
        val lp = lowPass
        val gapped = lastAccelMs?.let { nowMs - it >= staleMillis } ?: true
        if (lp == null || gapped) {
            // First sample or restart after a gap: do not blend with a stale estimate.
            lowPass = floatArrayOf(x, y, z)
        } else {
            lp[0] = alpha * lp[0] + (1 - alpha) * x
            lp[1] = alpha * lp[1] + (1 - alpha) * y
            lp[2] = alpha * lp[2] + (1 - alpha) * z
        }
        lastAccelMs = nowMs
    }

    fun gravitySensorFresh(nowMs: Long): Boolean = isFresh(lastGravityMs, nowMs)

    fun accelerometerFresh(nowMs: Long): Boolean = isFresh(lastAccelMs, nowMs)

    /** Current gravity estimate, or null when neither source is fresh. */
    fun current(nowMs: Long): FloatArray? = when {
        gravitySensorFresh(nowMs) -> sensorGravity?.copyOf()
        accelerometerFresh(nowMs) -> lowPass?.copyOf()
        else -> null
    }

    private fun isFresh(lastMs: Long?, nowMs: Long): Boolean =
        lastMs != null && nowMs - lastMs < staleMillis

    companion object {
        /** Long enough for ~1 Hz screen-off batching; matches the service's stall threshold. */
        const val DEFAULT_STALE_MS = 5_000L
        const val DEFAULT_ALPHA = 0.8f
    }
}
