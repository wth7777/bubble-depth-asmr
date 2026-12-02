package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Procedural stereo ASMR mix: filtered air-noise during holds + a copyright-free ambient pad. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile private var holdProgress = 0f
    @Volatile var ambientVolume = 0.38f
    @Volatile var hissVolume = 0.42f
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var phaseA = 0.0
    private var phaseB = 0.0
    private var phaseC = 0.0
    private var filteredNoise = 0.0f
    private val random = Random(0xC4A7)

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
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
        thread = Thread({ renderLoop() }, "Bubble-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        while (running) {
            val blockStartNs = System.nanoTime()
            val blockStartSeconds = blockStartNs / 1_000_000_000.0
            for (i in 0 until frames) {
                val t = blockStartSeconds + i / sampleRate.toDouble()
                // Slow, consonant-free evolving pad. No external recording or copyrighted melody.
                phaseA += 2.0 * PI * 110.0 / sampleRate
                phaseB += 2.0 * PI * 164.81 / sampleRate
                phaseC += 2.0 * PI * 220.0 / sampleRate
                if (phaseA > 2 * PI) phaseA -= 2 * PI
                if (phaseB > 2 * PI) phaseB -= 2 * PI
                if (phaseC > 2 * PI) phaseC -= 2 * PI
                val slowBreath = 0.78 + 0.22 * sin(2.0 * PI * 0.035 * t)
                val pad = ((sin(phaseA) * 0.42 + sin(phaseB) * 0.25 + sin(phaseC) * 0.12) * 0.17 * slowBreath).toFloat()

                var hiss = 0f
                if (holdCount > 0) {
                    val p = holdProgress
                    val white = random.nextFloat() * 2f - 1f
                    // Progressively lower the hiss cutoff over the ten-second hold.
                    val cutoff = 0.018f + (1f - p) * 0.16f
                    filteredNoise += cutoff * (white - filteredNoise)
                    val hissEnvelope = (0.72f + 0.28f * sin(2.0 * PI * 0.17 * t)).toFloat()
                    hiss = filteredNoise * hissEnvelope * hissVolume * (0.72f + 0.12f * holdCount.coerceAtMost(3).toFloat())
                } else {
                    filteredNoise *= 0.985f
                }
                val nowNs = blockStartNs + i * 1_000_000_000L / sampleRate
                val popAge = nowNs - popStartNs
                val pop = if (popAge in 0..85_000_000L) {
                    val age = popAge / 1_000_000_000.0
                    (sin(2.0 * PI * (185.0 - 900.0 * age) * age) * kotlin.math.exp(-age * 48.0) * 0.24).toFloat()
                } else 0f
                val sample = (pad * ambientVolume + hiss + pop).coerceIn(-0.85f, 0.85f)
                // Very slight stereo width for the ambient bed; hiss and pop remain centered.
                buffer[i * 2] = (sample + pad * ambientVolume * 0.035f).coerceIn(-0.9f, 0.9f)
                buffer[i * 2 + 1] = (sample - pad * ambientVolume * 0.035f).coerceIn(-0.9f, 0.9f)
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
        thread?.join(300)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
