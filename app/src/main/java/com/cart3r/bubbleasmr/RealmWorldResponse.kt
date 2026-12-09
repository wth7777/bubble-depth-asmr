package com.cart3r.bubbleasmr

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Produces restrained, realm-specific environmental response.
 *
 * This class does not generate geometry or issue GL calls.
 * Its outputs are intended for existing shader uniforms.
 *
 * All update operations are allocation-free.
 */
class RealmWorldResponse {

    private var elapsed = 0f
    private var realm = 0

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f

    private var smoothedBass = 0f
    private var smoothedMids = 0f
    private var smoothedHighs = 0f

    private var beatEnvelope = 0f
    private var previousBass = 0f

    private var touchX = 0f
    private var touchY = 0f
    private var touchStrength = 0f
    private var touchAge = 10f

    var landscapeFlow = 0f
        private set

    var forestBreath = 0f
        private set

    var geometryPulse = 0f
        private set

    var ambientGlow = 0f
        private set

    var worldMotion = 0f
        private set

    var worldPulse = 0f
        private set

    var touchAfterglow = 0f
        private set

    var touchPositionX = 0f
        private set

    var touchPositionY = 0f
        private set

    /**
     * Realm 0 = landscape, 1 = forest, 2 = geometry.
     */
    fun setRealm(value: Int) {
        realm = value.coerceIn(0, 2)
    }

    /**
     * Pass the already-normalized audio values from the existing audio bus.
     */
    fun setAudio(
        bassLevel: Float,
        midsLevel: Float,
        highsLevel: Float
    ) {
        bass = bassLevel.coerceIn(0f, 1f)
        mids = midsLevel.coerceIn(0f, 1f)
        highs = highsLevel.coerceIn(0f, 1f)
    }

    /**
     * Touch coordinates must use the same normalized -1..1
     * coordinate convention as the existing touch shader.
     */
    fun setTouch(
        x: Float,
        y: Float,
        strength: Float
    ) {
        touchX = x.coerceIn(-1f, 1f)
        touchY = y.coerceIn(-1f, 1f)
        touchStrength = strength.coerceIn(0f, 1f)
        touchAge = 0f
    }

    /**
     * Called when the finger lifts. The response fades naturally.
     */
    fun releaseTouch() {
        touchStrength = 0f
    }

    /**
     * Call once per rendered frame.
     */
    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0.001f, 0.05f)
        elapsed += dt

        smoothedBass = damp(
            smoothedBass,
            bass,
            if (bass > smoothedBass) 7.0f else 2.0f,
            dt
        )

        smoothedMids = damp(
            smoothedMids,
            mids,
            if (mids > smoothedMids) 4.5f else 1.7f,
            dt
        )

        smoothedHighs = damp(
            smoothedHighs,
            highs,
            if (highs > smoothedHighs) 5.0f else 2.2f,
            dt
        )

        // Detect a rising bass event, then decay it smoothly.
        val bassRise = max(0f, smoothedBass - previousBass)
        previousBass = smoothedBass

        beatEnvelope = max(
            beatEnvelope * exp(-dt * 2.8f),
            (bassRise * 3.5f).coerceIn(0f, 0.65f)
        )

        touchAge += dt

        val touchFade = exp(-touchAge * 0.72f)
        touchAfterglow = (
            touchStrength * touchFade
        ).coerceIn(0f, 1f)

        touchPositionX = damp(
            touchPositionX,
            touchX,
            5.0f,
            dt
        )

        touchPositionY = damp(
            touchPositionY,
            touchY,
            5.0f,
            dt
        )

        val slowBreath = (
            0.5f + 0.5f * sin(elapsed * 0.19f)
        )

        val audioEnergy = (
            smoothedBass * 0.38f +
            smoothedMids * 0.42f +
            smoothedHighs * 0.20f
        ).coerceIn(0f, 1f)

        worldPulse = (
            beatEnvelope * 0.55f +
            smoothedBass * 0.12f
        ).coerceIn(0f, 0.55f)

        ambientGlow = (
            0.20f +
            audioEnergy * 0.30f +
            slowBreath * 0.08f +
            touchAfterglow * 0.12f
        ).coerceIn(0.12f, 0.68f)

        when (realm) {
            0 -> {
                // Landscapes: slow terrain-flow influence.
                landscapeFlow = (
                    0.10f +
                    smoothedMids * 0.24f +
                    smoothedBass * 0.12f +
                    slowBreath * 0.08f
                ).coerceIn(0f, 0.48f)

                forestBreath = 0f
                geometryPulse = 0f

                worldMotion = landscapeFlow
            }

            1 -> {
                // Forests: gentle branch/canopy breathing.
                forestBreath = (
                    0.10f +
                    smoothedMids * 0.22f +
                    smoothedBass * 0.10f +
                    slowBreath * 0.09f
                ).coerceIn(0f, 0.45f)

                landscapeFlow = 0f
                geometryPulse = 0f

                worldMotion = forestBreath
            }

            else -> {
                // Geometry: restrained unfolding and light response.
                geometryPulse = (
                    0.08f +
                    smoothedMids * 0.13f +
                    smoothedHighs * 0.12f +
                    worldPulse * 0.20f
                ).coerceIn(0f, 0.38f)

                landscapeFlow = 0f
                forestBreath = 0f

                worldMotion = geometryPulse
            }
        }

        // Touch adds a local afterglow, not a whole-world displacement.
        worldMotion = (
            worldMotion + touchAfterglow * 0.06f
        ).coerceIn(0f, 0.50f)
    }

    fun reset() {
        elapsed = 0f
        realm = 0

        bass = 0f
        mids = 0f
        highs = 0f

        smoothedBass = 0f
        smoothedMids = 0f
        smoothedHighs = 0f

        beatEnvelope = 0f
        previousBass = 0f

        touchX = 0f
        touchY = 0f
        touchStrength = 0f
        touchAge = 10f

        landscapeFlow = 0f
        forestBreath = 0f
        geometryPulse = 0f
        ambientGlow = 0f
        worldMotion = 0f
        worldPulse = 0f
        touchAfterglow = 0f
        touchPositionX = 0f
        touchPositionY = 0f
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
