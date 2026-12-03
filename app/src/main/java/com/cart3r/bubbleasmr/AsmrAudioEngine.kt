package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

enum class AmbientMode(val title: String, val subtitle: String) {
    DEEP_DRIFT("Deep Drift", "The original slow, evolving ambient"),
    GOLDEN_CALM("Golden Calm · 432", "Warm, softly tuned golden harmonies"),
    CRYSTAL_SERENITY("Crystal Serenity · 528", "Airy glass tones and a gentle 528 Hz color")
}

/** Self-contained procedural ASMR audio. No third-party recordings or copyrighted assets. */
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
    private var airLow = 0f
    private var airBand = 0f
    private var airBlend = 0f
    private val random = Random(0xC4A7)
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

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val roots = doubleArrayOf(110.0, 130.81, 146.83, 98.0)
        val deepScale = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        val warmScale = doubleArrayOf(1.0, 1.1225, 1.2599, 1.4983, 1.5874, 1.8877, 2.0)
        val crystalScale = doubleArrayOf(1.0, 1.1892, 1.4142, 1.5874, 1.7818, 2.0, 2.3784)
        val sequence = intArrayOf(0, 2, 4, 1, 3, 2, 5, 3, 0, 2, 4, 6, 3, 1, 5, 2)
        var clock = 0.0
        while (running) {
            for (i in 0 until frames) {
                val mode = ambientMode
                // The three soundscapes deliberately use different rhythms, registers,
                // note movement and timbres so switching is unmistakable.
                val bpm = when (mode) {
                    AmbientMode.DEEP_DRIFT -> 58.0
                    AmbientMode.GOLDEN_CALM -> 72.0
                    AmbientMode.CRYSTAL_SERENITY -> 64.0
                }
                val beatSeconds = 60.0 / bpm
                val beatPosition = clock / beatSeconds
                val beatNumber = floor(beatPosition).toInt()
                val bar = ((beatNumber / 4) % 4 + 4) % 4
                val tuning = if (mode == AmbientMode.GOLDEN_CALM) 432.0 / 440.0 else 1.0
                val root = roots[bar] * tuning
                val breath = 0.72 + 0.28 * sin(2.0 * PI * 0.018 * clock)
                val slowPulse = 0.82 + 0.18 * sin(2.0 * PI * 0.11 * clock)

                val eighthPosition = clock / (beatSeconds * 0.5)
                val eighthIndex = floor(eighthPosition).toInt()
                val eighthPhase = (eighthPosition - floor(eighthPosition)).toFloat()
                val step = ((eighthIndex % sequence.size) + sequence.size) % sequence.size
                val scale = when (mode) {
                    AmbientMode.DEEP_DRIFT -> deepScale
                    AmbientMode.GOLDEN_CALM -> warmScale
                    AmbientMode.CRYSTAL_SERENITY -> crystalScale
                }
                val note = root * (if (mode == AmbientMode.GOLDEN_CALM) 2.0 else 2.7) * scale[sequence[step]]
                val pluckEnv = exp(-eighthPhase * if (mode == AmbientMode.CRYSTAL_SERENITY) 5.0 else 8.0)
                val pluck = when (mode) {
                    AmbientMode.DEEP_DRIFT ->
                        (sin(2.0 * PI * note * clock) * 0.035 + sin(2.0 * PI * note * 1.5 * clock) * 0.009) * pluckEnv
                    AmbientMode.GOLDEN_CALM ->
                        (sin(2.0 * PI * note * clock) * 0.075 + sin(2.0 * PI * note * 2.0 * clock) * 0.018) * pluckEnv
                    AmbientMode.CRYSTAL_SERENITY ->
                        (sin(2.0 * PI * note * clock) * 0.055 + sin(2.0 * PI * note * 3.01 * clock) * 0.012) *
                            (if (step % 3 == 0) pluckEnv else 0.0)
                }

                val pad = when (mode) {
                    AmbientMode.DEEP_DRIFT -> (
                        sin(2.0 * PI * root * clock) * 0.20 +
                        sin(2.0 * PI * root * 1.25 * clock + 0.2) * 0.16 +
                        sin(2.0 * PI * root * 1.5 * clock + 0.4) * 0.12
                    ) * breath
                    AmbientMode.GOLDEN_CALM -> (
                        sin(2.0 * PI * root * 0.5 * clock) * 0.17 +
                        sin(2.0 * PI * root * 1.5 * clock + 0.4) * 0.12 +
                        sin(2.0 * PI * root * 2.0 * clock + 0.8) * 0.07
                    ) * (0.8 + 0.2 * sin(2.0 * PI * 0.07 * clock))
                    AmbientMode.CRYSTAL_SERENITY -> (
                        sin(2.0 * PI * root * 1.5 * clock) * 0.09 +
                        sin(2.0 * PI * root * 2.0 * clock + 0.5) * 0.06
                    ) * slowPulse
                }
                val bell = if (mode == AmbientMode.CRYSTAL_SERENITY && step % 2 == 0) {
                    sin(2.0 * PI * root * 5.0 * scale[(step + 2) % scale.size] * clock) *
                        exp(-eighthPhase * 3.0) * 0.045
                } else if (mode == AmbientMode.GOLDEN_CALM && step % 4 == 1) {
                    sin(2.0 * PI * root * 3.0 * clock) * exp(-eighthPhase * 5.0) * 0.018
                } else 0.0

                val tunedColor = if (mode == AmbientMode.CRYSTAL_SERENITY) {
                    (sin(2.0 * PI * 528.0 * clock) * 0.018 +
                        sin(2.0 * PI * 264.0 * clock + 0.2) * 0.012) *
                        (0.72 + 0.28 * sin(2.0 * PI * 0.035 * clock))
                } else 0.0
                val music = (pad + pluck + bell + tunedColor) * ambientVolume

                val target = if (holdCount > 0) 1f else 0f
                airBlend += (target - airBlend) * if (target > airBlend) 0.0045f else 0.0014f
                val white = random.nextFloat() * 2f - 1f
                airLow += 0.055f * (white - airLow)
                val highNoise = white - airLow
                airBand += 0.075f * (highNoise - airBand)
                val p = holdProgress
                val whistleHz = 510.0 - 145.0 * p
                val whistle = sin(2.0 * PI * whistleHz * clock + 0.12 * sin(2.0 * PI * 1.4 * clock))
                val air = (airBand * 0.23f + whistle.toFloat() * 0.055f) * airBlend * hissVolume

                // A rounded, airy soap-film release: soft attack, falling pitch and
                // no sharp electronic impulse/click.
                val ageNs = System.nanoTime() - popStartNs
                val pop = if (ageNs in 0..210_000_000L) {
                    val age = ageNs / 1_000_000_000.0
                    val phase = 2.0 * PI * (520.0 * age - 620.0 * age * age)
                    val envelope = (1.0 - exp(-age * 180.0)) * exp(-age * 17.0)
                    val body = sin(phase) * envelope * 0.19
                    val airy = sin(2.0 * PI * 980.0 * age) * exp(-age * 38.0) * 0.012
                    ((body + airy) * popVolume).toFloat()
                } else 0f

                val center = (music + air + pop).toFloat()
                val width = ((pad + bell * 0.35) * ambientVolume * 0.18).toFloat()
                buffer[i * 2] = (center + width).coerceIn(-0.88f, 0.88f)
                buffer[i * 2 + 1] = (center - width).coerceIn(-0.88f, 0.88f)
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }

    fun close() {
        running = false
        thread?.join(350)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
