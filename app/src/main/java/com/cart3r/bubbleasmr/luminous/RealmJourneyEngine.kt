package com.cart3r.bubbleasmr.luminous

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Deterministic, bounded journey director.
 *
 * The camera approaches and orbits a destination from outside its bounds.
 * It never intentionally flies through the destination volume.
 */
class RealmJourneyEngine(seed: Int = 0x51A7) {
    private var randomState = if (seed == 0) 1 else seed
    private var destinationId = 0
    private var destination = makeDestination(destinationId)
    private var phase = JourneyPhase.DISCOVERY
    private var phaseTime = 0f
    private var phaseDuration = 5f
    private var camera = Vec3(0f, 3.2f, 25f)
    private var lookAt = destination.position
    private var steering = Vec2(0f, 0f)
    private var audio = AudioBands()
    private var frozen = false
    private var transition = 0f

    fun setAudio(value: AudioBands) { audio = value.normalized() }

    /** Deltas are normalized and accumulated gently, not applied as raw camera jumps. */
    fun steer(dx: Float, dy: Float) {
        steering = Vec2(
            (steering.x + dx).coerceIn(-1f, 1f),
            (steering.y + dy).coerceIn(-1f, 1f)
        )
    }

    fun holdAtSafeBoundary(hold: Boolean) { frozen = hold }

    fun update(deltaSeconds: Float): JourneySnapshot {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        if (!frozen) {
            phaseTime += dt
            val p = (phaseTime / phaseDuration).coerceIn(0f, 1f)
            transition = p
            updateCamera(p, dt)
            if (phaseTime >= phaseDuration) advancePhase()
        }
        steering = Vec2(steering.x * (1f - dt * 1.7f).coerceAtLeast(0f),
                        steering.y * (1f - dt * 1.7f).coerceAtLeast(0f))
        return JourneySnapshot(destination, phase, camera, lookAt,
            (phaseTime / phaseDuration).coerceIn(0f, 1f), transition,
            audio, emptyList(), steering)
    }

    fun currentDestination() = destination
    fun currentPhase() = phase

    private fun updateCamera(p: Float, dt: Float) {
        val a = p.smoothStep()
        val orbitAngle = (p * 2f * PI.toFloat()) + destination.id * 0.73f
        val radius = destination.scale * 2.6f + 7f
        val safeRadius = maxOf(radius, destination.scale * 2.2f + 5f)
        val orbit = Vec3(
            destination.position.x + cos(orbitAngle) * safeRadius,
            destination.position.y + 2.5f + sin(orbitAngle * 0.7f) * 1.4f,
            destination.position.z + sin(orbitAngle) * safeRadius
        )
        val approach = Vec3(destination.position.x, destination.position.y + 2f,
                            destination.position.z + safeRadius)
        val target = when (phase) {
            JourneyPhase.DISCOVERY -> Vec3(0f, 3.2f, destination.position.z + 42f)
            JourneyPhase.APPROACH -> lerp(Vec3(0f, 3.2f, destination.position.z + 42f), approach, a)
            JourneyPhase.ARRIVAL -> approach
            JourneyPhase.ORBIT, JourneyPhase.REVEAL -> orbit
            JourneyPhase.DEPARTURE -> Vec3(destination.position.x, destination.position.y + 4f,
                                           destination.position.z + safeRadius + 34f)
        }
        val steeringOffset = Vec3(steering.x * 4f, -steering.y * 2.8f, 0f)
        val bassLift = audio.bass * 0.45f
        camera = lerp(camera, target + steeringOffset + Vec3(0f, bassLift, 0f),
                      (dt * 0.8f).coerceIn(0f, 1f))
        // Keep the look target in front of the camera and outside the sculpture.
        lookAt = when (phase) {
            JourneyPhase.DISCOVERY, JourneyPhase.APPROACH, JourneyPhase.ARRIVAL,
            JourneyPhase.ORBIT, JourneyPhase.REVEAL -> destination.position
            JourneyPhase.DEPARTURE -> destination.position + Vec3(0f, 1f, -12f)
        }
    }

    private fun advancePhase() {
        phaseTime = 0f
        when (phase) {
            JourneyPhase.DISCOVERY -> setPhase(JourneyPhase.APPROACH, 13f)
            JourneyPhase.APPROACH -> setPhase(JourneyPhase.ARRIVAL, 4f)
            JourneyPhase.ARRIVAL -> setPhase(JourneyPhase.ORBIT, 14f)
            JourneyPhase.ORBIT -> setPhase(JourneyPhase.REVEAL, 7f)
            JourneyPhase.REVEAL -> setPhase(JourneyPhase.DEPARTURE, 8f)
            JourneyPhase.DEPARTURE -> {
                destinationId++
                destination = makeDestination(destinationId)
                setPhase(JourneyPhase.DISCOVERY, 5f)
            }
        }
    }

    private fun setPhase(next: JourneyPhase, duration: Float) {
        phase = next
        phaseDuration = duration
    }

    private fun makeDestination(id: Int): Destination {
        val roll = nextInt(100)
        val realm = when {
            id > 0 && id % 13 == 0 -> RealmType.MANDELBULB
            roll < 38 -> RealmType.LANDSCAPE
            roll < 70 -> RealmType.FOREST
            else -> RealmType.GEOMETRY
        }
        val x = (nextFloat() - 0.5f) * 24f
        val y = when (realm) {
            RealmType.LANDSCAPE -> -2f
            RealmType.FOREST -> 1f
            RealmType.GEOMETRY -> 2f
            RealmType.MANDELBULB -> 0f
        }
        val scale = when (realm) {
            RealmType.LANDSCAPE -> 9f
            RealmType.FOREST -> 8f
            RealmType.GEOMETRY -> 7f
            RealmType.MANDELBULB -> 5.5f
        }
        return Destination(id, randomState, realm, Vec3(x, y, -id * 110f - 70f), scale)
    }

    private fun nextInt(bound: Int): Int = (nextFloat() * bound).toInt().coerceIn(0, bound - 1)
    private fun nextFloat(): Float {
        randomState = randomState * 1664525 + 1013904223
        return ((randomState ushr 8) and 0x00FFFFFF) / 16777216f
    }

    private fun lerp(a: Vec3, b: Vec3, t: Float) =
        a + (b - a) * t.coerceIn(0f, 1f)
}
