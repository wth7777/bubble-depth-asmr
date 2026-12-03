package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tanh

/** The original, gently pulsing procedural sound: evolving pads, soft note pulses and occasional glass color. */
enum class AmbientMode(val title: String, val subtitle: String) {
    DEEP_DRIFT("Deep Drift", "The original slow, evolving ambient pulse"),
    GOLDEN_CALM("Golden Calm", "Warm harmonies with a soft piano-like pulse"),
    CRYSTAL_SERENITY("Crystal Serenity", "Airy glass tones over a flowing ambient bed"),
    QUIET_EARTH("Quiet Earth", "A lower, slower and more grounded variation"),
    GENTLE_TIDE("Gentle Tide", "Open suspended chords with a soft flowing pulse")
}

class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile private var holdProgress = 0f
    @Volatile var ambientVolume = 0.58f
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.62f
    @Volatile var ambientMode: AmbientMode = AmbientMode.DEEP_DRIFT
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0.0
    private var airBand = 0.0
    private var airBlend = 0.0
    // Local deterministic noise source for the air-release texture. This is not
    // used by the ambient music path, so the two volume controls stay independent.
    private var airNoiseState = 0x13579BDF
    @Volatile private var popStartNs = Long.MIN_VALUE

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
        val deepRoots = doubleArrayOf(110.0, 130.81, 146.83, 98.0)
        val goldenRoots = doubleArrayOf(130.81, 146.83, 164.81, 110.0)
        val crystalRoots = doubleArrayOf(146.83, 164.81, 196.0, 130.81)
        val earthRoots = doubleArrayOf(82.41, 98.0, 110.0, 73.42)
        val tideRoots = doubleArrayOf(123.47, 146.83, 164.81, 110.0)
        val deepScale = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        val warmScale = doubleArrayOf(1.0, 1.1225, 1.2599, 1.4983, 1.5874, 1.8877, 2.0)
        val crystalScale = doubleArrayOf(1.0, 1.1892, 1.4142, 1.5874, 1.7818, 2.0, 2.3784)
        val earthScale = doubleArrayOf(1.0, 1.1225, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        val tideScale = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        val sequence = intArrayOf(0, 2, 4, 1, 3, 2, 5, 3, 0, 2, 4, 6, 3, 1, 5, 2)
        var clock = 0.0
        var currentMode = ambientMode
        var previousMode = currentMode
        var modeChangeAt = 0.0

        fun musicAt(t: Double, mode: AmbientMode): Double {
            val bpm = when (mode) {
                AmbientMode.DEEP_DRIFT -> 58.0
                AmbientMode.GOLDEN_CALM -> 72.0
                AmbientMode.CRYSTAL_SERENITY -> 64.0
                AmbientMode.QUIET_EARTH -> 52.0
                AmbientMode.GENTLE_TIDE -> 60.0
            }
            val roots = when (mode) {
                AmbientMode.DEEP_DRIFT -> deepRoots
                AmbientMode.GOLDEN_CALM -> goldenRoots
                AmbientMode.CRYSTAL_SERENITY -> crystalRoots
                AmbientMode.QUIET_EARTH -> earthRoots
                AmbientMode.GENTLE_TIDE -> tideRoots
            }
            val scale = when (mode) {
                AmbientMode.DEEP_DRIFT -> deepScale
                AmbientMode.GOLDEN_CALM -> warmScale
                AmbientMode.CRYSTAL_SERENITY -> crystalScale
                AmbientMode.QUIET_EARTH -> earthScale
                AmbientMode.GENTLE_TIDE -> tideScale
            }
            val beatSeconds = 60.0 / bpm
            val beatPosition = t / beatSeconds
            val beatNumber = floor(beatPosition).toInt()
            val bar = ((beatNumber / 4) % roots.size + roots.size) % roots.size
            val tuning = if (mode == AmbientMode.GOLDEN_CALM) 432.0 / 440.0 else 1.0
            val root = roots[bar] * tuning
            val breath = 0.76 + 0.24 * sin(2.0 * PI * 0.018 * t)
            val slowPulse = 0.84 + 0.16 * sin(2.0 * PI * 0.11 * t)
            val eighthPosition = t / (beatSeconds * 0.5)
            val eighthIndex = floor(eighthPosition).toInt()
            val age = (eighthPosition - floor(eighthPosition)) * beatSeconds * 0.5
            val step = ((eighthIndex % sequence.size) + sequence.size) % sequence.size
            val note = root * (if (mode == AmbientMode.GOLDEN_CALM) 2.0 else if (mode == AmbientMode.QUIET_EARTH) 2.25 else 2.7) * scale[sequence[step]]

            // A 32 ms eased attack removes the step-boundary discontinuity that caused the old crackle.
            val attack = smooth01(age / 0.032)
            val decay = when (mode) {
                AmbientMode.CRYSTAL_SERENITY -> 4.8
                AmbientMode.GENTLE_TIDE -> 5.5
                else -> 7.0
            }
            val pluckEnv = attack * exp(-age * decay)
            val pluckLevel = when (mode) {
                AmbientMode.DEEP_DRIFT -> 0.048
                AmbientMode.GOLDEN_CALM -> 0.082
                AmbientMode.CRYSTAL_SERENITY -> 0.060
                AmbientMode.QUIET_EARTH -> 0.036
                AmbientMode.GENTLE_TIDE -> 0.050
            }
            val harmonic = when (mode) {
                AmbientMode.CRYSTAL_SERENITY -> 3.01
                AmbientMode.GOLDEN_CALM -> 2.0
                else -> 1.5
            }
            val pluck = (sin(2.0 * PI * note * t) * pluckLevel + sin(2.0 * PI * note * harmonic * t) * pluckLevel * 0.22) * pluckEnv

            val pad = when (mode) {
                AmbientMode.DEEP_DRIFT -> (sin(2.0 * PI * root * t) * 0.20 + sin(2.0 * PI * root * 1.25 * t + 0.2) * 0.16 + sin(2.0 * PI * root * 1.5 * t + 0.4) * 0.12) * breath
                AmbientMode.GOLDEN_CALM -> (sin(2.0 * PI * root * 0.5 * t) * 0.17 + sin(2.0 * PI * root * 1.5 * t + 0.4) * 0.12 + sin(2.0 * PI * root * 2.0 * t + 0.8) * 0.07) * (0.8 + 0.2 * sin(2.0 * PI * 0.07 * t))
                AmbientMode.CRYSTAL_SERENITY -> (sin(2.0 * PI * root * 1.5 * t) * 0.09 + sin(2.0 * PI * root * 2.0 * t + 0.5) * 0.06) * slowPulse
                AmbientMode.QUIET_EARTH -> (sin(2.0 * PI * root * 0.5 * t) * 0.19 + sin(2.0 * PI * root * t + 0.2) * 0.13 + sin(2.0 * PI * root * 1.5 * t + 0.4) * 0.08) * breath
                AmbientMode.GENTLE_TIDE -> (sin(2.0 * PI * root * t) * 0.16 + sin(2.0 * PI * root * 1.3348 * t + 0.25) * 0.12 + sin(2.0 * PI * root * 1.4983 * t - 0.2) * 0.10) * slowPulse
            }
            val bellAllowed = mode == AmbientMode.CRYSTAL_SERENITY || mode == AmbientMode.GOLDEN_CALM || mode == AmbientMode.GENTLE_TIDE
            val bell = if (bellAllowed && step % 4 == 1) {
                val bellAttack = smooth01(age / 0.045)
                sin(2.0 * PI * root * (if (mode == AmbientMode.CRYSTAL_SERENITY) 5.0 else 3.0) * scale[(step + 2) % scale.size] * t) * exp(-age * 4.5) * bellAttack * if (mode == AmbientMode.CRYSTAL_SERENITY) 0.032 else 0.014
            } else 0.0
            val tuningColor = when (mode) {
                AmbientMode.DEEP_DRIFT -> sin(2.0 * PI * 174.0 * t) * 0.0030 + sin(2.0 * PI * 285.0 * t) * 0.0012
                AmbientMode.GOLDEN_CALM -> sin(2.0 * PI * 174.0 * t) * 0.0018 + sin(2.0 * PI * 432.0 * t) * 0.0014
                AmbientMode.CRYSTAL_SERENITY -> sin(2.0 * PI * 528.0 * t) * 0.0020 + sin(2.0 * PI * 285.0 * t) * 0.0010
                AmbientMode.QUIET_EARTH -> sin(2.0 * PI * 174.0 * t) * 0.0030 + sin(2.0 * PI * 285.0 * t) * 0.0014
                AmbientMode.GENTLE_TIDE -> sin(2.0 * PI * 285.0 * t) * 0.0016 + sin(2.0 * PI * 528.0 * t) * 0.0014
            }
            return pad + pluck + bell + tuningColor
        }

        while (running) {
            for (i in 0 until frames) {
                val selected = ambientMode
                if (selected != currentMode) {
                    previousMode = currentMode
                    currentMode = selected
                    modeChangeAt = clock
                }
                val fade = smooth01((clock - modeChangeAt) / 2.5)
                val oldMusic = musicAt(clock, previousMode)
                val newMusic = musicAt(clock, currentMode)
                val startup = smooth01(clock / 2.0)
                // A true zero is a hard mute for the entire music bus. Do not use
                // a floor, compressor makeup gain, or shared master gain here.
                val requestedMusicGain = ambientVolume.coerceIn(0f, 1f)
                val musicGain = if (requestedMusicGain <= 0.0001f) 0.0 else requestedMusicGain.toDouble()
                val music = if (musicGain == 0.0) 0.0 else
                    (oldMusic * (1.0 - fade) + newMusic * fade) * musicGain * startup

                // Independent, band-limited noise air release. The former pair of
                // 37/53 Hz sine waves was too low and too quiet to sound like escaping air.
                val target = if (holdCount > 0 && hissVolume > 0.0001f) 1.0 else 0.0
                val envelopeRate = if (target > airBlend) 0.00034 else 0.000075
                airBlend += (target - airBlend) * envelopeRate
                airNoiseState = airNoiseState * 1664525 + 1013904223
                val noise = (((airNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                airLow += 0.012 * (noise - airLow) // DC/low-frequency removal
                val high = noise - airLow
                airBand += 0.22 * (high - airBand) // soft upper-frequency limit
                val requestedAirGain = hissVolume.coerceIn(0f, 1f)
                val air = if (requestedAirGain <= 0.0001f) 0.0 else
                    airBand * 0.22 * airBlend * requestedAirGain

                val ageNs = System.nanoTime() - popStartNs
                val pop = if (ageNs in 0..190_000_000L) {
                    val age = ageNs / 1_000_000_000.0
                    val phase = 2.0 * PI * (430.0 * age - 720.0 * age * age)
                    val envelope = (1.0 - exp(-age * 145.0)) * exp(-age * 20.0)
                    val body = sin(phase) * envelope * 0.20
                    val airy = sin(2.0 * PI * 920.0 * age) * exp(-age * 43.0) * 0.020
                    (body + airy) * popVolume.coerceIn(0f, 1f)
                } else 0.0

                val mono = tanh(music + air + pop).toFloat()
                val width = (music * 0.035).toFloat()
                buffer[i * 2] = (mono + width).coerceIn(-0.88f, 0.88f)
                buffer[i * 2 + 1] = (mono - width).coerceIn(-0.88f, 0.88f)
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }

    fun close() {
        running = false
        thread?.join(500)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
