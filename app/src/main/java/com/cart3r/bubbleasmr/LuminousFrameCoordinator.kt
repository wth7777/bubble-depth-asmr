package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.Vec3
import kotlin.math.exp

/**
 * Coordinates the guided journey and camera once per rendered frame.
 *
 * Call update() from the GL render thread.
 * Audio and touch input can be submitted from the host thread.
 */
class LuminousFrameCoordinator(
    private val journey: LuminousJourneyDirector = LuminousJourneyDirector(),
    private val camera: RealmCamera = RealmCamera()
) {
    data class Frame(
        val journey: LuminousJourneyDirector.Frame,
        val camera: RealmCamera.Matrices,
        val elapsedSeconds: Float
    )

    private var guidedPosition: Vec3? = null
    private var guidedTarget: Vec3? = null
    private var guidedBank = 0f
    private var guidedFov = 54f
    private var elapsed = 0f

    private var steeringX = 0f
    private var steeringY = 0f
    private var distanceInput = 0f

    private val inputLock = Any()

    fun resize(width: Int, height: Int) {
        camera.resize(width, height)
    }

    /**
     * Normalized audio bands, each in the range 0..1.
     * The existing audio capture pipeline remains the source.
     */
    fun setAudioLevels(
        bass: Float,
        mids: Float,
        highs: Float,
        musicalChange: Float
    ) {
        synchronized(inputLock) {
            journey.setAudio(bass, mids, highs, musicalChange)
            camera.setAudioInfluence(bass, musicalChange)
        }
    }

    /**
     * User steering is layered on top of the automatic route.
     * It does not pause or replace the journey.
     */
    fun setSteering(x: Float, y: Float) {
        synchronized(inputLock) {
            steeringX = x.coerceIn(-1f, 1f)
            steeringY = y.coerceIn(-1f, 1f)
        }
    }

    fun setDistanceInput(value: Float) {
        synchronized(inputLock) {
            distanceInput = value.coerceIn(-1f, 1f)
        }
    }

    fun releaseSteering() {
        synchronized(inputLock) {
            steeringX = 0f
            steeringY = 0f
            distanceInput = 0f
        }
    }

    /**
     * Advance the journey and produce camera matrices.
     *
     * The guided pose is smoothed here before it reaches RealmCamera.
     * This prevents phase changes from snapping the viewpoint.
     */
    fun update(deltaSeconds: Float): Frame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        elapsed += dt

        val journeyFrame = journey.update(dt)

        val desiredPosition = Vec3(
            journeyFrame.cameraPosition.x,
            journeyFrame.cameraPosition.y,
            journeyFrame.cameraPosition.z
        )
        val desiredTarget = Vec3(
            journeyFrame.lookAt.x,
            journeyFrame.lookAt.y,
            journeyFrame.lookAt.z
        )

        val blend = 1f - exp(-3.2f * dt)

        guidedPosition = smoothVector(
            guidedPosition ?: desiredPosition,
            desiredPosition,
            blend
        )
        guidedTarget = smoothVector(
            guidedTarget ?: desiredTarget,
            desiredTarget,
            blend
        )

        guidedBank += (journeyFrame.bank - guidedBank) * blend
        guidedFov += (journeyFrame.fieldOfView - guidedFov) * blend

        camera.setGuidedPose(
            RealmCamera.Pose(
                position = guidedPosition!!,
                target = guidedTarget!!,
                bank = guidedBank,
                fieldOfViewDegrees = guidedFov
            )
        )

        val steering: Pair<Float, Float>
        val distance: Float
        synchronized(inputLock) {
            steering = steeringX to steeringY
            distance = distanceInput
        }

        camera.setSteering(steering.first, steering.second)
        camera.setDistanceInput(distance)

        return Frame(
            journey = journeyFrame,
            camera = camera.update(dt),
            elapsedSeconds = elapsed
        )
    }

    fun reset() {
        journey.reset()
        camera.reset()
        guidedPosition = null
        guidedTarget = null
        guidedBank = 0f
        guidedFov = 54f
        elapsed = 0f
        releaseSteering()
    }

    private fun smoothVector(
        from: Vec3,
        to: Vec3,
        amount: Float
    ) = Vec3(
        from.x + (to.x - from.x) * amount,
        from.y + (to.y - from.y) * amount,
        from.z + (to.z - from.z) * amount
    )
}
