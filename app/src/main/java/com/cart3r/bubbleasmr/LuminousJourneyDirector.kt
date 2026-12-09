package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * CPU-only journey director.
 *
 * Produces a guided camera pose for RealmCamera.
 * User steering remains a separate influence inside RealmCamera.
 *
 * Coordinates: the journey progresses along negative Z.
 */
class LuminousJourneyDirector {

    enum class Phase {
        DISCOVERY,
        APPROACH,
        ARRIVAL,
        ORBIT,
        REVEAL,
        DEPARTURE
    }

    enum class Realm {
        LANDSCAPE,
        FOREST,
        GEOMETRY,
        MANDELBULB
    }

    data class Point(
        val x: Float,
        val y: Float,
        val z: Float
    )

    data class Destination(
        val id: Int,
        val realm: Realm,
        val center: Point,
        val viewingRadius: Float,
        val seed: Int
    )

    data class Frame(
        val phase: Phase,
        val destination: Destination,
        val cameraPosition: Point,
        val lookAt: Point,
        val bank: Float,
        val fieldOfView: Float,
        val travelProgress: Float,
        val revealAmount: Float,
        val orbitProgress: Float,
        val journeyTime: Float
    )

    private data class Durations(
        val discovery: Float = 3.5f,
        val approach: Float = 10f,
        val arrival: Float = 3f,
        val orbit: Float = 18f,
        val reveal: Float = 5f,
        val departure: Float = 7f
    )

    private val durations = Durations()

    private var destinationIndex = 0
    private var phase = Phase.DISCOVERY
    private var phaseTime = 0f
    private var journeyTime = 0f

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f
    private var musicalChange = 0f

    private var currentFrame: Frame? = null
    private var initialized = false

    private var orbitDirection = 1f
    private var orbitStartAngle = 0f

    private val startPosition = Point(0f, 1.8f, 12f)

    companion object {
        private const val DESTINATION_SPACING = 44f
        private const val MIN_VIEWING_RADIUS = 8.5f
        private const val MAX_DT = 0.05f
        private const val TAU = (2.0 * PI).toFloat()
    }

    /**
     * Audio values are normalized to 0..1 by the caller.
     * The journey uses them as subtle influences, not abrupt triggers.
     */
    fun setAudio(
        bass: Float,
        mids: Float,
        highs: Float,
        musicalChange: Float
    ) {
        this.bass = bass.coerceIn(0f, 1f)
        this.mids = mids.coerceIn(0f, 1f)
        this.highs = highs.coerceIn(0f, 1f)
        this.musicalChange = musicalChange.coerceIn(0f, 1f)
    }

    fun update(deltaSeconds: Float): Frame {
        val dt = deltaSeconds.coerceIn(0f, MAX_DT)

        if (!initialized) {
            initialized = true
            currentFrame = makeFrame(0f)
        }

        journeyTime += dt
        phaseTime += dt

        val phaseDuration = phaseDuration(phase)

        if (phaseTime >= phaseDuration) {
            phaseTime -= phaseDuration
            advancePhase()
        }

        val progress = smooth01(
            phaseTime / phaseDuration(phase)
        )

        val frame = makeFrame(progress)
        currentFrame = frame
        return frame
    }

    fun current(): Frame? = currentFrame

    fun reset() {
        destinationIndex = 0
        phase = Phase.DISCOVERY
        phaseTime = 0f
        journeyTime = 0f
        orbitDirection = 1f
        orbitStartAngle = 0f
        currentFrame = null
        initialized = false
    }

    private fun advancePhase() {
        phase = when (phase) {
            Phase.DISCOVERY -> Phase.APPROACH
            Phase.APPROACH -> Phase.ARRIVAL
            Phase.ARRIVAL -> Phase.ORBIT
            Phase.ORBIT -> Phase.REVEAL
            Phase.REVEAL -> Phase.DEPARTURE
            Phase.DEPARTURE -> {
                destinationIndex++
                orbitDirection = if (destinationIndex % 2 == 0) 1f else -1f
                orbitStartAngle = (destinationIndex % 4) * 0.24f
                Phase.DISCOVERY
            }
        }
    }

    private fun phaseDuration(value: Phase): Float {
        return when (value) {
            Phase.DISCOVERY -> durations.discovery
            Phase.APPROACH -> durations.approach
            Phase.ARRIVAL -> durations.arrival
            Phase.ORBIT -> durations.orbit
            Phase.REVEAL -> durations.reveal
            Phase.DEPARTURE -> durations.departure
        }
    }

    private fun makeFrame(progress: Float): Frame {
        val destination = destination(destinationIndex)
        val radius = destination.viewingRadius

        val approachPosition = Point(
            destination.center.x,
            destination.center.y + 1.8f,
            destination.center.z + radius
        )

        val approachLook = destination.center

        val orbitAngle = orbitStartAngle +
            progress * TAU * 0.72f * orbitDirection

        val orbitPosition = Point(
            destination.center.x + sin(orbitAngle) * radius,
            destination.center.y + 1.8f +
                sin(orbitAngle * 0.7f) * 0.65f,
            destination.center.z + cos(orbitAngle) * radius
        )

        val orbitLook = Point(
            destination.center.x,
            destination.center.y + 0.4f,
            destination.center.z
        )

        val departurePosition = Point(
            destination.center.x,
            destination.center.y + 1.8f,
            destination.center.z + radius
        )

        val nextDestination = destination(destinationIndex + 1)
        val nextViewingPosition = Point(
            nextDestination.center.x,
            nextDestination.center.y + 1.8f,
            nextDestination.center.z + nextDestination.viewingRadius
        )

        val position: Point
        val lookAt: Point
        val bank: Float
        val fov: Float
        val travel: Float
        val reveal: Float
        val orbit: Float

        when (phase) {
            Phase.DISCOVERY -> {
                val start = startForDestination(destinationIndex)
                val distantLook = distantAhead(start)

                position = start
                lookAt = mix(
                    distantLook,
                    approachLook,
                    smooth01(progress) * 0.25f
                )
                bank = 0.012f * sin(progress * PI.toFloat())
                fov = 52f
                travel = 0f
                reveal = 0f
                orbit = 0f
            }

            Phase.APPROACH -> {
                val eased = smooth01(progress)
                position = mix(startForDestination(destinationIndex), approachPosition, eased)
                lookAt = mix(
                    startLookForDestination(destinationIndex),
                    approachLook,
                    eased
                )
                bank = sin(progress * PI.toFloat()) * 0.035f
                fov = 54f + bass * 0.8f
                travel = progress
                reveal = 0f
                orbit = 0f
            }

            Phase.ARRIVAL -> {
                val settle = smooth01(progress)
                position = mix(
                    approachPosition,
                    Point(
                        approachPosition.x,
                        approachPosition.y + 0.15f,
                        approachPosition.z + 0.5f
                    ),
                    settle
                )
                lookAt = mix(approachLook, orbitLook, settle)
                bank = 0.012f * (1f - settle)
                fov = 54f
                travel = 1f
                reveal = settle * 0.12f
                orbit = 0f
            }

            Phase.ORBIT -> {
                position = orbitPosition
                lookAt = orbitLook
                bank = sin(orbitAngle) * 0.045f
                fov = 53f + highs * 0.6f
                travel = 1f
                reveal = 0.12f + mids * 0.08f
                orbit = progress
            }

            Phase.REVEAL -> {
                val revealPosition = Point(
                    orbitPosition.x * 0.92f + destination.center.x * 0.08f,
                    orbitPosition.y + 0.25f,
                    orbitPosition.z * 0.92f + destination.center.z * 0.08f
                )
                position = mix(orbitPosition, revealPosition, smooth01(progress))
                lookAt = orbitLook
                bank = 0.02f * sin(progress * PI.toFloat())
                fov = 52.5f
                travel = 1f
                reveal = 0.2f + 0.8f * smooth01(progress)
                orbit = 1f
            }

            Phase.DEPARTURE -> {
                val eased = smooth01(progress)

                val exitAngle = orbitStartAngle +
                    TAU * 0.72f * orbitDirection

                val orbitExit = Point(
                    destination.center.x + sin(exitAngle) * radius,
                    destination.center.y + 1.8f +
                        sin(exitAngle * 0.7f) * 0.65f,
                    destination.center.z + cos(exitAngle) * radius
                )

                // This is also startForDestination(destinationIndex + 1).
                val nextStart = Point(
                    destination.center.x,
                    destination.center.y + 1.8f,
                    destination.center.z + radius
                )

                position = mix(orbitExit, nextStart, eased)
                lookAt = mix(orbitLook, nextDestination.center, eased)
                bank = -0.035f * sin(progress * PI.toFloat()) *
                    orbitDirection
                fov = 54f + eased * 1.5f + bass * 0.4f
                travel = eased
                reveal = 1f - eased
                orbit = 1f
            }
        }

        return Frame(
            phase = phase,
            destination = destination,
            cameraPosition = position,
            lookAt = lookAt,
            bank = bank,
            fieldOfView = fov,
            travelProgress = travel.coerceIn(0f, 1f),
            revealAmount = reveal.coerceIn(0f, 1f),
            orbitProgress = orbit.coerceIn(0f, 1f),
            journeyTime = journeyTime
        )
    }

    /**
     * A destination is placed ahead of the previous one.
     * The rare special realm occurs once every 13 destinations.
     */
    private fun destination(index: Int): Destination {
        val pattern = index % 13

        val realm = when {
            index > 0 && pattern == 9 -> Realm.MANDELBULB
            pattern == 0 || pattern == 4 || pattern == 8 -> Realm.LANDSCAPE
            pattern == 1 || pattern == 5 || pattern == 10 -> Realm.FOREST
            else -> Realm.GEOMETRY
        }

        val variation = sin(index * 1.73f) * 2.2f
        val x = sin(index * 0.83f) * 5.5f
        val y = when (realm) {
            Realm.LANDSCAPE -> -0.4f
            Realm.FOREST -> 0.3f
            Realm.GEOMETRY -> 1.0f
            Realm.MANDELBULB -> 0.5f
        }

        return Destination(
            id = index,
            realm = realm,
            center = Point(
                x = x,
                y = y,
                z = -30f - index * DESTINATION_SPACING + variation
            ),
            viewingRadius = when (realm) {
                Realm.LANDSCAPE -> 12f
                Realm.FOREST -> 10.5f
                Realm.GEOMETRY -> 9.5f
                Realm.MANDELBULB -> 13f
            }.coerceAtLeast(MIN_VIEWING_RADIUS),
            seed = 7919 + index * 104729
        )
    }

    private fun startForDestination(index: Int): Point {
        if (index == 0) return startPosition
        val previous = destination(index - 1)
        return Point(
            previous.center.x,
            previous.center.y + 1.8f,
            previous.center.z + previous.viewingRadius
        )
    }

    private fun startLookForDestination(index: Int): Point {
        if (index == 0) return Point(0f, 0.5f, -8f)
        return destination(index - 1).center
    }

    private fun distantAhead(position: Point) = Point(
        position.x,
        position.y,
        position.z - 12f
    )

    private fun smooth01(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun mix(a: Point, b: Point, amount: Float) = Point(
        a.x + (b.x - a.x) * amount,
        a.y + (b.y - a.y) * amount,
        a.z + (b.z - a.z) * amount
    )
}
