package com.cart3r.bubbleasmr.audio

import kotlin.math.PI

/**
 * A dedicated, seamless spatial path for user-selected songs.
 * It does not share or reset the built-in 33-second salsa experience clock.
 *
 * Positive azimuth is clockwise/rightward. Distance is 0 (close) to 1 (retreated).
 * Every segment uses smoothstep so both angular and radial velocity reach zero at
 * transitions; the 720-degree finish returns to the exact front/close loop origin.
 */
class CustomSongEightDJourneyModel {
    data class Position(
        val azimuthRadians: Double,
        val distance: Double,
        val elevationRadians: Double
    )

    class MutablePosition(
        var azimuthRadians: Double = 0.0,
        var distance: Double = 0.0,
        var elevationRadians: Double = 0.0
    )

    fun positionAt(elapsedSeconds: Double): Position {
        val out = MutablePosition()
        writePositionAt(elapsedSeconds, out)
        return Position(out.azimuthRadians, out.distance, out.elevationRadians)
    }

    /** Allocation-free position update for the real-time audio thread. */
    fun writePositionAt(elapsedSeconds: Double, out: MutablePosition) {
        val t = positiveModulo(elapsedSeconds, TOTAL_SECONDS)
        val a360 = 2.0 * PI
        val reverse85 = Math.toRadians(85.0)
        val reverse275 = Math.toRadians(275.0)

        val azimuth = when {
            t < FIRST_ORBIT_SECONDS -> {
                a360 * smoothStep(t / FIRST_ORBIT_SECONDS)
            }
            t < FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS -> {
                a360 - reverse85 * smoothStep((t - FIRST_ORBIT_SECONDS) / REVERSE_85_SECONDS)
            }
            t < FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS + RETREAT_SECONDS -> {
                a360 - reverse85
            }
            t < FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS + RETREAT_SECONDS + REVERSE_275_SECONDS -> {
                val p = (t - FIRST_ORBIT_SECONDS - REVERSE_85_SECONDS - RETREAT_SECONDS) / REVERSE_275_SECONDS
                a360 - reverse85 - reverse275 * smoothStep(p)
            }
            t < FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS + RETREAT_SECONDS + REVERSE_275_SECONDS + APPROACH_SECONDS -> {
                0.0
            }
            else -> {
                val p = (t - FIRST_ORBIT_SECONDS - REVERSE_85_SECONDS - RETREAT_SECONDS -
                    REVERSE_275_SECONDS - APPROACH_SECONDS) / FINAL_720_SECONDS
                2.0 * a360 * smoothStep(p)
            }
        }

        val retreatStart = FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS
        val retreatEnd = retreatStart + RETREAT_SECONDS
        val approachStart = retreatEnd + REVERSE_275_SECONDS
        val approachEnd = approachStart + APPROACH_SECONDS
        val distance = when {
            t < retreatStart -> 0.0
            t < retreatEnd -> smoothStep((t - retreatStart) / RETREAT_SECONDS)
            t < approachStart -> 1.0
            t < approachEnd -> 1.0 - smoothStep((t - approachStart) / APPROACH_SECONDS)
            else -> 0.0
        }

        out.azimuthRadians = azimuth
        out.distance = distance
        out.elevationRadians = 0.0
    }

    private fun smoothStep(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    private fun positiveModulo(value: Double, modulus: Double): Double {
        val result = value % modulus
        return if (result < 0.0) result + modulus else result
    }

    companion object {
        const val FIRST_ORBIT_SECONDS = 24.0
        const val REVERSE_85_SECONDS = 8.0
        const val RETREAT_SECONDS = 6.0
        const val REVERSE_275_SECONDS = 24.0
        const val APPROACH_SECONDS = 6.0
        const val FINAL_720_SECONDS = 48.0
        const val TOTAL_SECONDS = FIRST_ORBIT_SECONDS + REVERSE_85_SECONDS + RETREAT_SECONDS +
            REVERSE_275_SECONDS + APPROACH_SECONDS + FINAL_720_SECONDS
    }
}
