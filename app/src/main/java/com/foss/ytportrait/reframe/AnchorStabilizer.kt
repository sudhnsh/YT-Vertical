package com.foss.ytportrait.reframe

import kotlin.math.abs

/**
 * Quantizes horizontal camera targets onto fixed composition anchor points and
 * suppresses movement whenever the target shifts by less than [changeThreshold]
 * (expressed as a fraction of frame width, e.g. 0.10f = 10%).
 */
class AnchorStabilizer(
    val anchorPoints: FloatArray = DEFAULT_ANCHOR_POINTS,
    changeThreshold: Float = 0.10f,
) {
    @Volatile
    var changeThreshold: Float = changeThreshold.coerceIn(0f, 0.45f)

    @Volatile
    var currentAnchorIndex: Int = closestAnchorIndex(0.5f)
        private set

    val currentAnchorX: Float
        get() = anchorPoints[currentAnchorIndex]

    fun update(candidateX: Float, isShotCut: Boolean): Float {
        val clamped = candidateX.coerceIn(0f, 1f)
        if (changeThreshold <= 0f) {
            currentAnchorIndex = closestAnchorIndex(clamped)
            return clamped
        }

        if (isShotCut) {
            currentAnchorIndex = closestAnchorIndex(clamped)
            return currentAnchorX
        }

        if (abs(clamped - currentAnchorX) < changeThreshold) {
            return currentAnchorX
        }

        currentAnchorIndex = closestAnchorIndex(clamped)
        return currentAnchorX
    }

    fun reset(centerX: Float = 0.5f) {
        currentAnchorIndex = closestAnchorIndex(centerX.coerceIn(0f, 1f))
    }

    private fun closestAnchorIndex(x: Float): Int {
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in anchorPoints.indices) {
            val d = abs(anchorPoints[i] - x)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    companion object {
        val DEFAULT_ANCHOR_POINTS = floatArrayOf(0.18f, 0.34f, 0.50f, 0.66f, 0.82f)
    }
}
