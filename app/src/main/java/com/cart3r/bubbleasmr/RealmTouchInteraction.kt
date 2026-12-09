package com.cart3r.bubbleasmr

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Converts normalized touch input into realm-specific interaction values.
 *
 * This class does not process Android MotionEvents or issue GL calls.
 * The active view forwards its existing touch events here.
 *
 * The scene driver remains responsible for camera steering and rendering.
 */
class RealmTouchInteraction {

    companion object {
        const val MODE_LANDSCAPE = 0
        const val MODE_FOREST = 1
        const val MODE_GEOMETRY = 2

        private const val HOLD_DELAY = 0.28f
        private const val EFFECT_FADE_RATE = 0.48f
        private const val STEERING_FADE_RATE = 2.2f
        private const val MAX_DELTA = 0.05f
    }

    private var realm = MODE_LANDSCAPE
    private var elapsed = 0f
    private var holdTime = 0f

    private var pointerDown = false
    private var lastX = 0f
    private var lastY = 0f

    private var targetStrength = 0f
    private var currentStrength = 0f

    private var targetSteeringX = 0f
    private var targetSteeringY = 0f

    var positionX = 0f
        private set

    var positionY = 0f
        private set

    var effectStrength = 0f
        private set

    var steeringX = 0f
        private set

    var steeringY = 0f
        private set

    var holdInfluence = 0f
        private set

    var travelDistance = 0f
        private set

    var effectMode = MODE_LANDSCAPE
        private set

    var isActive = false
        private set

    /**
     * Set the active realm when a destination becomes active.
     */
    fun setRealm(value: Int) {
        realm = value.coerceIn(MODE_LANDSCAPE, MODE_GEOMETRY)
        effectMode = realm
    }

    /**
     * Begin a new touch interaction.
     * Coordinates must already be normalized to -1..1.
     */
    fun pointerDown(x: Float, y: Float) {
        val nx = x.coerceIn(-1f, 1f)
        val ny = y.coerceIn(-1f, 1f)

        pointerDown = true
        isActive = true

        lastX = nx
        lastY = ny

        positionX = nx
        positionY = ny

        holdTime = 0f
        travelDistance = 0f

        targetStrength = 1f
        currentStrength = max(currentStrength, 0.35f)

        effectMode = realm
    }

    /**
     * Move the active touch.
     * Movement remains bounded and does not directly move the camera.
     */
    fun pointerMove(x: Float, y: Float) {
        if (!pointerDown) return

        val nx = x.coerceIn(-1f, 1f)
        val ny = y.coerceIn(-1f, 1f)

        val dx = nx - lastX
        val dy = ny - lastY

        travelDistance = min(
            4f,
            travelDistance + kotlin.math.sqrt(dx * dx + dy * dy)
        )

        lastX = nx
        lastY = ny

        positionX = nx
        positionY = ny

        targetSteeringX = nx
        targetSteeringY = ny

        targetStrength = max(
            targetStrength,
            0.72f
        )
    }

    /**
     * Release the pointer without abruptly removing the world effect.
     */
    fun pointerUp() {
        pointerDown = false
        targetStrength = 0f
        targetSteeringX = 0f
        targetSteeringY = 0f
    }

    /**
     * Call on each frame.
     */
    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0.001f, MAX_DELTA)
        elapsed += dt

        if (pointerDown) {
            holdTime += dt
            targetStrength = 1f
        } else {
            targetStrength = 0f
        }

        val strengthResponse = if (pointerDown) {
            9f
        } else {
            EFFECT_FADE_RATE
        }

        currentStrength = damp(
            currentStrength,
            targetStrength,
            strengthResponse,
            dt
        )

        effectStrength = currentStrength.coerceIn(0f, 1f)

        val steeringResponse = if (pointerDown) {
            5f
        } else {
            STEERING_FADE_RATE
        }
steeringX = damp(
            steeringX,
            targetSteeringX,
            steeringResponse,
            dt
        )

        steeringY = damp(
            steeringY,
            targetSteeringY,
            steeringResponse,
            dt
        )

        holdInfluence = if (pointerDown) {
            smoothstep(
                ((holdTime - HOLD_DELAY) / 1.2f)
                    .coerceIn(0f, 1f)
            )
        } else {
            damp(holdInfluence, 0f, 1.5f, dt)
        }

        if (!pointerDown && effectStrength < 0.005f) {
            isActive = false
            travelDistance = 0f
        }
    }

    /**
     * A normalized hold value for shader or scene interaction.
     */
    fun holdAmount(): Float = holdInfluence

    fun reset() {
        elapsed = 0f
        holdTime = 0f

        pointerDown = false
        isActive = false

        lastX = 0f
        lastY = 0f

        targetStrength = 0f
        currentStrength = 0f

        targetSteeringX = 0f
        targetSteeringY = 0f

        positionX = 0f
        positionY = 0f

        effectStrength = 0f
        steeringX = 0f
        steeringY = 0f

        holdInfluence = 0f
        travelDistance = 0f

        effectMode = realm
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

    private fun smoothstep(value: Float): Float {
        val x = value.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }
}
