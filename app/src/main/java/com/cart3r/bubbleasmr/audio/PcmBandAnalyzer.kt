package com.cart3r.bubbleasmr.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Stateful PCM16 mono/stereo analyzer. Feed decoded PCM, not microphone samples. */
class PcmBandAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
    private val fftSize: Int = 2048,
    private val onFrame: (LuminousAudioFrame) -> Unit
) {
    init { require(sampleRate >= 8000); require(channels in 1..8); require(fftSize >= 512 && fftSize and (fftSize - 1) == 0) }
    private val window = FloatArray(fftSize) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / (fftSize - 1))).toFloat() }
    // Keep channels separate until after the FFT. A conventional L/R mono average can
    // cancel real music content when a stereo mix contains phase-opposed material.
    private val samples = Array(channels) { FloatArray(fftSize) }
    private var write = 0
    private val real = Array(channels) { FloatArray(fftSize) }
    private val imag = Array(channels) { FloatArray(fftSize) }
    private var bassFloor = 0.00002f
    private var midsFloor = 0.00002f
    private var highsFloor = 0.00002f
    // Low initial peaks let each band calibrate independently on its first real signal.
    private var bassPeak = 0.0001f
    private var midsPeak = 0.0001f
    private var highsPeak = 0.0001f
    private var priorBass = 0f

    @Synchronized fun acceptPcm16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        val usable = length - length % (2 * channels)
        var p = offset
        val end = offset + usable
        while (p < end) {
            for (channel in 0 until channels) {
                val lo = bytes[p].toInt() and 0xff
                val hi = bytes[p + 1].toInt()
                samples[channel][write] = ((hi shl 8) or lo).toShort().toInt() / 32768f
                p += 2
            }
            write++
            if (write == fftSize) { analyze(); write = 0 }
        }
    }

    @Synchronized fun acceptShorts(pcm: ShortArray, length: Int = pcm.size) {
        var p = 0
        while (p + channels <= length) {
            for (channel in 0 until channels) {
                samples[channel][write] = pcm[p++].toFloat() / 32768f
            }
            write++
            if (write == fftSize) { analyze(); write = 0 }
        }
    }

    private fun analyze() {
        var bass = 0f; var mids = 0f; var highs = 0f
        var bassN = 0; var midsN = 0; var highsN = 0
        val binHz = sampleRate.toFloat() / fftSize

        // Average spectral magnitudes, not waveforms, so opposite-phase channels
        // reinforce the analyzer instead of disappearing in a mono downmix.
        for (channel in 0 until channels) {
            val re = real[channel]
            val im = imag[channel]
            val input = samples[channel]
            for (i in 0 until fftSize) {
                re[i] = input[i] * window[i]
                im[i] = 0f
            }
            fft(re, im)
            for (i in 1 until fftSize / 2) {
                val hz = i * binHz
                val mag = sqrt(re[i] * re[i] + im[i] * im[i]) / fftSize / channels
                when {
                    hz in 35f..250f -> { bass += mag; if (channel == 0) bassN++ }
                    hz > 250f && hz <= 4000f -> { mids += mag; if (channel == 0) midsN++ }
                    hz > 4000f && hz <= min(14000f, sampleRate * 0.46f) -> { highs += mag; if (channel == 0) highsN++ }
                }
            }
        }
        bass = if (bassN == 0) 0f else bass / bassN
        mids = if (midsN == 0) 0f else mids / midsN
        highs = if (highsN == 0) 0f else highs / highsN
        val b = normalize(bass, 0); val m = normalize(mids, 1); val h = normalize(highs, 2)
        val beat = ((b - priorBass).coerceAtLeast(0f) * 3.8f).coerceIn(0f, 1f)
        priorBass = b * 0.72f + priorBass * 0.28f
        onFrame(LuminousAudioFrame(b, m, h, beat, System.nanoTime()))
    }

    private fun normalize(value: Float, band: Int): Float {
        val floor = when (band) { 0 -> bassFloor; 1 -> midsFloor; else -> highsFloor }
        val peak = when (band) { 0 -> bassPeak; 1 -> midsPeak; else -> highsPeak }
        val nextFloor = if (value < floor) floor * 0.94f + value * 0.06f else floor * 0.999f + value * 0.001f
        val nextPeak = max(value, peak * 0.992f)
        when (band) { 0 -> { bassFloor = nextFloor; bassPeak = nextPeak }; 1 -> { midsFloor = nextFloor; midsPeak = nextPeak }; else -> { highsFloor = nextFloor; highsPeak = nextPeak } }
        val dynamicRange = max(peak - floor, 0.00008f)
        return ((value - floor) / dynamicRange).coerceIn(0f, 1f)
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wLenR = cos(angle).toFloat(); val wLenI = kotlin.math.sin(angle).toFloat()
            var base = 0
            while (base < n) {
                var wr = 1f; var wi = 0f
                for (k in 0 until len / 2) {
                    val uR = re[base + k]; val uI = im[base + k]
                    val vR = re[base + k + len / 2] * wr - im[base + k + len / 2] * wi
                    val vI = re[base + k + len / 2] * wi + im[base + k + len / 2] * wr
                    re[base + k] = uR + vR; im[base + k] = uI + vI
                    re[base + k + len / 2] = uR - vR; im[base + k + len / 2] = uI - vI
                    val nextWr = wr * wLenR - wi * wLenI; wi = wr * wLenI + wi * wLenR; wr = nextWr
                }
                base += len
            }
            len = len shl 1
        }
    }
}
