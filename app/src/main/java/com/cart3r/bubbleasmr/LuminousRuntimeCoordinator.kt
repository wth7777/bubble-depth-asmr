package com.cart3r.bubbleasmr

/**
 * Central coordinator for Luminous Realms.
 *
 * update() and draw() must run on the GL/render thread.
 * Audio and touch inputs may arrive from other threads.
 * No subsystem other than the renderer may issue GL calls.
 */

enum class LuminousPhase {
    DISCOVERY, APPROACH, ARRIVAL, ORBIT, REVEAL, DEPARTURE
}

data class LuminousVector3(
    val x: Float,
    val y: Float,
    val z: Float
)

data class LuminousAudioState(
    val bass: Float = 0f,
    val mids: Float = 0f,
    val highs: Float = 0f,
    val energy: Float = 0f,
    val change: Float = 0f
)

data class LuminousJourneyState(
    val destinationId: Int,
    val seed: Int,
    val realmId: Int,
    val phase: LuminousPhase,
    val phaseProgress: Float,
    val cameraPosition: LuminousVector3,
    val cameraTarget: LuminousVector3,
    val cameraBank: Float,
    val travel: Float
)

data class LuminousTouchState(
    val x: Float,
    val y: Float,
    val pressure: Float,
    val active: Boolean,
    val released: Boolean
)

data class LuminousRuntimeFrame(
    val journey: LuminousJourneyState,
    val audio: LuminousAudioState,
    val touchEffects: FloatArray,
    val elapsedSeconds: Float,
    val deltaSeconds: Float
)

/** Adapter around the existing journey director and camera. */
interface LuminousJourneyPort {
    fun update(deltaSeconds: Float): LuminousJourneyState
    fun steer(x: Float, y: Float)
    fun releaseSteering()
    fun setDistanceInput(value: Float)
}

/** Adapter around the existing audio analysis pipeline. */
interface LuminousAudioPort {
    fun submit(bass: Float, mids: Float, highs: Float)
    fun update(deltaSeconds: Float): LuminousAudioState
    fun reset()
}

/** Adapter around LuminousTouchField. */
interface LuminousTouchPort {
    fun begin(x: Float, y: Float, pressure: Float)
    fun move(x: Float, y: Float, pressure: Float)
    fun end()
    fun update(deltaSeconds: Float)
    fun copyEffects(): FloatArray
    fun clear()
}

/** Adapter around RealmGrowthEngine and its persistence layer. */
interface LuminousGrowthPort {
    fun setWorld(destinationId: Int, seed: Int, realmId: Int)
    fun update(deltaSeconds: Float, audio: LuminousAudioState)
    fun submitTouch(touch: LuminousTouchState)
    fun saveCurrentWorld(): Boolean
    fun restoreWorld(destinationId: Int, seed: Int, realmId: Int): Boolean
    fun resetTransientInput()
}

/** CPU-side world preparation and destination lifecycle. */
interface LuminousWorldPort {
    fun prepare(destinationId: Int, seed: Int, realmId: Int): Unit
    fun isReady(destinationId: Int): Boolean
    fun activate(destinationId: Int)
    fun protect(currentId: Int, incomingId: Int)
    fun retireUnprotectedWorlds()
    fun clear()
}

/** The only port allowed to issue OpenGL commands. */
interface LuminousRenderPort {
    fun draw(frame: LuminousRuntimeFrame)
    fun onSurfaceChanged(width: Int, height: Int)
    fun onContextCreated()
    fun onContextLost()
    fun release()
}

class LuminousRuntimeCoordinator(
    private val journey: LuminousJourneyPort,
    private val audio: LuminousAudioPort,
    private val touch: LuminousTouchPort,
    private val growth: LuminousGrowthPort,
    private val worlds: LuminousWorldPort,
    private val renderer: LuminousRenderPort
) {
    private data class PendingInput(
        var bass: Float = 0f,
        var mids: Float = 0f,
        var highs: Float = 0f,
        var steerX: Float = 0f,
        var steerY: Float = 0f,
        var steeringReleased: Boolean = false,
        var distance: Float = 0f,
        var touch: LuminousTouchState? = null
    )

    private val inputLock = Any()
    private val pending = PendingInput()

    private var activeDestination = INVALID_ID
    private var activeSeed = 0
    private var activeRealm = -1
    private var elapsedSeconds = 0f
    private var initialized = false
    private var disposed = false
/** Safe to call from an audio callback thread. */
    fun submitAudio(bass: Float, mids: Float, highs: Float) {
        synchronized(inputLock) {
            pending.bass = finiteBand(bass)
            pending.mids = finiteBand(mids)
            pending.highs = finiteBand(highs)
        }
    }

    /** Steering values should be normalized to -1..1. */
    fun steer(x: Float, y: Float) {
        synchronized(inputLock) {
            pending.steerX = x.coerceIn(-1f, 1f)
            pending.steerY = y.coerceIn(-1f, 1f)
            pending.steeringReleased = false
        }
    }

    fun releaseSteering() {
        synchronized(inputLock) {
            pending.steeringReleased = true
        }
    }

    fun setDistanceInput(value: Float) {
        synchronized(inputLock) {
            pending.distance = value.coerceIn(-1f, 1f)
        }
    }

    /** Screen coordinates are normalized to 0..1. */
    fun touchBegin(x: Float, y: Float, pressure: Float) {
        submitTouch(x, y, pressure, active = true, released = false)
    }

    fun touchMove(x: Float, y: Float, pressure: Float) {
        submitTouch(x, y, pressure, active = true, released = false)
    }

    fun touchEnd() {
        synchronized(inputLock) {
            pending.touch = LuminousTouchState(
                x = 0f,
                y = 0f,
                pressure = 0f,
                active = false,
                released = true
            )
        }
    }

    private fun submitTouch(
        x: Float,
        y: Float,
        pressure: Float,
        active: Boolean,
        released: Boolean
    ) {
        synchronized(inputLock) {
            pending.touch = LuminousTouchState(
                x = x.coerceIn(0f, 1f),
                y = y.coerceIn(0f, 1f),
                pressure = pressure.coerceIn(0f, 1f),
                active = active,
                released = released
            )
        }
    }

    /** Called once after the GL context has been created. */
    fun onContextCreated() {
        checkNotDisposed()
        renderer.onContextCreated()
        initialized = true
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        if (!initialized || disposed) return
        if (width <= 0 || height <= 0) return
        renderer.onSurfaceChanged(width, height)
    }

    /**
     * Main frame update.
     * Call only on the GL/render thread.
     */
    fun updateAndDraw(frameDeltaSeconds: Float) {
        if (!initialized || disposed) return

        val dt = frameDeltaSeconds
            .takeIf { it.isFinite() }
            ?.coerceIn(0f, 0.05f)
            ?: 0f

        elapsedSeconds += dt

        val input = takePendingInput()

        // 1. Apply new audio measurements.
        audio.submit(input.bass, input.mids, input.highs)
        val audioState = audio.update(dt)

        // 2. Apply independent camera controls.
        if (input.steeringReleased) {
            journey.releaseSteering()
        } else {
            journey.steer(input.steerX, input.steerY)
        }
        journey.setDistanceInput(input.distance)

        // 3. Advance the guided journey.
        val journeyState = journey.update(dt)

        // 4. Detect destination changes and prepare the world.
        handleDestination(journeyState)

        // 5. Update persistent touch effects.
        touch.update(dt)

        input.touch?.let { event ->
            if (event.released) {
                touch.end()
            } else if (event.active) {
                touch.move(event.x, event.y, event.pressure)
                growth.submitTouch(event)
            }
        }

        // 6. Advance procedural growth using smoothed audio.
        growth.update(dt, audioState)

        // 7. Assemble one consistent render frame.
        val frame = LuminousRuntimeFrame(
            journey = journeyState,
            audio = audioState,
            touchEffects = touch.copyEffects(),
            elapsedSeconds = elapsedSeconds,
            deltaSeconds = dt
        )

        // 8. Render only after all state is updated.
        renderer.draw(frame)

        // 9. Clean up worlds only after drawing is complete.
        worlds.retireUnprotectedWorlds()
    }

    private fun handleDestination(state: LuminousJourneyState) {
        val changed = state.destinationId != activeDestination

        if (!changed) return

        if (activeDestination != INVALID_ID) {
            growth.saveCurrentWorld()
        }

        worlds.prepare(
            state.destinationId,
            state.seed,
            state.realmId
        )

        if (!worlds.isReady(state.destinationId)) {
            // Keep the previous active world alive.
            return
        }

        val restored = growth.restoreWorld(
            state.destinationId,
            state.seed,
            state.realmId
        )

        if (!restored) {
            growth.setWorld(
                state.destinationId,
                state.seed,
                state.realmId
            )
        }

        worlds.activate(state.destinationId)

        activeDestination = state.destinationId
        activeSeed = state.seed
        activeRealm = state.realmId
    }

    private fun takePendingInput(): PendingInput {
        synchronized(inputLock) {
            val result = PendingInput(
                bass = pending.bass,
                mids = pending.mids,
                highs = pending.highs,
                steerX = pending.steerX,
                steerY = pending.steerY,
                steeringReleased = pending.steeringReleased,
                distance = pending.distance,
                touch = pending.touch
            )

            pending.touch = null
            pending.steeringReleased = false
            return result
        }
    }

    fun onContextLost() {
        if (disposed) return

        // Save CPU-side state before GPU resources disappear.
        if (activeDestination != INVALID_ID) {
            growth.saveCurrentWorld()
        }

        renderer.onContextLost()
        initialized = false
    }

    fun dispose() {
        if (disposed) return

        if (activeDestination != INVALID_ID) {
            growth.saveCurrentWorld()
        }

        touch.clear()
        growth.resetTransientInput()
        audio.reset()
        worlds.clear()

        if (initialized) {
            renderer.release()
        }

        initialized = false
        disposed = true
    }

    private fun checkNotDisposed() {
        check(!disposed) {
            "Luminous runtime has been disposed."
        }
    }

    private fun finiteBand(value: Float): Float =
        if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    companion object {
        const val INVALID_ID = -1
    }
}
