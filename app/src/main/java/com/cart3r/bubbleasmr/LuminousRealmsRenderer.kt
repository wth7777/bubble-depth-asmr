package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import com.cart3r.bubbleasmr.R
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min

/**
 * Procedural Luminous Realms renderer.
 *
 * Public methods intentionally match the existing host-facing API documented in
 * the handoff notes. All GL calls are confined to the GL thread.
 */
class LuminousRealmsRenderer(
    private val context: Context,
    private val onError: (String) -> Unit
) : GLSurfaceView.Renderer {

    private data class Controls(
        val bass: Float = 0f, val mids: Float = 0f, val highs: Float = 0f,
        val mood: Float = 0f, val quality: Float = 1f,
        val steerX: Float = 0f, val steerY: Float = 0f,
        val touchX: Float = 0.5f, val touchY: Float = 0.5f,
        val touchActive: Boolean = false
    )

    private val controls = AtomicReference(Controls())
    private val released = AtomicBoolean(false)
    private var program = 0
    private var width = 1
    private var height = 1
    private var startNanos = 0L
    private var lastError = ""
    private lateinit var quad: FloatBuffer

    private var aPosition = -1
    private var uResolution = -1
    private var uTime = -1
    private var uAudio = -1
    private var uMood = -1
    private var uCamera = -1
    private var uTouch = -1
    private var uTouchActive = -1
    private var uQuality = -1

    fun setAudioLevels(bass: Float, mids: Float, highs: Float) {
        update { it.copy(bass = bass.unit(), mids = mids.unit(), highs = highs.unit()) }
    }

    fun setMood(value: Float) {
        update { it.copy(mood = value.coerceIn(0f, 2f)) }
    }

    fun setQuality(value: Float) {
        update { it.copy(quality = value.coerceIn(0.45f, 1f)) }
    }

    /** Normalized steering deltas; the shader applies a smooth camera response. */
    fun steerCamera(x: Float, y: Float) {
        update {
            it.copy(
                steerX = (it.steerX + x * 0.65f).coerceIn(-1.5f, 1.5f),
                steerY = (it.steerY + y * 0.65f).coerceIn(-1.0f, 1.0f)
            )
        }
    }

    /** Normalized touch coordinates. The field remains visible after lift. */
    fun setTouch(x: Float, y: Float, active: Boolean) {
        update {
            it.copy(
                touchX = x.coerceIn(0f, 1f),
                touchY = y.coerceIn(0f, 1f),
                touchActive = active
            )
        }
    }

    fun releaseOnGlThread() {
        released.set(true)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        released.set(false)
        startNanos = System.nanoTime()
        try {
            val vertex = context.resources.openRawResource(R.raw.luminous_world_vert)
                .bufferedReader().use { it.readText() }
            val fragment = context.resources.openRawResource(R.raw.luminous_world_frag)
                .bufferedReader().use { it.readText() }
            program = linkProgram(vertex, fragment)
            aPosition = GLES30.glGetAttribLocation(program, "aPosition")
            uResolution = GLES30.glGetUniformLocation(program, "uResolution")
            uTime = GLES30.glGetUniformLocation(program, "uTime")
            uAudio = GLES30.glGetUniformLocation(program, "uAudio")
            uMood = GLES30.glGetUniformLocation(program, "uMood")
            uCamera = GLES30.glGetUniformLocation(program, "uCamera")
            uTouch = GLES30.glGetUniformLocation(program, "uTouch")
            uTouchActive = GLES30.glGetUniformLocation(program, "uTouchActive")
            uQuality = GLES30.glGetUniformLocation(program, "uQuality")
            quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f))
            quad.position(0)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glClearColor(0.005f, 0.008f, 0.025f, 1f)
        } catch (t: Throwable) {
            report("Luminous shader initialization failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(1, w)
        height = max(1, h)
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (released.get() || program == 0) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        val c = controls.get()
        val elapsed = (System.nanoTime() - startNanos) / 1_000_000_000f
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)
        quad.position(0)
        GLES30.glEnableVertexAttribArray(aPosition)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glUniform2f(uResolution, width.toFloat(), height.toFloat())
        GLES30.glUniform1f(uTime, elapsed)
        GLES30.glUniform3f(uAudio, c.bass, c.mids, c.highs)
        GLES30.glUniform1f(uMood, c.mood)
        GLES30.glUniform2f(uCamera, c.steerX, c.steerY)
        GLES30.glUniform2f(uTouch, c.touchX, c.touchY)
        GLES30.glUniform1f(uTouchActive, if (c.touchActive) 1f else 0f)
        GLES30.glUniform1f(uQuality, c.quality)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPosition)
    }

    private inline fun update(transform: (Controls) -> Controls) {
        controls.updateAndGet(transform)
    }

    private fun report(message: String) {
        if (message == lastError) return
        lastError = message
        Log.e("LuminousRealms", message)
        onError(message)
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glBindAttribLocation(p, 0, "aPosition")
        GLES30.glLinkProgram(p)
        val status = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            throw IllegalStateException("Program link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return p
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    private fun Float.unit() = if (isFinite()) coerceIn(0f, 1f) else 0f
}
