package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class LuminousRealmsRenderer(
    private val context: Context,
    private val onError: (String) -> Unit
) : GLSurfaceView.Renderer {

    companion object {
        private const val GRID_SIZE = 48
        private const val FLOATS_PER_VERTEX = 2
        private const val BYTES_PER_FLOAT = 4
        private const val FRAME_LIMIT_NS = 16_666_667L
    }

    private var worldProgram = 0
    private var surfaceProgram = 0

    private var worldPosition = -1
    private var worldTime = -1
    private var worldResolution = -1
    private var worldAudio = -1
    private var worldCamera = -1
    private var worldMood = -1
    private var worldQuality = -1
    private var worldTouch = -1

    private var surfacePosition = -1
    private var surfaceTime = -1
    private var surfaceAudio = -1
    private var surfaceCamera = -1
    private var surfaceMood = -1

    private var surfaceAudioUniform = -1
    private var surfaceMoodUniform = -1

    private var width = 1
    private var height = 1
    private var startTimeNs = 0L
    private var lastFrameNs = 0L
    private var elapsedSeconds = 0f

    private var audioBass = 0f
    private var audioMids = 0f
    private var audioHighs = 0f

    private var cameraYaw = 0f
    private var cameraPitch = 0f
    private var mood = 0f
    private var quality = 1f

    private var touchX = 0.5f
    private var touchY = 0.5f
    private var touchAge = -1f

    private var quadBuffer: FloatBuffer? = null
    private var gridBuffer: FloatBuffer? = null
    private var indexBuffer: ShortBuffer? = null
    private var gridVertexCount = 0
    private var gridIndexCount = 0

    private val stateLock = Any()
    private var disposed = false
    private var errorReported = false

    override fun onSurfaceCreated(
        gl: GL10?,
        config: EGLConfig?
    ) {
        disposed = false
        errorReported = false

        GLES30.glClearColor(0.004f, 0.012f, 0.035f, 1f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(
            GLES30.GL_SRC_ALPHA,
            GLES30.GL_ONE_MINUS_SRC_ALPHA
        )

        try {
            worldProgram = createProgram(
                readShader(R.raw.luminous_world_vert),
                readShader(R.raw.luminous_world_frag)
            )

            surfaceProgram = createProgram(
                readShader(R.raw.cymatic_surface_vert),
                readShader(R.raw.cymatic_surface_frag)
            )

            cacheUniforms()
            createQuad()
            createSurfaceGrid()

            startTimeNs = SystemClock.elapsedRealtimeNanos()
            lastFrameNs = startTimeNs
        } catch (e: Exception) {
            reportError("Luminous Realms initialization failed: ${e.message}")
        }
    }

    override fun onSurfaceChanged(
        gl: GL10?,
        w: Int,
        h: Int
    ) {
        width = max(1, w)
        height = max(1, h)
        GLES30.glViewport(0, 0, width, height)
    }

    private fun readShader(resourceId: Int): String {
        return context.resources.openRawResource(resourceId)
            .bufferedReader()
            .use { it.readText() }
    }

    private fun createProgram(
        vertexSource: String,
        fragmentSource: String
    ): Int {
        val vertexShader = compileShader(
            GLES30.GL_VERTEX_SHADER,
            vertexSource
        )

        val fragmentShader = compileShader(
            GLES30.GL_FRAGMENT_SHADER,
            fragmentSource
        )

        val program = GLES30.glCreateProgram()
        check(program != 0) { "glCreateProgram failed" }

        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        GLES30.glLinkProgram(program)

        val status = IntArray(1)
        GLES30.glGetProgramiv(
            program,
            GLES30.GL_LINK_STATUS,
            status,
            0
        )

        val log = GLES30.glGetProgramInfoLog(program)

        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        check(status[0] == GLES30.GL_TRUE) {
            "Program link failed: $log"
        }

        return program
    }

    private fun compileShader(
        type: Int,
        source: String
    ): Int {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed: $type" }

        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val status = IntArray(1)
        GLES30.glGetShaderiv(
            shader,
            GLES30.GL_COMPILE_STATUS,
            status,
            0
        )

        if (status[0] != GLES30.GL_TRUE) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException(
                "Shader compilation failed: $log"
            )
        }

        return shader
    }

    private fun cacheUniforms() {
        worldPosition = GLES30.glGetAttribLocation(
            worldProgram, "aPosition"
        )
        worldTime = GLES30.glGetUniformLocation(
            worldProgram, "uTime"
        )
        worldResolution = GLES30.glGetUniformLocation(
            worldProgram, "uResolution"
        )
        worldAudio = GLES30.glGetUniformLocation(
            worldProgram, "uAudio"
        )
        worldCamera = GLES30.glGetUniformLocation(
            worldProgram, "uCamera"
        )
        worldMood = GLES30.glGetUniformLocation(
            worldProgram, "uMood"
        )
        worldQuality = GLES30.glGetUniformLocation(
            worldProgram, "uQuality"
        )
        worldTouch = GLES30.glGetUniformLocation(
            worldProgram, "uTouch"
        )

        surfacePosition = GLES30.glGetAttribLocation(
            surfaceProgram, "aPosition"
        )
        surfaceTime = GLES30.glGetUniformLocation(
            surfaceProgram, "uTime"
        )
        surfaceAudio = GLES30.glGetUniformLocation(
            surfaceProgram, "uAudio"
        )
        surfaceCamera = GLES30.glGetUniformLocation(
            surfaceProgram, "uCamera"
        )
        surfaceMood = GLES30.glGetUniformLocation(
            surfaceProgram, "uMood"
        )
    }

    private fun createQuad() {
        val vertices = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
quadBuffer = ByteBuffer
            .allocateDirect(vertices.size * BYTES_PER_FLOAT)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(vertices)
                position(0)
            }
    }

    private fun createSurfaceGrid() {
        val vertices = FloatArray((GRID_SIZE + 1) * (GRID_SIZE + 1) * 2)
        var v = 0

        for (y in 0..GRID_SIZE) {
            for (x in 0..GRID_SIZE) {
                vertices[v++] = x.toFloat() / GRID_SIZE * 2f - 1f
                vertices[v++] = y.toFloat() / GRID_SIZE * 2f - 1f
            }
        }

        gridBuffer = ByteBuffer
            .allocateDirect(vertices.size * BYTES_PER_FLOAT)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(vertices)
                position(0)
            }

        val indices = ShortArray(GRID_SIZE * GRID_SIZE * 6)
        var k = 0

        for (y in 0 until GRID_SIZE) {
            for (x in 0 until GRID_SIZE) {
                val a = y * (GRID_SIZE + 1) + x
                val b = a + 1
                val c = a + GRID_SIZE + 1
                val d = c + 1

                indices[k++] = a.toShort()
                indices[k++] = c.toShort()
                indices[k++] = b.toShort()
                indices[k++] = b.toShort()
                indices[k++] = c.toShort()
                indices[k++] = d.toShort()
            }
        }

        indexBuffer = ByteBuffer
            .allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(indices)
                position(0)
            }

        gridVertexCount = vertices.size / FLOATS_PER_VERTEX
        gridIndexCount = indices.size
    }

    fun setAudioLevels(bass: Float, mids: Float, highs: Float) {
        synchronized(stateLock) {
            audioBass = bass.coerceIn(0f, 1f)
            audioMids = mids.coerceIn(0f, 1f)
            audioHighs = highs.coerceIn(0f, 1f)
        }
    }

    fun setMood(value: Int) {
        synchronized(stateLock) {
            mood = value.coerceIn(0, 3).toFloat()
        }
    }

    fun setQuality(value: Float) {
        synchronized(stateLock) {
            quality = value.coerceIn(0.35f, 1f)
        }
    }

    fun steerCamera(dx: Float, dy: Float) {
        synchronized(stateLock) {
            cameraYaw = (cameraYaw + dx * 0.004f).coerceIn(-1.4f, 1.4f)
            cameraPitch = (cameraPitch + dy * 0.003f).coerceIn(-0.8f, 0.8f)
        }
    }

    fun setTouch(x: Float, y: Float, active: Boolean) {
        synchronized(stateLock) {
            touchX = x.coerceIn(0f, 1f)
            touchY = y.coerceIn(0f, 1f)
            touchAge = if (active) 0f else -1f
        }
    }

    fun releaseOnGlThread() {
        if (worldProgram != 0) {
            GLES30.glDeleteProgram(worldProgram)
            worldProgram = 0
        }

        if (surfaceProgram != 0) {
            GLES30.glDeleteProgram(surfaceProgram)
            surfaceProgram = 0
        }

        quadBuffer = null
        gridBuffer = null
        indexBuffer = null
        gridIndexCount = 0
        gridVertexCount = 0
    }

    override fun onDrawFrame(gl: GL10?) {
        if (disposed || worldProgram == 0 || surfaceProgram == 0) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        val now = SystemClock.elapsedRealtimeNanos()
        val dt = if (lastFrameNs == 0L) {
            0f
        } else {
            ((now - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        }
        lastFrameNs = now
        elapsedSeconds += dt

        val state = synchronized(stateLock) {
            floatArrayOf(
                audioBass,
                audioMids,
                audioHighs,
                cameraYaw,
                cameraPitch,
                mood,
                quality,
                touchX,
                touchY,
                touchAge
            ).also { arr ->
                if (arr[9] >= 0f) {
                    arr[9] += dt
                    if (arr[9] > 3.5f) arr[9] = -1f
                }
            }
        }

        val audio = state[0]
        val mids = state[1]
        val highs = state[2]
        val yaw = state[3]
        val pitch = state[4]
        val currentMood = state[5]
        val currentQuality = state[6]
        val tx = state[7]
        val ty = state[8]
        val touch = state[9]

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        drawWorld(
            audio, mids, highs,
            yaw, pitch,
            currentMood, currentQuality,
            tx, ty, touch
        )

        drawSurface(
            audio, mids, highs,
            yaw, pitch, currentMood
        )
    }

    private fun drawWorld(
        bass: Float,
        mids: Float,
        highs: Float,
        yaw: Float,
        pitch: Float,
        currentMood: Float,
        currentQuality: Float,
        tx: Float,
        ty: Float,
        touch: Float
    ) {
        GLES30.glUseProgram(worldProgram)

        quadBuffer?.position(0)
        GLES30.glEnableVertexAttribArray(worldPosition)
        GLES30.glVertexAttribPointer(
            worldPosition,
            2,
            GLES30.GL_FLOAT,
            false,
            0,
            quadBuffer
        )

        GLES30.glUniform1f(worldTime, elapsedSeconds)
        GLES30.glUniform2f(
            worldResolution,
            width.toFloat(),
            height.toFloat()
        )
        GLES30.glUniform3f(worldAudio, bass, mids, highs)
        GLES30.glUniform2f(worldCamera, yaw, pitch)
        GLES30.glUniform1f(worldMood, currentMood)
        GLES30.glUniform1f(worldQuality, currentQuality)
        GLES30.glUniform3f(worldTouch, tx, ty, touch)

        GLES30.glDrawArrays(
            GLES30.GL_TRIANGLE_STRIP,
            0,
            4
        )

        GLES30.glDisableVertexAttribArray(worldPosition)
    }

    private fun drawSurface(
        bass: Float,
        mids: Float,
        highs: Float,
        yaw: Float,
        pitch: Float,
        currentMood: Float
    ) {
        val vertices = gridBuffer ?: return
        val indices = indexBuffer ?: return
        if (gridIndexCount == 0) return

        GLES30.glUseProgram(surfaceProgram)

        vertices.position(0)
        GLES30.glEnableVertexAttribArray(surfacePosition)
        GLES30.glVertexAttribPointer(
            surfacePosition,
            2,
            GLES30.GL_FLOAT,
            false,
            0,
            vertices
        )

        GLES30.glUniform1f(surfaceTime, elapsedSeconds)
        GLES30.glUniform3f(surfaceAudio, bass, mids, highs)
        GLES30.glUniform2f(surfaceCamera, yaw, pitch)
        GLES30.glUniform1f(surfaceMood, currentMood)

        GLES30.glDrawElements(
            GLES30.GL_TRIANGLES,
            gridIndexCount,
            GLES30.GL_UNSIGNED_SHORT,
            indices
        )

        GLES30.glDisableVertexAttribArray(surfacePosition)
    }

    private fun reportError(message: String) {
        if (errorReported) return
        errorReported = true
        onError(message)
    }
}
