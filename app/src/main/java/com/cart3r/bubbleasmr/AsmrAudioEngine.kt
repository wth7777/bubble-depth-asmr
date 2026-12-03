package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

/** Procedural audio: retained pressurized-air release/pop plus a clearly audible ambient synth groove. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile private var holdProgress = 0f
    @Volatile var ambientVolume = 0.70f
    @Volatile var hissVolume = 0.48f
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
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = audioTrack
        running = true
        audioTrack.play()
        thread = Thread({ renderLoop() }, "Bubble-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val beatSeconds = 60.0 / 78.0
        // A four-bar minor-key progression; the phrase loops cleanly every four bars.
        val roots = doubleArrayOf(110.0, 130.81, 146.83, 98.0)
        val pluckSteps = intArrayOf(0, 2, 4, 1, 3, 2, 5, 3, 0, 2, 4, 6, 3, 1, 5, 2)
        val scale = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983, 1.7818, 2.0, 2.2449)
        var musicClock = 0.0

        while (running) {
            for (i in 0 until frames) {
                val t = musicClock
                val beatPosition = t / beatSeconds
                val beatNumber = floor(beatPosition).toInt()
                val beatPhase = (beatPosition - floor(beatPosition)).toFloat()
                val beatInBar = ((beatNumber % 4) + 4) % 4
                val bar = ((beatNumber / 4) % 4 + 4) % 4
                val root = roots[bar]
                val breath = 0.72 + 0.28 * sin(2.0 * PI * 0.027 * t)
                val slowShimmer = 0.82 + 0.18 * sin(2.0 * PI * 0.11 * t + 0.7)

                // Wider, slowly evolving suspended-minor pad with gentle detuning.
                // The upper chord tones keep the sound airy instead of bass-heavy.
                val padFundamental = sin(2.0 * PI * root * t) * 0.15
                val padThird = sin(2.0 * PI * root * 1.2 * t + 0.13) * 0.15
                val padFifth = sin(2.0 * PI * root * 1.498 * t + 0.27) * 0.14
                val padSeventh = sin(2.0 * PI * root * 1.782 * t + 0.52) * 0.105
                val padOctave = sin(2.0 * PI * root * 2.003 * t + 0.2) * 0.09
                val padAir = sin(2.0 * PI * root * 3.997 * t + 0.4) * 0.065 + sin(2.0 * PI * root * 5.01 * t) * 0.04
                val pad = (padFundamental + padThird + padFifth + padSeventh + padOctave + padAir) * 0.68 * breath * slowShimmer

                // Soft but unmistakable kick on beats 1 and 3, with a short downward pitch sweep.
                val kickAge = beatPhase * beatSeconds
                val kick = if (beatInBar == 0 || beatInBar == 2) {
                    val phase = 2.0 * PI * (54.0 * kickAge + 34.0 * (1.0 - exp(-kickAge * 22.0)) / 22.0)
                    sin(phase) * exp(-kickAge * 10.5) * 0.27
                } else 0.0

                // Gentle snare/clap on beats 2 and 4, with filtered body and short noise transient.
                val snare = if (beatInBar == 1 || beatInBar == 3) {
                    val env = exp(-beatPhase * 34.0)
                    (random.nextDouble(-1.0, 1.0) * 0.075 + sin(2.0 * PI * 185.0 * t) * 0.035) * env
                } else 0.0

                // Eighth-note closed hats and syncopated soft synth plucks create a real groove.
                val eighthPosition = t / (beatSeconds * 0.5)
                val eighthIndex = floor(eighthPosition).toInt()
                val eighthPhase = (eighthPosition - floor(eighthPosition)).toFloat()
                val hat = if (eighthPhase < 0.16f) random.nextDouble(-1.0, 1.0) * exp(-eighthPhase * 42.0) * 0.028 else 0.0
                val step = ((eighthIndex % pluckSteps.size) + pluckSteps.size) % pluckSteps.size
                val pluckNote = root * 2.0 * scale[pluckSteps[step]]
                val pluckEnv = exp(-eighthPhase * 9.5f)
                val pluck = (sin(2.0 * PI * pluckNote * t) + 0.28 * sin(2.0 * PI * pluckNote * 2.01 * t)) * pluckEnv * 0.095
                // Occasional glassy bell accents add a little sparkle without crowding the loop.
                val bellGate = if (step % 4 == 2 || step % 4 == 3) exp(-eighthPhase.toDouble() * 5.2) else 0.0
                val bellNote = root * 3.0 * scale[(pluckSteps[(step + 5) % pluckSteps.size] + 1).coerceIn(0, 6)]
                val bell = (sin(2.0 * PI * bellNote * t) + 0.24 * sin(2.0 * PI * bellNote * 2.76 * t)) * bellGate * 0.042
                val music = (pad + kick + snare + hat + pluck + bell) * ambientVolume

                // Preserve the soft pressurized-air / tire-deflation sound from the first revision.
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

                val popAgeNs = System.nanoTime() - popStartNs
                val pop = if (popAgeNs in 0..105_000_000L) {
                    val age = popAgeNs / 1_000_000_000.0
                    val body = sin(2.0 * PI * (205.0 - 760.0 * age) * age) * exp(-age * 39.0)
                    val tick = random.nextDouble(-1.0, 1.0) * exp(-age * 100.0)
                    ((body * 0.19 + tick * 0.025) * hissVolume).toFloat()
                } else 0f

                // Gentle stereo width on the pad; drums remain centered.
                val center = (music + air + pop).toFloat()
                val width = ((pad + bell * 0.35) * ambientVolume * 0.28).toFloat()
                buffer[i * 2] = (center + width).coerceIn(-0.92f, 0.92f)
                buffer[i * 2 + 1] = (center - width).coerceIn(-0.92f, 0.92f)
                musicClock += 1.0 / sampleRate
            }
            val written = track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1
            if (written < 0) break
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
