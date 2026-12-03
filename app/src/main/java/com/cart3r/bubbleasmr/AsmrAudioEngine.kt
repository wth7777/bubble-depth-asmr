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
        val beatSeconds = 60.0 / 66.0
        val roots = doubleArrayOf(110.0, 130.81, 146.83, 98.0)
        val scale = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        val plucks = intArrayOf(0, 2, 4, 1, 3, 2, 5, 3, 0, 2, 4, 6, 3, 1, 5, 2)
        var clock = 0.0
        while (running) {
            for (i in 0 until frames) {
                val mode = ambientMode
                val beatPosition = clock / beatSeconds
                val beatNumber = floor(beatPosition).toInt()
                val beatPhase = (beatPosition - floor(beatPosition)).toFloat()
                val bar = ((beatNumber / 4) % 4 + 4) % 4
                val root = roots[bar] * if (mode == AmbientMode.GOLDEN_CALM) (432.0 / 440.0) else 1.0
                val breath = 0.78 + 0.22 * sin(2.0 * PI * 0.025 * clock)
                val shimmer = 0.88 + 0.12 * sin(2.0 * PI * 0.075 * clock + 0.7)
                val pad = (
                    sin(2.0 * PI * root * clock) * 0.17 +
                    sin(2.0 * PI * root * 1.2 * clock + 0.13) * 0.15 +
                    sin(2.0 * PI * root * 1.498 * clock + 0.27) * 0.14 +
                    sin(2.0 * PI * root * 1.782 * clock + 0.52) * 0.10 +
                    sin(2.0 * PI * root * 2.003 * clock + 0.2) * 0.08
                ) * breath * shimmer

                val eighthPosition = clock / (beatSeconds * 0.5)
                val eighthIndex = floor(eighthPosition).toInt()
                val eighthPhase = (eighthPosition - floor(eighthPosition)).toFloat()
                val step = ((eighthIndex % plucks.size) + plucks.size) % plucks.size
                val note = root * 2.0 * scale[plucks[step]]
                val env = exp(-eighthPhase * 8.0)
                val pluck = (sin(2.0 * PI * note * clock) + 0.22 * sin(2.0 * PI * note * 2.01 * clock)) * env * 0.045
                val bellNote = root * 3.0 * scale[(plucks[(step + 5) % plucks.size] + 1).coerceIn(0, 6)]
                val bell = (sin(2.0 * PI * bellNote * clock) + 0.18 * sin(2.0 * PI * bellNote * 2.76 * clock)) *
                    (if (step % 5 == 2) exp(-eighthPhase * 4.0) else 0.0) * 0.035

                val special528 = if (mode == AmbientMode.CRYSTAL_SERENITY) {
                    // A gently blended, softly modulated 528 Hz color; never a naked continuous beep.
                    (sin(2.0 * PI * 528.0 * clock) * 0.018 +
                        sin(2.0 * PI * 264.0 * clock + 0.2) * 0.012) *
                        (0.72 + 0.28 * sin(2.0 * PI * 0.035 * clock))
                } else 0.0
                val music = (pad + pluck + bell + special528) * ambientVolume

                // Soft air release: lower level, reduced high-frequency hiss and rounded tone.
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

                val ageNs = System.nanoTime() - popStartNs
                val pop = if (ageNs in 0..115_000_000L) {
                    val age = ageNs / 1_000_000_000.0
                    val f0 = 245.0
                    val body = sin(2.0 * PI * (f0 - 620.0 * age) * age) * exp(-age * 42.0)
                    val softTick = sin(2.0 * PI * 1450.0 * age) * exp(-age * 115.0)
                    ((body * 0.20 + softTick * 0.018) * popVolume).toFloat()
                } else 0f

                val center = (music + air + pop).toFloat()
                val width = ((pad + bell * 0.3) * ambientVolume * 0.22).toFloat()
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
