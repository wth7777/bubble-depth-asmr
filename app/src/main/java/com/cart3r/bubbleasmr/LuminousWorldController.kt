package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.JourneySnapshot
import com.cart3r.bubbleasmr.luminous.RealmJourneyEngine
import com.cart3r.bubbleasmr.luminous.RealmType
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class LuminousWorldFrame(
    val journey: JourneySnapshot,
    val world: RealmWorld,
    val interaction: RealmInteractionFrame,
    val audio: RealmAudioFrame,
    val worldTime: Float,
    val ambientIntensity: Float,
    val qualityScale: Float,
    val destinationChanged: Boolean
)

class LuminousWorldController(
    private val seed: Long = System.nanoTime()
) {
    private val journey = RealmJourneyEngine()
    private val interactions = RealmInteractionEngine()
    private val audio = RealmAudioEngine()

    private val random = Random(seed)

    private var currentWorld: RealmWorld? = null
    private var currentSeed = seed
    private var worldTime = 0f

    private var previousDestinationId = -1
    private var ambientIntensity = 0.35f
    private var qualityScale = 1f

    private var lastFrame: LuminousWorldFrame? = null

    init {
        generateInitialWorld()
    }

    private fun generateInitialWorld() {
        val structure = WorldStructure.LANDSCAPE
        currentWorld = RealmWorldGenerator.generate(
            structure,
            currentSeed
        )
        interactions.setRealm(structure)
    }

    fun setAudioLevels(
        bass: Float,
        mids: Float,
        highs: Float
    ) {
        audio.setAudioLevels(bass, mids, highs)
    }

    fun setSteering(x: Float, y: Float) {
        journey.steer(x, y)
        interactions.setSteering(x, y)
    }

    fun releaseSteering() {
        journey.steer(0f, 0f)
        interactions.releaseSteering()
    }

    fun onTouch(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        pressure: Float,
        held: Boolean
    ) {
        val frameTime = worldTime

        interactions.onTouch(
            RealmTouchEvent(
                x = x,
                y = y,
                deltaX = dx,
                deltaY = dy,
                pressure = pressure,
                held = held,
                timestamp = frameTime
            )
        )

        // Camera influence is deliberately separate from
        // the world effect created by the same gesture.
        if (held) {
            journey.steer(
                dx * 1.8f,
                dy * 1.8f
            )
        }
    }

    fun setQuality(scale: Float) {
        qualityScale = scale.coerceIn(0.45f, 1f)
    }

    fun update(deltaSeconds: Float): LuminousWorldFrame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        worldTime += dt

        val journeyFrame = journey.update(dt)
        val audioFrame = audio.update(dt)
        val interactionFrame = interactions.update(dt)

        val destinationId =
            journeyFrame.destination.id

        val changed = destinationId != previousDestinationId

        if (changed) {
            previousDestinationId = destinationId

            val newStructure = when (
                journeyFrame.destination.realm
            ) {
                RealmType.LANDSCAPE ->
                    WorldStructure.LANDSCAPE

                RealmType.FOREST ->
                    WorldStructure.FOREST

                RealmType.GEOMETRY ->
                    WorldStructure.GEOMETRY

                RealmType.MANDELBULB ->
                    WorldStructure.MANDELBULB

                else -> WorldStructure.LANDSCAPE
            }

            currentSeed = nextSeed()

            currentWorld = RealmWorldGenerator.generate(
                newStructure,
                currentSeed
            )

            interactions.setRealm(newStructure)
        }

        val energy = audioFrame.energy

        ambientIntensity +=
            ((0.25f + energy * 0.35f) - ambientIntensity) *
                min(1f, dt * 0.8f)

        val frame = LuminousWorldFrame(
            journey = journeyFrame,
            world = currentWorld!!,
            interaction = interactionFrame,
            audio = audioFrame,
            worldTime = worldTime,
            ambientIntensity = ambientIntensity,
            qualityScale = qualityScale,
            destinationChanged = changed
        )

        lastFrame = frame
        return frame
    }

    fun resetAudio() {
        audio.reset()
    }

    private fun nextSeed(): Long {
        return random.nextLong()
    }
}
