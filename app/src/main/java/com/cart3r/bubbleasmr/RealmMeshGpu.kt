package com.cart3r.bubbleasmr

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Indexed triangle mesh stored in GPU buffers.
 *
 * All methods must be called on the active OpenGL thread.
 * Positions and colors are tightly packed XYZ and RGB arrays.
 */
data class RealmMeshData(
    val positions: FloatArray,
    val colors: FloatArray,
    val indices: IntArray
)

class RealmMeshGpu(
    private val onError: (String) -> Unit
) {
    private var program = 0
    private var vertexBuffer = 0
    private var indexBuffer = 0
    private var indexCount = 0
    private var ready = false

    private var mvpLocation = -1
    private var modelLocation = -1
    private var lightLocation = -1
    private var glowLocation = -1
    private var colorShiftLocation = -1

    private var cpuVertexBuffer: FloatBuffer? = null
    private var cpuIndexBuffer: IntBuffer? = null

    private var uploaded = false

    fun initialize(vertexSource: String, fragmentSource: String) {
        release()

        val vertexShader = compile(GLES30.GL_VERTEX_SHADER, vertexSource) ?: return
        val fragmentShader = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource) ?: run {
            GLES30.glDeleteShader(vertexShader)
            return
        }

        val candidate = GLES30.glCreateProgram()
        if (candidate == 0) {
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            onError("Unable to create realm mesh program")
            return
        }

        GLES30.glAttachShader(candidate, vertexShader)
        GLES30.glAttachShader(candidate, fragmentShader)
        GLES30.glBindAttribLocation(candidate, 0, "aPosition")
        GLES30.glBindAttribLocation(candidate, 1, "aColor")
        GLES30.glLinkProgram(candidate)

        val status = IntArray(1)
        GLES30.glGetProgramiv(candidate, GLES30.GL_LINK_STATUS, status, 0)
        val log = GLES30.glGetProgramInfoLog(candidate)

        GLES30.glDetachShader(candidate, vertexShader)
        GLES30.glDetachShader(candidate, fragmentShader)
        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        if (status[0] == 0) {
            GLES30.glDeleteProgram(candidate)
            onError("Realm mesh shader link failed: $log")
            return
        }

        program = candidate

        mvpLocation = GLES30.glGetUniformLocation(program, "uMvp")
        modelLocation = GLES30.glGetUniformLocation(program, "uModel")
        lightLocation = GLES30.glGetUniformLocation(program, "uLightDirection")
        glowLocation = GLES30.glGetUniformLocation(program, "uGlow")
        colorShiftLocation = GLES30.glGetUniformLocation(program, "uColorShift")

        val buffers = IntArray(2)
        GLES30.glGenBuffers(2, buffers, 0)
        vertexBuffer = buffers[0]
        indexBuffer = buffers[1]

        ready = vertexBuffer != 0 && indexBuffer != 0
        if (!ready) {
            onError("Unable to allocate realm mesh GPU buffers")
        }
    }

    /**
     * Uploads a mesh. Call only when the world changes,
     * not every frame.
     */
    fun upload(mesh: RealmMeshData): Boolean {
        if (!ready) return false

        val vertexCount = mesh.positions.size / 3

        if (mesh.positions.isEmpty() ||
            mesh.positions.size % 3 != 0 ||
            mesh.colors.size != vertexCount * 3 ||
            mesh.indices.isEmpty() ||
            mesh.indices.size % 3 != 0
        ) {
            onError("Invalid realm mesh dimensions")
            return false
        }

        if (mesh.indices.any { it < 0 || it >= vertexCount }) {
            onError("Realm mesh contains an invalid index")
            return false
        }

        val interleaved = FloatArray(vertexCount * 6)

        for (vertex in 0 until vertexCount) {
            val source = vertex * 3
            val target = vertex * 6
            interleaved[target] = mesh.positions[source]
            interleaved[target + 1] = mesh.positions[source + 1]
            interleaved[target + 2] = mesh.positions[source + 2]
            interleaved[target + 3] = mesh.colors[source]
            interleaved[target + 4] = mesh.colors[source + 1]
            interleaved[target + 5] = mesh.colors[source + 2]
        }

        val vertexBytes = ByteBuffer.allocateDirect(interleaved.size * 4)
            .order(ByteOrder.nativeOrder())
        val vertexFloats = vertexBytes.asFloatBuffer()
        vertexFloats.put(interleaved)
        vertexFloats.position(0)

        val indexBytes = ByteBuffer.allocateDirect(mesh.indices.size * 4)
            .order(ByteOrder.nativeOrder())
        val indices = indexBytes.asIntBuffer()
        indices.put(mesh.indices)
        indices.position(0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER, interleaved.size * 4, vertexFloats, GLES30.GL_STATIC_DRAW
        )
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, indexBuffer)
        GLES30.glBufferData(
            GLES30.GL_ELEMENT_ARRAY_BUFFER, mesh.indices.size * 4, indices, GLES30.GL_STATIC_DRAW
        )

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)

        indexCount = mesh.indices.size
        uploaded = true

        cpuVertexBuffer = null
        cpuIndexBuffer = null

        return true
    }

    /**
     * Draws the current mesh.
     *
     * mvpMatrix = projection * view * model
     * modelMatrix = object transform
     */
    fun draw(
        mvpMatrix: FloatArray,
        modelMatrix: FloatArray,
        glow: Float,
        colorShift: Float,
        lightX: Float = -0.35f,
        lightY: Float = 0.82f,
        lightZ: Float = 0.44f
    ) {
        if (!ready || !uploaded || indexCount == 0) return
        if (mvpMatrix.size != 16 || modelMatrix.size != 16) return

        GLES30.glUseProgram(program)

        GLES30.glUniformMatrix4fv(mvpLocation, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(modelLocation, 1, false, modelMatrix, 0)
        GLES30.glUniform3f(lightLocation, lightX, lightY, lightZ)
        GLES30.glUniform1f(glowLocation, glow.coerceIn(0f, 1f))
        GLES30.glUniform1f(colorShiftLocation, colorShift)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, indexBuffer)

        val stride = 6 * 4

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glUseProgram(0)
    }

    private fun compile(type: Int, source: String): Int? {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) {
            onError("Unable to allocate realm mesh shader")
            return null
        }
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            onError("Realm mesh shader compile failed: $log")
            return null
        }
        return shader
    }

    fun release() {
        ready = false
        uploaded = false
        indexCount = 0
        if (vertexBuffer != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vertexBuffer), 0)
            vertexBuffer = 0
        }
        if (indexBuffer != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(indexBuffer), 0)
            indexBuffer = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        cpuVertexBuffer = null
        cpuIndexBuffer = null
    }
}
