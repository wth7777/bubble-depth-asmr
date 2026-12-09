package com.cart3r.bubbleasmr

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

class RealmTouchResponse {

    data class Frame(
        val steeringX: Float,
        val steeringY: Float,
        val steeringVelocityX: Float,
        val steeringVelocityY: Float,
        val touchX: Float,
        val touchY: Float,
        val touchStrength: Float,
        val touchAge: Float,
        val landscapeRipple: Float,
        val forestGrowth: Float,
        val geometryUnfold: Float,
        val active: Boolean
    )

    private var pointerDown = false

    private var pointerX = 0f
    private var pointerY = 0f
    private var previousX = 0f
    private var previousY = 0f

    private var steeringX = 0f
    private var steeringY = 0f
    private var velocityX = 0f
    private var velocityY = 0f

    private var effectX = 0f
    private var effectY = 0f
    private var effectStrength = 0f
    private var effectAge = 10f

    private var lastFrame = Frame(
        0f, 0f, 0f, 0f,
        0f, 0f, 0f, 10f,
        0f, 0f, 0f, false
    )

    @Synchronized
    fun pointerDown(x: Float, y: Float) {
        val nx = normalize(x)
        val ny = normalize(y)

        pointerDown = true
        pointerX = nx
        pointerY = ny
        previousX = nx
        previousY = ny

        effectX = nx
        effectY = ny
        effectStrength = max(effectStrength, 0.72f)
        effectAge = 0f
    }

    @Synchronized
    fun pointerMove(x: Float, y: Float) {
        if (!pointerDown) return

        val nx = normalize(x)
        val ny = normalize(y)

        val dx = (nx - previousX).coerceIn(-0.35f, 0.35f)
        val dy = (ny - previousY).coerceIn(-0.35f, 0.35f)

        velocityX = (velocityX * 0.55f + dx * 2.2f).coerceIn(-1f, 1f)
        velocityY = (velocityY * 0.55f + dy * 2.2f).coerceIn(-1f, 1f)

        steeringX = (steeringX + dx * 1.7f).coerceIn(-1f, 1f)
        steeringY = (steeringY + dy * 1.7f).coerceIn(-1f, 1f)

        pointerX = nx
        pointerY = ny
        previousX = nx
        previousY = ny

        effectX = nx
        effectY = ny
        effectStrength = max(effectStrength, 0.82f)
        effectAge = 0f
    }

    @Synchronized
    fun pointerUp() {
        pointerDown = false
        velocityX *= 0.72f
        velocityY *= 0.72f
    }

    @Synchronized
    fun update(dtSeconds: Float, realm: Int): Frame {
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)

        if (pointerDown) {
            val follow = smoothingAlpha(dt, 0.075f)
            steeringX += (pointerX * 0.32f - steeringX) * follow
            steeringY += (pointerY * 0.22f - steeringY) * follow
        } else {
            val recenter = exp(-dt * 0.48f)
            steeringX *= recenter
            steeringY *= recenter

            velocityX *= exp(-dt * 1.8f)
            velocityY *= exp(-dt * 1.8f)
        }

        effectAge += dt

        if (!pointerDown) {
            effectStrength *= exp(-dt * 0.62f)
        } else {
            effectStrength += (0.9f - effectStrength) *
                smoothingAlpha(dt, 0.12f)
        }

        effectStrength = effectStrength.coerceIn(0f, 1f)

        val lingering = effectStrength *
            exp(-max(0f, effectAge - 0.12f) * 0.30f)

        val landscape = if (realm == 0) lingering else 0f
        val forest = if (realm == 1) lingering else 0f
        val geometry = if (realm == 2) lingering else 0f

        lastFrame = Frame(
            steeringX = steeringX.coerceIn(-1f, 1f),
            steeringY = steeringY.coerceIn(-1f, 1f),
            steeringVelocityX = velocityX,
            steeringVelocityY = velocityY,
            touchX = effectX,
            touchY = effectY,
            touchStrength = lingering.coerceIn(0f, 1f),
            touchAge = effectAge,
            landscapeRipple = landscape,
            forestGrowth = forest,
            geometryUnfold = geometry,
            active = pointerDown
        )
return lastFrame
    }

    @Synchronized
    fun snapshot(): Frame = lastFrame

    @Synchronized
    fun reset() {
        pointerDown = false
        pointerX = 0f
        pointerY = 0f
        previousX = 0f
        previousY = 0f
        steeringX = 0f
        steeringY = 0f
        velocityX = 0f
        velocityY = 0f
        effectX = 0f
        effectY = 0f
        effectStrength = 0f
        effectAge = 10f
    }

    private fun normalize(value: Float): Float {
        if (!value.isFinite()) return 0f
        return (value * 2f - 1f).coerceIn(-1f, 1f)
    }

    private fun smoothingAlpha(dt: Float, timeConstant: Float): Float {
        return (1f - exp(-dt / timeConstant)).coerceIn(0f, 1f)
    }
}
