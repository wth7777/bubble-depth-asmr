package com.cart3r.bubbleasmr.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.PI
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
    private val right: FloatArray,
    private val sphericalMesh: SphericalHrirMesh?
) {
    // Precompute each measured ear's direct-arrival peak once. The old
    // three-nearest interpolation changed its contributor set abruptly at
    // spherical Voronoi boundaries, most audibly in the rear hemisphere.
    private val leftPeaks = IntArray(measurementCount) { peakIndex(left, it * tapCount) }
    private val rightPeaks = IntArray(measurementCount) { peakIndex(right, it * tapCount) }
    /** Maximum measured interaural onset difference; barycentric ITD stays within this bound. */
    val maxInterauralDelaySamples: Int = (0 until measurementCount).maxOf {
        abs(leftPeaks[it] - rightPeaks[it])
    }
    // Reused on the audio thread: no per-block mesh lookup allocations.
    private val meshVertexScratch = IntArray(3)
    private val meshWeightScratch = FloatArray(3)

    /**
     * Piecewise-linear interpolation over the convex spherical triangulation of
     * the actual 710 KEMAR measurement directions. Adjacent faces share edge
     * vertices, so the HRIR response is continuous across triangle boundaries.
     * Each ear is onset-aligned independently and its weighted direct-arrival
     * delay is restored, retaining measured interaural timing.
     */
    fun interpolate(azimuthRadians: Double, elevationRadians: Double, outLeft: FloatArray, outRight: FloatArray) {
        interpolateInternal(azimuthRadians, elevationRadians, outLeft, outRight, null)
    }

    /**
     * Interpolate onset-aligned HRIRs and return the relative interaural delay
     * separately. The renderer smooths that scalar ITD trajectory and rebuilds
     * a windowed-sinc fractional-delay filter, rather than morphing HRIRs that
     * contain different ear delays (which can create comb-filter coloration).
     * delayOut[0] is the left-ear delay and delayOut[1] is the right-ear delay.
     */
    internal fun interpolateForMovingRenderer(
        azimuthRadians: Double,
        elevationRadians: Double,
        outLeft: FloatArray,
        outRight: FloatArray,
        delayOut: FloatArray
    ) {
        require(delayOut.size >= 2)
        interpolateInternal(azimuthRadians, elevationRadians, outLeft, outRight, delayOut)
    }

    private fun interpolateInternal(
        azimuthRadians: Double,
        elevationRadians: Double,
        outLeft: FloatArray,
        outRight: FloatArray,
        delayOut: FloatArray?
    ) {
        require(outLeft.size >= tapCount && outRight.size >= tapCount)
        val ce = cos(elevationRadians)
        val x = (ce * sin(azimuthRadians)).toFloat()
        val y = sin(elevationRadians).toFloat()
        val z = (ce * cos(azimuthRadians)).toFloat()
        val mesh = sphericalMesh
        if (mesh == null) {
            interpolateInverseDistance(x, y, z, outLeft, outRight, delayOut)
            return
        }
        check(mesh.locate(x, y, z, meshVertexScratch, meshWeightScratch) >= 0) { "KEMAR spherical mesh did not cover requested direction" }
        val i0 = meshVertexScratch[0]; val i1 = meshVertexScratch[1]; val i2 = meshVertexScratch[2]
        val w0 = meshWeightScratch[0].toDouble(); val w1 = meshWeightScratch[1].toDouble(); val w2 = meshWeightScratch[2].toDouble()
        val delayL = w0 * leftPeaks[i0] + w1 * leftPeaks[i1] + w2 * leftPeaks[i2]
        val delayR = w0 * rightPeaks[i0] + w1 * rightPeaks[i1] + w2 * rightPeaks[i2]
        val base0 = i0 * tapCount; val base1 = i1 * tapCount; val base2 = i2 * tapCount
        val peakL0 = leftPeaks[i0]; val peakL1 = leftPeaks[i1]; val peakL2 = leftPeaks[i2]
        val peakR0 = rightPeaks[i0]; val peakR1 = rightPeaks[i1]; val peakR2 = rightPeaks[i2]
        if (delayOut != null) {
            val itd = delayL - delayR
            delayOut[0] = max(0.0, itd).toFloat()
            delayOut[1] = max(0.0, -itd).toFloat()
        }
        for (tap in 0 until tapCount) {
            val leftOffset = if (delayOut == null) -delayL else 0.0
            val rightOffset = if (delayOut == null) -delayR else 0.0
            outLeft[tap] = (w0 * sampleLinear(left, base0, tap + leftOffset + peakL0) +
                w1 * sampleLinear(left, base1, tap + leftOffset + peakL1) +
                w2 * sampleLinear(left, base2, tap + leftOffset + peakL2)).toFloat()
            outRight[tap] = (w0 * sampleLinear(right, base0, tap + rightOffset + peakR0) +
                w1 * sampleLinear(right, base1, tap + rightOffset + peakR1) +
                w2 * sampleLinear(right, base2, tap + rightOffset + peakR2)).toFloat()
        }
    }

    /** Compatibility path used only by explicitly mesh-free synthetic parser fixtures. */
    private fun interpolateInverseDistance(
        x: Float, y: Float, z: Float, outLeft: FloatArray, outRight: FloatArray, delayOut: FloatArray?
    ) {
        var totalWeight = 0.0; var delayL = 0.0; var delayR = 0.0
        for (measurement in 0 until measurementCount) {
            val d = measurement * 3
            val dot = (directions[d] * x + directions[d + 1] * y + directions[d + 2] * z).toDouble().coerceIn(-1.0, 1.0)
            val chordSquared = max(1.0e-12, 2.0 - 2.0 * dot)
            val weight = 1.0 / (chordSquared * chordSquared)
            totalWeight += weight; delayL += weight * leftPeaks[measurement]; delayR += weight * rightPeaks[measurement]
        }
        delayL /= totalWeight; delayR /= totalWeight
        if (delayOut != null) {
            val itd = delayL - delayR
            delayOut[0] = max(0.0, itd).toFloat()
            delayOut[1] = max(0.0, -itd).toFloat()
        }
        for (tap in 0 until tapCount) {
            var sumL = 0.0; var sumR = 0.0
            for (measurement in 0 until measurementCount) {
                val d = measurement * 3
                val dot = (directions[d] * x + directions[d + 1] * y + directions[d + 2] * z).toDouble().coerceIn(-1.0, 1.0)
                val chordSquared = max(1.0e-12, 2.0 - 2.0 * dot)
                val weight = 1.0 / (chordSquared * chordSquared) / totalWeight
                val base = measurement * tapCount
                val leftOffset = if (delayOut == null) -delayL else 0.0
                val rightOffset = if (delayOut == null) -delayR else 0.0
                val leftPosition = tap + leftOffset + leftPeaks[measurement]
                val rightPosition = tap + rightOffset + rightPeaks[measurement]
                sumL += weight * sampleLinear(left, base, leftPosition)
                sumR += weight * sampleLinear(right, base, rightPosition)
            }
            outLeft[tap] = sumL.toFloat(); outRight[tap] = sumR.toFloat()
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
        private val MESH_MAGIC = byteArrayOf(75, 84, 82, 73, 48, 48, 48, 49) // KTRI0001
        const val EXPECTED_SAMPLE_RATE = 44_100
        const val EXPECTED_TAPS = 128
        const val EXPECTED_MEASUREMENTS = 710

        /** Strict parser for the generated, little-endian MIT KEMAR runtime asset. */
        fun fromBytes(
            bytes: ByteArray,
            requireCompleteDataset: Boolean = true,
            requireSphericalMesh: Boolean = true
        ): MitKemarHrtfDataset {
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
            val baseBytes = 24L + count.toLong() * (12L + taps.toLong() * 8L)
            require(baseBytes <= bytes.size.toLong()) { "HRTF asset size mismatch" }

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
            val mesh = if (input.position().toLong() < bytes.size.toLong()) {
                require(bytes.size.toLong() - input.position().toLong() >= 16L) { "Truncated spherical mesh trailer" }
                val meshMagic = ByteArray(8); input.get(meshMagic)
                require(meshMagic.contentEquals(MESH_MAGIC)) { "Unknown HRTF asset trailer" }
                val meshVertices = input.int
                val triangleCount = input.int
                require(meshVertices == count) { "Spherical mesh vertex count mismatch" }
                require(triangleCount in 4..10000) { "Invalid spherical mesh triangle count" }
                require(input.remaining().toLong() == triangleCount.toLong() * 12L) { "Spherical mesh trailer size mismatch" }
                val triangles = IntArray(triangleCount * 3)
                for (i in triangles.indices) {
                    val index = input.int
                    require(index in 0 until count) { "Spherical mesh index out of range" }
                    triangles[i] = index
                }
                SphericalHrirMesh(directions, triangles)
            } else {
                require(!requireSphericalMesh) { "Production KEMAR asset is missing its spherical triangle mesh" }
                null
            }
            require(!requireSphericalMesh || mesh != null) { "Spherical mesh is required" }
            return MitKemarHrtfDataset(sampleRate, taps, count, directions, left, right, mesh)
        }
    }
}

/** Allocation-free barycentric lookup on the offline-generated convex spherical mesh. */
private class SphericalHrirMesh(private val xyz: FloatArray, private val triangles: IntArray) {
    init {
        require(xyz.size >= 9 && xyz.size % 3 == 0)
        require(triangles.size >= 12 && triangles.size % 3 == 0)
        for (v in xyz) require(v.isFinite())
        for (i in triangles) require(i in 0 until xyz.size / 3)
    }

    fun locate(dx: Float, dy: Float, dz: Float, vertexOut: IntArray, weightOut: FloatArray): Int {
        val norm = sqrt(dx * dx + dy * dy + dz * dz)
        if (!norm.isFinite() || norm < 1.0e-8f) return -1
        val x = dx / norm; val y = dy / norm; val z = dz / norm
        var best = -1; var bestMinimum = -Float.MAX_VALUE
        var bestA = 0f; var bestB = 0f; var bestC = 0f
        var face = 0
        while (face < triangles.size / 3) {
            val ia = triangles[face * 3]; val ib = triangles[face * 3 + 1]; val ic = triangles[face * 3 + 2]
            val a = ia * 3; val b = ib * 3; val c = ic * 3
            val abx = xyz[b] - xyz[a]; val aby = xyz[b + 1] - xyz[a + 1]; val abz = xyz[b + 2] - xyz[a + 2]
            val acx = xyz[c] - xyz[a]; val acy = xyz[c + 1] - xyz[a + 1]; val acz = xyz[c + 2] - xyz[a + 2]
            val nx = aby * acz - abz * acy; val ny = abz * acx - abx * acz; val nz = abx * acy - aby * acx
            val denominator = nx * x + ny * y + nz * z
            if (kotlin.math.abs(denominator) > 1.0e-9f) {
                val plane = nx * xyz[a] + ny * xyz[a + 1] + nz * xyz[a + 2]
                val scale = plane / denominator
                if (scale > 0f && scale.isFinite()) {
                    val px = x * scale - xyz[a]; val py = y * scale - xyz[a + 1]; val pz = z * scale - xyz[a + 2]
                    val d00 = abx * abx + aby * aby + abz * abz; val d01 = abx * acx + aby * acy + abz * acz
                    val d11 = acx * acx + acy * acy + acz * acz; val d20 = px * abx + py * aby + pz * abz
                    val d21 = px * acx + py * acy + pz * acz; val denom = d00 * d11 - d01 * d01
                    if (kotlin.math.abs(denom) > 1.0e-12f) {
                        val wb = (d11 * d20 - d01 * d21) / denom; val wc = (d00 * d21 - d01 * d20) / denom
                        val wa = 1f - wb - wc; val minimum = minOf(wa, wb, wc)
                        if (minimum >= -2.0e-5f && minimum > bestMinimum) {
                            best = face; bestMinimum = minimum; bestA = wa; bestB = wb; bestC = wc
                        }
                    }
                }
            }
            face++
        }
        if (best < 0) return -1
        val base = best * 3
        vertexOut[0] = triangles[base]; vertexOut[1] = triangles[base + 1]; vertexOut[2] = triangles[base + 2]
        val sum = bestA + bestB + bestC
        if (!sum.isFinite() || kotlin.math.abs(sum) < 1.0e-8f) return -1
        weightOut[0] = (bestA / sum).coerceIn(0f, 1f); weightOut[1] = (bestB / sum).coerceIn(0f, 1f)
        weightOut[2] = (bestC / sum).coerceIn(0f, 1f)
        weightOut[2] += 1f - (weightOut[0] + weightOut[1] + weightOut[2])
        return best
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
    private val targetItd = FloatArray(2)
    private val currentItd = FloatArray(2)
    private val combinedTapCount = taps + FRACTIONAL_DELAY_TAPS - 1 + dataset.maxInterauralDelaySamples
    private val combinedLeft = FloatArray(combinedTapCount)
    private val combinedRight = FloatArray(combinedTapCount)

    // Contributions from earlier input samples whose complete, direction-stamped
    // HRIR + ITD tails have not finished. The combined filter is stamped once per
    // input sample, so later direction changes cannot reinterpret old contributions.
    private val pendingLeft = FloatArray(combinedTapCount)
    private val pendingRight = FloatArray(combinedTapCount)
    private var pendingRead = 0
    private var filtersInitialized = false

    var leftOutput: Double = 0.0
        private set
    var rightOutput: Double = 0.0
        private set

    init {
        require(sampleRate == dataset.sampleRate) { "HRTF and audio sample rates must match" }
        require(taps == MitKemarHrtfDataset.EXPECTED_TAPS)
    }

    /** Call once per render block; aligned HRIR shape and scalar ITD morph over ~35 ms. */
    fun updateDirection(azimuthRadians: Double, elevationRadians: Double, frameCount: Int) {
        dataset.interpolateForMovingRenderer(
            azimuthRadians, elevationRadians, targetLeft, targetRight, targetItd
        )
        if (!filtersInitialized) {
            for (tap in 0 until taps) {
                currentLeft[tap] = targetLeft[tap]
                currentRight[tap] = targetRight[tap]
            }
            currentItd[0] = targetItd[0]
            currentItd[1] = targetItd[1]
            filtersInitialized = true
        } else {
            val blockSeconds = frameCount.coerceAtLeast(1).toDouble() / sampleRate
            val alpha = (1.0 - exp(-blockSeconds / FILTER_MORPH_SECONDS)).toFloat()
            for (tap in 0 until taps) {
                currentLeft[tap] += (targetLeft[tap] - currentLeft[tap]) * alpha
                currentRight[tap] += (targetRight[tap] - currentRight[tap]) * alpha
            }
            currentItd[0] += (targetItd[0] - currentItd[0]) * alpha
            currentItd[1] += (targetItd[1] - currentItd[1]) * alpha
        }
        buildDelayedFilter(currentLeft, currentItd[0], combinedLeft)
        buildDelayedFilter(currentRight, currentItd[1], combinedRight)
    }

    /**
     * Process one mono input sample into anatomically ordered left/right outputs.
     * Each input sample stamps the complete current aligned-HRIR + fractional-ITD
     * filter into the future-output ring. Existing tails remain immutable.
     */
    fun processSample(input: Double) {
        val sample = input.toFloat()
        var leftIndex = pendingRead
        var rightIndex = pendingRead
        for (tap in 0 until combinedTapCount) {
            pendingLeft[leftIndex] += sample * combinedLeft[tap]
            pendingRight[rightIndex] += sample * combinedRight[tap]
            leftIndex++
            if (leftIndex == combinedTapCount) leftIndex = 0
            rightIndex++
            if (rightIndex == combinedTapCount) rightIndex = 0
        }

        leftOutput = pendingLeft[pendingRead].toDouble()
        rightOutput = pendingRight[pendingRead].toDouble()
        pendingLeft[pendingRead] = 0f
        pendingRight[pendingRead] = 0f
        pendingRead++
        if (pendingRead == combinedTapCount) pendingRead = 0
    }

    private fun buildDelayedFilter(aligned: FloatArray, delaySamples: Float, output: FloatArray) {
        output.fill(0f)
        val whole = delaySamples.toInt().coerceIn(0, dataset.maxInterauralDelaySamples)
        val fraction = (delaySamples - whole).coerceIn(0f, 0.999999f)
        val phase = (fraction * FRACTIONAL_DELAY_PHASES).toInt().coerceIn(0, FRACTIONAL_DELAY_PHASES - 1)
        val delayKernel = FRACTIONAL_DELAY_TABLE[phase]
        for (sourceTap in 0 until taps) {
            val source = aligned[sourceTap]
            if (source == 0f) continue
            val base = whole + sourceTap
            for (delayTap in 0 until FRACTIONAL_DELAY_TAPS) {
                output[base + delayTap] += source * delayKernel[delayTap]
            }
        }
    }

    fun reset() {
        pendingLeft.fill(0f)
        pendingRight.fill(0f)
        pendingRead = 0
        filtersInitialized = false
        targetLeft.fill(0f)
        targetRight.fill(0f)
        currentLeft.fill(0f)
        currentRight.fill(0f)
        targetItd.fill(0f)
        currentItd.fill(0f)
        combinedLeft.fill(0f)
        combinedRight.fill(0f)
        leftOutput = 0.0
        rightOutput = 0.0
    }

    companion object {
        private const val FILTER_MORPH_SECONDS = 0.035
        private const val FRACTIONAL_DELAY_TAPS = 49
        private const val FRACTIONAL_DELAY_PHASES = 1024
        private val FRACTIONAL_DELAY_TABLE: Array<FloatArray> = buildFractionalDelayTable()

        private fun buildFractionalDelayTable(): Array<FloatArray> {
            val table = Array(FRACTIONAL_DELAY_PHASES) { FloatArray(FRACTIONAL_DELAY_TAPS) }
            for (phase in 0 until FRACTIONAL_DELAY_PHASES) {
                val fraction = phase.toDouble() / FRACTIONAL_DELAY_PHASES
                val center = (FRACTIONAL_DELAY_TAPS - 1) * 0.5 + fraction
                val coefficients = table[phase]
                var total = 0.0
                for (tap in 0 until FRACTIONAL_DELAY_TAPS) {
                    val x = tap - center
                    val sinc = if (abs(x) < 1.0e-12) 1.0 else sin(PI * x) / (PI * x)
                    val windowPosition = 2.0 * PI * tap / (FRACTIONAL_DELAY_TAPS - 1)
                    val window = 0.42 - 0.5 * cos(windowPosition) + 0.08 * cos(2.0 * windowPosition)
                    val value = sinc * window
                    coefficients[tap] = value.toFloat()
                    total += value
                }
                for (tap in coefficients.indices) coefficients[tap] = (coefficients[tap] / total).toFloat()
            }
            return table
        }
    }
}
