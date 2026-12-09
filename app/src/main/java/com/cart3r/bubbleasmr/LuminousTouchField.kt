package com.cart3r.bubbleasmr

import android.opengl.Matrix
import kotlin.math.max
import kotlin.math.min

/**
 * Persistent touch effects in 3D world space.
 *
 * Realm IDs:
 * 0 = landscape
 * 1 = forest
 * 2 = geometry
 * 3 = special sculpture
 */
class LuminousTouchField(
    private val capacity: Int = 8
) {
    enum class EffectKind(val code: Float) {
        LANDSCAPE_RIPPLE(0f),
        LANDSCAPE_FLOW(1f),
        FOREST_AWAKEN(2f),
        FOREST_GROWTH(3f),
        GEOMETRY_UNFOLD(4f),
        GEOMETRY_LINK(5f),
        SPECIAL_RESONANCE(6f)
    }

    data class Sample(
        val x: Float,
        val y: Float,
        val z: Float,
        val strength: Float,
        val radius: Float,
        val age: Float,
        val kind: EffectKind
    )

    private class Effect {
        var active = false
        var held = false
        var x = 0f
        var y = 0f
        var z = 0f
        var strength = 0f
        var radius = 1f
        var age = 0f
        var holdTime = 0f
        var lifetime = 8f
        var kind = EffectKind.LANDSCAPE_RIPPLE
    }

    private val effects = Array(capacity) { Effect() }

    private val inverseMatrix = FloatArray(16)
    private val nearPoint = FloatArray(4)
    private val farPoint = FloatArray(4)

    /**
     * Begin a new touch effect.
     *
     * screenX/screenY are pixel coordinates from Android MotionEvent.
     * planeY is the world-space height where the touch should land.
     */
    @Synchronized
    fun begin(
        slot: Int,
        screenX: Float,
        screenY: Float,
        width: Int,
        height: Int,
        viewProjection: FloatArray,
        realm: Int,
        planeY: Float,
        pressure: Float = 1f
    ): Boolean {
        if (slot !in effects.indices) return false

        val effect = effects[slot]
        val point = unprojectToPlane(
            screenX,
            screenY,
            width,
            height,
            viewProjection,
            planeY
        ) ?: return false

        effect.active = true
        effect.held = true
        effect.x = point[0]
        effect.y = point[1]
        effect.z = point[2]
        effect.strength = pressure.coerceIn(0.15f, 1f)
        effect.radius = radiusFor(realm)
        effect.age = 0f
        effect.holdTime = 0f
        effect.lifetime = lifetimeFor(realm)
        effect.kind = kindFor(realm, false)

        return true
    }

    /**
     * Move an existing touch.
     * The effect remains anchored to its latest world position.
     */
    @Synchronized
    fun move(
        slot: Int,
        screenX: Float,
        screenY: Float,
        width: Int,
        height: Int,
        viewProjection: FloatArray,
        realm: Int,
        planeY: Float,
        pressure: Float = 1f
    ): Boolean {
        if (slot !in effects.indices) return false

        val effect = effects[slot]
        if (!effect.active || !effect.held) return false

        val point = unprojectToPlane(
            screenX,
            screenY,
            width,
            height,
            viewProjection,
            planeY
        ) ?: return false

        effect.x = point[0]
        effect.y = point[1]
        effect.z = point[2]
        effect.strength = max(
            effect.strength,
            pressure.coerceIn(0.15f, 1f) * 0.85f
        )

        effect.kind = kindFor(
            realm,
            effect.holdTime >= 0.65f
        )

        return true
    }

    /**
     * Release the finger without removing the effect.
     * It continues evolving until its lifetime expires.
     */
    @Synchronized
    fun end(slot: Int) {
        if (slot !in effects.indices) return

        val effect = effects[slot]
        if (!effect.active) return

        effect.held = false
        effect.age = 0f
        effect.lifetime = max(effect.lifetime, 5f)
    }

    @Synchronized
    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        for (effect in effects) {
            if (!effect.active) continue

            if (effect.held) {
                effect.holdTime += dt
                effect.strength = min(
                    1f,
                    effect.strength + dt * 0.12f
                )
            } else {
                effect.age += dt

                if (effect.age >= effect.lifetime) {
                    effect.active = false
                    effect.strength = 0f
                }
            }
        }
    }

    /**
     * Copies active effects into a caller-owned FloatArray.
     *
     * Eight floats per effect:
     * x, y, z, strength, radius, age, kind, held(0 or 1)
     *
     * Returns the number of active effects.
     */
    @Synchronized
    fun copyTo(output: FloatArray): Int {
        require(output.size >= capacity * FLOATS_PER_EFFECT)

        var count = 0

        for (effect in effects) {
            if (!effect.active) continue

            val offset = count * FLOATS_PER_EFFECT

            val fade = if (effect.held) {
                1f
            } else {
                val t = (
                    effect.age / effect.lifetime
                ).coerceIn(0f, 1f)

                val remaining = 1f - t
                remaining * remaining * (3f - 2f * remaining)
            }

            output[offset] = effect.x
            output[offset + 1] = effect.y
            output[offset + 2] = effect.z
            output[offset + 3] = effect.strength * fade
            output[offset + 4] = effect.radius
            output[offset + 5] = effect.age
            output[offset + 6] = effect.kind.code
            output[offset + 7] = if (effect.held) 1f else 0f

            count++
            if (count >= capacity) break
        }

        return count
    }

    @Synchronized
    fun clear() {
        for (effect in effects) {
            effect.active = false
            effect.held = false
            effect.strength = 0f
            effect.age = 0f
        }
    }

    private fun unprojectToPlane(
        screenX: Float,
        screenY: Float,
        width: Int,
        height: Int,
        viewProjection: FloatArray,
        planeY: Float
    ): FloatArray? {
        if (width <= 0 || height <= 0) return null
        if (viewProjection.size < 16) return null

        if (!Matrix.invertM(
                inverseMatrix,
                0,
                viewProjection,
                0
            )
        ) {
            return null
        }

        val ndcX = (2f * screenX / width) - 1f
        val ndcY = 1f - (2f * screenY / height)

        nearPoint[0] = ndcX
        nearPoint[1] = ndcY
        nearPoint[2] = -1f
        nearPoint[3] = 1f

        farPoint[0] = ndcX
        farPoint[1] = ndcY
        farPoint[2] = 1f
        farPoint[3] = 1f

        val nearWorld = FloatArray(4)
        val farWorld = FloatArray(4)

        Matrix.multiplyMV(
            nearWorld, 0,
            inverseMatrix, 0,
            nearPoint, 0
        )

        Matrix.multiplyMV(
            farWorld, 0,
            inverseMatrix, 0,
            farPoint, 0
        )

        if (nearWorld[3] == 0f || farWorld[3] == 0f) {
            return null
        }

        val nx = nearWorld[0] / nearWorld[3]
        val ny = nearWorld[1] / nearWorld[3]
        val nz = nearWorld[2] / nearWorld[3]

        val fx = farWorld[0] / farWorld[3]
        val fy = farWorld[1] / farWorld[3]
        val fz = farWorld[2] / farWorld[3]

        val dy = fy - ny
        if (kotlin.math.abs(dy) < 0.00001f) return null

        val t = (planeY - ny) / dy
        if (t < 0f || t > 1f) return null

        return floatArrayOf(
            nx + (fx - nx) * t,
            planeY,
            nz + (fz - nz) * t
        )
    }

    private fun kindFor(
        realm: Int,
        heldLongEnough: Boolean
    ): EffectKind {
        return when (realm) {
            0 -> if (heldLongEnough) {
                EffectKind.LANDSCAPE_FLOW
            } else {
                EffectKind.LANDSCAPE_RIPPLE
            }
            1 -> if (heldLongEnough) {
                EffectKind.FOREST_GROWTH
            } else {
                EffectKind.FOREST_AWAKEN
            }
            2 -> if (heldLongEnough) {
                EffectKind.GEOMETRY_UNFOLD
            } else {
                EffectKind.GEOMETRY_LINK
            }
            else -> EffectKind.SPECIAL_RESONANCE
        }
    }

    private fun radiusFor(realm: Int): Float {
        return when (realm) {
            0 -> 5.5f
            1 -> 3.5f
            2 -> 4.2f
            else -> 6f
        }
    }

    private fun lifetimeFor(realm: Int): Float {
        return when (realm) {
            0 -> 9f
            1 -> 12f
            2 -> 10f
            else -> 14f
        }
    }

    companion object {
        const val FLOATS_PER_EFFECT = 8
    }
}
