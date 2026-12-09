package com.cart3r.bubbleasmr

import kotlin.math.exp

/**
 * Single CPU-side coordinator for the Luminous Realms scene.
 *
 * Call update() from the GL render thread.
 * Submit audio and steering through the thread-safe input methods.
 *
 * This class does not issue GL calls. The renderer consumes SceneFrame
 * and performs uploads/draws on the GL thread.
 */
class LuminousScenePipeline(
    private val worldBuilder:
        (LuminousJourneyDirector.Realm, Int) -> RealmWorld
) {
    data class SceneFrame(
        val journey: LuminousJourneyDirector.Frame,
        val camera: RealmCamera.Matrices,
        val transition: LuminousRealmTransition.State,
        val worlds: LuminousWorldCache.WorldPair,
        val elapsedSeconds: Float
    )

    private val coordinator = LuminousFrameCoordinator()
    private val transitionManager = LuminousRealmTransition()
    private val worldCache = LuminousWorldCache(maximumWorlds = 2)

    private var elapsedSeconds = 0f

    fun resize(width: Int, height: Int) {
        coordinator.resize(width, height)
    }

    fun setAudioLevels(
        bass: Float,
        mids: Float,
        highs: Float,
        musicalChange: Float
    ) {
        coordinator.setAudioLevels(
            bass,
            mids,
            highs,
            musicalChange
        )
    }

    fun setSteering(x: Float, y: Float) {
        coordinator.setSteering(x, y)
    }

    fun setDistanceInput(value: Float) {
        coordinator.setDistanceInput(value)
    }

    fun releaseSteering() {
        coordinator.releaseSteering()
    }

    /**
     * Advances all CPU-side scene systems exactly once.
     *
     * World generation occurs only when a destination first becomes
     * current, or when the transition manager requests preloading.
     */
    fun update(deltaSeconds: Float): SceneFrame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        elapsedSeconds += dt

        val cameraFrame = coordinator.update(dt)
        val journeyFrame = cameraFrame.journey

        transitionManager.observeDestination(
            journeyFrame.destination
        )

        val transitionState = transitionManager.update(dt)

        val worldPair = worldCache.prepare(
            state = transitionState,
            prepareNext = transitionState.prepareNextWorld,
            buildWorld = worldBuilder
        )

        return SceneFrame(
            journey = journeyFrame,
            camera = cameraFrame.camera,
            transition = transitionState,
            worlds = worldPair,
            elapsedSeconds = elapsedSeconds
        )
    }

    fun reset() {
        coordinator.reset()
        transitionManager.reset()
        worldCache.clear()
        elapsedSeconds = 0f
    }

    fun cachedWorldCount(): Int = worldCache.cachedWorldCount()
}
