package com.foss.ytportrait.reframe

import kotlin.math.PI
import kotlin.math.abs

/**
 * Causal One Euro Filter for smooth, low-latency 60 FPS camera interpolation
 * from low-frequency (1–10 FPS) ML or motion target updates.
 */
class OneEuroFilter(
    private val minCutoff: Float = 1.0f,
    private val beta: Float = 0.05f,
    private val dCutoff: Float = 1.0f,
    private val deadzone: Float = 0.02f,
    initialValue: Float = 0.5f,
) {
    private var xPrev: Float = initialValue
    private var dxPrev: Float = 0f
    private var lastTarget: Float = initialValue
    private var lastUpdateNs: Long = 0L

    fun setTarget(target: Float) {
        if (abs(target - lastTarget) >= deadzone) {
            lastTarget = target
        }
    }

    fun reset(value: Float) {
        xPrev = value
        lastTarget = value
        dxPrev = 0f
        lastUpdateNs = System.nanoTime()
    }

    fun step(nowNs: Long = System.nanoTime()): Float {
        if (lastUpdateNs == 0L) {
            lastUpdateNs = nowNs
            return xPrev
        }
        val dt = ((nowNs - lastUpdateNs) / 1_000_000_000.0f).coerceIn(1e-4f, 0.25f)
        lastUpdateNs = nowNs

        val dx = (lastTarget - xPrev) / dt
        val alphaD = smoothingFactor(dt, dCutoff)
        val dxHat = exponentialSmoothing(alphaD, dx, dxPrev)
        dxPrev = dxHat

        val cutoff = minCutoff + beta * abs(dxHat)
        val alpha = smoothingFactor(dt, cutoff)
        val xHat = exponentialSmoothing(alpha, lastTarget, xPrev)
        xPrev = xHat
        return xHat
    }

    private fun smoothingFactor(dt: Float, cutoff: Float): Float {
        val r = 2f * PI.toFloat() * cutoff * dt
        return r / (r + 1f)
    }

    private fun exponentialSmoothing(alpha: Float, x: Float, xPrev: Float): Float {
        return alpha * x + (1f - alpha) * xPrev
    }
}
