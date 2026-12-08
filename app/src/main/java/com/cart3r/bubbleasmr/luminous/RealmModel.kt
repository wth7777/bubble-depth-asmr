package com.cart3r.bubbleasmr.luminous

import kotlin.math.max
import kotlin.math.min

enum class RealmType { LANDSCAPE, FOREST, GEOMETRY, MANDELBULB }
enum class JourneyPhase { DISCOVERY, APPROACH, ARRIVAL, ORBIT, REVEAL, DEPARTURE }

data class Vec2(val x: Float, val y: Float)
data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
}

data class AudioBands(
    val bass: Float = 0f,
    val mids: Float = 0f,
    val highs: Float = 0f,
    val beat: Float = 0f
) {
    fun normalized() = AudioBands(
        bass.coerceIn(0f, 1f), mids.coerceIn(0f, 1f),
        highs.coerceIn(0f, 1f), beat.coerceIn(0f, 1f)
    )
}

data class TouchEffect(
    val x: Float,
    val y: Float,
    val radius: Float,
    val energy: Float,
    val age: Float,
    val realm: RealmType,
    val dx: Float,
    val dy: Float
)

data class Destination(
    val id: Int,
    val seed: Int,
    val realm: RealmType,
    val position: Vec3,
    val scale: Float
)

data class JourneySnapshot(
    val destination: Destination,
    val phase: JourneyPhase,
    val camera: Vec3,
    val lookAt: Vec3,
    val phaseProgress: Float,
    val transition: Float,
    val audio: AudioBands,
    val touches: List<TouchEffect>,
    val userSteering: Vec2
)

internal fun Float.clamp01() = max(0f, min(1f, this))
internal fun Float.smoothStep(): Float {
    val t = clamp01()
    return t * t * (3f - 2f * t)
}
