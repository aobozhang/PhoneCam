package com.aobo.phonecam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Camera frames (SurfaceTexture) -> GLES2 (rotation, mirror, OSD) -> encoder input surface.
 * Presentation timestamps from the camera are forwarded so A/V sync keeps its CLOCK_MONOTONIC base.
 */
class GlRenderer(
    private val encoderSurface: Surface,
    private val captureW: Int,
    private val captureH: Int,
    private val outW: Int,
    private val outH: Int,
    private val rotation: Int,
    private val mirror: Boolean,
    private val sensorOrientation: Int,
) {
    private val thread = HandlerThread("gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val ready = CountDownLatch(1)
    private val stopped = CountDownLatch(1)

    @Volatile
    var cameraSurface: Surface? = null
        private set

    @Volatile
    private var running = true
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var surfaceTexture: SurfaceTexture? = null
    private var mainProgram = 0
    private var overlayProgram = 0
    private var oesTexture = 0
    private val texMatrix = FloatArray(16)
    private val positionBuffer: FloatBuffer
    private val texCoordBuffer: FloatBuffer
    private val quadBuffer: FloatBuffer
    private val quadTexBuffer: FloatBuffer
    private val overlayTextures = ArrayList<Triple<Int, FloatArray, Long>>()
    private var overlaySignature: String = ""
    private var lastOsdSecond = -1L

    private val combinedMatrix = FloatArray(16)

    init {
        positionBuffer = floatBuffer(floatArrayOf(
            -1f, -1f, 1f, -1f, 1f, 1f,
            -1f, -1f, 1f, 1f, -1f, 1f,
        ))
        texCoordBuffer = floatBuffer(floatArrayOf(
            0f, 0f, 1f, 0f, 1f, 1f,
            0f, 0f, 1f, 1f, 0f, 1f,
        ))
        quadBuffer = floatBuffer(FloatArray(12))
        quadTexBuffer = floatBuffer(floatArrayOf(
            0f, 0f, 0f, 1f, 1f, 1f,
            0f, 0f, 1f, 1f, 1f, 0f,
        ))
    }

    fun start() {
        handler.post { setup() }
        if (!ready.await(3, TimeUnit.SECONDS)) Log.e(TAG, "GL renderer not ready in time")
    }

    private fun floatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(data)
            position(0)
        }

    private fun setup() {
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw IllegalStateException("eglInitialize failed")
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw IllegalStateException("eglChooseConfig failed")
            }
            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext failed")
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface failed")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }

            mainProgram = buildProgram(MAIN_VERTEX, MAIN_FRAGMENT)
            overlayProgram = buildProgram(OVERLAY_VERTEX, OVERLAY_FRAGMENT)

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            oesTexture = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(oesTexture)
            st.setDefaultBufferSize(captureW, captureH)
            st.setOnFrameAvailableListener({ drawFrame() }, handler)
            surfaceTexture = st
            cameraSurface = Surface(st)
            Log.i(TAG, "GL ready capture=${captureW}x$captureH out=${outW}x$outH rot=$rotation mirror=$mirror")
        } catch (e: Exception) {
            Log.e(TAG, "GL setup failed", e)
            running = false
        } finally {
            ready.countDown()
        }
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("program link failed: $log")
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("shader compile failed: $log")
        }
        return shader
    }

    private fun composeMatrix(st: FloatArray) {
        // Desired display = Snapshot.transform raw: mirror then rotate clockwise. The SurfaceTexture
        // matrix already carries the camera sensor rotation, so compensate for it here.
        val intrinsic = sensorOrientation
        val deg = if (mirror) (rotation + intrinsic) % 360 else (rotation - intrinsic + 360) % 360
        val angle = Math.toRadians(deg.toDouble())
        val c = Math.cos(angle).toFloat()
        val s = Math.sin(angle).toFloat()
        val u = FloatArray(16)
        u[0] = c; u[1] = s; u[4] = -s; u[5] = c; u[10] = 1f; u[15] = 1f
        u[12] = 0.5f - c * 0.5f + s * 0.5f
        u[13] = 0.5f - s * 0.5f - c * 0.5f
        if (mirror) {
            // mirror x on the sampled coordinates: x' = 1 - x
            u[0] = -u[0]; u[4] = -u[4]; u[8] = -u[8]
            u[12] = 1f - u[12]
        }
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) sum += st[k * 4 + row] * u[col * 4 + k]
                combinedMatrix[col * 4 + row] = sum
            }
        }
    }

    private fun drawFrame() {
        if (!running) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(mainProgram)
            val aPos = GLES20.glGetAttribLocation(mainProgram, "aPosition")
            val aTex = GLES20.glGetAttribLocation(mainProgram, "aTexCoord")
            val uMatrix = GLES20.glGetUniformLocation(mainProgram, "uTexMatrix")
            composeMatrix(texMatrix)
            GLES20.glUniformMatrix4fv(uMatrix, 1, false, combinedMatrix, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mainProgram, "sTexture"), 0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6)
            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aTex)

            drawOverlay()

            val timestampNs = st.timestamp
            if (timestampNs > 0) EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNs)
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                Log.w(TAG, "eglSwapBuffers failed: 0x" + Integer.toHexString(EGL14.eglGetError()))
            }
        } catch (e: Exception) {
            Log.e(TAG, "draw frame failed", e)
        }
    }

    private fun drawOverlay() {
        val now = System.currentTimeMillis()
        val second = now / 1000
        val items = Osd.layout(outW, outH, now)
        val signature = if (items.isEmpty()) "" else items.joinToString("|") { "${it.text}@${it.boxX},${it.boxY},${it.boxW},${it.boxH}" }
        val needsRebuild = signature != overlaySignature || (items.isNotEmpty() && second != lastOsdSecond)
        if (!needsRebuild) {
            if (overlayTextures.isNotEmpty()) drawOverlayTextures()
            return
        }
        overlaySignature = signature
        lastOsdSecond = second
        for (entry in overlayTextures) GLES20.glDeleteTextures(1, intArrayOf(entry.first), 0)
        overlayTextures.clear()
        for (item in items) {
            val bitmap = Osd.renderItem(item)
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            val x0 = item.boxX / outW * 2f - 1f
            val x1 = (item.boxX + item.boxW) / outW * 2f - 1f
            val yTop = 1f - item.boxY / outH * 2f
            val yBottom = 1f - (item.boxY + item.boxH) / outH * 2f
            overlayTextures.add(Triple(ids[0], floatArrayOf(x0, yTop, x0, yBottom, x1, yBottom, x0, yTop, x1, yBottom, x1, yTop), 0L))
        }
        drawOverlayTextures()
    }

    private fun drawOverlayTextures() {
        if (overlayTextures.isEmpty()) return
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(overlayProgram)
        val aPos = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        val aTex = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
        GLES20.glUniform1i(GLES20.glGetUniformLocation(overlayProgram, "sTexture"), 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aTex)
        for (entry in overlayTextures) {
            val coords = entry.second
            quadBuffer.clear()
            for (i in 0 until 6) {
                quadBuffer.put(coords[i * 2])
                quadBuffer.put(coords[i * 2 + 1])
            }
            quadBuffer.position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, entry.first)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            quadTexBuffer.position(0)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTexBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6)
        }
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    fun stop() {
        if (!running) {
            ready.await(1, TimeUnit.SECONDS)
        }
        running = false
        handler.post {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
                cameraSurface?.release()
                for (entry in overlayTextures) GLES20.glDeleteTextures(1, intArrayOf(entry.first), 0)
                overlayTextures.clear()
                if (oesTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexture), 0)
                if (mainProgram != 0) GLES20.glDeleteProgram(mainProgram)
                if (overlayProgram != 0) GLES20.glDeleteProgram(overlayProgram)
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (e: Exception) {
                Log.w(TAG, "GL cleanup: ${e.message}")
            }
            thread.quitSafely()
            stopped.countDown()
        }
        stopped.await(1, TimeUnit.SECONDS)
    }

    companion object {
        private const val TAG = "PhoneCam"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MAIN_VERTEX = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                vTexCoord = (uTexMatrix * aTexCoord).xy;
                gl_Position = aPosition;
            }
        """
        private const val MAIN_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
        private const val OVERLAY_VERTEX = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                vTexCoord = aTexCoord;
                gl_Position = aPosition;
            }
        """
        private const val OVERLAY_FRAGMENT = """
            precision mediump float;
            uniform sampler2D sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
