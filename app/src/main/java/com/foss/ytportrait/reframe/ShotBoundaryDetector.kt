package com.foss.ytportrait.reframe

import kotlin.math.abs

data class FrameAnalysisResult(
    val isShotCut: Boolean,
    val suggestedCenterX: Float,
    val motionEnergy: Float,
)

/**
 * Lightweight 160x90 shot-boundary and motion center-of-mass detector.
 * Runs in < 1 ms on a single background thread so low-end devices stay responsive.
 */
class ShotBoundaryDetector(
    private val width: Int = 160,
    private val height: Int = 90,
    private val madCutThreshold: Float = 0.20f,
    private val histCutThreshold: Float = 0.42f,
    private val minCutIntervalMs: Long = 400L,
) {
    private var prevLuma = FloatArray(width * height)
    private var prevHist = FloatArray(HIST_BINS)
    private val currLuma = FloatArray(width * height)
    private val currHist = FloatArray(HIST_BINS)
    private var hasPrev = false
    private var lastCutTimeMs = 0L

    fun analyzeRgba(rgbaBytes: ByteArray, timestampMs: Long = System.currentTimeMillis()): FrameAnalysisResult {
        val pixelCount = width * height
        if (rgbaBytes.size < pixelCount * 4) {
            return FrameAnalysisResult(isShotCut = false, suggestedCenterX = 0.5f, motionEnergy = 0f)
        }

        currHist.fill(0f)
        for (i in 0 until pixelCount) {
            val offset = i * 4
            val r = rgbaBytes[offset].toInt() and 0xFF
            val g = rgbaBytes[offset + 1].toInt() and 0xFF
            val b = rgbaBytes[offset + 2].toInt() and 0xFF
            val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            currLuma[i] = luma
            val bin = (luma * (HIST_BINS - 1)).toInt().coerceIn(0, HIST_BINS - 1)
            currHist[bin] += 1f
        }

        for (b in 0 until HIST_BINS) {
            currHist[b] /= pixelCount.toFloat()
        }

        if (!hasPrev) {
            currLuma.copyInto(prevLuma)
            currHist.copyInto(prevHist)
            hasPrev = true
            return FrameAnalysisResult(isShotCut = false, suggestedCenterX = 0.5f, motionEnergy = 0f)
        }

        var sumDiff = 0f
        var weightedX = 0f
        var motionWeightSum = 0f

        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val idx = rowOffset + x
                val diff = abs(currLuma[idx] - prevLuma[idx])
                sumDiff += diff
                if (diff > 0.08f) {
                    val normX = x.toFloat() / (width - 1).toFloat()
                    weightedX += normX * diff
                    motionWeightSum += diff
                }
            }
        }

        val mad = sumDiff / pixelCount.toFloat()
        var histDiff = 0f
        for (b in 0 until HIST_BINS) {
            histDiff += abs(currHist[b] - prevHist[b])
        }

        val isCut = (mad > madCutThreshold || histDiff > histCutThreshold) &&
            (timestampMs - lastCutTimeMs >= minCutIntervalMs)

        if (isCut) {
            lastCutTimeMs = timestampMs
        }

        currLuma.copyInto(prevLuma)
        currHist.copyInto(prevHist)

        val motionCenterX = if (motionWeightSum > 0.5f) {
            (weightedX / motionWeightSum).coerceIn(0.15f, 0.85f)
        } else {
            0.5f
        }

        return FrameAnalysisResult(
            isShotCut = isCut,
            suggestedCenterX = motionCenterX,
            motionEnergy = mad,
        )
    }

    fun reset() {
        hasPrev = false
        lastCutTimeMs = 0L
    }

    companion object {
        private const val HIST_BINS = 16
    }
}
