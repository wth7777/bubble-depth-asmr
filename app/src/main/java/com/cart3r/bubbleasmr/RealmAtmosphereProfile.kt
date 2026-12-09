package com.cart3r.bubbleasmr

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Controls atmospheric depth and lighting for Luminous Realms.
 *
 * This is a CPU-side controller only. It does not perform rendering,
 * allocate meshes, or issue OpenGL calls.
 *
 * All values are bounded and updated without per-frame allocations.
 */
class RealmAtmosphereProfile {

    private var elapsed = 0f
    private var realm = 0

    private var audioBass = 0f
    private var audioMids = 0f
    private var audioHighs = 0f

    private var targetFogNear = 18f
    private var targetFogFar = 105f

    var fogNear = 18f
        private set

    var fogFar = 105f
        private set

    var horizonGlow = 0.28f
        private set

    var aerialPerspective = 0.65f
        private set

    var foregroundContrast = 1f
        private set

    var distantContrast = 0.55f
        private set

    var lightDirectionX = -0.35f
        private set

    var lightDirectionY = 0.78f
        private set

    var lightDirectionZ = 0.50f
        private set

    var atmosphereRed = 0.025f
        private set

    var atmosphereGreen = 0.045f
        private set

    var atmosphereBlue = 0.105f
        private set

    var lightIntensity = 0.55f
        private set

    var atmosphereDrift = 0f
        private set

    /**
     * 0 = landscape
     * 1 = forest
     * 2 = geometry
     */
    fun setRealm(value: Int) {
        realm = value.coerceIn(0, 2)
        applyRealmTargets()
    }

    /**
     * Use normalized, smoothed audio values.
     */
    fun setAudio(
        bass: Float,
        mids: Float,
        highs: Float
    ) {
        audioBass = bass.coerceIn(0f, 1f)
        audioMids = mids.coerceIn(0f, 1f)
        audioHighs = highs.coerceIn(0f, 1f)
    }

    private fun applyRealmTargets() {
        when (realm) {
            0 -> {
                // Landscapes: broad distant horizon.
                targetFogNear = 25f
                targetFogFar = 135f

                atmosphereRed = 0.025f
                atmosphereGreen = 0.060f
                atmosphereBlue = 0.135f

                horizonGlow = 0.34f
                aerialPerspective = 0.72f
                foregroundContrast = 1.08f
                distantContrast = 0.48f
            }

            1 -> {
                // Forests: more intimate depth between trees.
                targetFogNear = 12f
                targetFogFar = 82f

                atmosphereRed = 0.018f
                atmosphereGreen = 0.075f
                atmosphereBlue = 0.105f

                horizonGlow = 0.25f
                aerialPerspective = 0.78f
                foregroundContrast = 1.05f
                distantContrast = 0.42f
            }

            else -> {
                // Geometry: clearer silhouettes and restrained haze.
                targetFogNear = 22f
                targetFogFar = 115f

                atmosphereRed = 0.055f
                atmosphereGreen = 0.035f
                atmosphereBlue = 0.125f

                horizonGlow = 0.30f
                aerialPerspective = 0.58f
                foregroundContrast = 1.12f
                distantContrast = 0.62f
            }
        }
    }

    /**
     * Call once per frame.
     */
    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0.001f, 0.05f)
        elapsed += dt

        fogNear = damp(fogNear, targetFogNear, 1.2f, dt)
        fogFar = damp(fogFar, targetFogFar, 1.0f, dt)

        val slowWave = 0.5f + 0.5f * sin(elapsed * 0.12f)
        val secondaryWave = 0.5f + 0.5f * sin(
            elapsed * 0.075f + 1.7f
        )

        // Audio influences atmosphere gently, never flashes.
        val audioEnergy = (
            audioBass * 0.25f +
            audioMids * 0.45f +
            audioHighs * 0.30f
        ).coerceIn(0f, 1f)

        horizonGlow = (
            horizonGlow +
            slowWave * 0.025f +
            audioEnergy * 0.045f
        ).coerceIn(0.08f, 0.48f)

        lightIntensity = (
            0.48f +
            secondaryWave * 0.09f +
            audioEnergy * 0.07f
        ).coerceIn(0.35f, 0.72f)

        atmosphereDrift = (
            sin(elapsed * 0.035f) * 0.5f +
            sin(elapsed * 0.021f + 2f) * 0.5f
        )

        // Very slow directional lighting movement.
        lightDirectionX = -0.35f +
            cos(elapsed * 0.035f) * 0.08f

        lightDirectionY = 0.78f +
            sin(elapsed * 0.027f) * 0.035f

        lightDirectionZ = 0.50f

        normalizeLightDirection()
    }

    private fun normalizeLightDirection() {
        val length = kotlin.math.sqrt(
            lightDirectionX * lightDirectionX +
            lightDirectionY * lightDirectionY +
            lightDirectionZ * lightDirectionZ
        ).coerceAtLeast(0.0001f)

        lightDirectionX /= length
        lightDirectionY /= length
        lightDirectionZ /= length
    }

    fun reset() {
        elapsed = 0f

        audioBass = 0f
        audioMids = 0f
        audioHighs = 0f

        realm = 0

        applyRealmTargets()

        fogNear = targetFogNear
        fogFar = targetFogFar

        lightIntensity = 0.55f
        atmosphereDrift = 0f

        lightDirectionX = -0.35f
        lightDirectionY = 0.78f
        lightDirectionZ = 0.50f

        normalizeLightDirection()
    }

    private fun damp(
        current: Float,
        target: Float,
        response: Float,
        dt: Float
    ): Float {
        val blend = (
            1f - exp(-response * dt)
        ).coerceIn(0f, 1f)

        return current + (target - current) * blend
    }
}
