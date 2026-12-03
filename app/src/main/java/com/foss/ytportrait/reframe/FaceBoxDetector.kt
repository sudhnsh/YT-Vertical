package com.foss.ytportrait.reframe

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector

data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = ((left + right) * 0.5f).coerceIn(0f, 1f)
    val centerY: Float get() = ((top + bottom) * 0.5f).coerceIn(0f, 1f)
}

data class DetectedFaceBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float,
    val mouthBox: NormalizedBox? = null,
    val lipScore: Float = 0f,
    val isSpeaking: Boolean = false,
) {
    val centerX: Float get() = ((left + right) * 0.5f).coerceIn(0f, 1f)
    val centerY: Float get() = ((top + bottom) * 0.5f).coerceIn(0f, 1f)
    val area: Float get() = (right - left).coerceAtLeast(0f) * (bottom - top).coerceAtLeast(0f)
}

/**
 * Offline MediaPipe BlazeFace detector operating on flipped RGBA FBO readbacks.
 * Returns normalized [0..1] top-left-origin face boxes and mouth ROI boxes.
 */
class FaceBoxDetector(
    private val context: Context,
    private val width: Int = 480,
    private val height: Int = 270,
    private val minConfidence: Float = 0.45f,
) {
    private val argbPixels = IntArray(width * height)
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val detectorLock = Any()
    private var faceDetector: FaceDetector? = null
    private var initAttempted = false
    private var closed = false

    fun detectRgba(rgbaBytes: ByteArray): List<DetectedFaceBox> = synchronized(detectorLock) {
        if (closed || rgbaBytes.size < width * height * 4) return emptyList()
        val detector = getOrInitDetector() ?: return emptyList()

        // OpenGL glReadPixels is bottom-to-top; flip vertically into top-to-bottom ARGB_8888.
        for (y in 0 until height) {
            val srcY = height - 1 - y
            val srcRowOffset = srcY * width * 4
            val dstRowOffset = y * width
            for (x in 0 until width) {
                val p = srcRowOffset + x * 4
                val r = rgbaBytes[p].toInt() and 0xFF
                val g = rgbaBytes[p + 1].toInt() and 0xFF
                val b = rgbaBytes[p + 2].toInt() and 0xFF
                argbPixels[dstRowOffset + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bitmap.setPixels(argbPixels, 0, width, 0, 0, width, height)

        val mpImage = BitmapImageBuilder(bitmap).build()
        val result = try {
            detector.detect(mpImage)
        } catch (t: Throwable) {
            Log.w(TAG, "Face detection failed on frame", t)
            return emptyList()
        }

        val w = width.toFloat()
        val h = height.toFloat()
        return result.detections()
            .mapNotNull { detection ->
                val box = detection.boundingBox()
                val score = detection.categories().firstOrNull()?.score() ?: 0.5f
                if (score < minConfidence) return@mapNotNull null

                val l = (box.left / w).coerceIn(0f, 1f)
                val t = (box.top / h).coerceIn(0f, 1f)
                val r = (box.right / w).coerceIn(0f, 1f)
                val b = (box.bottom / h).coerceIn(0f, 1f)
                if (r <= l || b <= t) return@mapNotNull null

                val faceW = r - l
                val faceH = b - t

                // BlazeFace keypoint index 3 is mouth center (normalized [0..1] in image space)
                val keypoints = detection.keypoints().orElse(null)
                val mouthKp = keypoints?.getOrNull(BLAZEFACE_MOUTH_KEYPOINT_INDEX)
                val mx = if (mouthKp != null && mouthKp.x() in l..r && mouthKp.y() in t..b) {
                    mouthKp.x()
                } else {
                    (l + r) * 0.5f
                }
                val my = if (mouthKp != null && mouthKp.x() in l..r && mouthKp.y() in t..b) {
                    mouthKp.y()
                } else {
                    t + faceH * 0.76f
                }

                val mouthW = (faceW * 0.38f).coerceAtLeast(0.015f)
                val mouthH = (faceH * 0.22f).coerceAtLeast(0.012f)
                val ml = (mx - mouthW * 0.5f).coerceIn(l, r)
                val mr = (mx + mouthW * 0.5f).coerceIn(ml + 0.004f, r)
                val mt = (my - mouthH * 0.5f).coerceIn(t, b)
                val mb = (my + mouthH * 0.5f).coerceIn(mt + 0.004f, b)

                DetectedFaceBox(
                    left = l,
                    top = t,
                    right = r,
                    bottom = b,
                    confidence = score,
                    mouthBox = NormalizedBox(left = ml, top = mt, right = mr, bottom = mb),
                )
            }
            .sortedByDescending { it.area * (0.5f + it.confidence) }
    }

    private fun getOrInitDetector(): FaceDetector? {
        if (initAttempted) return faceDetector
        initAttempted = true
        faceDetector = runCatching {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .build()
            val options = FaceDetector.FaceDetectorOptions.builder()
                .setBaseOptions(baseOptions)
                .setMinDetectionConfidence(minConfidence)
                .setRunningMode(RunningMode.IMAGE)
                .build()
            FaceDetector.createFromOptions(context, options)
        }.onFailure {
            Log.e(TAG, "Failed to initialize MediaPipe FaceDetector", it)
        }.getOrNull()
        return faceDetector
    }

    fun close() = synchronized(detectorLock) {
        closed = true
        faceDetector?.close()
        faceDetector = null
    }

    companion object {
        private const val TAG = "FaceBoxDetector"
        private const val MODEL_ASSET = "blaze_face_short_range.tflite"
        private const val BLAZEFACE_MOUTH_KEYPOINT_INDEX = 3
    }
}
