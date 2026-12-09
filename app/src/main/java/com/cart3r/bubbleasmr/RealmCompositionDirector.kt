package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Creates a stable visual composition for each Luminous Realms destination.
 *
 * CPU-only controller. It does not generate meshes, allocate GPU resources,
 * or perform OpenGL operations.
 */
class RealmCompositionDirector {

    data class Composition(
        val focalX: Float,
        val focalY: Float,
        val focalScale: Float,
        val foregroundWeight: Float,
        val middleWeight: Float,
        val horizonWeight: Float,
        val asymmetry: Float,
        val lightingBalance: Float,
        val reveal: Float,
        val atmosphere: Float,
        val seed: Int
    )

    companion object {
        const val LANDSCAPE = 0
        const val FOREST = 1
        const val GEOMETRY = 2

        private const val MAX_DELTA = 0.05f
        private const val TWO_PI = (PI * 2.0).toFloat()
    }

    private var destinationId = -1
    private var realm = LANDSCAPE
    private var elapsed = 0f

    private var current: Composition? = null
    private var outgoing: Composition? = null
    private var target: Composition? = null

    private var reveal = 0f
    private var lighting = 0.5f
    private var atmosphere = 0.5f

    private var transitionProgress = 1f

    /**
     * Select a destination once when it becomes active.
     * Repeated calls for the same destination are ignored.
     */
    fun selectDestination(
        newDestinationId: Int,
        newRealm: Int
    ) {
        if (newDestinationId == destinationId &&
            newRealm == realm &&
            target != null
        ) {
            return
        }

        outgoing = current ?: target
        destinationId = newDestinationId
        realm = newRealm.coerceIn(LANDSCAPE, GEOMETRY)

        val seed = mix(
            newDestinationId * 73856093 xor
                (realm + 1) * 19349663
        )

        val randomA = unitHash(seed)
        val randomB = unitHash(seed xor 0x45d9f3b)
        val randomC = unitHash(seed xor 0x119de1f3)

        val focalX = when (realm) {
            LANDSCAPE -> -0.28f + randomA * 0.56f
            FOREST -> -0.20f + randomA * 0.40f
            else -> -0.12f + randomA * 0.24f
        }

        val focalY = when (realm) {
            LANDSCAPE -> 0.02f + randomB * 0.18f
            FOREST -> -0.12f + randomB * 0.24f
            else -> -0.08f + randomB * 0.16f
        }

        val focalScale = when (realm) {
            LANDSCAPE -> 0.82f + randomC * 0.35f
            FOREST -> 0.90f + randomC * 0.30f
            else -> 0.78f + randomC * 0.34f
        }

        val composition = when (realm) {
            LANDSCAPE -> Composition(
                focalX, focalY, focalScale,
                0.48f, 0.34f, 0.18f,
                0.35f + randomA * 0.30f,
                0.5f, 0f, 0.48f, seed
            )

            FOREST -> Composition(
                focalX, focalY, focalScale,
                0.30f, 0.48f, 0.22f,
                0.40f + randomB * 0.30f,
                0.55f, 0f, 0.58f, seed
            )

            else -> Composition(
                focalX, focalY, focalScale,
                0.22f, 0.48f, 0.30f,
                0.25f + randomC * 0.25f,
                0.5f, 0f, 0.42f, seed
            )
        }

        target = composition
        reveal = 0f
        transitionProgress = 0f
    }

    /**
     * Advance reveal, lighting and atmosphere smoothly.
     */
    fun update(
        deltaSeconds: Float,
        revealInput: Float,
        audioEnergy: Float
    ): Composition {
        val dt = deltaSeconds.coerceIn(0f, MAX_DELTA)
        elapsed += dt

        val desiredReveal = revealInput.coerceIn(0f, 1f)

        reveal = damp(
            reveal,
            desiredReveal,
            1.5f,
            dt
        )
val energy = audioEnergy.coerceIn(0f, 1f)
        val slowCycle = wave(elapsed * 0.075f)
        val lightingTarget = (
            0.44f + slowCycle * 0.12f + energy * 0.08f
        ).coerceIn(0.25f, 0.78f)

        val atmosphereTarget = (
            0.38f + slowCycle * 0.10f + energy * 0.10f
        ).coerceIn(0.20f, 0.75f)

        lighting = damp(lighting, lightingTarget, 0.55f, dt)
        atmosphere = damp(atmosphere, atmosphereTarget, 0.45f, dt)

        transitionProgress = damp(
            transitionProgress,
            1f,
            0.8f,
            dt
        )

        val destination = target ?: defaultComposition()

        val updatedTarget = destination.copy(
            reveal = reveal,
            lightingBalance = lighting,
            atmosphere = atmosphere
        )

        val previous = outgoing

        val result = if (previous != null &&
            transitionProgress < 0.999f
        ) {
            blend(
                previous,
                updatedTarget,
                smoothStep(transitionProgress)
            )
        } else {
            updatedTarget
        }

        current = result
        if (transitionProgress >= 0.999f) {
            outgoing = null
        }

        return result
    }

    fun snapshot(): Composition {
        return current ?: target ?: defaultComposition()
    }

    fun reset() {
        destinationId = -1
        elapsed = 0f
        reveal = 0f
        lighting = 0.5f
        atmosphere = 0.5f
        transitionProgress = 1f
        current = null
        outgoing = null
        target = null
    }

    private fun defaultComposition() = Composition(
        focalX = 0f,
        focalY = 0f,
        focalScale = 1f,
        foregroundWeight = 0.34f,
        middleWeight = 0.40f,
        horizonWeight = 0.26f,
        asymmetry = 0.3f,
        lightingBalance = lighting,
        reveal = reveal,
        atmosphere = atmosphere,
        seed = 1
    )

    private fun blend(
        a: Composition,
        b: Composition,
        t: Float
    ): Composition {
        fun mixFloat(x: Float, y: Float) = x + (y - x) * t

        return Composition(
            focalX = mixFloat(a.focalX, b.focalX),
            focalY = mixFloat(a.focalY, b.focalY),
            focalScale = mixFloat(a.focalScale, b.focalScale),
            foregroundWeight = mixFloat(
                a.foregroundWeight, b.foregroundWeight
            ),
            middleWeight = mixFloat(
                a.middleWeight, b.middleWeight
            ),
            horizonWeight = mixFloat(
                a.horizonWeight, b.horizonWeight
            ),
            asymmetry = mixFloat(a.asymmetry, b.asymmetry),
            lightingBalance = mixFloat(
                a.lightingBalance, b.lightingBalance
            ),
            reveal = mixFloat(a.reveal, b.reveal),
            atmosphere = mixFloat(a.atmosphere, b.atmosphere),
            seed = b.seed
        )
    }

    private fun wave(value: Float): Float {
        return (sin(value.toDouble() % TWO_PI).toFloat() + 1f) * 0.5f
    }

    private fun smoothStep(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun damp(
        current: Float,
        target: Float,
        response: Float,
        dt: Float
    ): Float {
        val amount = (1f - exp(-response * dt))
            .coerceIn(0f, 1f)

        return current + (target - current) * amount
    }

    private fun mix(value: Int): Int {
        var x = value
        x = (x xor (x ushr 16)) * 0x45d9f3b
        x = (x xor (x ushr 16)) * 0x45d9f3b
        return x xor (x ushr 16)
    }

    private fun unitHash(value: Int): Float {
        return (mix(value) and 0x7fffffff).toFloat() /
            0x7fffffff.toFloat()
    }
}
