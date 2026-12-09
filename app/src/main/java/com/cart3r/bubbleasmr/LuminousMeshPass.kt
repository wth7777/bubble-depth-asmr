package com.cart3r.bubbleasmr

import android.opengl.GLES30
import android.opengl.Matrix
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Shared 3D mesh renderer for all Luminous Realms.
 *
 * Supports terrain, forest structures, and geometric formations.
 * Meshes are uploaded only when their cache key changes.
 *
 * All methods must be called on the OpenGL render thread.
 */
class LuminousMeshPass(
    private val context: android.content.Context,
    private val onError: (String) -> Unit
) {
    private data class GpuMesh(
        val vao: Int,
        val vertexBuffer: Int,
        val indexBuffer: Int,
        val indexCount: Int
    )

    companion object {
        private const val MAX_CACHED_MESHES = 8
        private const val FLOAT_BYTES = 4
        private const val POSITION_COMPONENTS = 3
        private const val COLOR_COMPONENTS = 3
        private const val VERTEX_STRIDE = 6 * FLOAT_BYTES
    }

    private val meshes = LinkedHashMap<String, GpuMesh>()

    private var program = 0

    private var mvpLocation = -1
    private var modelLocation = -1
    private var lightLocation = -1
    private var glowLocation = -1
    private var colorShiftLocation = -1
    private var uOpacity = -1
    private var uTime = -1
    private var uRealm = -1
    private var audioBassLocation = -1
    private var audioMidsLocation = -1
    private var audioHighsLocation = -1
    private var audioBeatLocation = -1
    private var touchPositionLocation = -1
    private var touchStrengthLocation = -1
    private var touchAgeLocation = -1
    private var touchModeLocation = -1

    private var worldMotionLocation = -1
    private var worldPulseLocation = -1
    private var ambientGlowLocation = -1
    private var touchAfterglowLocation = -1
    private var worldTouchPositionLocation = -1

    private var fogNearLocation = -1
    private var fogFarLocation = -1

    private lateinit var touchUniforms: RealmTouchUniforms

    private val combinedMatrix = FloatArray(16)

    private var surfaceReady = false
    private var matrixCheckLogged = false

    /**
     * Rebuild shader state after EGL context creation or recreation.
     * Old handles are discarded because they belong to the old context.
     */
    fun onSurfaceCreated() {
        meshes.clear()
        program = 0
        surfaceReady = false

        try {
            program = createProgram()
            cacheUniforms()
            surfaceReady = true
        } catch (t: Throwable) {
            onError("Luminous mesh initialization failed: ${t.message}")
        }
    }

    /**
     * Draw a mesh using a view-projection matrix and model matrix.
     *
     * cacheKey must uniquely identify the mesh data for its lifetime.
     * Change the key whenever the mesh contents change.
     */
    fun draw(
        cacheKey: String,
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray,
        viewProjection: FloatArray,
        model: FloatArray,
        glow: Float,
        colorShift: Float,
        opacity: Float = 1f,
        elapsedSeconds: Float = 0f,
        realmId: Int = 0,
        audioBass: Float = 0f,
        audioMids: Float = 0f,
        audioHighs: Float = 0f,
        audioBeat: Float = 0f,
        touchX: Float = 0f,
        touchY: Float = 0f,
        touchStrength: Float = 0f,
        touchAge: Float = 0f,
        touchMode: Float = 0f,
        worldMotion: Float = 0f,
        worldPulse: Float = 0f,
        ambientGlow: Float = 0f,
        touchAfterglow: Float = 0f,
        worldTouchPositionX: Float = 0f,
        worldTouchPositionY: Float = 0f,
        fogNear: Float = 18f,
        fogFar: Float = 105f,
        packedEffects: FloatArray = floatArrayOf(),
        effectCount: Int = 0
    ) {
        if (!surfaceReady || program == 0) return

        if (viewProjection.size < 16 || model.size < 16) {
            onError("Invalid Luminous mesh matrix")
            return
        }

        val gpuMesh = meshes[cacheKey] ?: run {
            val created = uploadMesh(positions, colors, indices)
                ?: return
            meshes[cacheKey] = created
            trimCache()
            created
        }

        GLES30.glUseProgram(program)

        GLES30.glUniformMatrix4fv(
            mvpLocation,
            1,
            false,
            viewProjection,
            0
        )

        GLES30.glUniformMatrix4fv(
            modelLocation,
            1,
            false,
            model,
            0
        )

        GLES30.glUniform3f(
            lightLocation,
            -0.35f,
            0.82f,
            0.44f
        )

        GLES30.glUniform1f(
            glowLocation,
            glow.coerceIn(0f, 2f)
        )

        GLES30.glUniform1f(
            colorShiftLocation,
            colorShift.coerceIn(-1f, 1f)
        )

        GLES30.glUniform1f(
            uOpacity,
            opacity.coerceIn(0f, 1f)
        )

        GLES30.glUniform1f(
            uTime,
            elapsedSeconds
        )

        GLES30.glUniform1f(
            uRealm,
            realmId.toFloat()
        )

        if (audioBassLocation >= 0) {
            GLES30.glUniform1f(
                audioBassLocation,
                audioBass.coerceIn(0f, 1f)
            )
        }

        if (audioMidsLocation >= 0) {
            GLES30.glUniform1f(
                audioMidsLocation,
                audioMids.coerceIn(0f, 1f)
            )
        }

        if (audioHighsLocation >= 0) {
            GLES30.glUniform1f(
                audioHighsLocation,
                audioHighs.coerceIn(0f, 1f)
            )
        }

        if (audioBeatLocation >= 0) {
            GLES30.glUniform1f(
                audioBeatLocation,
                audioBeat.coerceIn(0f, 1f)
            )
        }

        if (touchPositionLocation >= 0) {
            GLES30.glUniform2f(
                touchPositionLocation,
                touchX.coerceIn(-1f, 1f),
                touchY.coerceIn(-1f, 1f)
            )
        }

        if (touchStrengthLocation >= 0) {
            GLES30.glUniform1f(
                touchStrengthLocation,
                touchStrength.coerceIn(0f, 1f)
            )
        }

        if (touchAgeLocation >= 0) {
            GLES30.glUniform1f(
                touchAgeLocation,
                touchAge.coerceIn(0f, 10f)
            )
        }

        if (touchModeLocation >= 0) {
            GLES30.glUniform1f(
                touchModeLocation,
                touchMode.coerceIn(0f, 2f)
            )
        }

        if (worldMotionLocation >= 0) {
            GLES30.glUniform1f(
                worldMotionLocation,
                worldMotion.coerceIn(0f, 1f)
            )
        }

        if (worldPulseLocation >= 0) {
            GLES30.glUniform1f(
                worldPulseLocation,
                worldPulse.coerceIn(0f, 1f)
            )
        }

        if (ambientGlowLocation >= 0) {
            GLES30.glUniform1f(
                ambientGlowLocation,
                ambientGlow.coerceIn(0f, 1f)
            )
        }

        if (touchAfterglowLocation >= 0) {
            GLES30.glUniform1f(
                touchAfterglowLocation,
                touchAfterglow.coerceIn(0f, 1f)
            )
        }

        if (worldTouchPositionLocation >= 0) {
            GLES30.glUniform2f(
                worldTouchPositionLocation,
                worldTouchPositionX.coerceIn(-1f, 1f),
                worldTouchPositionY.coerceIn(-1f, 1f)
            )
        }

        if (fogNearLocation >= 0) {
            GLES30.glUniform1f(
                fogNearLocation,
                fogNear.coerceAtLeast(1f)
            )
        }
        if (fogFarLocation >= 0) {
            GLES30.glUniform1f(
                fogFarLocation,
                fogFar.coerceAtLeast(fogNear + 1f)
            )
        }

        touchUniforms.upload(packedEffects, effectCount)

        val alpha = opacity.coerceIn(0f, 1f)

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(
            GLES30.GL_SRC_ALPHA,
            GLES30.GL_ONE_MINUS_SRC_ALPHA
        )

        GLES30.glDepthMask(alpha >= 0.999f)

        try {
            GLES30.glBindVertexArray(gpuMesh.vao)

            GLES30.glDrawElements(
                GLES30.GL_TRIANGLES,
                gpuMesh.indexCount,
                GLES30.GL_UNSIGNED_INT,
                0
            )
        } finally {
            GLES30.glDepthMask(true)
        }

        GLES30.glBindVertexArray(0)
        GLES30.glUseProgram(0)

        val drawGlError = GLES30.glGetError()
        if (drawGlError != GLES30.GL_NO_ERROR) {
            Log.e("LuminousRealms", "GL error after mesh draw: $drawGlError")
        }
    }

    /** Replaces an existing cached mesh with new data, freeing the old GL resources. */
    fun replaceMesh(
        cacheKey: String,
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray
    ) {
        val oldMesh = meshes.remove(cacheKey)

        if (oldMesh != null) {
            deleteMesh(oldMesh)
        }

        val replacement = uploadMesh(positions, colors, indices) ?: return

        meshes[cacheKey] = replacement
        trimCache()
    }

    private fun uploadMesh(
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray
    ): GpuMesh? {
        if (positions.isEmpty() || colors.isEmpty() || indices.isEmpty()) {
            return null
        }

        if (positions.size % POSITION_COMPONENTS != 0) {
            onError("Mesh positions are not XYZ-aligned")
            return null
        }

        val vertexCount = positions.size / POSITION_COMPONENTS

        if (colors.size != vertexCount * COLOR_COMPONENTS) {
            onError("Mesh color count does not match vertex count")
            return null
        }

        if (indices.any { it < 0 || it >= vertexCount }) {
            onError("Mesh contains an invalid index")
            return null
        }

        if (indices.size % 3 != 0) {
            onError("Mesh index count is not triangle-aligned")
            return null
        }

        // Interleave position and color for one compact vertex buffer.
        val interleaved = FloatArray(vertexCount * 6)
        var destination = 0

        for (vertex in 0 until vertexCount) {
            val p = vertex * 3
            interleaved[destination++] = positions[p]
            interleaved[destination++] = positions[p + 1]
            interleaved[destination++] = positions[p + 2]
            interleaved[destination++] = colors[p]
            interleaved[destination++] = colors[p + 1]
            interleaved[destination++] = colors[p + 2]
        }

        val vertexBuffer = ByteBuffer
            .allocateDirect(interleaved.size * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(interleaved)
                position(0)
            }

        val indexBuffer: IntBuffer = ByteBuffer
            .allocateDirect(indices.size * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
            .asIntBuffer()
            .apply {
                put(indices)
                position(0)
            }

        val vaoIds = IntArray(1)
        val bufferIds = IntArray(2)

        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(2, bufferIds, 0)

        val vao = vaoIds[0]
        val vbo = bufferIds[0]
        val ebo = bufferIds[1]

        if (vao == 0 || vbo == 0 || ebo == 0) {
            if (vao != 0) {
                GLES30.glDeleteVertexArrays(1, vaoIds, 0)
            }
            GLES30.glDeleteBuffers(2, bufferIds, 0)
            onError("Unable to allocate Luminous mesh buffers")
            return null
        }

        GLES30.glBindVertexArray(vao)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            interleaved.size * FLOAT_BYTES,
            vertexBuffer,
            GLES30.GL_STATIC_DRAW
        )

        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ebo)
        GLES30.glBufferData(
            GLES30.GL_ELEMENT_ARRAY_BUFFER,
            indices.size * FLOAT_BYTES,
            indexBuffer,
            GLES30.GL_STATIC_DRAW
        )

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(
            0,
            POSITION_COMPONENTS,
            GLES30.GL_FLOAT,
            false,
            VERTEX_STRIDE,
            0
        )

        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(
            1,
            COLOR_COMPONENTS,
            GLES30.GL_FLOAT,
            false,
            VERTEX_STRIDE,
            POSITION_COMPONENTS * FLOAT_BYTES
        )

        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        return GpuMesh(
            vao = vao,
            vertexBuffer = vbo,
            indexBuffer = ebo,
            indexCount = indices.size
        )
    }

    private fun trimCache() {
        while (meshes.size > MAX_CACHED_MESHES) {
            val oldestKey = meshes.keys.firstOrNull() ?: break
            val old = meshes.remove(oldestKey) ?: continue
            deleteMesh(old)
        }
    }

    private fun deleteMesh(mesh: GpuMesh) {
        GLES30.glDeleteBuffers(
            1,
            intArrayOf(mesh.vertexBuffer),
            0
        )
        GLES30.glDeleteBuffers(
            1,
            intArrayOf(mesh.indexBuffer),
            0
        )
        GLES30.glDeleteVertexArrays(
            1,
            intArrayOf(mesh.vao),
            0
        )
    }

    private fun createProgram(): Int {
        val vertexSource = readRaw(R.raw.realm_mesh_vert)
        val fragmentSource = readRaw(R.raw.realm_mesh_frag)

        val vertex = compileShader(
            GLES30.GL_VERTEX_SHADER,
            vertexSource
        )

        val fragment = try {
            compileShader(
                GLES30.GL_FRAGMENT_SHADER,
                fragmentSource
            )
        } catch (t: Throwable) {
            GLES30.glDeleteShader(vertex)
            throw t
        }

        val result = GLES30.glCreateProgram()
        check(result != 0) { "Could not create mesh program" }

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
            error("Mesh shader link failed: $log")
        }

        val linkGlError = GLES30.glGetError()
        if (linkGlError != GLES30.GL_NO_ERROR) {
            Log.e("LuminousRealms", "GL error after mesh program link: $linkGlError")
        }

        return result
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "Could not create mesh shader" }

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
            error("Mesh shader compile failed: $log")
        }

        return shader
    }

    private fun cacheUniforms() {
        mvpLocation = GLES30.glGetUniformLocation(program, "uMvp")
        modelLocation = GLES30.glGetUniformLocation(program, "uModel")
        if (mvpLocation == -1) {
            Log.e("LuminousRealms", "Mesh uniform uMvp not found in program (R.raw.realm_mesh_vert / R.raw.realm_mesh_frag)")
        }
        if (modelLocation == -1) {
            Log.e("LuminousRealms", "Mesh uniform uModel not found in program (R.raw.realm_mesh_vert / R.raw.realm_mesh_frag)")
        }
        Log.i(
            "LuminousRealms",
            "MESH_UNIFORMS_BOUND uMvp=$mvpLocation uModel=$modelLocation"
        )
        lightLocation = GLES30.glGetUniformLocation(
            program,
            "uLightDirection"
        )
        glowLocation = GLES30.glGetUniformLocation(program, "uGlow")
        colorShiftLocation = GLES30.glGetUniformLocation(
            program,
            "uColorShift"
        )
        uOpacity = GLES30.glGetUniformLocation(program, "uOpacity")
        uTime = GLES30.glGetUniformLocation(program, "uTime")
        uRealm = GLES30.glGetUniformLocation(program, "uRealm")
        audioBassLocation = GLES30.glGetUniformLocation(program, "uAudioBass")
        audioMidsLocation = GLES30.glGetUniformLocation(program, "uAudioMids")
        audioHighsLocation = GLES30.glGetUniformLocation(program, "uAudioHighs")
        audioBeatLocation = GLES30.glGetUniformLocation(program, "uAudioBeat")
        touchPositionLocation = GLES30.glGetUniformLocation(program, "uTouchPosition")
        touchStrengthLocation = GLES30.glGetUniformLocation(program, "uTouchStrength")
        touchAgeLocation = GLES30.glGetUniformLocation(program, "uTouchAge")
        touchModeLocation = GLES30.glGetUniformLocation(program, "uTouchMode")

        worldMotionLocation = GLES30.glGetUniformLocation(program, "uWorldMotion")
        worldPulseLocation = GLES30.glGetUniformLocation(program, "uWorldPulse")
        ambientGlowLocation = GLES30.glGetUniformLocation(program, "uAmbientGlow")
        touchAfterglowLocation = GLES30.glGetUniformLocation(program, "uTouchAfterglow")
        worldTouchPositionLocation = GLES30.glGetUniformLocation(program, "uWorldTouchPosition")

        fogNearLocation = GLES30.glGetUniformLocation(program, "uFogNear")
        fogFarLocation = GLES30.glGetUniformLocation(program, "uFogFar")
        touchUniforms = RealmTouchUniforms(program)
    }

    private fun readRaw(resourceId: Int): String {
        return context.resources.openRawResource(resourceId)
            .bufferedReader()
            .use { it.readText() }
    }

    /**
     * Call on the GL thread while the context is valid.
     */
    fun release() {
        meshes.values.forEach(::deleteMesh)
        meshes.clear()

        if (program != 0) {
            GLES30.glDeleteProgram(program)
        }

        program = 0
        surfaceReady = false
    }
}
