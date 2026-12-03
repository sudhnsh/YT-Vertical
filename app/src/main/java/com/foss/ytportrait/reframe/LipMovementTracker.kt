package com.foss.ytportrait.reframe

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight, model-free lip-movement detector (Option B).
 * Measures temporal luma change inside each face's mouth ROI (centered on BlazeFace's
 * mouth keypoint), compensated for rigid face translation and upper-face/cheek motion.
 */
class LipMovementTracker(
    private val width: Int = 480,
    private val height: Int = 270,
    private val speakingThreshold: Float = 0.018f,
) {
    private data class TrackedFace(
        var centerX: Float,
        var centerY: Float,
        var smoothedScore: Float,
    )

    private val prevLuma = FloatArray(width * height)
    private val currLuma = FloatArray(width * height)
    private var hasPrev = false
    private val trackedFaces = mutableListOf<TrackedFace>()

    fun evaluate(
        rgbaBytes: ByteArray,
        faces: List<DetectedFaceBox>,
        isShotCut: Boolean,
    ): List<DetectedFaceBox> {
        val pixelCount = width * height
        if (rgbaBytes.size < pixelCount * 4) return faces

        // OpenGL glReadPixels is bottom-to-top; store currLuma top-to-bottom to match face boxes.
        for (y in 0 until height) {
            val srcY = height - 1 - y
            val srcRowOffset = srcY * width * 4
            val dstRowOffset = y * width
            for (x in 0 until width) {
                val p = srcRowOffset + x * 4
                val r = rgbaBytes[p].toInt() and 0xFF
                val g = rgbaBytes[p + 1].toInt() and 0xFF
                val b = rgbaBytes[p + 2].toInt() and 0xFF
                currLuma[dstRowOffset + x] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            }
        }

        if (isShotCut || !hasPrev) {
            currLuma.copyInto(prevLuma)
            hasPrev = true
            trackedFaces.clear()
            faces.forEach { f -> trackedFaces.add(TrackedFace(f.centerX, f.centerY, 0f)) }
            return faces
        }

        val nextTracked = mutableListOf<TrackedFace>()
        val updatedFaces = faces.map { face ->
            val prevMatch = findNearestTracked(face.centerX, face.centerY)
            val dxPx = if (prevMatch != null) {
                ((face.centerX - prevMatch.centerX) * width).roundToInt()
            } else {
                0
            }
            val dyPx = if (prevMatch != null) {
                ((face.centerY - prevMatch.centerY) * height).roundToInt()
            } else {
                0
            }

            val mouth = face.mouthBox
            val rawLipEnergy = if (mouth != null) {
                val mouthDiff = meanShiftedLumaDiff(
                    left = mouth.left,
                    top = mouth.top,
                    right = mouth.right,
                    bottom = mouth.bottom,
                    dxPx = dxPx,
                    dyPx = dyPx,
                )
                // Upper-face / cheek reference box to cancel rigid head turns & lighting flicker
                val faceW = face.right - face.left
                val faceH = face.bottom - face.top
                val cheekDiff = meanShiftedLumaDiff(
                    left = face.left + faceW * 0.22f,
                    top = face.top + faceH * 0.25f,
                    right = face.right - faceW * 0.22f,
                    bottom = face.top + faceH * 0.54f,
                    dxPx = dxPx,
                    dyPx = dyPx,
                )
                (mouthDiff - cheekDiff * 0.85f).coerceAtLeast(0f)
            } else {
                0f
            }

            val prevScore = prevMatch?.smoothedScore ?: 0f
            val smoothed = (0.45f * rawLipEnergy + 0.55f * prevScore).coerceIn(0f, 1f)
            nextTracked.add(TrackedFace(face.centerX, face.centerY, smoothed))

            face.copy(
                lipScore = smoothed,
                isSpeaking = smoothed >= speakingThreshold,
            )
        }

        trackedFaces.clear()
        trackedFaces.addAll(nextTracked)
        currLuma.copyInto(prevLuma)
        return updatedFaces
    }

    fun reset() {
        hasPrev = false
        trackedFaces.clear()
    }

    private fun findNearestTracked(cx: Float, cy: Float): TrackedFace? {
        var best: TrackedFace? = null
        var bestDist = 0.16f
        for (t in trackedFaces) {
            val d = abs(t.centerX - cx) + abs(t.centerY - cy)
            if (d < bestDist) {
                bestDist = d
                best = t
            }
        }
        return best
    }

    private fun meanShiftedLumaDiff(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        dxPx: Int,
        dyPx: Int,
    ): Float {
        val x0 = (left * width).toInt().coerceIn(0, width - 1)
        val x1 = (right * width).toInt().coerceIn(x0 + 1, width)
        val y0 = (top * height).toInt().coerceIn(0, height - 1)
        val y1 = (bottom * height).toInt().coerceIn(y0 + 1, height)

        var sum = 0f
        var count = 0
        for (y in y0 until y1) {
            val py = (y - dyPx).coerceIn(0, height - 1)
            val currRow = y * width
            val prevRow = py * width
            for (x in x0 until x1) {
                val px = (x - dxPx).coerceIn(0, width - 1)
                sum += abs(currLuma[currRow + x] - prevLuma[prevRow + px])
                count++
            }
        }
        return if (count > 0) sum / count else 0f
    }
}
