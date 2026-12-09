package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Reusable background/atmosphere pass.
 *
 * Does not own GLSurfaceView.
 * All GL methods must be called on the GL thread.
 */
class LuminousAtmospherePass(
    private val context: Context,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TOUCH_COUNT = 8
        private const val TOUCH_FLOATS = TOUCH_COUNT * 4
        private const val FLOAT_BYTES = 4

        private val QUAD = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
    }

    data class Frame(
        val time: Float,
        val travel: Float,
        val cameraX: Float,
        val cameraY: Float,
        val bass: Float,
        val mids: Float,
        val highs: Float,
        val glow: Float,
        val colorShift: Float,
        val realm: Int,
        val touches: FloatArray,
        val fogNear: Float = 18f,
        val fogFar: Float = 105f,
        val horizonGlow: Float = 0.28f,
        val aerialPerspective: Float = 0.65f,
        val foregroundContrast: Float = 1f,
        val distantContrast: Float = 0.55f,
        val lightDirectionX: Float = -0.35f,
        val lightDirectionY: Float = 0.78f,
        val lightDirectionZ: Float = 0.50f,
        val atmosphereRed: Float = 0.025f,
        val atmosphereGreen: Float = 0.045f,
        val atmosphereBlue: Float = 0.105f,
        val lightIntensity: Float = 0.55f,
        val atmosphereDrift: Float = 0f
    )

    private var program = 0
    private var vao = 0
    private var vbo = 0

    private var resolutionLocation = -1
    private var timeLocation = -1
    private var travelLocation = -1
    private var cameraLocation = -1
    private var bassLocation = -1
    private var midsLocation = -1
    private var highsLocation = -1
    private var glowLocation = -1
    private var colorShiftLocation = -1
    private var realmLocation = -1
    private var touchesLocation = -1

    private var fogNearLocation = -1
    private var fogFarLocation = -1
    private var horizonGlowLocation = -1
    private var aerialPerspectiveLocation = -1
    private var lightDirectionLocation = -1
    private var lightIntensityLocation = -1
    private var atmosphereColorLocation = -1
    private var atmosphereDriftLocation = -1

    private var width = 1
    private var height = 1

    private val quadBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(QUAD.size * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD)
                position(0)
            }

    private val touchBuffer = FloatArray(TOUCH_FLOATS)

    fun onSurfaceCreated() {
        // A new EGL context invalidates old handles.
        program = 0
        vao = 0
        vbo = 0

        try {
            createProgram()
            createQuad()
            cacheUniforms()
        } catch (t: Throwable) {
            onError("Atmosphere initialization failed: ${t.message}")
            release()
        }
    }

    fun resize(surfaceWidth: Int, surfaceHeight: Int) {
        width = surfaceWidth.coerceAtLeast(1)
        height = surfaceHeight.coerceAtLeast(1)
    }

    /**
     * Draws only the background. Does not clear the framebuffer.
     * The owning renderer controls clearing and depth-buffer state.
     */
    fun draw(frame: Frame) {
        if (program == 0 || vao == 0) return

        touchBuffer.fill(0f)
        val count = minOf(frame.touches.size, TOUCH_FLOATS)
        frame.touches.copyInto(
            destination = touchBuffer,
            startIndex = 0,
            endIndex = count
        )

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)

        GLES30.glUseProgram(program)

        set2f(
            resolutionLocation,
            width.toFloat(),
            height.toFloat()
        )
        set1f(timeLocation, frame.time)
        set1f(travelLocation, frame.travel)
        set2f(cameraLocation, frame.cameraX, frame.cameraY)
        set1f(bassLocation, frame.bass)
        set1f(midsLocation, frame.mids)
        set1f(highsLocation, frame.highs)
        set1f(glowLocation, frame.glow)
        set1f(colorShiftLocation, frame.colorShift)

        if (realmLocation >= 0) {
            GLES30.glUniform1i(
                realmLocation,
                frame.realm.coerceIn(0, 3)
            )
        }

        if (touchesLocation >= 0) {
            GLES30.glUniform4fv(
                touchesLocation,
                TOUCH_COUNT,
                touchBuffer,
                0
            )
        }

        if (fogNearLocation >= 0) {
            GLES30.glUniform1f(fogNearLocation, frame.fogNear.coerceAtLeast(1f))
        }
        if (fogFarLocation >= 0) {
            GLES30.glUniform1f(fogFarLocation, frame.fogFar.coerceAtLeast(frame.fogNear + 1f))
        }
        if (horizonGlowLocation >= 0) {
            GLES30.glUniform1f(horizonGlowLocation, frame.horizonGlow.coerceIn(0f, 1f))
        }
        if (aerialPerspectiveLocation >= 0) {
            GLES30.glUniform1f(aerialPerspectiveLocation, frame.aerialPerspective.coerceIn(0f, 1f))
        }
        if (lightDirectionLocation >= 0) {
            GLES30.glUniform3f(
                lightDirectionLocation,
                frame.lightDirectionX,
                frame.lightDirectionY,
                frame.lightDirectionZ
            )
        }
        if (lightIntensityLocation >= 0) {
            GLES30.glUniform1f(lightIntensityLocation, frame.lightIntensity.coerceIn(0f, 1f))
        }
        if (atmosphereColorLocation >= 0) {
            GLES30.glUniform3f(
                atmosphereColorLocation,
                frame.atmosphereRed,
                frame.atmosphereGreen,
                frame.atmosphereBlue
            )
        }
        if (atmosphereDriftLocation >= 0) {
            GLES30.glUniform1f(atmosphereDriftLocation, frame.atmosphereDrift.coerceIn(-1f, 1f))
        }

        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(
            GLES30.GL_TRIANGLE_STRIP,
            0,
            4
        )
        GLES30.glBindVertexArray(0)

        GLES30.glUseProgram(0)
    }

    private fun set1f(location: Int, value: Float) {
        if (location >= 0) GLES30.glUniform1f(location, value)
    }

    private fun set2f(location: Int, x: Float, y: Float) {
        if (location >= 0) GLES30.glUniform2f(location, x, y)
    }

    private fun createProgram() {
        val vertex = compileShader(
            GLES30.GL_VERTEX_SHADER,
            readRaw(R.raw.luminous_realm_vert)
        )

        val fragment = try {
            compileShader(
                GLES30.GL_FRAGMENT_SHADER,
                readRaw(R.raw.luminous_realm_frag)
            )
        } catch (t: Throwable) {
            GLES30.glDeleteShader(vertex)
            throw t
        }

        val result = GLES30.glCreateProgram()
        check(result != 0) { "Unable to create atmosphere program" }

        GLES30.glAttachShader(result, vertex)
        GLES30.glAttachShader(result, fragment)
        GLES30.glLinkProgram(result)

        val status = IntArray(1)
        GLES30.glGetProgramiv(
            result,
            GLES30.GL_LINK_STATUS,
            status,
            0
        )

        val log = GLES30.glGetProgramInfoLog(result)

        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)

        if (status[0] == 0) {
            GLES30.glDeleteProgram(result)
            error("Atmosphere link failed: $log")
        }

        program = result
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "Unable to create shader" }

        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val status = IntArray(1)
        GLES30.glGetShaderiv(
            shader,
            GLES30.GL_COMPILE_STATUS,
            status,
            0
        )

        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Atmosphere shader compile failed: $log")
        }

        return shader
    }

    private fun createQuad() {
        val vaoIds = IntArray(1)
        val bufferIds = IntArray(1)

        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(1, bufferIds, 0)

        vao = vaoIds[0]
        vbo = bufferIds[0]

        check(vao != 0 && vbo != 0) {
            "Unable to allocate atmosphere quad"
        }

        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)

        quadBuffer.position(0)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            QUAD.size * FLOAT_BYTES,
            quadBuffer,
            GLES30.GL_STATIC_DRAW
        )

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(
            0,
            2,
            GLES30.GL_FLOAT,
            false,
            2 * FLOAT_BYTES,
            0
        )

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun cacheUniforms() {
        resolutionLocation = uniform("uResolution")
        timeLocation = uniform("uTime")
        travelLocation = uniform("uTravel")
        cameraLocation = uniform("uCamera")
        bassLocation = uniform("uBass")
        midsLocation = uniform("uMids")
        highsLocation = uniform("uHighs")
        glowLocation = uniform("uGlow")
        colorShiftLocation = uniform("uColorShift")
        realmLocation = uniform("uRealm")
        touchesLocation = uniform("uTouch[0]")

        fogNearLocation = uniform("uFogNear")
        fogFarLocation = uniform("uFogFar")
        horizonGlowLocation = uniform("uHorizonGlow")
        aerialPerspectiveLocation = uniform("uAerialPerspective")
        lightDirectionLocation = uniform("uLightDirection")
        lightIntensityLocation = uniform("uLightIntensity")
        atmosphereColorLocation = uniform("uAtmosphereColor")
        atmosphereDriftLocation = uniform("uAtmosphereDrift")
    }

    private fun uniform(name: String): Int =
        GLES30.glGetUniformLocation(program, name)

    private fun readRaw(resourceId: Int): String =
        context.resources.openRawResource(resourceId)
            .bufferedReader()
            .use { it.readText() }

    /**
     * Call on the GL thread while the context is valid.
     */
    fun release() {
        if (vbo != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
        }
        if (vao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
        }

        vbo = 0
        vao = 0
        program = 0
    }
}
