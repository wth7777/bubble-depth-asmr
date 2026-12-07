package com.cart3r.bubbleasmr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Playback-only FFT analysis for Stillwater's own ambient MediaPlayer sessions. */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val TARGET_CAPTURE_RATE = 20_000 // Visualizer uses milli-Hz.
    private const val DEFAULT_SAMPLE_RATE_HZ = 44_100f

    private data class Bands(val bass: Float, val mids: Float, val highs: Float)

    private val lock = Any()
    private val visualizers = ConcurrentHashMap<Int, Visualizer>()
    private val levels = HashMap<Int, Bands>()
    @Volatile private var enabled = false

    fun attach(context: Context, player: MediaPlayer) {
        if (Build.VERSION.SDK_INT < 23) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "RECORD_AUDIO not granted; built-in playback FFT is unavailable")
            return
        }
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0 || visualizers.containsKey(sessionId)) return

        var candidate: Visualizer? = null
        try {
            candidate = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            candidate.captureSize = minOf(range[1], maxOf(range[0], 1024))
            runCatching { candidate.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
            candidate.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (!enabled || fft == null || fft.size < 8 || !visualizers.containsKey(sessionId)) return
                    val hz = if (samplingRate > 100_000) samplingRate / 1000f else DEFAULT_SAMPLE_RATE_HZ
                    val bands = analyzeFft(fft, hz)
                    synchronized(lock) {
                        levels[sessionId] = bands
                        publishAggregateLocked()
                    }
                }
            }, minOf(TARGET_CAPTURE_RATE, Visualizer.getMaxCaptureRate()), false, true)
            candidate.enabled = enabled
            val previous = visualizers.putIfAbsent(sessionId, candidate)
            if (previous != null) {
                runCatching { candidate.release() }
            } else {
                Log.i(TAG, "Attached playback FFT to MediaPlayer session $sessionId (enabled=$enabled)")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not attach playback FFT to session $sessionId", t)
            runCatching { candidate?.release() }
        }
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val visualizer = visualizers.remove(sessionId)
        synchronized(lock) {
            levels.remove(sessionId)
            publishAggregateLocked()
        }
        if (visualizer != null) {
            runCatching { visualizer.enabled = false }
            runCatching { visualizer.release() }
            Log.i(TAG, "Detached playback FFT from MediaPlayer session $sessionId")
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        visualizers.values.forEach { effect ->
            runCatching { effect.enabled = value }
                .onFailure { Log.w(TAG, "Could not change Visualizer enabled state", it) }
        }
        if (!value) {
            synchronized(lock) {
                levels.clear()
                FractalAudioBus.publishInternal(0f, 0f, 0f)
            }
        }
    }

    private fun analyzeFft(fft: ByteArray, sampleRateHz: Float): Bands {
        val binHz = sampleRateHz / fft.size.toFloat()
        var bassPower = 0.0
        var midPower = 0.0
        var highPower = 0.0
        var bassCount = 0
        var midCount = 0
        var highCount = 0
        for (bin in 1 until (fft.size / 2)) {
            val frequency = bin * binHz
            val real = fft[bin * 2].toInt()
            val imaginary = fft[bin * 2 + 1].toInt()
            val magnitude = (real * real + imaginary * imaginary).toDouble()
            when {
                frequency in 35f..250f -> { bassPower += magnitude; bassCount++ }
                frequency > 250f && frequency <= 4_000f -> { midPower += magnitude; midCount++ }
                frequency > 4_000f && frequency <= 16_000f -> { highPower += magnitude; highCount++ }
            }
        }
        fun normalized(power: Double, count: Int, gain: Float): Float {
            if (count == 0) return 0f
            return (sqrt(power / count).toFloat() / 128f * gain).coerceIn(0f, 1f)
        }
        return Bands(
            normalized(bassPower, bassCount, 3.2f),
            normalized(midPower, midCount, 4.2f),
            normalized(highPower, highCount, 5.0f)
        )
    }

    /** Use the strongest active session, not an average diluted by a prepared-but-idle successor. */
    private fun publishAggregateLocked() {
        if (!enabled) return
        if (levels.isEmpty()) {
            FractalAudioBus.publishInternal(0f, 0f, 0f)
            return
        }
        var bass = 0f
        var mids = 0f
        var highs = 0f
        levels.values.forEach { value ->
            bass = maxOf(bass, value.bass)
            mids = maxOf(mids, value.mids)
            highs = maxOf(highs, value.highs)
        }
        FractalAudioBus.publishInternal(bass, mids, highs)
    }
}
