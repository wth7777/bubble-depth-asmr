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
import com.cart3r.bubbleasmr.audio.LuminousSpectrumBus
import com.cart3r.bubbleasmr.audio.LuminousVisualizerSpectrumAnalyzer
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** FFT analysis of Stillwater-owned MediaPlayer output. This never records microphone input. */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val CAPTURE_RATE = 20_000
    private const val REPORT_INTERVAL_MS = 2_500L
    private const val ACTIVE_FRESH_MS = 650L
    private const val RETRY_MS = 1_200L

    private data class Bands(val bass: Float, val mids: Float, val highs: Float) {
        companion object { val ZERO = Bands(0f, 0f, 0f) }
    }

    private data class SessionState(
        val visualizer: Visualizer,
        val player: WeakReference<MediaPlayer>,
        val label: String,
        val spectrumAnalyzer: LuminousVisualizerSpectrumAnalyzer,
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
    @Volatile private var retryScheduled = false

    private val retryTask = object : Runnable {
        override fun run() {
            retryScheduled = false
            val waiting = synchronized(pending) {
                pending.entries.map { Triple(it.key, it.value.context, it.value.label) }
            }
            waiting.forEach { (player, context, label) -> attach(context, player, label) }
            if (pending.isNotEmpty()) scheduleRetry()
        }
    }

    /** Attach after MediaPlayer is prepared. Failed attempts remain queued and are retried. */
    fun attach(context: Context, player: MediaPlayer, label: String = "ambient") {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            queueRetry(player, app, label, "WAITING_PERMISSION")
            return
        }

        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0) {
            queueRetry(player, app, label, "WAITING_SESSION session=$sessionId")
            return
        }
        if (sessions.containsKey(sessionId)) {
            pending.remove(player)
            Log.d(TAG, "ALREADY_ATTACHED label=$label session=$sessionId")
            return
        }

        var visualizer: Visualizer? = null
        try {
            visualizer = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            // Prefer a larger FFT for useful low-frequency resolution; clamp to the
            // device's advertised Visualizer range rather than assuming support.
            visualizer.captureSize = minOf(range[1], maxOf(range[0], 4096))
            runCatching { visualizer.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
            val state = SessionState(visualizer, WeakReference(player), label, LuminousVisualizerSpectrumAnalyzer())

            visualizer.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (fft == null || fft.size < 8) return
                    val current = sessions[sessionId] ?: return
                    val owner = current.player.get()
                    val playing = owner != null && runCatching { owner.isPlaying }.getOrDefault(false)
                    val now = SystemClock.elapsedRealtime()
                    current.callbacks++
                    current.lastCallbackMs = now
                    current.bands = if (playing) analyzeFft(fft, samplingRate) else Bands.ZERO
                    if (playing) {
                        val sampleRateHz = if (samplingRate > 100_000) samplingRate / 1000f else samplingRate.toFloat()
                        val spectrum = current.spectrumAnalyzer.analyze(fft, sampleRateHz)
                        LuminousSpectrumBus.publishInternal("fractal:media:$sessionId", spectrum)
                    } else {
                        LuminousSpectrumBus.removeInternal("fractal:media:$sessionId")
                    }
                    synchronized(lock) { publishAggregateLocked(now) }
                    if (now - current.lastReportMs >= REPORT_INTERVAL_MS) {
                        current.lastReportMs = now
                        Log.i(TAG, "FFT_OK label=${current.label} session=$sessionId playing=$playing callbacks=${current.callbacks} bass=${current.bands.bass} mids=${current.bands.mids} highs=${current.bands.highs}")
                    }
                }
            }, minOf(CAPTURE_RATE, Visualizer.getMaxCaptureRate()), false, true)

            // Enable before publishing the session. If enable throws, no dead session is
            // left in the map to block all subsequent retries (the previous failure mode).
            visualizer.enabled = true
            val previous = sessions.putIfAbsent(sessionId, state)
            if (previous != null) {
                runCatching { visualizer.enabled = false }
                runCatching { visualizer.release() }
                pending.remove(player)
                Log.w(TAG, "SESSION_COLLISION label=$label session=$sessionId; kept existing session")
                return
            }

            pending.remove(player)
            Log.i(TAG, "ATTACHED label=$label session=$sessionId enabled=true")
        } catch (t: Throwable) {
            // Do not strand a failed player. Keep retrying while it remains owned by
            // AsmrAudioEngine; permission or transient Visualizer failures can recover.
            if (sessionId > 0) sessions.remove(sessionId)
            runCatching { visualizer?.enabled = false }
            runCatching { visualizer?.release() }
            queueRetry(player, app, label, "ATTACH_RETRY session=$sessionId ${t.javaClass.simpleName}:${t.message}")
        }
    }

    private fun queueRetry(player: MediaPlayer, context: Context, label: String, reason: String) {
        val firstWait = pending.put(player, Pending(context.applicationContext, label)) == null
        if (firstWait) Log.w(TAG, "$reason label=$label; retrying")
        scheduleRetry()
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        pending.remove(player)
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val state = sessions.remove(sessionId)
        LuminousSpectrumBus.removeInternal("fractal:media:$sessionId")
        synchronized(lock) { publishAggregateLocked(SystemClock.elapsedRealtime()) }
        if (state != null) {
            runCatching { state.visualizer.enabled = false }
            runCatching { state.visualizer.release() }
            Log.i(TAG, "DETACHED label=${state.label} session=$sessionId callbacks=${state.callbacks}")
        }
    }

    /** Compatibility shim. External Audio never owns or gates internal MediaPlayer analysis. */
    @Deprecated("Internal ambience analysis is independent of external playback capture")
    fun setEnabled(value: Boolean) {
        Log.i(TAG, "IGNORED_LEGACY_ENABLE_REQUEST=$value; internal analysis owns its player lifecycle")
        val waiting = synchronized(pending) {
            pending.entries.map { Triple(it.key, it.value.context, it.value.label) }
        }
        waiting.forEach { (player, context, label) -> attach(context, player, label) }
        if (pending.isNotEmpty()) scheduleRetry()
    }

    private fun scheduleRetry() {
        if (retryScheduled) return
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
