package com.cart3r.bubbleasmr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** FFT analysis of Stillwater-owned MediaPlayer output. No microphone/AudioRecord access. */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val CAPTURE_RATE = 20_000
    private const val REPORT_INTERVAL_MS = 2_500L
    private const val ACTIVE_FRESH_MS = 650L
    private const val RETRY_MS = 700L

    private data class Bands(val bass: Float, val mids: Float, val highs: Float) {
        companion object { val ZERO = Bands(0f, 0f, 0f) }
    }
    private data class SessionState(
        val visualizer: Visualizer,
        val player: WeakReference<MediaPlayer>,
        val label: String,
        @Volatile var callbacks: Long = 0L,
        @Volatile var lastReportMs: Long = 0L,
        @Volatile var lastCallbackMs: Long = 0L,
        @Volatile var bands: Bands = Bands.ZERO
    )
    private data class Pending(val context: Context, val label: String)

    private val lock = Any()
    private val sessions = ConcurrentHashMap<Int, SessionState>()
    private val pending = Collections.synchronizedMap(WeakHashMap<MediaPlayer, Pending>())
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var enabled = false
    @Volatile private var retryScheduled = false

    private val retryTask = object : Runnable {
        override fun run() {
            retryScheduled = false
            if (!enabled) return
            val waiting = synchronized(pending) { pending.entries.map { Triple(it.key, it.value.context, it.value.label) } }
            waiting.forEach { (player, context, label) -> attach(context, player, label) }
            if (pending.isNotEmpty()) scheduleRetry()
        }
    }

    /** Call from MediaPlayer.OnPreparedListener. Context is used only for permission checks. */
    fun attach(context: Context, player: MediaPlayer, label: String = "ambient") {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending[player] = Pending(app, label)
            Log.i(TAG, "WAITING_PERMISSION label=$label")
            if (enabled) scheduleRetry()
            return
        }
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0) {
            pending[player] = Pending(app, label)
            Log.w(TAG, "WAITING_SESSION label=$label session=$sessionId")
            if (enabled) scheduleRetry()
            return
        }
        pending.remove(player)
        if (sessions.containsKey(sessionId)) {
            Log.d(TAG, "ALREADY_ATTACHED label=$label session=$sessionId")
            return
        }

        var visualizer: Visualizer? = null
        try {
            visualizer = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            visualizer.captureSize = minOf(range[1], maxOf(range[0], 1024))
            runCatching { visualizer.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
            val state = SessionState(visualizer, WeakReference(player), label)
            visualizer.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit
                override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (!enabled || fft == null || fft.size < 8) return
                    val current = sessions[sessionId] ?: return
                    val owner = current.player.get()
                    // A prepared successor is deliberately silent until promoted and started.
                    val playing = owner != null && runCatching { owner.isPlaying }.getOrDefault(false)
                    val now = SystemClock.elapsedRealtime()
                    current.callbacks++
                    current.lastCallbackMs = now
                    current.bands = if (playing) analyzeFft(fft, samplingRate) else Bands.ZERO
                    synchronized(lock) { publishAggregateLocked(now) }
                    if (now - current.lastReportMs >= REPORT_INTERVAL_MS) {
                        current.lastReportMs = now
                        Log.i(TAG, "FFT_OK label=${current.label} session=$sessionId playing=$playing callbacks=${current.callbacks} bass=${current.bands.bass} mids=${current.bands.mids} highs=${current.bands.highs}")
                    }
                }
            }, minOf(CAPTURE_RATE, Visualizer.getMaxCaptureRate()), false, true)
            val previous = sessions.putIfAbsent(sessionId, state)
            if (previous != null) {
                runCatching { visualizer.release() }
                Log.w(TAG, "SESSION_COLLISION label=$label session=$sessionId; kept existing session")
                return
            }
            visualizer.enabled = enabled
            Log.i(TAG, "ATTACHED label=$label session=$sessionId enabled=$enabled")
        } catch (t: Throwable) {
            Log.e(TAG, "ATTACH_FAILED label=$label session=$sessionId ${t.javaClass.simpleName}:${t.message}", t)
            runCatching { visualizer?.release() }
        }
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        pending.remove(player)
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val state = sessions.remove(sessionId)
        synchronized(lock) { publishAggregateLocked(SystemClock.elapsedRealtime()) }
        if (state != null) {
            runCatching { state.visualizer.enabled = false }
            runCatching { state.visualizer.release() }
            Log.i(TAG, "DETACHED label=${state.label} session=$sessionId callbacks=${state.callbacks}")
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        sessions.values.forEach { state ->
            runCatching { state.visualizer.enabled = value }
                .onFailure { Log.w(TAG, "ENABLE_FAILED ${it.javaClass.simpleName}:${it.message}") }
        }
        if (!value) {
            handler.removeCallbacks(retryTask)
            retryScheduled = false
            synchronized(lock) { FractalAudioBus.publishMediaPlayer(0f, 0f, 0f) }
        } else {
            val waiting = synchronized(pending) { pending.entries.map { Triple(it.key, it.value.context, it.value.label) } }
            waiting.forEach { (player, context, label) -> attach(context, player, label) }
            if (pending.isNotEmpty()) scheduleRetry()
        }
        Log.i(TAG, "ANALYZER_ENABLED=$value sessions=${sessions.size} pending=${pending.size}")
    }

    private fun scheduleRetry() {
        if (!enabled || retryScheduled) return
        retryScheduled = true
        handler.postDelayed(retryTask, RETRY_MS)
    }

    private fun analyzeFft(fft: ByteArray, samplingRateMilliHz: Int): Bands {
        val sampleRateHz = if (samplingRateMilliHz > 100_000) samplingRateMilliHz / 1000f else samplingRateMilliHz.toFloat()
        if (sampleRateHz <= 0f) return Bands.ZERO
        val binHz = sampleRateHz / fft.size.toFloat()
        var bp = 0.0; var mp = 0.0; var hp = 0.0
        var bc = 0; var mc = 0; var hc = 0
        for (bin in 1 until fft.size / 2) {
            val frequency = bin * binHz
            val real = fft[bin * 2].toInt()
            val imaginary = fft[bin * 2 + 1].toInt()
            val power = (real * real + imaginary * imaginary).toDouble()
            when {
                frequency in 35f..250f -> { bp += power; bc++ }
                frequency > 250f && frequency <= 4_000f -> { mp += power; mc++ }
                frequency > 4_000f && frequency <= 16_000f -> { hp += power; hc++ }
            }
        }
        fun norm(power: Double, count: Int, gain: Float): Float =
            if (count == 0) 0f else (sqrt(power / count).toFloat() / 128f * gain).coerceIn(0f, 1f)
        return Bands(norm(bp, bc, 3.2f), norm(mp, mc, 4.2f), norm(hp, hc, 5f))
    }

    private fun publishAggregateLocked(now: Long) {
        if (!enabled) return
        var bass = 0f; var mids = 0f; var highs = 0f
        sessions.values.forEach { state ->
            val owner = state.player.get()
            val active = owner != null && runCatching { owner.isPlaying }.getOrDefault(false)
            val fresh = now - state.lastCallbackMs <= ACTIVE_FRESH_MS
            if (active && fresh) {
                bass = maxOf(bass, state.bands.bass)
                mids = maxOf(mids, state.bands.mids)
                highs = maxOf(highs, state.bands.highs)
            }
        }
        FractalAudioBus.publishMediaPlayer(bass, mids, highs)
    }
}
