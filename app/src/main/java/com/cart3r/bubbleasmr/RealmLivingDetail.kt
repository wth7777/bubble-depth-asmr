package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Supplies bounded, smoothly changing detail controls for Luminous Realms.
 *
 * This class performs no rendering, mesh generation, allocations during
 * update(), or OpenGL operations. Its output can be consumed by the active
 * scene driver and renderer.
 */
class RealmLivingDetail {

    data class Frame(
        val time: Float,
        val terrainFlow: Float,
        val branchBreath: Float,
        val geometryUnfold: Float,
        val particleDrift: Float,
        val detailGlow: Float,
        val audioMotion: Float
    )

    companion object {
        const val LANDSCAPE = 0
        const val FOREST = 1
        const val GEOMETRY = 2

        private const val MAX_DELTA = 0.05f
        private const val TWO_PI = (PI * 2.0).toFloat()
    }

    private var elapsed = 0f
    private var realm = LANDSCAPE

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f

    private var terrainFlow = 0f
    private var branchBreath = 0f
    private var geometryUnfold = 0f
    private var particleDrift = 0f
    private var detailGlow = 0.25f
    private var audioMotion = 0f

    private var targetTerrain = 0f
    private var targetBreath = 0f
    private var targetUnfold = 0f
    private var targetParticle = 0f
    private var targetGlow = 0.25f

    private val output = Frame(
        time = 0f,
        terrainFlow = 0f,
        branchBreath = 0f,
        geometryUnfold = 0f,
        particleDrift = 0f,
        detailGlow = 0.25f,
        audioMotion = 0f
    )

    fun setRealm(value: Int) {
        realm = value.coerceIn(LANDSCAPE, GEOMETRY)
    }

    fun setAudioLevels(
        bassLevel: Float,
        midLevel: Float,
        highLevel: Float
    ) {
        bass = bassLevel.coerceIn(0f, 1f)
        mids = midLevel.coerceIn(0f, 1f)
        highs = highLevel.coerceIn(0f, 1f)
    }

    fun update(deltaSeconds: Float): Frame {
        val dt = deltaSeconds.coerceIn(0f, MAX_DELTA)
        elapsed += dt

        val slowWave = wave(elapsed * 0.16f)
        val mediumWave = wave(elapsed * 0.31f + 1.7f)
        val fineWave = wave(elapsed * 0.73f + 3.1f)

        val audioEnergy = (
            bass * 0.46f +
            mids * 0.34f +
            highs * 0.20f
        ).coerceIn(0f, 1f)

        audioMotion = damp(
            audioMotion,
            audioEnergy,
            2.2f,
            dt
        )

        when (realm) {
            LANDSCAPE -> {
                targetTerrain = 0.16f + slowWave * 0.12f +
                    bass * 0.12f

                targetBreath = 0.025f
                targetUnfold = 0.025f

                targetParticle = 0.12f + fineWave * 0.08f +
                    highs * 0.10f

                targetGlow = 0.25f + mids * 0.10f +
                    bass * 0.08f
            }

            FOREST -> {
                targetTerrain = 0.025f

                targetBreath = 0.13f + slowWave * 0.12f +
                    mids * 0.10f

                targetUnfold = 0.08f + mediumWave * 0.07f

                targetParticle = 0.16f + fineWave * 0.10f +
                    highs * 0.12f

                targetGlow = 0.28f + highs * 0.12f +
                    mids * 0.08f
            }

            GEOMETRY -> {
                targetTerrain = 0.025f
                targetBreath = 0.025f

                targetUnfold = 0.13f + mediumWave * 0.12f +
                    bass * 0.10f

                targetParticle = 0.10f + fineWave * 0.08f +
                    highs * 0.10f

                targetGlow = 0.27f + bass * 0.12f +
                    highs * 0.10f
            }
        }

        terrainFlow = damp(terrainFlow, targetTerrain, 1.4f, dt)
        branchBreath = damp(branchBreath, targetBreath, 1.2f, dt)
        geometryUnfold = damp(geometryUnfold, targetUnfold, 1.3f, dt)
        particleDrift = damp(particleDrift, targetParticle, 1.5f, dt)
        detailGlow = damp(detailGlow, targetGlow, 1.8f, dt)

        return Frame(
            time = elapsed,
            terrainFlow = terrainFlow.coerceIn(0f, 0.55f),
            branchBreath = branchBreath.coerceIn(0f, 0.55f),
            geometryUnfold = geometryUnfold.coerceIn(0f, 0.55f),
            particleDrift = particleDrift.coerceIn(0f, 0.55f),
            detailGlow = detailGlow.coerceIn(0f, 0.8f),
            audioMotion = audioMotion.coerceIn(0f, 1f)
        )
    }

    fun reset() {
        elapsed = 0f
        bass = 0f
        mids = 0f
        highs = 0f

        terrainFlow = 0f
        branchBreath = 0f
        geometryUnfold = 0f
        particleDrift = 0f
        detailGlow = 0.25f
        audioMotion = 0f

        targetTerrain = 0f
        targetBreath = 0f
        targetUnfold = 0f
        targetParticle = 0f
        targetGlow = 0.25f
    }

    private fun wave(value: Float): Float {
        return (sin(value.toDouble() % TWO_PI).toFloat() + 1f) * 0.5f
    }

    private fun damp(
        current: Float,
        target: Float,
        response: Float,
        dt: Float
    ): Float {
        val amount = (1f - kotlin.math.exp(-response * dt))
            .coerceIn(0f, 1f)

        return current + (target - current) * amount
    }
}
