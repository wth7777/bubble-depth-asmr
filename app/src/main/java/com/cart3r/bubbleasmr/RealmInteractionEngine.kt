package com.cart3r.bubbleasmr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class RealmInteractionType {
    TERRAIN_RIPPLE,
    TERRAIN_GRAVITY,
    TERRAIN_FLOW,
    FOREST_AWAKEN,
    FOREST_GROWTH,
    FOREST_LIGHT,
    GEOMETRY_ORBIT,
    GEOMETRY_UNFOLD,
    GEOMETRY_LINK,
    SPECIAL_RESONANCE
}

data class RealmTouchEvent(
    val x: Float,
    val y: Float,
    val deltaX: Float,
    val deltaY: Float,
    val pressure: Float,
    val held: Boolean,
    val timestamp: Float
)

data class WorldInteractionEffect(
    val type: RealmInteractionType,
    val x: Float,
    val y: Float,
    val strength: Float,
    val age: Float,
    val duration: Float,
    val seed: Float,
    val direction: Float
) {
    val normalizedAge: Float
        get() = (age / duration).coerceIn(0f, 1f)

    val envelope: Float
        get() {
            val t = normalizedAge
            val fadeIn = min(1f, t * 7f)
            val fadeOut = 1f - t * t
            return fadeIn * fadeOut
        }

    val alive: Boolean
        get() = age < duration
}

data class RealmInteractionFrame(
    val effects: List<WorldInteractionEffect>,
    val terrainBend: Float,
    val terrainFlow: Float,
    val forestGrowth: Float,
    val forestLight: Float,
    val geometryUnfold: Float,
    val geometryOrbit: Float,
    val specialResonance: Float,
    val cameraSteerX: Float,
    val cameraSteerY: Float
)

class RealmInteractionEngine(
    private val maxEffects: Int = 32
) {
    private val effects =
        ArrayList<WorldInteractionEffect>(maxEffects)

    private var activeRealm = WorldStructure.LANDSCAPE

    private var steeringX = 0f
    private var steeringY = 0f

    private var terrainBend = 0f
    private var terrainFlow = 0f
    private var forestGrowth = 0f
    private var forestLight = 0f
    private var geometryUnfold = 0f
    private var geometryOrbit = 0f
    private var specialResonance = 0f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchHeld = false
    private var holdDuration = 0f
    private var effectSeed = 1f

    fun setRealm(realm: WorldStructure) {
        if (activeRealm == realm) return

        activeRealm = realm
        holdDuration = 0f
        touchHeld = false

        // Existing effects are allowed to fade naturally.
        // A realm transition does not erase the world abruptly.
    }

    /**
     * Steering is independent of world interaction.
     * Inputs are normalized to -1..1.
     */
    fun setSteering(x: Float, y: Float) {
        steeringX = x.coerceIn(-1f, 1f)
        steeringY = y.coerceIn(-1f, 1f)
    }

    fun releaseSteering() {
        steeringX = 0f
        steeringY = 0f
    }

    fun onTouch(event: RealmTouchEvent) {
        val x = event.x.coerceIn(-1f, 1f)
        val y = event.y.coerceIn(-1f, 1f)

        val pressure = event.pressure.coerceIn(0f, 1f)

        if (event.held) {
            if (!touchHeld) {
                holdDuration = 0f
                createTapEffect(x, y, pressure)
            }

            touchHeld = true
            holdDuration += 0.016f

            updateHeldInteraction(
                x, y, pressure,
                event.deltaX, event.deltaY
            )
        } else {
            if (touchHeld) {
                createReleaseEffect(
                    lastTouchX,
                    lastTouchY,
                    pressure
                )
            }

            touchHeld = false
            holdDuration = 0f
        }

        lastTouchX = x
        lastTouchY = y
    }

    private fun createTapEffect(
        x: Float,
        y: Float,
        pressure: Float
    ) {
        val effect = when (activeRealm) {
            WorldStructure.LANDSCAPE ->
                WorldInteractionEffect(
                    RealmInteractionType.TERRAIN_RIPPLE,
                    x, y, 0.8f + pressure * 0.2f,
                    0f, 8f, nextSeed(), 0f
                )
            WorldStructure.FOREST ->
                WorldInteractionEffect(
                    RealmInteractionType.FOREST_AWAKEN,
                    x, y, 1f, 0f, 12f,
                    nextSeed(), 0f
                )

            WorldStructure.GEOMETRY ->
                WorldInteractionEffect(
                    RealmInteractionType.GEOMETRY_LINK,
                    x, y, 1f, 0f, 10f,
                    nextSeed(), 0f
                )

            WorldStructure.MANDELBULB ->
                WorldInteractionEffect(
                    RealmInteractionType.SPECIAL_RESONANCE,
                    x, y, 1f, 0f, 14f,
                    nextSeed(), 0f
                )
        }

        addEffect(effect)
    }

    private fun updateHeldInteraction(
        x: Float,
        y: Float,
        pressure: Float,
        dx: Float,
        dy: Float
    ) {
        val strength =
            (pressure * 0.65f +
                min(holdDuration / 2.5f, 0.35f))
                .coerceIn(0f, 1f)

        when (activeRealm) {
            WorldStructure.LANDSCAPE -> {
                terrainBend = max(
                    terrainBend,
                    strength
                )

                if (abs(dx) + abs(dy) > 0.001f) {
                    addEffect(
                        WorldInteractionEffect(
                            RealmInteractionType.TERRAIN_FLOW,
                            x, y, strength * 0.65f,
                            0f, 5f, nextSeed(),
                            dx - dy
                        )
                    )
                }

                if (holdDuration > 0.5f) {
                    addEffect(
                        WorldInteractionEffect(
                            RealmInteractionType.TERRAIN_GRAVITY,
                            x, y, strength,
                            0f, 6f, nextSeed(), 0f
                        )
                    )
                }
            }

            WorldStructure.FOREST -> {
                forestLight = max(
                    forestLight,
                    strength
                )

                if (holdDuration > 0.25f) {
                    forestGrowth = max(
                        forestGrowth,
                        strength
                    )
                }
            }

            WorldStructure.GEOMETRY -> {
                geometryOrbit = max(
                    geometryOrbit,
                    strength
                )

                if (holdDuration > 0.4f) {
                    geometryUnfold = max(
                        geometryUnfold,
                        strength
                    )
                }
            }

            WorldStructure.MANDELBULB -> {
                specialResonance = max(
                    specialResonance,
                    strength
                )
            }
        }
    }

    private fun createReleaseEffect(
        x: Float,
        y: Float,
        pressure: Float
    ) {
        val type = when (activeRealm) {
            WorldStructure.LANDSCAPE ->
                RealmInteractionType.TERRAIN_FLOW

            WorldStructure.FOREST ->
                RealmInteractionType.FOREST_LIGHT

            WorldStructure.GEOMETRY ->
                RealmInteractionType.GEOMETRY_UNFOLD

            WorldStructure.MANDELBULB ->
                RealmInteractionType.SPECIAL_RESONANCE
        }

        addEffect(
            WorldInteractionEffect(
                type, x, y,
                (0.45f + pressure * 0.45f)
                    .coerceIn(0f, 1f),
                0f, 15f,
                nextSeed(),
                lastTouchX - lastTouchY
            )
        )
    }

    fun update(deltaSeconds: Float): RealmInteractionFrame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)

        var i = effects.lastIndex

        while (i >= 0) {
            val old = effects[i]
            val updated = old.copy(age = old.age + dt)
            if (!updated.alive) {
                effects.removeAt(i)
            } else {
                effects[i] = updated
            }

            i--
        }

        terrainBend = decay(terrainBend, dt, 0.8f)
        terrainFlow = decay(terrainFlow, dt, 0.7f)
        forestGrowth = decay(forestGrowth, dt, 0.12f)
        forestLight = decay(forestLight, dt, 0.35f)
        geometryUnfold = decay(geometryUnfold, dt, 0.2f)
        geometryOrbit = decay(geometryOrbit, dt, 0.45f)
        specialResonance = decay(specialResonance, dt, 0.25f)

        return RealmInteractionFrame(
            effects.toList(),
            terrainBend,
            terrainFlow,
            forestGrowth,
            forestLight,
            geometryUnfold,
            geometryOrbit,
            specialResonance,
            steeringX,
            steeringY
        )
    }

    private fun decay(
        value: Float,
        dt: Float,
        rate: Float
    ): Float {
        return value * (1f - rate * dt)
    }

    private fun addEffect(
        effect: WorldInteractionEffect
    ) {
        if (effects.size >= maxEffects) {
            effects.removeAt(0)
        }

        effects.add(effect)
    }

    private fun nextSeed(): Float {
        effectSeed += 1.618034f
        return (sin(effectSeed * 12.9898f) * 43758.5453f)
            .let { it - kotlin.math.floor(it) }
    }
}
