package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos

/**
 * Manages transitions between generated realms.
 *
 * It does not generate geometry or issue GL calls.
 * It provides a stable transition state for the renderer.
 */
class LuminousRealmTransition {

    enum class Realm {
        LANDSCAPE,
        FOREST,
        GEOMETRY,
        MANDELBULB
    }

    data class State(
        val currentRealm: Realm,
        val nextRealm: Realm,
        val currentDestinationId: Int,
        val nextDestinationId: Int,
        val currentSeed: Int,
        val nextSeed: Int,
        val currentOpacity: Float,
        val nextOpacity: Float,
        val atmosphereBlend: Float,
        val prepareNextWorld: Boolean,
        val transitionActive: Boolean
    )

    private var currentId = -1
    private var nextId = -1

    private var currentRealm = Realm.LANDSCAPE
    private var nextRealm = Realm.FOREST

    private var currentSeed = 0
    private var nextSeed = 0

    private var transitionProgress = 0f
    private var transitionDuration = 5.5f
    private var transitionActive = false

    private var preparedNext = false

    companion object {
        private const val PREPARE_AHEAD = 0.62f
    }

    /**
     * Call when the journey director supplies a new destination.
     */
    fun observeDestination(
        destination: LuminousJourneyDirector.Destination
    ) {
        if (destination.id == currentId) return

        if (currentId < 0) {
            currentId = destination.id
            currentRealm = destination.realm.toRealm()
            currentSeed = destination.seed
            nextId = -1
            return
        }

        // Ignore duplicate notifications while a transition is active.
        if (transitionActive && destination.id == nextId) return

        nextId = destination.id
        nextRealm = destination.realm.toRealm()
        nextSeed = destination.seed

        transitionProgress = 0f
        transitionActive = true
        preparedNext = false
    }

    /**
     * Advance transition timing.
     */
    fun update(dtSeconds: Float): State {
        val dt = dtSeconds.coerceIn(0f, 0.05f)

        if (transitionActive) {
            transitionProgress = (
                transitionProgress + dt / transitionDuration
            ).coerceIn(0f, 1f)

            if (transitionProgress >= 1f) {
                currentId = nextId
                currentRealm = nextRealm
                currentSeed = nextSeed

                nextId = -1
                transitionProgress = 0f
                transitionActive = false
                preparedNext = false
            }
        }

        val p = smooth(transitionProgress)

        val currentOpacity: Float
        val nextOpacity: Float

        if (transitionActive) {
            // Crossfade with a gentle overlap.
            currentOpacity = 1f - p
            nextOpacity = p
        } else {
            currentOpacity = 1f
            nextOpacity = 0f
        }

        val prepare = transitionActive &&
            transitionProgress >= PREPARE_AHEAD &&
            !preparedNext

        if (prepare) preparedNext = true

        return State(
            currentRealm = currentRealm,
            nextRealm = if (transitionActive) nextRealm else currentRealm,
            currentDestinationId = currentId,
            nextDestinationId = if (transitionActive) nextId else currentId,
            currentSeed = currentSeed,
            nextSeed = if (transitionActive) nextSeed else currentSeed,
            currentOpacity = currentOpacity,
            nextOpacity = nextOpacity,
            atmosphereBlend = p,
            prepareNextWorld = prepare,
            transitionActive = transitionActive
        )
    }

    fun reset() {
        currentId = -1
        nextId = -1
        currentRealm = Realm.LANDSCAPE
        nextRealm = Realm.FOREST
        currentSeed = 0
        nextSeed = 0
        transitionProgress = 0f
        transitionActive = false
        preparedNext = false
    }

    private fun smooth(value: Float): Float {
        val p = value.coerceIn(0f, 1f)
        return (1f - cos(p * PI.toFloat())) * 0.5f
    }

    private fun LuminousJourneyDirector.Realm.toRealm(): Realm {
        return when (this) {
            LuminousJourneyDirector.Realm.LANDSCAPE -> Realm.LANDSCAPE
            LuminousJourneyDirector.Realm.FOREST -> Realm.FOREST
            LuminousJourneyDirector.Realm.GEOMETRY -> Realm.GEOMETRY
            LuminousJourneyDirector.Realm.MANDELBULB -> Realm.MANDELBULB
        }
    }
}
