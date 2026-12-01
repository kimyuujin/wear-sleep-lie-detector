package com.worker.sleeplie.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class ConfettiPhysicsTest {

    private val particles = ConfettiPhysics.burst(seed = 42L)

    @Test
    fun `burst is deterministic per seed`() {
        assertEquals(72, particles.size)
        assertEquals(particles, ConfettiPhysics.burst(seed = 42L))
    }

    @Test
    fun `every particle is gone by the end so the animation stops by itself`() {
        for (p in particles) {
            assertTrue(p.delay + p.life <= ConfettiPhysics.DURATION_SEC + 1e-4f)
            assertNull(ConfettiPhysics.frame(p, ConfettiPhysics.DURATION_SEC))
        }
    }

    @Test
    fun `particles spread outward from the centre then fall`() {
        val main = particles.filter { it.originX == 0f && it.originY == 0f }
        assertTrue(main.size >= 40)
        for (p in main) {
            val early = ConfettiPhysics.frame(p, p.delay + 0.3f)!!
            assertTrue(hypot(early.x, early.y) > 0.1f)
            val late = ConfettiPhysics.frame(p, p.delay + 1.5f)!!
            assertTrue("gravity pulls down", late.y > early.y)
        }
    }

    @Test
    fun `no flash - alpha is capped and colours come from the warm palette`() {
        val palette = ConfettiPhysics.PALETTE.toSet()
        assertTrue(0xFFFFFFFF !in palette)
        var t = 0f
        while (t < ConfettiPhysics.DURATION_SEC) {
            for (p in particles) {
                val f = ConfettiPhysics.frame(p, t) ?: continue
                assertTrue(f.alpha in 0f..ConfettiPhysics.MAX_ALPHA)
            }
            t += 0.05f
        }
        assertTrue(particles.all { it.colorIndex in ConfettiPhysics.PALETTE.indices })
    }
}
