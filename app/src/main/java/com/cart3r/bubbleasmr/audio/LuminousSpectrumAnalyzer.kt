package com.cart3r.bubbleasmr.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 24-band logarithmic spectrum analysis for Luminous Realms.
 *
 * Input is decoded PCM16 from an existing playback/capture path. This class never opens
 * a microphone or AudioRecord. Stereo channels are transformed independently and their
 * magnitudes are combined, avoiding phase cancellation from a mono waveform downmix.
 *
 * 4096 samples at 48 kHz give ~11.7 Hz bin spacing; a 1024-sample hop updates features
 * every ~21.3 ms. FFT work stays on the PCM producer thread, never the GL render thread.
 */
class LuminousSpectrumAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
    private val onFrame: (LuminousSpectrumFrame) -> Unit,
    private val fftSize: Int = 4096,
    private val hopSize: Int = 1024
) {
    init {
        require(sampleRate >= 8000)
        require(channels in 1..8)
        require(fftSize >= 1024 && fftSize and (fftSize - 1) == 0)
        require(hopSize in 256..fftSize && fftSize % hopSize == 0)
    }

    private val window = FloatArray(fftSize) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (fftSize - 1))).toFloat()
    }
    private val ring = Array(channels) { FloatArray(fftSize) }
    private val real = Array(channels) { FloatArray(fftSize) }
    private val imag = Array(channels) { FloatArray(fftSize) }
    private val combinedMagnitude = FloatArray(fftSize / 2)
    private val previousBands = FloatArray(BAND_COUNT)
    private val bandEnvelope = FloatArray(BAND_COUNT)
    private val bandFloor = FloatArray(BAND_COUNT) { 0.0000008f }
    private val bandPeak = FloatArray(BAND_COUNT) { 0.00002f }
    private val edges = IntArray(BAND_COUNT + 1)
    private var writeIndex = 0
    private var samplesSeen = 0L
    private var lastFrameNanos = 0L
    private var fluxBaseline = 0f
    private var previousLow = 0f

    init {
        val minHz = 28.0
        val maxHz = min(16_000.0, sampleRate * 0.44)
        for (i in 0..BAND_COUNT) {
            val hz = minHz * (maxHz / minHz).let { ratio -> ratio.pow(i.toDouble() / BAND_COUNT) }
            edges[i] = (hz * fftSize / sampleRate).toInt().coerceIn(1, fftSize / 2 - 1)
        }
        for (i in 1 until edges.size) {
            if (edges[i] <= edges[i - 1]) edges[i] = (edges[i - 1] + 1).coerceAtMost(fftSize / 2 - 1)
        }
    }

    @Synchronized
    fun acceptPcm16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        val frameBytes = channels * 2
        val usable = length - length % frameBytes
        var p = offset
        val end = offset + usable
        while (p < end) {
            for (channel in 0 until channels) {
                val lo = bytes[p].toInt() and 0xff
                val hi = bytes[p + 1].toInt()
                ring[channel][writeIndex] = (((hi shl 8) or lo).toShort().toInt() / 32768f)
                p += 2
            }
            writeIndex++
            if (writeIndex == fftSize) writeIndex = 0
            samplesSeen++
            if (samplesSeen >= fftSize && (samplesSeen - fftSize) % hopSize == 0L) analyze()
        }
    }

    @Synchronized
    fun acceptShorts(pcm: ShortArray, length: Int = pcm.size) {
        val end = length.coerceIn(0, pcm.size) - (length.coerceIn(0, pcm.size) % channels)
        var p = 0
        while (p < end) {
            for (channel in 0 until channels) ring[channel][writeIndex] = pcm[p++].toFloat() / 32768f
            writeIndex++
            if (writeIndex == fftSize) writeIndex = 0
            samplesSeen++
            if (samplesSeen >= fftSize && (samplesSeen - fftSize) % hopSize == 0L) analyze()
        }
    }

    private fun analyze() {
        combinedMagnitude.fill(0f)
        var inputEnergy = 0f
        for (channel in 0 until channels) {
            val re = real[channel]
            val im = imag[channel]
            val source = ring[channel]
            var index = writeIndex // oldest sample after the circular buffer is full
            for (i in 0 until fftSize) {
                val sample = source[index]
                re[i] = sample * window[i]
                im[i] = 0f
                inputEnergy += sample * sample
                index++
                if (index == fftSize) index = 0
            }
            fft(re, im)
            for (bin in 1 until fftSize / 2) {
                val magnitude = sqrt(re[bin] * re[bin] + im[bin] * im[bin]) / fftSize
                combinedMagnitude[bin] += magnitude / channels
            }
        }

        val rms = sqrt(inputEnergy / (fftSize * channels))
        val now = System.nanoTime()
        val dt = if (lastFrameNanos == 0L) hopSize.toFloat() / sampleRate
                  else ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.12f)
        lastFrameNanos = now

        val raw = FloatArray(BAND_COUNT)
        var totalRaw = 0f
        var weightedHz = 0f
        var spectralFlux = 0f
        var priorEnergy = 0f
        for (band in 0 until BAND_COUNT) {
            var sumSquares = 0f
            var count = 0
            for (bin in edges[band] until edges[band + 1]) {
                val magnitude = combinedMagnitude[bin]
                sumSquares += magnitude * magnitude
                count++
                val hz = bin.toFloat() * sampleRate / fftSize
                weightedHz += hz * magnitude
                totalRaw += magnitude
            }
            raw[band] = if (count == 0) 0f else sqrt(sumSquares / count)
        }

        val normalized = FloatArray(BAND_COUNT)
        val attack = 1f - kotlin.math.exp(-dt / 0.026f)
        val release = 1f - kotlin.math.exp(-dt / 0.19f)
        for (band in 0 until BAND_COUNT) {
            val value = raw[band]
            val floor = bandFloor[band]
            val peak = bandPeak[band]
            bandFloor[band] = if (value < floor) floor * 0.94f + value * 0.06f
                               else floor * 0.9995f + value * 0.0005f
            bandPeak[band] = max(value, peak * 0.996f)
            val range = max(bandPeak[band] - bandFloor[band], 0.000002f)
            val target = if (rms < SILENCE_RMS) 0f
                         else ((value - bandFloor[band]) / range).coerceIn(0f, 1f)
            normalized[band] = target
            val coefficient = if (target > bandEnvelope[band]) attack else release
            bandEnvelope[band] += (target - bandEnvelope[band]) * coefficient
            val positiveDelta = (bandEnvelope[band] - previousBands[band]).coerceAtLeast(0f)
            spectralFlux += positiveDelta
            priorEnergy += previousBands[band]
            previousBands[band] = bandEnvelope[band]
        }

        // Flux is normalized against the previous spectrum. A steady sustained tone
        // quickly settles toward zero; new attacks produce a short, distinct transient.
        val fluxRatio = (spectralFlux / (priorEnergy + 0.045f)).coerceIn(0f, 1f)
        fluxBaseline = fluxBaseline * 0.965f + fluxRatio * 0.035f
        val onset = ((fluxRatio - fluxBaseline * 1.55f).coerceAtLeast(0f) * 3.2f).coerceIn(0f, 1f)
        val low = normalized.slice(0..5).average().toFloat()
        val lowRise = (low - previousLow).coerceAtLeast(0f)
        previousLow = low * 0.72f + previousLow * 0.28f
        val beat = max(onset, (lowRise * 2.8f).coerceIn(0f, 1f))
        val centroid = if (totalRaw <= 1e-9f) 0f
                       else (weightedHz / totalRaw / (sampleRate * 0.5f)).coerceIn(0f, 1f)

        val bandsOut = bandEnvelope.copyOf()
        val bass = average(bandsOut, 0, 6)
        val lowMid = average(bandsOut, 6, 10)
        val mid = average(bandsOut, 10, 16)
        val highMid = average(bandsOut, 16, 20)
        val highs = average(bandsOut, 20, 24)
        onFrame(
            LuminousSpectrumFrame(
                bands = bandsOut,
                bass = bass,
                lowMids = lowMid,
                mids = mid,
                highMids = highMid,
                highs = highs,
                beat = beat,
                spectralFlux = fluxRatio,
                centroid = centroid,
                rms = rms,
                timestampNanos = now
            )
        )
    }

    private fun average(values: FloatArray, from: Int, until: Int): Float {
        var sum = 0f
        for (i in from until until) sum += values[i]
        return sum / (until - from)
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wrLen = cos(angle).toFloat()
            val wiLen = kotlin.math.sin(angle).toFloat()
            var base = 0
            while (base < n) {
                var wr = 1f; var wi = 0f
                for (k in 0 until len / 2) {
                    val even = base + k
                    val odd = even + len / 2
                    val vr = re[odd] * wr - im[odd] * wi
                    val vi = re[odd] * wi + im[odd] * wr
                    val ur = re[even]; val ui = im[even]
                    re[even] = ur + vr; im[even] = ui + vi
                    re[odd] = ur - vr; im[odd] = ui - vi
                    val nextWr = wr * wrLen - wi * wiLen
                    wi = wr * wiLen + wi * wrLen
                    wr = nextWr
                }
                base += len
            }
            len = len shl 1
        }
    }

    companion object {
        const val BAND_COUNT = 24
        private const val SILENCE_RMS = 0.000025f
    }
}

/** Immutable feature snapshot delivered to the render side. bands[] is always 24 values. */
data class LuminousSpectrumFrame(
    val bands: FloatArray = FloatArray(LuminousSpectrumAnalyzer.BAND_COUNT),
    val bass: Float = 0f,
    val lowMids: Float = 0f,
    val mids: Float = 0f,
    val highMids: Float = 0f,
    val highs: Float = 0f,
    val beat: Float = 0f,
    val spectralFlux: Float = 0f,
    val centroid: Float = 0f,
    val rms: Float = 0f,
    val timestampNanos: Long = 0L
)
