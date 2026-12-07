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

/** Playback-only FFT analysis for Stillwater's own MediaPlayer sessions. */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val TARGET_CAPTURE_RATE = 20_000
    private const val DEFAULT_SAMPLE_RATE_HZ = 44_100f
    private const val REPORT_INTERVAL_MS = 2_500L

    private data class Bands(val bass: Float, val mids: Float, val highs: Float)
    private data class SessionState(
        val visualizer: Visualizer,
        @Volatile var callbacks: Long = 0,
        @Volatile var lastReportMs: Long = 0,
        @Volatile var lastBands: Bands = Bands(0f, 0f, 0f)
    )

    private val lock = Any()
    private val sessions = ConcurrentHashMap<Int, SessionState>()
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

    /** Call after MediaPlayer.onPrepared, not merely after setDataSource/prepareAsync. */
    fun attach(context: Context, player: MediaPlayer) {
        if (Build.VERSION.SDK_INT < 23) {
            Log.w(TAG, "Visualizer playback analysis requires API 23+")
            return
        }
        val appContext = context.applicationContext
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending[player] = appContext
            Log.i(TAG, "WAITING_PERMISSION player=${playerIdentity(player)}; RECORD_AUDIO is required for playback visualization only")
            scheduleRetry()
            return
        }
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0) {
            pending[player] = appContext
            Log.w(TAG, "WAITING_SESSION player=${playerIdentity(player)} session=$sessionId; will retry")
            scheduleRetry()
            return
        }
        pending.remove(player)
        if (sessions.containsKey(sessionId)) {
            Log.d(TAG, "ALREADY_ATTACHED player=${playerIdentity(player)} session=$sessionId")
            return
        }

        var candidate: Visualizer? = null
        try {
            candidate = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = minOf(range[1], maxOf(range[0], 1024))
            candidate.captureSize = captureSize
            runCatching { candidate.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
            val state = SessionState(candidate)
            candidate.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (!enabled || fft == null || fft.size < 8) return
                    val active = sessions[sessionId] ?: return
                    val sampleRateHz = if (samplingRate > 100_000) samplingRate / 1000f else DEFAULT_SAMPLE_RATE_HZ
                    val bands = analyzeFft(fft, sampleRateHz)
                    active.callbacks++
                    active.lastBands = bands
                    synchronized(lock) {
                        levels[sessionId] = bands
                        publishAggregateLocked()
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - active.lastReportMs >= REPORT_INTERVAL_MS) {
                        active.lastReportMs = now
                        Log.i(TAG, "FFT_OK session=$sessionId callbacks=${active.callbacks} rateHz=$sampleRateHz bytes=${fft.size} bass=${bands.bass} mids=${bands.mids} highs=${bands.highs}")
                    }
                }
            }, minOf(TARGET_CAPTURE_RATE, Visualizer.getMaxCaptureRate()), false, true)

            val previous = sessions.putIfAbsent(sessionId, state)
            if (previous != null) {
                runCatching { candidate.release() }
                Log.d(TAG, "SESSION_COLLISION player=${playerIdentity(player)} session=$sessionId; existing analyzer retained")
                return
            }
            candidate.enabled = enabled
            Log.i(TAG, "ATTACHED player=${playerIdentity(player)} session=$sessionId enabled=$enabled captureSize=$captureSize captureRate=${minOf(TARGET_CAPTURE_RATE, Visualizer.getMaxCaptureRate())}")
        } catch (t: Throwable) {
            Log.e(TAG, "ATTACH_FAILED player=${playerIdentity(player)} session=$sessionId error=${t.javaClass.simpleName}:${t.message}", t)
            runCatching { candidate?.release() }
        }
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        pending.remove(player)
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val state = sessions.remove(sessionId)
        synchronized(lock) {
            levels.remove(sessionId)
            publishAggregateLocked()
        }
        if (state != null) {
            runCatching { state.visualizer.enabled = false }
            runCatching { state.visualizer.release() }
            Log.i(TAG, "DETACHED player=${playerIdentity(player)} session=$sessionId callbacks=${state.callbacks}")
        } else {
            Log.d(TAG, "DETACH_NOOP player=${playerIdentity(player)} session=$sessionId")
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        sessions.values.forEach { state ->
            runCatching { state.visualizer.enabled = value }
                .onFailure { Log.w(TAG, "ENABLE_FAILED error=${it.javaClass.simpleName}:${it.message}") }
        }
        Log.i(TAG, "ANALYZER_ENABLED=$value activeSessions=${sessions.size} pendingPlayers=${pending.size}")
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

    private fun playerIdentity(player: MediaPlayer): String = Integer.toHexString(System.identityHashCode(player))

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
        return Bands(normalized(bassPower, bassCount, 3.2f), normalized(midPower, midCount, 4.2f), normalized(highPower, highCount, 5.0f))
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
