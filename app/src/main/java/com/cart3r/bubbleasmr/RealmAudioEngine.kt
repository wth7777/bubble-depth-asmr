package com.cart3r.bubbleasmr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class RealmAudioFrame(
    val bass: Float,
    val mids: Float,
    val highs: Float,
    val energy: Float,
    val bassPulse: Float,
    val movement: Float,
    val structuralGrowth: Float,
    val detail: Float,
    val atmosphericGlow: Float,
    val colorShift: Float,
    val musicalChange: Float
)

class RealmAudioEngine {

    private var inputBass = 0f
    private var inputMids = 0f
    private var inputHighs = 0f

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f

    private var previousBass = 0f
    private var previousEnergy = 0f

    private var bassPulse = 0f
    private var movement = 0f
    private var structuralGrowth = 0f
    private var detail = 0f
    private var atmosphericGlow = 0f
    private var colorShift = 0f
    private var musicalChange = 0f

    private var elapsed = 0f

    /**
     * Receives normalized audio-band levels.
     * Expected range: 0..1.
     *
     * This is an adapter boundary. The existing
     * FractalAudioBus remains responsible for audio capture.
     */
    @Synchronized
    fun setAudioLevels(
        bass: Float,
        mids: Float,
        highs: Float
    ) {
        inputBass = sanitize(bass)
        inputMids = sanitize(mids)
        inputHighs = sanitize(highs)
    }

    /**
     * Advance once per rendered frame.
     */
    @Synchronized
    fun update(deltaSeconds: Float): RealmAudioFrame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        elapsed += dt

        previousBass = bass

        bass = smooth(
            bass, inputBass, dt,
            attack = 8f, release = 2.0f
        )

        mids = smooth(
            mids, inputMids, dt,
            attack = 6f, release = 1.8f
        )

        highs = smooth(
            highs, inputHighs, dt,
            attack = 10f, release = 3.0f
        )

        val energy = (
            bass * 0.48f +
            mids * 0.34f +
            highs * 0.18f
        ).coerceIn(0f, 1f)

        // Detect meaningful bass increases without
        // turning every small fluctuation into a beat.
        val bassRise = max(0f, bass - previousBass)

        if (bassRise > 0.035f) {
            bassPulse = max(
                bassPulse,
                (bassRise * 5.5f).coerceIn(0f, 1f)
            )
        }

        bassPulse = decay(
            bassPulse, dt, 2.8f
        )

        // Broad environmental movement.
        movement = smooth(
            movement,
            bass * 0.85f + energy * 0.15f,
            dt,
            attack = 2.5f,
            release = 1.0f
        )

        // Organic structural response.
        structuralGrowth = smooth(
            structuralGrowth,
            mids * 0.8f + bass * 0.2f,
            dt,
            attack = 2.0f,
            release = 0.65f
        )

        // Fine detail and luminous particles.
        detail = smooth(
            detail,
            highs * 0.85f + mids * 0.15f,
            dt,
            attack = 5f,
            release = 1.7f
        )

        // Atmospheric light follows overall musical energy.
        atmosphericGlow = smooth(
            atmosphericGlow,
            energy,
            dt,
            attack = 1.5f,
            release = 0.8f
        )

        // Musical change is based on a gradual difference
        // in the overall energy envelope.
        val energyChange = abs(energy - previousEnergy)

        musicalChange = max(
            musicalChange * kotlin.math.exp(-dt * 1.8f),
            (energyChange * 3.5f).coerceIn(0f, 1f)
        )

        previousEnergy = energy

        // Slow color evolution rather than flashing.
        colorShift = (
            0.5f +
            sin(elapsed * 0.075f + mids * 1.7f) * 0.22f +
            bass * 0.12f +
            highs * 0.08f
        ).coerceIn(0f, 1f)

        return RealmAudioFrame(
            bass = bass,
            mids = mids,
            highs = highs,
            energy = energy,
            bassPulse = bassPulse,
            movement = movement,
            structuralGrowth = structuralGrowth,
            detail = detail,
            atmosphericGlow = atmosphericGlow,
            colorShift = colorShift,
            musicalChange = musicalChange
        )
    }

    @Synchronized
    fun reset() {
        inputBass = 0f
        inputMids = 0f
        inputHighs = 0f

        bass = 0f
        mids = 0f
        highs = 0f

        previousBass = 0f
        previousEnergy = 0f

        bassPulse = 0f
        movement = 0f
        structuralGrowth = 0f
        detail = 0f
        atmosphericGlow = 0f
        musicalChange = 0f
    }

    private fun smooth(
        current: Float,
        target: Float,
        dt: Float,
        attack: Float,
        release: Float
    ): Float {
        val rate =
            if (target > current) attack else release

        val amount = 1f - kotlin.math.exp(-rate * dt)

        return current + (target - current) * amount
    }

    private fun decay(
        value: Float,
        dt: Float,
        rate: Float
    ): Float {
        return value * kotlin.math.exp(-rate * dt)
    }

    private fun sanitize(value: Float): Float {
        return if (value.isFinite()) {
            value.coerceIn(0f, 1f)
        } else {
            0f
        }
    }
}
