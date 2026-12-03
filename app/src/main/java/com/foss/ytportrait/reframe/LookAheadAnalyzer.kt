package com.foss.ytportrait.reframe

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offscreen 160x90 EGL14 pbuffer analyzer that decodes the look-ahead stream
 * at 1–10 FPS and feeds [ReframeTimeline] ~1.5–2 seconds ahead of main playback.
 */
class LookAheadAnalyzer(
    private val timeline: ReframeTimeline,
    private val onSurfaceReady: (Surface) -> Unit,
) {
    @Volatile var targetFps: Int = 10
    @Volatile var currentPositionMs: Long = 0L

    private val released = AtomicBoolean(false)
    private val glThread = HandlerThread("LookAheadGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTextureId = 0
    private var program = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val readBuffer = ByteBuffer.allocateDirect(SAMPLE_W * SAMPLE_H * 4)
        .order(ByteOrder.nativeOrder())
    private val rgbaScratch = ByteArray(SAMPLE_W * SAMPLE_H * 4)
    private val detector = ShotBoundaryDetector(SAMPLE_W, SAMPLE_H)
    private var lastSampleNs = 0L

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    init {
        glHandler.post { initGl() }
    }

    fun resetDetector() {
        glHandler.post { detector.reset() }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        glHandler.post {
            surface?.release()
            surfaceTexture?.release()
            if (oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            glThread.quitSafely()
        }
    }

    private fun initGl() {
        if (released.get()) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return

        val configAttrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttrs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] == 0
        ) return
        val config = configs[0] ?: return

        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        val pbufferAttrs = intArrayOf(
            EGL14.EGL_WIDTH, SAMPLE_W,
            EGL14.EGL_HEIGHT, SAMPLE_H,
            EGL14.EGL_NONE,
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufferAttrs, 0)
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(SAMPLE_W, SAMPLE_H)
        st.setOnFrameAvailableListener({ onFrame(it) }, glHandler)
        surfaceTexture = st
        val surf = Surface(st)
        surface = surf
        onSurfaceReady(surf)
    }

    private fun onFrame(st: SurfaceTexture) {
        if (released.get()) return
        st.updateTexImage()

        val nowNs = System.nanoTime()
        val minIntervalNs = 1_000_000_000L / targetFps.coerceIn(1, 15)
        if (nowNs - lastSampleNs < minIntervalNs) return
        lastSampleNs = nowNs

        st.getTransformMatrix(stMatrix)
        GLES20.glViewport(0, 0, SAMPLE_W, SAMPLE_H)
        GLES20.glUseProgram(program)

        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        quadVertices.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(posLoc)
        quadVertices.position(2)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(texLoc)

        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(program, "uStMatrix"),
            1,
            false,
            stMatrix,
            0,
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        readBuffer.position(0)
        GLES20.glReadPixels(0, 0, SAMPLE_W, SAMPLE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer)
        readBuffer.position(0)
        readBuffer.get(rgbaScratch)

        val posMs = currentPositionMs
        val result = detector.analyzeRgba(rgbaScratch, posMs)
        timeline.record(posMs, result)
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

    companion object {
        private const val SAMPLE_W = 160
        private const val SAMPLE_H = 90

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
            varying vec2 vTexUv;
            void main() {
                gl_Position = aPosition;
                vTexUv = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexUv;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexUv);
            }
        """
    }
}
