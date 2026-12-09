package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * The single owner of the Luminous Realms OpenGL surface.
 *
 * Responsibilities:
 * - Own the GLSurfaceView.Renderer lifecycle.
 * - Maintain a stable frame clock.
 * - Clear the color and depth buffers.
 * - Draw the atmosphere.
 * - Draw the 3D world through LuminousMeshPass.
 * - Handle EGL context recreation.
 *
 * All scene and OpenGL rendering methods execute on the GL thread.
 */
class LuminousSurfaceRenderer(
    context: Context,
    private val scene: LuminousSceneDriver,
    private val onError: (String) -> Unit
) : GLSurfaceView.Renderer {

    private val atmosphere =
        LuminousAtmospherePass(context.applicationContext, onError)

    private val meshes =
        LuminousMeshPass(context.applicationContext, onError)

    private var surfaceWidth = 1
    private var surfaceHeight = 1

    private var previousFrameNanos = 0L
    private var surfaceReady = false
    private var released = false

    private var elapsedSeconds = 0f

    override fun onSurfaceCreated(
        gl: GL10?,
        config: EGLConfig?
    ) {
        // Every EGL context owns its own GL handles.
        // Both passes rebuild their resources here.
        previousFrameNanos = 0L
        surfaceReady = false
        released = false

        try {
            GLES30.glClearColor(
                0.008f,
                0.012f,
                0.035f,
                1f
            )

            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthFunc(GLES30.GL_LEQUAL)
            GLES30.glDepthMask(true)

            atmosphere.onSurfaceCreated()
            meshes.onSurfaceCreated()

            scene.onGlContextCreated()

            GLES30.glViewport(
                0,
                0,
                surfaceWidth,
                surfaceHeight
            )

            surfaceReady = true
        } catch (t: Throwable) {
            surfaceReady = false
            onError("Luminous surface creation failed: ${t.message}")
        }
    }

    override fun onSurfaceChanged(
        gl: GL10?,
        width: Int,
        height: Int
    ) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)

        GLES30.glViewport(
            0,
            0,
            surfaceWidth,
            surfaceHeight
        )

        atmosphere.resize(
            surfaceWidth,
            surfaceHeight
        )

        scene.onSurfaceChanged(
            surfaceWidth,
            surfaceHeight
        )
    }

    override fun onDrawFrame(gl: GL10?) {
        if (!surfaceReady || released) {
            GLES30.glClear(
                GLES30.GL_COLOR_BUFFER_BIT or
                    GLES30.GL_DEPTH_BUFFER_BIT
            )
            return
        }

        val now = System.nanoTime()

        val deltaSeconds = if (previousFrameNanos == 0L) {
            1f / 60f
        } else {
            ((now - previousFrameNanos).coerceAtLeast(0L) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
        }

        previousFrameNanos = now
        elapsedSeconds += deltaSeconds

        try {
            // Clear both buffers once, at the beginning of the frame.
            GLES30.glDepthMask(true)
            GLES30.glClear(
                GLES30.GL_COLOR_BUFFER_BIT or
                    GLES30.GL_DEPTH_BUFFER_BIT
            )

            // Advance the journey, camera, audio and interaction state.
            val frame = scene.update(deltaSeconds)

            // Background pass: never clears the framebuffer.
            atmosphere.draw(frame.atmosphere)

            // Restore depth state before drawing the 3D world.
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(true)
            GLES30.glDepthFunc(GLES30.GL_LEQUAL)

            // The scene driver submits cached terrain, forest and
            // geometry meshes through this shared GPU mesh pass.
            scene.drawMeshes(
                meshes,
                frame,
                elapsedSeconds
            )

            // Leave predictable state for the next frame.
            GLES30.glDepthMask(true)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBindVertexArray(0)
            GLES30.glUseProgram(0)

        } catch (t: Throwable) {
            // Avoid a permanently stalled render loop.
            surfaceReady = false
            onError("Luminous frame failed: ${t.message}")

            GLES30.glClear(
                GLES30.GL_COLOR_BUFFER_BIT or
                    GLES30.GL_DEPTH_BUFFER_BIT
            )
        }
    }

    /**
     * Must be called on the GL thread.
     * For GLSurfaceView, invoke through queueEvent { renderer.release() }.
     */
    fun release() {
        if (released) return

        atmosphere.release()
        meshes.release()

        scene.onGlContextReleased()

        released = true
        surfaceReady = false
        previousFrameNanos = 0L
    }

    fun elapsedTimeSeconds(): Float = elapsedSeconds
}

/**
 * Contract between the surface renderer and the journey/scene systems.
 *
 * The implementation owns journey state, camera state, world selection,
 * audio influence and touch effects.
 *
 * It must not create or destroy the GLSurfaceView.
 */
interface LuminousSceneDriver {

    /**
     * Immutable-by-contract snapshot for one rendered frame.
     *
     * Arrays are owned by the scene driver and must remain valid
     * until drawMeshes() returns. The renderer must not retain them.
     */
    data class Frame(
        val atmosphere: LuminousAtmospherePass.Frame,
        val viewProjection: FloatArray,
        val cameraPosition: FloatArray,
        val transitionMix: Float,
        val destinationId: Int
    ) {
        init {
            require(viewProjection.size >= 16) {
                "View-projection matrix must contain 16 values"
            }
            require(cameraPosition.size >= 3) {
                "Camera position must contain XYZ"
            }
        }
    }

    /**
     * Called after a new GL context is available.
     * Rebuild or invalidate any scene-owned GPU state here.
     */
    fun onGlContextCreated()

    /**
     * Called when the GL context is being released.
     */
    fun onGlContextReleased()

    /**
     * Called after the viewport dimensions change.
     */
    fun onSurfaceChanged(width: Int, height: Int)

    /**
     * Advance the scene exactly once per rendered frame.
     * Keep world generation out of this method unless it is a
     * deliberately scheduled, bounded preparation operation.
     */
    fun update(deltaSeconds: Float): Frame

    /**
     * Draws the active world and, when available, the incoming world.
     * transitionMix is 0 for the outgoing world and 1 for the incoming.
     */
    fun drawMeshes(
        meshPass: LuminousMeshPass,
        frame: Frame,
        elapsedSeconds: Float
    )
}
