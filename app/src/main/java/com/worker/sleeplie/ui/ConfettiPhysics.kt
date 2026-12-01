package com.worker.sleeplie.ui

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure particle model for the reward burst (no Android types, unit-tested).
 *
 * Units: positions are in "screen radius" units with the origin at the screen centre and
 * +y pointing down, time in seconds. Each particle flies out radially with exponential drag,
 * falls with gravity and fades out; every particle is gone by [DURATION_SEC], so the
 * animation always ends on its own.
 */
object ConfettiPhysics {
    const val DURATION_SEC = 2.8f
    const val MAX_ALPHA = 0.9f
    private const val GRAVITY = 1.3f
    private const val DRAG = 2.2f
    private const val FADE_IN_SEC = 0.08f
    private const val FADE_OUT_SEC = 0.7f

    /** Warm, low-glare palette (ARGB): gold, coral, mint, lavender. No white. */
    val PALETTE: LongArray = longArrayOf(
        0xFFF2C14E, // gold
        0xFFFF8A73, // coral
        0xFF7FD8BE, // mint
        0xFFB9A5E6, // lavender
    )

    enum class Shape { RIBBON, SPARK }

    data class Particle(
        val delay: Float,
        val originX: Float,
        val originY: Float,
        val vx: Float,
        val vy: Float,
        val life: Float,
        val size: Float,
        val spinDegPerSec: Float,
        val colorIndex: Int,
        val shape: Shape,
    )

    data class Frame(val x: Float, val y: Float, val alpha: Float, val rotationDeg: Float)

    /**
     * A main burst from the centre plus a smaller, slightly delayed secondary burst
     * off-centre, like a firework. Deterministic for a given [seed].
     */
    fun burst(seed: Long, count: Int = 72): List<Particle> {
        val rnd = Random(seed)
        val mainCount = (count * 0.7f).toInt()
        val list = ArrayList<Particle>(count)
        repeat(count) { i ->
            val main = i < mainCount
            val delay = if (main) rnd.nextFloat() * 0.06f else 0.35f + rnd.nextFloat() * 0.1f
            val ox = if (main) 0f else -0.15f + 0.3f * (if (i % 2 == 0) 1f else 0f)
            val oy = if (main) 0f else -0.2f
            val angle = rnd.nextFloat() * 2f * PI.toFloat()
            val speed = if (main) 1.3f + rnd.nextFloat() * 1.0f else 0.8f + rnd.nextFloat() * 0.6f
            val life = min(1.6f + rnd.nextFloat() * 0.8f, DURATION_SEC - delay)
            list += Particle(
                delay = delay,
                originX = ox,
                originY = oy,
                vx = cos(angle) * speed,
                vy = sin(angle) * speed - 0.35f, // slight upward kick before gravity wins
                life = life,
                size = 0.025f + rnd.nextFloat() * 0.03f,
                spinDegPerSec = (rnd.nextFloat() - 0.5f) * 720f,
                colorIndex = rnd.nextInt(PALETTE.size),
                shape = if (rnd.nextFloat() < 0.65f) Shape.RIBBON else Shape.SPARK,
            )
        }
        return list
    }

    /** Particle state at time [t] seconds after the burst, or null when not visible. */
    fun frame(p: Particle, t: Float): Frame? {
        val tau = t - p.delay
        if (tau < 0f || tau >= p.life) return null
        val travel = (1f - exp(-DRAG * tau)) / DRAG
        val x = p.originX + p.vx * travel
        val y = p.originY + p.vy * travel + 0.5f * GRAVITY * tau * tau
        val fadeIn = (tau / FADE_IN_SEC).coerceAtMost(1f)
        val fadeOut = ((p.life - tau) / FADE_OUT_SEC).coerceAtMost(1f)
        val alpha = MAX_ALPHA * fadeIn * fadeOut
        if (alpha <= 0f) return null
        return Frame(x, y, alpha, p.spinDegPerSec * tau)
    }
}
