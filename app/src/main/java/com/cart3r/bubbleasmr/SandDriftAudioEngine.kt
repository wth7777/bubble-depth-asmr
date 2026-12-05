package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Lazily starts an audible granular sand bed only while the user is moving a finger. */
internal class SandDriftAudioEngine {
    private val sampleRate = 24000
    private val blockFrames = 512
    @Volatile private var volume = 0.82f
    @Volatile private var targetIntensity = 0f
    @Volatile private var stopping = false
    @Volatile private var track: AudioTrack? = null
    @Volatile private var writer: Thread? = null
    private val lock = Any()

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        runCatching { track?.setVolume(volume) }
    }

    fun startOrUpdate(intensity: Float) {
        targetIntensity = intensity.coerceIn(0.25f, 1f)
        ensureStarted()
    }

    private fun ensureStarted() {
        if (stopping || writer?.isAlive == true) return
        synchronized(lock) {
            if (stopping || writer?.isAlive == true) return
            // Reclaim a track if a previous writer exited after a device/audio error.
            runCatching { track?.release() }
            track = null
            try {
                val minBytes = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBytes <= 0) {
                    Log.e("StillwaterSand", "Invalid AudioTrack buffer size: $minBytes")
                    return
                }
                val created = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minBytes * 4, blockFrames * 2 * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                if (created.state != AudioTrack.STATE_INITIALIZED) {
                    created.release()
                    Log.e("StillwaterSand", "AudioTrack did not initialize")
                    return
                }
                created.setVolume(volume)
                created.play()
                track = created
                stopping = false
                writer = Thread({ writeLoop(created) }, "Stillwater-Sand-Audio").apply { start() }
                Log.i("StillwaterSand", "Sand audio stream started")
            } catch (error: Exception) {
                Log.e("StillwaterSand", "Unable to start sand audio", error)
                runCatching { track?.release() }
                track = null
                writer = null
            }
        }
    }

    private fun writeLoop(player: AudioTrack) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val samples = ShortArray(blockFrames)
        val random = Random(System.nanoTime())
        var low = 0.0
        var mid = 0.0
        var high = 0.0
        var envelope = 0f
        var phase = 0.0
        var quietBlocks = 0
        try {
            while (!stopping && track === player) {
                val target = if (volume <= 0f) 0f else targetIntensity
                val step = if (target > envelope) 0.62f else 0.34f // ~attack 50ms / release 280ms
                envelope += (target - envelope) * step
                for (i in samples.indices) {
                    val white = random.nextDouble(-1.0, 1.0)
                    low += (white - low) * 0.004
                    mid += (white - mid) * 0.045
                    high += (white - high) * 0.30
                    phase += 2.0 * PI * 0.11 / sampleRate
                    val swish = 0.84 + 0.10 * sin(phase) + 0.06 * sin(phase * 1.73 + 1.2)
                    val granular = (low * 0.20 + (mid - low) * 0.40 + (high - mid) * 0.72)
                    val softGrain = if (random.nextFloat() > 0.9990f) random.nextDouble(-0.12, 0.12) else 0.0
                    // Audible but gentle: continuous fine grains, filtered air, and a low sand body.
                    val sample = ((granular * swish + softGrain) * envelope * 0.76)
                        .coerceIn(-0.82, 0.82)
                    samples[i] = (sample * Short.MAX_VALUE).toInt().toShort()
                }
                val written = player.write(samples, 0, samples.size)
                if (written < 0) {
                    Log.e("StillwaterSand", "AudioTrack write failed: $written")
                    break
                }
                if (target <= 0f && envelope < 0.002f) quietBlocks++ else quietBlocks = 0
                if (quietBlocks >= 3 && targetIntensity <= 0f) {
                    runCatching { player.pause(); player.flush() }
                    break
                }
            }
        } catch (error: Exception) {
            if (!stopping) Log.e("StillwaterSand", "Sand audio writer stopped unexpectedly", error)
        }
    }

    fun fadeOut() {
        targetIntensity = 0f
    }

    fun stopImmediately() {
        targetIntensity = 0f
        runCatching { track?.setVolume(0f); track?.pause(); track?.flush() }
    }

    fun release() {
        synchronized(lock) {
            stopping = true
            targetIntensity = 0f
            val oldWriter = writer
            val oldTrack = track
            track = null
            writer = null
            runCatching { oldTrack?.setVolume(0f); oldTrack?.pause(); oldTrack?.flush() }
            if (oldWriter != null && oldWriter !== Thread.currentThread()) {
                runCatching { oldWriter.join(180) }
            }
            runCatching { oldTrack?.release() }
        }
    }
}
