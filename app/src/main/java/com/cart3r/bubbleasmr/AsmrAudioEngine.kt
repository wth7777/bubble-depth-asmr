package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/** Procedural sound playground. Each pad has an independent, smoothly gated loop. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile var holdProgress = 0f
    /** Master level for the six sound-playground pads. */
    @Volatile var ambientVolume = 0.58f
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.72f
    /** Bit 0..5: 174, 285, 432, 528, distant cowbell, wind chimes. */
    @Volatile var enabledSoundMask: Int = 0
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0.0
    private var airBand = 0.0
    private var airBlend = 0.0
    private var airNoiseState = 0x13579BDF
    @Volatile private var popStartNs = Long.MIN_VALUE
    @Volatile private var uiClickStartNs = Long.MIN_VALUE

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(minBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = audioTrack
        running = true
        audioTrack.play()
        thread = Thread({ renderLoop() }, "Stillwater-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun smooth01(x: Double): Double {
        val v = x.coerceIn(0.0, 1.0)
        return v * v * (3.0 - 2.0 * v)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val frequencies = doubleArrayOf(174.0, 285.0, 432.0, 528.0)
        val padGain = doubleArrayOf(0.050, 0.036, 0.030, 0.022)
        val gates = DoubleArray(6)
        val phases = DoubleArray(6)
        var clock = 0.0
        var seenPop = Long.MIN_VALUE
        var popAt = -10.0
        var seenClick = Long.MIN_VALUE
        var clickAt = -10.0

        while (running) {
            for (i in 0 until frames) {
                val master = ambientVolume.coerceIn(0f, 1f).toDouble()
                val mask = enabledSoundMask
                var mix = 0.0

                // Four quiet frequency beds: soft harmonic pairs with slow, non-rhythmic drift.
                for (index in 0..3) {
                    val target = if ((mask and (1 shl index)) != 0) 1.0 else 0.0
                    gates[index] += (target - gates[index]) * if (target > gates[index]) 0.00016 else 0.000075
                    val f = frequencies[index]
                    val drift = 1.0 + 0.0022 * sin(2.0 * PI * (0.017 + index * 0.003) * clock)
                    val wobble = 0.72 + 0.28 * sin(2.0 * PI * (0.035 + index * 0.004) * clock + index)
                    phases[index] += 2.0 * PI * f * drift / sampleRate
                    val fundamental = sin(phases[index])
                    val overtone = sin(phases[index] * (if (index == 3) 2.003 else 1.5) + 0.35) * 0.20
                    mix += (fundamental + overtone) * padGain[index] * wobble * gates[index] * master
                }

                // Distant cowbell: a quiet, repeating metallic pair with a long gap between strikes.
                val cowTarget = if ((mask and (1 shl 4)) != 0) 1.0 else 0.0
                gates[4] += (cowTarget - gates[4]) * if (cowTarget > gates[4]) 0.00016 else 0.000075
                val cowCycle = clock % 13.5
                val cowAge = minOf(cowCycle, kotlin.math.abs(cowCycle - 5.1), kotlin.math.abs(cowCycle - 9.4))
                val cowEnv = if (cowAge < 0.72) exp(-cowAge * 5.2) else 0.0
                val cow = (sin(2.0 * PI * 642.0 * clock) * 0.58 + sin(2.0 * PI * 913.0 * clock + 0.4) * 0.32 + sin(2.0 * PI * 1287.0 * clock) * 0.10)
                mix += cow * cowEnv * gates[4] * master * 0.022

                // Wind chimes: a slow five-note phrase with overlapping, soft decays.
                val chimeTarget = if ((mask and (1 shl 5)) != 0) 1.0 else 0.0
                gates[5] += (chimeTarget - gates[5]) * if (chimeTarget > gates[5]) 0.00016 else 0.000075
                val phrase = clock % 18.0
                val chimeTimes = doubleArrayOf(0.8, 3.6, 6.2, 10.7, 14.1)
                val chimeFreqs = doubleArrayOf(783.99, 987.77, 1174.66, 880.0, 1318.51)
                var chime = 0.0
                for (n in chimeTimes.indices) {
                    val age = phrase - chimeTimes[n]
                    if (age >= 0.0 && age < 3.6) {
                        val env = (1.0 - exp(-age * 35.0)) * exp(-age * 1.25)
                        val f = chimeFreqs[n]
                        chime += (sin(2.0 * PI * f * age) + 0.32 * sin(2.0 * PI * f * 2.76 * age)) * env
                    }
                }
                mix += chime * gates[5] * master * 0.010

                // Independent air release, audible only while a finger is holding a bubble.
                val airTarget = if (holdCount > 0 && hissVolume > 0.0001f) 1.0 else 0.0
                airBlend += (airTarget - airBlend) * if (airTarget > airBlend) 0.00034 else 0.000075
                airNoiseState = airNoiseState * 1664525 + 1013904223
                val noise = (((airNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                airLow += 0.012 * (noise - airLow)
                val high = noise - airLow
                airBand += 0.22 * (high - airBand)
                mix += airBand * 0.22 * airBlend * hissVolume.coerceIn(0f, 1f)

                // Event stamps retrigger the transient even if another pop occurs quickly.
                val popEvent = popStartNs
                if (popEvent != seenPop) { seenPop = popEvent; popAt = clock }
                val popAge = clock - popAt
                if (popAge in 0.0..0.22) {
                    val bodyEnv = (1.0 - exp(-popAge * 210.0)) * exp(-popAge * 25.0)
                    val bodyPhase = 2.0 * PI * (510.0 * popAge - 620.0 * popAge * popAge)
                    val snap = sin(bodyPhase) * bodyEnv * 0.19
                    val airyEnv = exp(-popAge * 38.0)
                    val airy = (sin(2.0 * PI * 1180.0 * popAge) * 0.018 + sin(2.0 * PI * 1760.0 * popAge) * 0.007) * airyEnv
                    mix += (snap + airy) * popVolume.coerceIn(0f, 1f)
                }

                val clickEvent = uiClickStartNs
                if (clickEvent != seenClick) { seenClick = clickEvent; clickAt = clock }
                val clickAge = clock - clickAt
                if (clickAge in 0.0..0.035) {
                    val clickEnv = exp(-clickAge * 180.0)
                    val clickNoise = sin(2.0 * PI * 940.0 * clickAge) * 0.040 +
                        sin(2.0 * PI * 2350.0 * clickAge) * 0.035 +
                        sin(2.0 * PI * 4100.0 * clickAge) * 0.016 +
                        sin(2.0 * PI * 6900.0 * clickAge) * 0.008
                    mix += clickNoise * clickEnv
                }

                val mono = tanh(mix).toFloat()
                buffer[i * 2] = mono
                buffer[i * 2 + 1] = mono
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }
    fun playUiClick() { uiClickStartNs = System.nanoTime() }

    fun close() {
        running = false
        thread?.join(500)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
