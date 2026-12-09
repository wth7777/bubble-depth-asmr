package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp

object RealmJourneyTiming {

    data class PhaseProfile(
        val duration: Float,
        val startSpeed: Float,
        val endSpeed: Float,
        val cameraEase: Float,
        val detailReveal: Float,
        val orbitAmount: Float
    )

    internal fun profile(phase: LuminousSceneDriverImpl.JourneyPhase): PhaseProfile {
        return when (phase) {
            LuminousSceneDriverImpl.JourneyPhase.DISCOVERY ->
                PhaseProfile(
                    duration = 7.5f,
                    startSpeed = 0.12f,
                    endSpeed = 0.30f,
                    cameraEase = 0.35f,
                    detailReveal = 0.22f,
                    orbitAmount = 0.08f
                )

            LuminousSceneDriverImpl.JourneyPhase.APPROACH ->
                PhaseProfile(
                    duration = 8.0f,
                    startSpeed = 0.30f,
                    endSpeed = 0.72f,
                    cameraEase = 0.65f,
                    detailReveal = 0.58f,
                    orbitAmount = 0.14f
                )

            LuminousSceneDriverImpl.JourneyPhase.ARRIVAL ->
                PhaseProfile(
                    duration = 5.5f,
                    startSpeed = 0.72f,
                    endSpeed = 0.06f,
                    cameraEase = 0.90f,
                    detailReveal = 0.86f,
                    orbitAmount = 0.20f
                )

            LuminousSceneDriverImpl.JourneyPhase.ORBIT ->
                PhaseProfile(
                    duration = 13.0f,
                    startSpeed = 0.06f,
                    endSpeed = 0.06f,
                    cameraEase = 0.95f,
                    detailReveal = 1.0f,
                    orbitAmount = 0.55f
                )

            LuminousSceneDriverImpl.JourneyPhase.REVEAL ->
                PhaseProfile(
                    duration = 8.0f,
                    startSpeed = 0.06f,
                    endSpeed = 0.12f,
                    cameraEase = 0.80f,
                    detailReveal = 1.0f,
                    orbitAmount = 0.32f
                )

            LuminousSceneDriverImpl.JourneyPhase.DEPARTURE ->
                PhaseProfile(
                    duration = 6.5f,
                    startSpeed = 0.12f,
                    endSpeed = 0.62f,
                    cameraEase = 0.58f,
                    detailReveal = 0.48f,
                    orbitAmount = 0.16f
                )
        }
    }

    internal fun smoothStep(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    internal fun smootherStep(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * t * (t * (t * 6f - 15f) + 10f)
    }

    internal fun cosineEase(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return (1f - cos(t * PI.toFloat())) * 0.5f
    }

    internal fun damp(
        current: Float,
        target: Float,
        dt: Float,
        response: Float
    ): Float {
        val safeDt = dt.coerceIn(0.001f, 0.05f)
        val alpha = 1f - exp(-safeDt * response.coerceAtLeast(0.01f))
        return current + (target - current) * alpha
    }

    internal fun phaseProgress(
        elapsed: Float,
        phase: LuminousSceneDriverImpl.JourneyPhase
    ): Float {
        val duration = profile(phase).duration.coerceAtLeast(0.1f)
        return (elapsed / duration).coerceIn(0f, 1f)
    }
}
