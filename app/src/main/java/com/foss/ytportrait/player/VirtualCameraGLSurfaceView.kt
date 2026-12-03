package com.foss.ytportrait.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.foss.ytportrait.FramingMode
import com.foss.ytportrait.reframe.AnchorStabilizer
import com.foss.ytportrait.reframe.DetectedFaceBox
import com.foss.ytportrait.reframe.FaceBoxDetector
import com.foss.ytportrait.reframe.LipMovementTracker
import com.foss.ytportrait.reframe.NormalizedBox
import com.foss.ytportrait.reframe.OneEuroFilter
import com.foss.ytportrait.reframe.ReframeTimeline
import com.foss.ytportrait.reframe.ShotBoundaryDetector
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class VirtualCameraGLSurfaceView(
    context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onCutDetected: (() -> Unit)? = null,
    private val onAnchorChanged: ((Int, Float) -> Unit)? = null,
    private val onFacesUpdated: ((List<DetectedFaceBox>) -> Unit)? = null,
) : GLSurfaceView(context) {

    private val renderer: VirtualCameraRenderer

    init {
        setEGLContextClientVersion(2)
        renderer = VirtualCameraRenderer(
            context = context.applicationContext,
            requestRender = { requestRender() },
            onSurfaceReady = onSurfaceReady,
            onCutDetected = onCutDetected,
            onAnchorChanged = onAnchorChanged,
            onFacesUpdated = onFacesUpdated,
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setFramingMode(mode: FramingMode) {
        renderer.framingMode = mode
    }

    fun setTargetMlFps(fps: Int) {
        renderer.targetMlFps = fps.coerceIn(1, 15)
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            renderer.videoAspect = width.toFloat() / height.toFloat()
        }
    }

    fun setManualOverride(enabled: Boolean, centerX: Float = 0.5f, zoom: Float = 1.0f) {
        renderer.manualOverride = enabled
        renderer.manualCenterX = centerX.coerceIn(0f, 1f)
        renderer.manualZoom = zoom.coerceIn(1f, 3f)
    }

    fun resetAutoCamera() {
        renderer.manualOverride = false
        renderer.manualZoom = 1.0f
        renderer.resetFilters()
    }

    fun setReframeTimeline(timeline: ReframeTimeline?) {
        renderer.reframeTimeline = timeline
    }

    fun setPlaybackPositionMs(positionMs: Long) {
        renderer.playbackPositionMs = positionMs
    }

    fun setAnchorThreshold(thresholdFraction: Float) {
        renderer.setAnchorThreshold(thresholdFraction)
    }

    fun release() {
        renderer.release()
    }
}

private class VirtualCameraRenderer(
    context: Context,
    private val requestRender: () -> Unit,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onCutDetected: (() -> Unit)?,
    private val onAnchorChanged: ((Int, Float) -> Unit)?,
    private val onFacesUpdated: ((List<DetectedFaceBox>) -> Unit)?,
) : GLSurfaceView.Renderer {

    @Volatile var framingMode: FramingMode = FramingMode.SMART_PORTRAIT
    @Volatile var targetMlFps: Int = 10
    @Volatile var videoAspect: Float = 16f / 9f
    @Volatile var manualOverride: Boolean = false
    @Volatile var manualCenterX: Float = 0.5f
    @Volatile var manualZoom: Float = 1.0f
    @Volatile var reframeTimeline: ReframeTimeline? = null
    @Volatile var playbackPositionMs: Long = 0L
    private var lastHandledCutMs: Long = -1L

    private var viewWidth: Int = 1080
    private var viewHeight: Int = 1920

    private val mainHandler = Handler(Looper.getMainLooper())
    private val centerXFilter = OneEuroFilter(minCutoff = 1.1f, beta = 0.08f, deadzone = 0.01f)
    private val anchorStabilizer = AnchorStabilizer()
    private val shotDetector = ShotBoundaryDetector(SAMPLE_W, SAMPLE_H)
    private val faceDetector = FaceBoxDetector(context, SAMPLE_W, SAMPLE_H)
    private val lipTracker = LipMovementTracker(SAMPLE_W, SAMPLE_H)
    private var lastReportedAnchorIndex = anchorStabilizer.currentAnchorIndex
    private var lastSpeakerCenterX = 0.5f
    private var lastSpeakerTimeMs = 0L
    @Volatile private var lastDetectedVideoFaces: List<DetectedFaceBox> = emptyList()
    private var lastReportedScreenFaces: List<DetectedFaceBox> = emptyList()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val analysisDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val analysisScope = CoroutineScope(SupervisorJob() + analysisDispatcher)
    private val isAnalyzing = AtomicBoolean(false)
    private var lastSampleTimeNs = 0L

    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null
    private val frameAvailable = AtomicBoolean(false)
    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    // Offscreen 160x90 FBO for lightweight shot/motion/ML sampling
    private var fboId = 0
    private var fboTexId = 0
    private val readBuffer = ByteBuffer.allocateDirect(SAMPLE_W * SAMPLE_H * 4)
        .order(ByteOrder.nativeOrder())
    private val rgbaScratch = ByteArray(SAMPLE_W * SAMPLE_H * 4)

    // Shader programs
    private var screenProgram = 0
    private var fboProgram = 0

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    fun setAnchorThreshold(thresholdFraction: Float) {
        anchorStabilizer.changeThreshold = thresholdFraction.coerceIn(0f, 0.45f)
    }

    fun resetFilters() {
        lastHandledCutMs = -1L
        lastSpeakerTimeMs = 0L
        anchorStabilizer.reset(0.5f)
        centerXFilter.reset(anchorStabilizer.currentAnchorX)
        shotDetector.reset()
        lipTracker.reset()
        notifyAnchorIfChanged()
    }

    private fun notifyAnchorIfChanged() {
        val idx = anchorStabilizer.currentAnchorIndex
        if (idx != lastReportedAnchorIndex) {
            lastReportedAnchorIndex = idx
            val anchorX = anchorStabilizer.currentAnchorX
            onAnchorChanged?.let { cb -> mainHandler.post { cb(idx, anchorX) } }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        screenProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_SCREEN)
        fboProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_FBO)
        setupSampleFbo()

        val st = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener {
                frameAvailable.set(true)
                requestRender()
            }
        }
        surfaceTexture = st
        val surf = Surface(st)
        videoSurface = surf
        mainHandler.post { onSurfaceReady(surf) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        var gotNewFrame = false
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            gotNewFrame = true
        }

        val nowNs = System.nanoTime()

        // Prefer 1.5s look-ahead timeline decisions when available; fall back to causal FBO analysis
        var usedLookAhead = false
        if (framingMode == FramingMode.SMART_PORTRAIT && !manualOverride) {
            val decision = reframeTimeline?.getDecisionFor(playbackPositionMs)
            if (decision != null) {
                usedLookAhead = true
                if (decision.isShotCut && decision.cutTimestampMs != lastHandledCutMs) {
                    lastHandledCutMs = decision.cutTimestampMs
                    val snappedX = anchorStabilizer.update(decision.suggestedCenterX, isShotCut = true)
                    centerXFilter.reset(snappedX)
                    notifyAnchorIfChanged()
                    onCutDetected?.let { cb -> mainHandler.post(cb) }
                } else {
                    val stabilizedX = anchorStabilizer.update(decision.suggestedCenterX, isShotCut = false)
                    centerXFilter.setTarget(stabilizedX)
                    notifyAnchorIfChanged()
                }
            }
        }

        // Throttled 1-10 FPS frame sampling for ShotBoundaryDetector + MediaPipe FaceDetector
        if (!usedLookAhead && gotNewFrame) {
            val minIntervalNs = 1_000_000_000L / targetMlFps.coerceAtLeast(1)
            if (nowNs - lastSampleTimeNs >= minIntervalNs && isAnalyzing.compareAndSet(false, true)) {
                lastSampleTimeNs = nowNs
                sampleFrameToFboAndAnalyze()
            }
        }

        // Render 60 FPS Virtual Camera viewport
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(screenProgram)
        bindQuad(screenProgram)

        val uStMatrixLoc = GLES20.glGetUniformLocation(screenProgram, "uStMatrix")
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(screenProgram, "uTexture"), 0)

        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val uModeLoc = GLES20.glGetUniformLocation(screenProgram, "uMode")
        val uCropRectLoc = GLES20.glGetUniformLocation(screenProgram, "uCropRect")
        val uFitRatioLoc = GLES20.glGetUniformLocation(screenProgram, "uFitRatio")

        val screenFaces: List<DetectedFaceBox>
        if (framingMode == FramingMode.SMART_PORTRAIT) {
            GLES20.glUniform1i(uModeLoc, 0)
            val zoom = if (manualOverride) manualZoom else 1.0f
            val cropW = ((viewAspect / videoAspect) / zoom).coerceIn(0.10f, 1.0f)
            val cropH = (1.0f / zoom).coerceIn(0.20f, 1.0f)
            val rawCenterX = if (manualOverride) manualCenterX else centerXFilter.step(nowNs)
            val halfW = cropW * 0.5f
            val clampedCenterX = rawCenterX.coerceIn(halfW, 1.0f - halfW)
            val minU = clampedCenterX - halfW
            val minV = 0.5f - cropH * 0.5f
            GLES20.glUniform4f(uCropRectLoc, minU, minV, cropW, cropH)
            GLES20.glUniform1f(uFitRatioLoc, 1.0f)

            screenFaces = lastDetectedVideoFaces.mapNotNull { face ->
                val l = (face.left - minU) / cropW
                val r = (face.right - minU) / cropW
                val t = (face.top - minV) / cropH
                val b = (face.bottom - minV) / cropH
                if (r <= 0f || l >= 1f || b <= 0f || t >= 1f) null
                else {
                    val mappedMouth = face.mouthBox?.let { m ->
                        NormalizedBox(
                            left = (m.left - minU) / cropW,
                            top = (m.top - minV) / cropH,
                            right = (m.right - minU) / cropW,
                            bottom = (m.bottom - minV) / cropH,
                        )
                    }
                    DetectedFaceBox(
                        left = l,
                        top = t,
                        right = r,
                        bottom = b,
                        confidence = face.confidence,
                        mouthBox = mappedMouth,
                        lipScore = face.lipScore,
                        isSpeaking = face.isSpeaking,
                    )
                }
            }
        } else {
            GLES20.glUniform1i(uModeLoc, 1)
            val fitHeightRatio = (viewAspect / videoAspect).coerceIn(0.15f, 1.0f)
            GLES20.glUniform4f(uCropRectLoc, 0f, 0f, 1f, 1f)
            GLES20.glUniform1f(uFitRatioLoc, fitHeightRatio)

            val minY = 0.5f - fitHeightRatio * 0.5f
            screenFaces = lastDetectedVideoFaces.map { face ->
                val mappedMouth = face.mouthBox?.let { m ->
                    NormalizedBox(
                        left = m.left,
                        top = minY + m.top * fitHeightRatio,
                        right = m.right,
                        bottom = minY + m.bottom * fitHeightRatio,
                    )
                }
                DetectedFaceBox(
                    left = face.left,
                    top = minY + face.top * fitHeightRatio,
                    right = face.right,
                    bottom = minY + face.bottom * fitHeightRatio,
                    confidence = face.confidence,
                    mouthBox = mappedMouth,
                    lipScore = face.lipScore,
                    isSpeaking = face.isSpeaking,
                )
            }
        }

        if (screenFaces != lastReportedScreenFaces) {
            lastReportedScreenFaces = screenFaces
            onFacesUpdated?.let { cb -> mainHandler.post { cb(screenFaces) } }
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun sampleFrameToFboAndAnalyze() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glViewport(0, 0, SAMPLE_W, SAMPLE_H)
        GLES20.glUseProgram(fboProgram)
        bindQuad(fboProgram)

        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(fboProgram, "uStMatrix"),
            1,
            false,
            stMatrix,
            0,
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(fboProgram, "uTexture"), 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        readBuffer.position(0)
        GLES20.glReadPixels(0, 0, SAMPLE_W, SAMPLE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer)
        readBuffer.position(0)
        readBuffer.get(rgbaScratch)

        analysisScope.launch {
            try {
                val nowMs = System.currentTimeMillis()
                val result = shotDetector.analyzeRgba(rgbaScratch, nowMs)
                val rawFaces = faceDetector.detectRgba(rgbaScratch)
                val faces = lipTracker.evaluate(rgbaScratch, rawFaces, result.isShotCut)
                lastDetectedVideoFaces = faces

                if (framingMode == FramingMode.SMART_PORTRAIT && !manualOverride) {
                    val activeSpeaker = faces.filter { it.isSpeaking }.maxByOrNull { it.lipScore }
                    val targetFace = when {
                        activeSpeaker != null -> {
                            lastSpeakerCenterX = activeSpeaker.centerX
                            lastSpeakerTimeMs = nowMs
                            activeSpeaker
                        }
                        nowMs - lastSpeakerTimeMs < SPEAKER_HOLD_MS && faces.isNotEmpty() -> {
                            faces.minByOrNull { abs(it.centerX - lastSpeakerCenterX) }
                        }
                        else -> faces.firstOrNull()
                    }
                    val candidateX = targetFace?.centerX ?: result.suggestedCenterX
                    if (result.isShotCut) {
                        lastSpeakerTimeMs = 0L
                        val snappedX = anchorStabilizer.update(candidateX, isShotCut = true)
                        centerXFilter.reset(snappedX)
                        notifyAnchorIfChanged()
                        onCutDetected?.let { cb -> mainHandler.post(cb) }
                    } else if (targetFace != null || result.motionEnergy > 0.015f) {
                        val stabilizedX = anchorStabilizer.update(candidateX, isShotCut = false)
                        centerXFilter.setTarget(stabilizedX)
                        notifyAnchorIfChanged()
                    }
                }
            } finally {
                isAnalyzing.set(false)
            }
        }
    }

    private fun setupSampleFbo() {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glGenTextures(1, texs, 0)
        fboId = fbos[0]
        fboTexId = texs[0]

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            SAMPLE_W,
            SAMPLE_H,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            fboTexId,
            0,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun bindQuad(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        quadVertices.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(posLoc)
        quadVertices.position(2)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(texLoc)
    }

    private fun buildProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
        return GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
        }
    }

    fun release() {
        analysisScope.cancel()
        faceDetector.close()
        videoSurface?.release()
        surfaceTexture?.release()
    }

    companion object {
        private const val SAMPLE_W = 480
        private const val SAMPLE_H = 270
        private const val SPEAKER_HOLD_MS = 1_200L

        private val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uStMatrix;
            varying vec2 vScreenUv;
            varying vec2 vRawUv;
            void main() {
                gl_Position = aPosition;
                vScreenUv = aTexCoord;
                vRawUv = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER_FBO = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vRawUv;
            void main() {
                gl_FragColor = texture2D(uTexture, vRawUv);
            }
        """

        private const val FRAGMENT_SHADER_SCREEN = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform mat4 uStMatrix;
            uniform int uMode;
            uniform vec4 uCropRect;
            uniform float uFitRatio;
            varying vec2 vScreenUv;
            void main() {
                if (uMode == 0) {
                    vec2 croppedUv = vec2(
                        uCropRect.x + vScreenUv.x * uCropRect.z,
                        uCropRect.y + vScreenUv.y * uCropRect.w
                    );
                    vec2 texUv = (uStMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
                    gl_FragColor = texture2D(uTexture, texUv);
                } else {
                    float minY = 0.5 - uFitRatio * 0.5;
                    float maxY = 0.5 + uFitRatio * 0.5;
                    if (vScreenUv.y >= minY && vScreenUv.y <= maxY) {
                        vec2 fitUv = vec2(vScreenUv.x, (vScreenUv.y - minY) / uFitRatio);
                        vec2 texUv = (uStMatrix * vec4(fitUv, 0.0, 1.0)).xy;
                        gl_FragColor = texture2D(uTexture, texUv);
                    } else {
                        vec2 bgUv = vec2(0.35 + vScreenUv.x * 0.30, vScreenUv.y);
                        vec2 texUv = (uStMatrix * vec4(bgUv, 0.0, 1.0)).xy;
                        vec4 c = texture2D(uTexture, texUv) * 0.35;
                        c.a = 1.0;
                        gl_FragColor = c;
                    }
                }
            }
        """
    }
}
