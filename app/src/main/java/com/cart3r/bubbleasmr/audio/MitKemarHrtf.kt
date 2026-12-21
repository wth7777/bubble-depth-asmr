package com.cart3r.bubbleasmr.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Immutable measured MIT KEMAR HRIR dataset. The asset is generated from the
 * official compact.zip archive; it contains 710 measured/mirrored directions,
 * 128 taps per ear, and the native 44.1 kHz sample rate.
 */
class MitKemarHrtfDataset private constructor(
    val sampleRate: Int,
    val tapCount: Int,
    val measurementCount: Int,
    private val directions: FloatArray,
    private val left: FloatArray,
    private val right: FloatArray
) {
    /** Interpolate a measured HRIR pair for a head-relative source direction. */
    fun interpolate(azimuthRadians: Double, elevationRadians: Double, outLeft: FloatArray, outRight: FloatArray) {
        require(outLeft.size >= tapCount && outRight.size >= tapCount)
        val ce = cos(elevationRadians)
        val x = (ce * sin(azimuthRadians)).toFloat()
        val y = sin(elevationRadians).toFloat()
        val z = (ce * cos(azimuthRadians)).toFloat()

        var best0 = -1
        var best1 = -1
        var best2 = -1
        var score0 = -2.0
        var score1 = -2.0
        var score2 = -2.0
        for (measurement in 0 until measurementCount) {
            val base = measurement * 3
            val dot = (directions[base] * x + directions[base + 1] * y + directions[base + 2] * z).toDouble()
            if (dot > score0) {
                score2 = score1; best2 = best1
                score1 = score0; best1 = best0
                score0 = dot; best0 = measurement
            } else if (dot > score1) {
                score2 = score1; best2 = best1
                score1 = dot; best1 = measurement
            } else if (dot > score2) {
                score2 = dot; best2 = measurement
            }
        }
        check(best0 >= 0 && best1 >= 0 && best2 >= 0) { "HRTF dataset has fewer than three directions" }

        if (score0 >= 0.9999999) {
            copyMeasurement(best0, outLeft, outRight)
            return
        }

        val chord0 = sqrt(max(1.0e-12, 2.0 - 2.0 * score0))
        val chord1 = sqrt(max(1.0e-12, 2.0 - 2.0 * score1))
        val chord2 = sqrt(max(1.0e-12, 2.0 - 2.0 * score2))
        val raw0 = 1.0 / (chord0 * chord0)
        val raw1 = 1.0 / (chord1 * chord1)
        val raw2 = 1.0 / (chord2 * chord2)
        val total = raw0 + raw1 + raw2
        val w0 = raw0 / total
        val w1 = raw1 / total
        val w2 = raw2 / total

        val base0 = best0 * tapCount
        val base1 = best1 * tapCount
        val base2 = best2 * tapCount
        val peakL0 = peakIndex(left, base0)
        val peakL1 = peakIndex(left, base1)
        val peakL2 = peakIndex(left, base2)
        val peakR0 = peakIndex(right, base0)
        val peakR1 = peakIndex(right, base1)
        val peakR2 = peakIndex(right, base2)
        val delayL = w0 * peakL0 + w1 * peakL1 + w2 * peakL2
        val delayR = w0 * peakR0 + w1 * peakR1 + w2 * peakR2

        // Align each ear's contributor responses around its own direct-arrival
        // peak before interpolation, then restore that ear's weighted delay.
        // This reduces phase smearing without collapsing the measured left/right ITD.
        for (tap in 0 until tapCount) {
            val posL0 = tap - delayL + peakL0
            val posL1 = tap - delayL + peakL1
            val posL2 = tap - delayL + peakL2
            val posR0 = tap - delayR + peakR0
            val posR1 = tap - delayR + peakR1
            val posR2 = tap - delayR + peakR2
            outLeft[tap] = (w0 * sampleLinear(left, base0, posL0) +
                w1 * sampleLinear(left, base1, posL1) + w2 * sampleLinear(left, base2, posL2)).toFloat()
            outRight[tap] = (w0 * sampleLinear(right, base0, posR0) +
                w1 * sampleLinear(right, base1, posR1) + w2 * sampleLinear(right, base2, posR2)).toFloat()
        }
    }

    private fun copyMeasurement(index: Int, outLeft: FloatArray, outRight: FloatArray) {
        val base = index * tapCount
        for (tap in 0 until tapCount) {
            outLeft[tap] = left[base + tap]
            outRight[tap] = right[base + tap]
        }
    }

    private fun peakIndex(values: FloatArray, base: Int): Int {
        var peak = 0
        var peakValue = 0.0f
        for (tap in 0 until tapCount) {
            val value = abs(values[base + tap])
            if (value > peakValue) { peakValue = value; peak = tap }
        }
        return peak
    }

    private fun sampleLinear(values: FloatArray, base: Int, position: Double): Double {
        if (position < 0.0 || position >= tapCount - 1.0) return 0.0
        val index = position.toInt()
        val fraction = position - index
        return values[base + index] * (1.0 - fraction) + values[base + index + 1] * fraction
    }

    companion object {
        private val MAGIC = byteArrayOf(75, 69, 77, 65, 82, 48, 49, 0) // KEMAR01\0
        const val EXPECTED_SAMPLE_RATE = 44_100
        const val EXPECTED_TAPS = 128
        const val EXPECTED_MEASUREMENTS = 710

        /** Strict parser for the generated, little-endian MIT KEMAR runtime asset. */
        fun fromBytes(bytes: ByteArray, requireCompleteDataset: Boolean = true): MitKemarHrtfDataset {
            require(bytes.size >= 24) { "HRTF asset is truncated" }
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8)
            input.get(magic)
            require(magic.contentEquals(MAGIC)) { "HRTF asset magic mismatch" }
            val version = input.int
            val sampleRate = input.int
            val taps = input.int
            val count = input.int
            require(version == 1) { "Unsupported HRTF asset version: $version" }
            require(sampleRate == EXPECTED_SAMPLE_RATE) { "Unexpected HRTF sample rate: $sampleRate" }
            require(taps == EXPECTED_TAPS) { "Unexpected HRIR tap count: $taps" }
            require(count >= 3 && count <= 1000) { "Invalid HRTF measurement count: $count" }
            if (requireCompleteDataset) require(count == EXPECTED_MEASUREMENTS) {
                "Expected $EXPECTED_MEASUREMENTS KEMAR directions, found $count"
            }
            val expectedBytes = 24L + count.toLong() * (12L + taps.toLong() * 8L)
            require(expectedBytes == bytes.size.toLong()) { "HRTF asset size mismatch" }

            val directions = FloatArray(count * 3)
            val left = FloatArray(count * taps)
            val right = FloatArray(count * taps)
            for (measurement in 0 until count) {
                val d = measurement * 3
                val x = input.float
                val y = input.float
                val z = input.float
                val norm = sqrt(x * x + y * y + z * z)
                require(norm.isFinite() && norm > 0.99f && norm < 1.01f) { "Invalid HRTF direction vector" }
                directions[d] = x / norm
                directions[d + 1] = y / norm
                directions[d + 2] = z / norm
                val filterBase = measurement * taps
                for (tap in 0 until taps) {
                    val value = input.float
                    require(value.isFinite()) { "Non-finite left HRIR sample" }
                    left[filterBase + tap] = value
                }
                for (tap in 0 until taps) {
                    val value = input.float
                    require(value.isFinite()) { "Non-finite right HRIR sample" }
                    right[filterBase + tap] = value
                }
            }
            return MitKemarHrtfDataset(sampleRate, taps, count, directions, left, right)
        }
    }
}

/** Stateful, allocation-free two-ear FIR renderer for one moving mono source. */
class HrtfBinauralRenderer(
    private val dataset: MitKemarHrtfDataset,
    private val sampleRate: Int = MitKemarHrtfDataset.EXPECTED_SAMPLE_RATE
) {
    private val taps = dataset.tapCount
    private val targetLeft = FloatArray(taps)
    private val targetRight = FloatArray(taps)
    private val currentLeft = FloatArray(taps)
    private val currentRight = FloatArray(taps)
    private val history = FloatArray(taps)
    private var historyWrite = 0
    private var filtersInitialized = false
    var leftOutput: Double = 0.0
        private set
    var rightOutput: Double = 0.0
        private set

    init {
        require(sampleRate == dataset.sampleRate) { "HRTF and audio sample rates must match" }
        require(taps == MitKemarHrtfDataset.EXPECTED_TAPS)
    }

    /** Call once per render block; filter coefficients morph smoothly over ~35 ms. */
    fun updateDirection(azimuthRadians: Double, elevationRadians: Double, frameCount: Int) {
        dataset.interpolate(azimuthRadians, elevationRadians, targetLeft, targetRight)
        if (!filtersInitialized) {
            for (tap in 0 until taps) {
                currentLeft[tap] = targetLeft[tap]
                currentRight[tap] = targetRight[tap]
            }
            filtersInitialized = true
            return
        }
        val blockSeconds = frameCount.coerceAtLeast(1).toDouble() / sampleRate
        val alpha = (1.0 - exp(-blockSeconds / FILTER_MORPH_SECONDS)).toFloat()
        for (tap in 0 until taps) {
            currentLeft[tap] += (targetLeft[tap] - currentLeft[tap]) * alpha
            currentRight[tap] += (targetRight[tap] - currentRight[tap]) * alpha
        }
    }

    /** Process one mono source sample into anatomically ordered left/right outputs. */
    fun processSample(input: Double) {
        history[historyWrite] = input.toFloat()
        var index = historyWrite
        var leftSum = 0.0f
        var rightSum = 0.0f
        for (tap in 0 until taps) {
            val sample = history[index]
            leftSum += sample * currentLeft[tap]
            rightSum += sample * currentRight[tap]
            index--
            if (index < 0) index = taps - 1
        }
        historyWrite++
        if (historyWrite == taps) historyWrite = 0
        leftOutput = leftSum.toDouble()
        rightOutput = rightSum.toDouble()
    }

    fun reset() {
        history.fill(0.0f)
        historyWrite = 0
        filtersInitialized = false
        leftOutput = 0.0
        rightOutput = 0.0
    }

    companion object { private const val FILTER_MORPH_SECONDS = 0.035 }
}
