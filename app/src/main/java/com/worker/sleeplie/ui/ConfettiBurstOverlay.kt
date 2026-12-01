package com.worker.sleeplie.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate

/**
 * One-shot confetti / firework burst drawn over the screen. Plays once per [burstId]
 * (about 2.8 s), then calls [onFinished] and stops requesting frames, so nothing keeps
 * running afterwards. No full-screen flash: only small warm particles on the dark UI.
 */
@Composable
fun ConfettiBurstOverlay(burstId: Long, onFinished: () -> Unit, modifier: Modifier = Modifier) {
    val particles = remember(burstId) { ConfettiPhysics.burst(seed = burstId) }
    val colors = remember { ConfettiPhysics.PALETTE.map { Color(it) } }
    var t by remember(burstId) { mutableFloatStateOf(0f) }
    val finished by rememberUpdatedState(onFinished)

    LaunchedEffect(burstId) {
        val start = withFrameNanos { it }
        while (t < ConfettiPhysics.DURATION_SEC) {
            withFrameNanos { now -> t = (now - start) / 1_000_000_000f }
        }
        finished()
    }

    // `t` is read only inside the draw block, so each frame invalidates drawing, not composition.
    Canvas(modifier.fillMaxSize()) {
        val time = t
        if (time >= ConfettiPhysics.DURATION_SEC) return@Canvas
        val radius = size.minDimension / 2f
        val cx = size.width / 2f
        val cy = size.height / 2f
        for (p in particles) {
            val f = ConfettiPhysics.frame(p, time) ?: continue
            val center = Offset(cx + f.x * radius, cy + f.y * radius)
            val s = p.size * radius
            val color = colors[p.colorIndex].copy(alpha = f.alpha)
            when (p.shape) {
                ConfettiPhysics.Shape.RIBBON -> rotate(f.rotationDeg, pivot = center) {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(center.x - s, center.y - s * 0.45f),
                        size = Size(s * 2f, s * 0.9f),
                        cornerRadius = CornerRadius(s * 0.3f),
                    )
                }
                ConfettiPhysics.Shape.SPARK -> drawCircle(color = color, radius = s * 0.6f, center = center)
            }
        }
    }
}
