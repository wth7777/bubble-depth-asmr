package com.cart3r.bubbleasmr.audio

import kotlin.math.PI

/**
 * Exact 33-second head-relative movement choreography for the 8D seed-shaker.
 *
 * The rearward angular excursion is limited to 85 degrees and the retreat
 * envelope is capped at 0.45 of the former maximum distance. This keeps the
 * shaker perceptibly moving around and slightly away from the listener without
 * allowing it to recede so far that it becomes faint.
 *
 * Angles are clockwise-positive, with 0 radians directly in front. The model
 * is periodic and allocation-free for use in the PCM render loop.
 */
internal object EightDJourneyModel {
    const val JOURNEY_SECONDS = 33.0

    private const val FIRST_ORBIT_END = 10.0
    private const val FRONT_PAUSE_END = 10.5
    private const val REVERSE_ARC_END = 17.5
    private const val RETREAT_END = 23.5
    private const val FAR_HOLD_END = 24.5

    private const val TOTAL_TURN_RADIANS = 2.0 * PI
    private const val REVERSE_85_RADIANS = 85.0 * PI / 180.0
    private const val RETURN_275_RADIANS = 275.0 * PI / 180.0

    /**
     * 0 = close, 1 = former maximum distance. The new retreat intentionally
     * peaks at 0.45, retaining 55% of the previous maximum proximity.
     */
    private const val MAX_RETREAT = 0.45

    /** Clockwise-positive head-relative azimuth. Front is 0; rear is PI. */
    fun azimuth(timeSeconds: Double): Double {
        val t = wrap(timeSeconds)
        return when {
            t < FIRST_ORBIT_END ->
                TOTAL_TURN_RADIANS * smoothStep(t / FIRST_ORBIT_END)
            t < FRONT_PAUSE_END -> TOTAL_TURN_RADIANS
            t < REVERSE_ARC_END ->
                TOTAL_TURN_RADIANS - REVERSE_85_RADIANS *
                    smoothStep((t - FRONT_PAUSE_END) / (REVERSE_ARC_END - FRONT_PAUSE_END))
            t < FAR_HOLD_END -> TOTAL_TURN_RADIANS - REVERSE_85_RADIANS
            else ->
                RETURN_275_RADIANS *
                    (1.0 - smoothStep((t - FAR_HOLD_END) / (JOURNEY_SECONDS - FAR_HOLD_END)))
        }
    }

    /**
     * 0 = close, 0.45 = deliberately restrained retreat. Retreats during
     * 17.5–23.5s, holds for one second, then approaches smoothly to the front.
     */
    fun distance(timeSeconds: Double): Double {
        val t = wrap(timeSeconds)
        return when {
            t < REVERSE_ARC_END -> 0.0
            t < RETREAT_END ->
                MAX_RETREAT * smoothStep((t - REVERSE_ARC_END) / (RETREAT_END - REVERSE_ARC_END))
            t < FAR_HOLD_END -> MAX_RETREAT
            else ->
                MAX_RETREAT * (1.0 - smoothStep((t - FAR_HOLD_END) / (JOURNEY_SECONDS - FAR_HOLD_END)))
        }
    }

    private fun wrap(timeSeconds: Double): Double {
        val wrapped = timeSeconds % JOURNEY_SECONDS
        return if (wrapped < 0.0) wrapped + JOURNEY_SECONDS else wrapped
    }

    private fun smoothStep(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }
}
