package com.cart3r.bubbleasmr.audio

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Converts Android Visualizer's interleaved 8-bit complex FFT into the same 24-band
 * feature contract used by the PCM analyzer. Analysis runs on the Visualizer callback
 * thread; the GL renderer only consumes immutable snapshots from LuminousSpectrumBus.
 */
class LuminousVisualizerSpectrumAnalyzer {
    private val previousBands = FloatArray(LuminousSpectrumAnalyzer.BAND_COUNT)
    private val envelope = FloatArray(LuminousSpectrumAnalyzer.BAND_COUNT)
    private var lastFrameNanos = 0L
    private var fluxBaseline = 0f
    private var previousLow = 0f

    @Synchronized
    fun analyze(fft: ByteArray, sampleRateHz: Float, nowNanos: Long = System.nanoTime()): LuminousSpectrumFrame {
        if (fft.size < 32 || sampleRateHz < 8_000f) {
            return LuminousSpectrumFrame(timestampNanos = nowNanos)
        }
        val bandCount = LuminousSpectrumAnalyzer.BAND_COUNT
        val binHz = sampleRateHz / fft.size.toFloat()
        val maxHz = min(16_000f, sampleRateHz * 0.44f)
        val edges = IntArray(bandCount + 1)
        for (i in 0..bandCount) {
            val fraction = i.toFloat() / bandCount
            val hz = 28f * (maxHz / 28f).pow(fraction)
            edges[i] = (hz / binHz).toInt().coerceIn(1, fft.size / 2 - 1)
        }
        for (i in 1 until edges.size) {
            if (edges[i] <= edges[i - 1]) edges[i] = (edges[i - 1] + 1).coerceAtMost(fft.size / 2 - 1)
        }

        val raw = FloatArray(bandCount)
        var totalMagnitude = 0f
        var weightedHz = 0f
        var totalPower = 0f
        var totalBins = 0
        for (band in 0 until bandCount) {
            val start = edges[band].coerceAtMost(fft.size / 2 - 1)
            val end = edges[band + 1].coerceAtMost(fft.size / 2)
            var power = 0f
            var count = 0
            for (bin in start until end) {
                val re = fft[bin * 2].toInt()
                val im = fft[bin * 2 + 1].toInt()
                val magnitude = sqrt((re * re + im * im).toFloat()) / 128f
                power += magnitude * magnitude
                count++
                totalMagnitude += magnitude
                weightedHz += bin * binHz * magnitude
                totalPower += magnitude * magnitude
                totalBins++
            }
            val magnitudeRms = if (count == 0) 0f else sqrt(power / count)
            // Match the established Visualizer three-band dB expansion while retaining
            // independent levels for each logarithmic band.
            raw[band] = ((20f * (ln(magnitudeRms.coerceAtLeast(0.00001f)) / ln(10f)) + 55f) / 39f)
                .coerceIn(0f, 1f)
        }

        val dt = if (lastFrameNanos == 0L) 0.05f
            else ((nowNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.005f, 0.15f)
        lastFrameNanos = nowNanos
        val attack = 1f - exp(-dt / 0.045f)
        val release = 1f - exp(-dt / 0.24f)
        var flux = 0f
        var priorEnergy = 0f
        for (i in 0 until bandCount) {
            val target = raw[i]
            val k = if (target > envelope[i]) attack else release
            envelope[i] += (target - envelope[i]) * k
            flux += (envelope[i] - previousBands[i]).coerceAtLeast(0f)
            priorEnergy += previousBands[i]
        }
        val fluxRatio = (flux / (priorEnergy + 0.045f)).coerceIn(0f, 1f)
        fluxBaseline = fluxBaseline * 0.965f + fluxRatio * 0.035f
        val onset = ((fluxRatio - fluxBaseline * 1.55f).coerceAtLeast(0f) * 3.2f).coerceIn(0f, 1f)
        var low = 0f
        for (i in 0 until 6) low += envelope[i] / 6f
        val lowRise = (low - previousLow).coerceAtLeast(0f)
        previousLow = low * 0.72f + previousLow * 0.28f
        val centroid = if (totalMagnitude <= 1e-8f) 0f
            else (weightedHz / totalMagnitude / (sampleRateHz * 0.5f)).coerceIn(0f, 1f)
        val rms = if (totalBins == 0) 0f else sqrt(totalPower / totalBins)
        val output = envelope.copyOf()
        for (i in output.indices) previousBands[i] = envelope[i]
        fun average(from: Int, until: Int): Float {
            var sum = 0f
            for (i in from until until) sum += output[i]
            return sum / (until - from)
        }
        return LuminousSpectrumFrame(
            bands = output,
            bass = average(0, 6),
            lowMids = average(6, 10),
            mids = average(10, 16),
            highMids = average(16, 20),
            highs = average(20, 24),
            beat = max(onset, (lowRise * 2.8f).coerceIn(0f, 1f)),
            spectralFlux = fluxRatio,
            centroid = centroid,
            rms = rms,
            timestampNanos = nowNanos
        )
    }
}
