package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min

/**
 * Owns the lightweight full-screen atmospheric shader pass.
 *
 * Call every method from the GLSurfaceView GL thread.
 * Audio values must be normalized to 0..1.
 */
class LuminousRealmGpuBridge(
    private val context: Context,
    private val onError: (String) -> Unit
) {
    data class TouchUniform(
        val x: Float,
        val y: Float,
        val strength: Float,
        val remainingLife: Float
    )

    data class FrameInput(
        val timeSeconds: Float,
        val travel: Float,
        val cameraX: Float,
        val cameraY: Float,
        val bass: Float,
        val mids: Float,
        val highs: Float,
        val glow: Float,
        val colorShift: Float,
        val realm: Int,
        val touches: List<TouchUniform>
    )

    private var program = 0
    private var vertexBuffer = 0
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var ready = false

    private val locations = HashMap<String, Int>()

    private val quad = floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f
    )

    private var quadBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quad)
                position(0)
            }

    fun initialize() {
        release()

        val vertexSource = readRawResource(R.raw.luminous_realm_vert)
        val fragmentSource = readRawResource(R.raw.luminous_realm_frag)

        val vertexShader = compileShader(
            GLES30.GL_VERTEX_SHADER,
            vertexSource
        ) ?: return

        val fragmentShader = compileShader(
            GLES30.GL_FRAGMENT_SHADER,
            fragmentSource
        ) ?: run {
            GLES30.glDeleteShader(vertexShader)
            return
        }

        val linkedProgram = GLES30.glCreateProgram()
        if (linkedProgram == 0) {
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            onError("Could not create Luminous Realms shader program")
            return
        }

        GLES30.glAttachShader(linkedProgram, vertexShader)
        GLES30.glAttachShader(linkedProgram, fragmentShader)
        GLES30.glLinkProgram(linkedProgram)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(
            linkedProgram,
            GLES30.GL_LINK_STATUS,
            linkStatus,
            0
        )
        val linkLog = GLES30.glGetProgramInfoLog(linkedProgram)

        GLES30.glDetachShader(linkedProgram, vertexShader)
        GLES30.glDetachShader(linkedProgram, fragmentShader)
        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        if (linkStatus[0] == 0) {
            GLES30.glDeleteProgram(linkedProgram)
            onError("Luminous shader link failed: $linkLog")
            return
        }

        program = linkedProgram
        cacheUniformLocations()
        createQuadBuffer()

        ready = true
    }

    fun resize(width: Int, height: Int) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    fun render(frame: FrameInput) {
        if (!ready || program == 0 || vertexBuffer == 0) {
            return
        }

        GLES30.glUseProgram(program)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0.004f, 0.006f, 0.022f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        uniform2f("uResolution", surfaceWidth.toFloat(), surfaceHeight.toFloat())
        uniform1f("uTime", frame.timeSeconds)
        uniform1f("uTravel", frame.travel)
        uniform2f("uCamera", frame.cameraX, frame.cameraY)
        uniform1f("uBass", frame.bass.coerceIn(0f, 1f))
        uniform1f("uMids", frame.mids.coerceIn(0f, 1f))
        uniform1f("uHighs", frame.highs.coerceIn(0f, 1f))
        uniform1f("uGlow", frame.glow.coerceIn(0f, 1f))
        uniform1f("uColorShift", frame.colorShift)
        uniform1i("uRealm", frame.realm.coerceIn(0, 3))
        uploadTouches(frame.touches)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 2 * 4, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glUseProgram(0)
    }

    private fun uploadTouches(touches: List<TouchUniform>) {
        val packed = FloatArray(8 * 4)
        val count = minOf(touches.size, 8)
        for (i in 0 until count) {
            val touch = touches[i]
            val offset = i * 4
            packed[offset] = touch.x.coerceIn(0f, 1f)
            packed[offset + 1] = touch.y.coerceIn(0f, 1f)
            packed[offset + 2] = touch.strength.coerceIn(0f, 1f)
            packed[offset + 3] = touch.remainingLife.coerceIn(0f, 1f)
        }
        val location = uniform("uTouch[0]")
        if (location >= 0) {
            GLES30.glUniform4fv(location, 8, packed, 0)
        }
    }

    private fun createQuadBuffer() {
        val buffers = IntArray(1)
        GLES30.glGenBuffers(1, buffers, 0)
        vertexBuffer = buffers[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer)
        quadBuffer.position(0)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER, quad.size * 4, quadBuffer, GLES30.GL_STATIC_DRAW
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun cacheUniformLocations() {
        locations.clear()
        val names = arrayOf(
            "uResolution", "uTime", "uTravel", "uCamera", "uBass", "uMids",
            "uHighs", "uGlow", "uColorShift", "uRealm", "uTouch[0]"
        )
        for (name in names) {
            locations[name] = GLES30.glGetUniformLocation(program, name)
        }
    }

    private fun uniform(name: String): Int {
        return locations[name] ?: -1
    }

    private fun uniform1f(name: String, value: Float) {
        val location = uniform(name)
        if (location >= 0) GLES30.glUniform1f(location, value)
    }

    private fun uniform1i(name: String, value: Int) {
        val location = uniform(name)
        if (location >= 0) GLES30.glUniform1i(location, value)
    }

    private fun uniform2f(name: String, x: Float, y: Float) {
        val location = uniform(name)
        if (location >= 0) GLES30.glUniform2f(location, x, y)
    }

    private fun compileShader(type: Int, source: String): Int? {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) {
            onError("Could not allocate Luminous shader")
            return null
        }
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            onError("Luminous shader compilation failed: $log")
            return null
        }
        return shader
    }

    private fun readRawResource(resourceId: Int): String {
        return context.resources.openRawResource(resourceId)
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun release() {
        ready = false
        if (vertexBuffer != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vertexBuffer), 0)
            vertexBuffer = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        locations.clear()
    }
}
