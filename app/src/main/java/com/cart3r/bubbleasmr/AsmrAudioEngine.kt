package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

/** Procedural ASMR mix: breathy escaping-air sound, soft pop, and original ambient synth beat. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile private var holdProgress = 0f
    @Volatile var ambientVolume = 0.34f
    @Volatile var hissVolume = 0.48f
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0f
    private var airBand = 0f
    private var airBlend = 0f
    private val random = Random(0xC4A7)

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(4096)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = audioTrack
        running = true
        audioTrack.play()
        thread = Thread({ renderLoop() }, "Bubble-ASMR-Audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val beatSeconds = 60.0 / 78.0
        val chordRoots = doubleArrayOf(110.0, 130.81, 98.0, 146.83)
        val arpPattern = intArrayOf(0, 2, 1, 3, 2, 1, 0, 2)
        val arpMultipliers = doubleArrayOf(2.0, 3.0, 2.5, 4.0)

        while (running) {
            val blockStartNs = System.nanoTime()
            for (i in 0 until frames) {
                val t = blockStartNs / 1_000_000_000.0 + i / sampleRate.toDouble()
                val beatPosition = t / beatSeconds
                val beatNumber = floor(beatPosition).toInt()
                val beatPhase = (beatPosition - floor(beatPosition)).toFloat()
                val beatInBar = ((beatNumber % 4) + 4) % 4
                val bar = floor(beatPosition / 4.0).toInt()
                val root = chordRoots[((bar / 2) % chordRoots.size).toInt()]
                val slowBreath = 0.78 + 0.22 * sin(2.0 * PI * 0.035 * t)

                // Warm, slowly evolving chord pad with a little upper shimmer.
                val pad = (
                    sin(2.0 * PI * root * t) * 0.34 +
                    sin(2.0 * PI * root * 1.25 * t) * 0.23 +
                    sin(2.0 * PI * root * 1.5 * t) * 0.20 +
                    sin(2.0 * PI * root * 2.0 * t) * 0.09 +
                    sin(2.0 * PI * root * 3.0 * t) * 0.035
                ) * 0.19 * slowBreath

                // A quiet pulsing synth bass follows the beat without becoming a drone.
                val bassEnvelope = exp((-beatPhase * 5.5f).toDouble())
                val bass = sin(2.0 * PI * (root * 0.5) * t) * bassEnvelope * 0.055

                // Soft eighth-note synth plucks provide musical movement.
                val eighthPosition = t / (beatSeconds * 0.5)
                val eighthIndex = floor(eighthPosition).toInt()
                val eighthPhase = (eighthPosition - floor(eighthPosition)).toFloat()
                val note = root * arpMultipliers[arpPattern[((eighthIndex % 8) + 8) % 8]]
                val pluckEnvelope = exp((-eighthPhase * 12f).toDouble())
                val pluck = (sin(2.0 * PI * note * t) + 0.24 * sin(2.0 * PI * note * 2.01 * t)) * pluckEnvelope * 0.035

                // Gentle electronic kick on beats 1 and 3.
                val kick = if (beatInBar == 0 || beatInBar == 2) {
                    val frequency = 48.0 + 38.0 * exp((-beatPhase * 18f).toDouble())
                    sin(2.0 * PI * frequency * beatPhase * beatSeconds) * exp((-beatPhase * 15f).toDouble()) * 0.105
                } else 0.0

                // Soft snare texture on beats 2 and 4, plus a very quiet eighth-note hat.
                val snare = if (beatInBar == 1 || beatInBar == 3) {
                    random.nextDouble(-1.0, 1.0) * exp((-beatPhase * 38f).toDouble()) * 0.018
                } else 0.0
                val hat = if (eighthPhase < 0.18f) {
                    random.nextDouble(-1.0, 1.0) * exp((-eighthPhase * 30f).toDouble()) * 0.006
                } else 0.0
                val music = (pad + bass + pluck + kick + snare + hat) * ambientVolume

                // Pressurized-air release: soft breath noise plus a descending airy whistle.
                val target = if (holdCount > 0) 1f else 0f
                airBlend += (target - airBlend) * if (target > airBlend) 0.0065f else 0.0018f
                val p = holdProgress
                val white = random.nextFloat() * 2f - 1f
                airLow += 0.12f * (white - airLow)
                val highNoise = white - airLow
                airBand += 0.22f * (highNoise - airBand)
                val whistleHz = 920.0 - 420.0 * p
                val whistle = sin(2.0 * PI * whistleHz * t + 0.18 * sin(2.0 * PI * 2.1 * t))
                val breathPulse = 0.86 + 0.14 * sin(2.0 * PI * 0.23 * t)
                val touchGain = (0.72 + 0.18 * (holdCount.coerceAtMost(4) - 1).coerceAtLeast(0)).toFloat()
                val air = (airBand * 0.66f + whistle.toFloat() * 0.12f) * breathPulse.toFloat() * airBlend * hissVolume * touchGain

                val nowNs = blockStartNs + i * 1_000_000_000L / sampleRate
                val popAge = nowNs - popStartNs
                val pop = if (popAge in 0..105_000_000L) {
                    val age = popAge / 1_000_000_000.0
                    val body = sin(2.0 * PI * (205.0 - 760.0 * age) * age) * exp(-age * 39.0)
                    val tick = random.nextDouble(-1.0, 1.0) * exp(-age * 100.0)
                    ((body * 0.19 + tick * 0.025) * hissVolume).toFloat()
                } else 0f

                val center = (music + air + pop).toFloat().coerceIn(-0.82f, 0.82f)
                val width = (pad * ambientVolume * 0.045).toFloat()
                buffer[i * 2] = (center + width).coerceIn(-0.9f, 0.9f)
                buffer[i * 2 + 1] = (center - width).coerceIn(-0.9f, 0.9f)
            }
            val written = track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1
            if (written < 0) break
        }
    }

    @Volatile private var popStartNs = Long.MIN_VALUE

    fun playPop() {
        popStartNs = System.nanoTime()
    }

    fun close() {
        running = false
        thread?.join(350)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
