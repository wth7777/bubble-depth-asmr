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
    // Precompute each measured ear's direct-arrival peak once. The old
    // three-nearest interpolation changed its contributor set abruptly at
    // spherical Voronoi boundaries, most audibly in the rear hemisphere.
    private val leftPeaks = IntArray(measurementCount) { peakIndex(left, it * tapCount) }
    private val rightPeaks = IntArray(measurementCount) { peakIndex(right, it * tapCount) }

    /**
     * Smooth all-direction inverse-distance interpolation for one head-relative
     * source direction. Every measured direction contributes continuously; no
     * top-three membership switch can abruptly change the ear spectrum.
     * Per-ear direct-arrival alignment retains the measured interaural delay.
     */
    fun interpolate(azimuthRadians: Double, elevationRadians: Double, outLeft: FloatArray, outRight: FloatArray) {
        require(outLeft.size >= tapCount && outRight.size >= tapCount)
        val ce = cos(elevationRadians)
        val x = (ce * sin(azimuthRadians)).toFloat()
        val y = sin(elevationRadians).toFloat()
        val z = (ce * cos(azimuthRadians)).toFloat()

        var totalWeight = 0.0
        var delayL = 0.0
        var delayR = 0.0
        for (measurement in 0 until measurementCount) {
            val direction = measurement * 3
            val dot = (directions[direction] * x + directions[direction + 1] * y +
                directions[direction + 2] * z).toDouble().coerceIn(-1.0, 1.0)
            val chordSquared = max(1.0e-12, 2.0 - 2.0 * dot)
            // Fourth-power inverse chord distance gives nearby measurements
            // priority while retaining a continuous, nonzero contribution from
            // every direction. Unlike a hard top-K cutoff, weights never jump.
            val weight = 1.0 / (chordSquared * chordSquared)
            totalWeight += weight
            delayL += weight * leftPeaks[measurement]
            delayR += weight * rightPeaks[measurement]
        }
        delayL /= totalWeight
        delayR /= totalWeight

        // Align each ear independently around its own direct-arrival peak,
        // interpolate the complete measured field, then restore weighted ITD.
        for (tap in 0 until tapCount) {
            var sumL = 0.0
            var sumR = 0.0
            for (measurement in 0 until measurementCount) {
                val direction = measurement * 3
                val dot = (directions[direction] * x + directions[direction + 1] * y +
                    directions[direction + 2] * z).toDouble().coerceIn(-1.0, 1.0)
                val chordSquared = max(1.0e-12, 2.0 - 2.0 * dot)
                val weight = 1.0 / (chordSquared * chordSquared) / totalWeight
                val base = measurement * tapCount
                val peakL = leftPeaks[measurement]
                val peakR = rightPeaks[measurement]
                sumL += weight * sampleLinear(left, base, tap - delayL + peakL)
                sumR += weight * sampleLinear(right, base, tap - delayR + peakR)
            }
            outLeft[tap] = sumL.toFloat()
            outRight[tap] = sumR.toFloat()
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
