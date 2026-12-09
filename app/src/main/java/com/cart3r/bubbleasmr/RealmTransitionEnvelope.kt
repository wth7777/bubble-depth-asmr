package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shapes an existing destination transition.
 *
 * This class does NOT own journey phases, destination selection,
 * asynchronous world loading, or transition timing.
 *
 * LuminousSceneDriverImpl remains the owner of those systems.
 * This class converts the existing transition progress into
 * smooth visual blend weights and restrained camera offsets.
 *
 * No per-frame allocations or OpenGL calls.
 */
class RealmTransitionEnvelope {

    var progress = 0f
        private set

    var smoothProgress = 0f
        private set

    var outgoingWeight = 1f
        private set

    var incomingWeight = 0f
        private set

    var cameraArc = 0f
        private set

    var cameraLift = 0f
        private set

    var atmosphereBlend = 0f
        private set

    var focalBlend = 0f
        private set

    var isTransitioning = false
        private set

    /**
     * Feed the existing journey director's transition progress.
     * Progress must be normalized to 0..1.
     */
    fun update(
        transitionProgress: Float,
        deltaSeconds: Float
    ) {
        val dt = deltaSeconds.coerceIn(0.001f, 0.05f)

        progress = transitionProgress.coerceIn(0f, 1f)

        isTransitioning = progress > 0f && progress < 1f

        val p = progress

        // Smoothstep: gentle acceleration and deceleration.
        smoothProgress = p * p * (3f - 2f * p)

        // Crossfade weights form a complementary pair.
        val angle = smoothProgress * HALF_PI

        outgoingWeight = cos(angle).coerceIn(0f, 1f)
        incomingWeight = sin(angle).coerceIn(0f, 1f)

        // A shallow arc gives the transition a sense of travel.
        // It returns to zero at both ends.
        val arc = sin(p * PI.toFloat())

        cameraArc = arc * CAMERA_ARC_DISTANCE
        cameraLift = arc * CAMERA_LIFT_DISTANCE

        // Atmosphere changes more gradually than geometry.
        atmosphereBlend = smootherStep(p)

        // Focal blend favors the incoming destination slightly later.
        focalBlend = smootherStep(
            ((p - FOCAL_BLEND_START) /
                (1f - FOCAL_BLEND_START)).coerceIn(0f, 1f)
        )

        // Keep dt consumed deliberately: this controller is driven
        // by the journey's progress, not by an independent timer.
        @Suppress("UNUSED_VARIABLE")
        val frameDelta = dt
    }

    fun reset() {
        progress = 0f
        smoothProgress = 0f

        outgoingWeight = 1f
        incomingWeight = 0f

        cameraArc = 0f
        cameraLift = 0f

        atmosphereBlend = 0f
        focalBlend = 0f

        isTransitioning = false
    }

    private fun smootherStep(value: Float): Float {
        val x = value.coerceIn(0f, 1f)
        return x * x * x * (x * (x * 6f - 15f) + 10f)
    }

    companion object {
        private const val CAMERA_ARC_DISTANCE = 1.4f
        private const val CAMERA_LIFT_DISTANCE = 0.55f
        private const val FOCAL_BLEND_START = 0.35f

        private const val HALF_PI = PI.toFloat() * 0.5f
    }
}
