package com.cart3r.bubbleasmr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Playback-only FFT analysis for Stillwater's own MediaPlayer audio sessions. */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val TARGET_CAPTURE_RATE = 20_000
    private const val DEFAULT_SAMPLE_RATE_HZ = 44_100f

    private data class Bands(val bass: Float, val mids: Float, val highs: Float)

    private val lock = Any()
    private val visualizers = ConcurrentHashMap<Int, Visualizer>()
    private val levels = HashMap<Int, Bands>()
    private val pending = Collections.synchronizedMap(WeakHashMap<MediaPlayer, Context>())
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var enabled = false
    @Volatile private var retryPosted = false

    private val retryPending = object : Runnable {
        override fun run() {
            retryPosted = false
            if (!enabled || pending.isEmpty()) return
            val waiting = synchronized(pending) { pending.entries.map { it.key to it.value } }
            waiting.forEach { (player, context) -> attach(context, player) }
            if (enabled && pending.isNotEmpty()) scheduleRetry()
        }
    }

    fun attach(context: Context, player: MediaPlayer) {
        if (Build.VERSION.SDK_INT < 23) return
        val appContext = context.applicationContext
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending[player] = appContext
            Log.i(TAG, "Waiting for RECORD_AUDIO permission to analyze built-in playback (no microphone recording)")
            scheduleRetry()
            return
        }
        pending.remove(player)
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
                    val sampleRate = if (samplingRate > 100_000) samplingRate / 1000f else DEFAULT_SAMPLE_RATE_HZ
                    val bands = analyzeFft(fft, sampleRate)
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
                Log.i(TAG, "Attached MediaPlayer FFT to session $sessionId (enabled=$enabled)")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not attach playback FFT to session $sessionId", t)
            runCatching { candidate?.release() }
        }
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        pending.remove(player)
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val visualizer = visualizers.remove(sessionId)
        synchronized(lock) {
            levels.remove(sessionId)
            publishAggregateLocked()
        }
        if (visualizer != null) {
            runCatching { visualizer.enabled = false }
            runCatching { visualizer.release() }
            Log.i(TAG, "Detached MediaPlayer FFT from session $sessionId")
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        visualizers.values.forEach { effect ->
            runCatching { effect.enabled = value }
                .onFailure { Log.w(TAG, "Could not change Visualizer enabled state", it) }
        }
        if (value) {
            val waiting = synchronized(pending) { pending.entries.map { it.key to it.value } }
            waiting.forEach { (player, context) -> attach(context, player) }
            if (pending.isNotEmpty()) scheduleRetry()
        } else {
            mainHandler.removeCallbacks(retryPending)
            retryPosted = false
            synchronized(lock) {
                levels.clear()
                FractalAudioBus.clearMediaPlayer()
            }
        }
    }

    private fun scheduleRetry() {
        if (!enabled || retryPosted) return
        retryPosted = true
        mainHandler.postDelayed(retryPending, 700L)
    }

    private fun analyzeFft(fft: ByteArray, sampleRateHz: Float): Bands {
        val binHz = sampleRateHz / fft.size.toFloat()
        var bassPower = 0.0
        var midPower = 0.0
        var highPower = 0.0
        var bassCount = 0
        var midCount = 0
        var highCount = 0
        for (bin in 1 until fft.size / 2) {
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

    private fun publishAggregateLocked() {
        if (!enabled) return
        if (levels.isEmpty()) {
            FractalAudioBus.clearMediaPlayer()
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
        FractalAudioBus.publishMediaPlayer(bass, mids, highs)
    }
}
