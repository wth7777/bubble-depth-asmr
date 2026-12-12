package com.cart3r.bubbleasmr.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Android 10+ external-app playback capture. Internal app playback is not used as input here. */
@RequiresApi(Build.VERSION_CODES.Q)
class LuminousExternalPcmCapture(
    private val projection: MediaProjection,
    private val bus: LuminousAudioBus,
    private val spectrumBus: LuminousSpectrumBus = LuminousSpectrumBus,
    private val sampleRate: Int = 48_000,
    private val channels: Int = 2
) {
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private val callbackHandler = Handler(Looper.getMainLooper())
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Android can revoke capture independently (for example, from the system UI).
            stop()
        }
    }
    @Volatile private var callbackRegistered = false

    fun start() {
        check(running.compareAndSet(false, true)) { "External capture already running" }
        try {
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate).setChannelMask(channelMask).build()
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val minBytes = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            check(minBytes > 0) { "AudioRecord minimum buffer query failed: $minBytes" }
            val bufferBytes = maxOf(minBytes * 2, sampleRate * channels * 2 / 5)
            val record = AudioRecord.Builder().setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes).setAudioPlaybackCaptureConfig(config).build()
            check(record.state == AudioRecord.STATE_INITIALIZED) { "External AudioRecord failed to initialize" }
            recorder = record
            projection.registerCallback(projectionCallback, callbackHandler)
            callbackRegistered = true
            bus.setExternalActive(true)
            spectrumBus.setExternalActive(true)
            val analyzer = PcmBandAnalyzer(
                sampleRate, channels,
                onSpectrumFrame = spectrumBus::publishExternal,
                onFrame = bus::publishExternal
            )
            record.startRecording()
            worker = thread(name = "LuminousExternalPcm", isDaemon = true) {
                val buffer = ShortArray(2048 * channels)
                while (running.get()) {
                    val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count > 0) analyzer.acceptShorts(buffer, count)
                    else if (count < 0) Log.w("LuminousAudio", "External AudioRecord read failed: $count")
                }
            }
        } catch (t: Throwable) {
            stop()
            throw t
        }
    }

    @Synchronized fun stop() {
        running.set(false)
        val activeRecorder = recorder
        recorder = null
        runCatching { activeRecorder?.stop() }
        runCatching { activeRecorder?.release() }
        val activeWorker = worker
        worker = null
        if (activeWorker != null && activeWorker !== Thread.currentThread()) {
            runCatching { activeWorker.join(350) }
        }
        if (callbackRegistered) {
            callbackRegistered = false
            runCatching { projection.unregisterCallback(projectionCallback) }
        }
        bus.setExternalActive(false)
        spectrumBus.setExternalActive(false)
    }
}
