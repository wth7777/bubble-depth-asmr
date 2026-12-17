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
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * FFT analysis of Stillwater-owned MediaPlayer output.
 *
 * Several ambience MediaPlayers deliberately share one generated audio-session ID so a
 * single Visualizer can analyze their mixed output. The session therefore owns a SET of
 * players, not one arbitrary player. In particular, a prepared gapless standby player must
 * never make an otherwise-playing shared session look silent.
 */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val CAPTURE_RATE = 20_000
    private const val REPORT_INTERVAL_MS = 2_500L
    private const val ACTIVE_FRESH_MS = 650L
    private const val RETRY_MS = 1_200L

    private data class Bands(val bass: Float, val mids: Float, val highs: Float) {
        companion object { val ZERO = Bands(0f, 0f, 0f) }
    }

    private class SessionState(
        val sessionId: Int,
        val visualizer: Visualizer,
        val spectrumAnalyzer: LuminousVisualizerSpectrumAnalyzer,
        firstPlayer: MediaPlayer,
        firstLabel: String
    ) {
        // Identity semantics matter: MediaPlayer equality is object ownership, not value equality.
        val players: MutableSet<MediaPlayer> = Collections.newSetFromMap(IdentityHashMap())
        val labels: MutableSet<String> = linkedSetOf()
        @Volatile var callbacks: Long = 0L
        @Volatile var lastReportMs: Long = 0L
        @Volatile var lastCallbackMs: Long = 0L
        @Volatile var bands: Bands = Bands.ZERO

        init {
            players.add(firstPlayer)
            labels.add(firstLabel)
        }
    }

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

    /** Attach after MediaPlayer is prepared. A shared session gets one Visualizer and many owners. */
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

        // Fast path: the shared session already has a live analyzer. Register this player
        // as another owner rather than ignoring it or replacing the original owner.
        synchronized(lock) {
            val existing = sessions[sessionId]
            if (existing != null) {
                existing.players.add(player)
                existing.labels.add(label)
                pending.remove(player)
                Log.d(TAG, "PLAYER_ADDED label=$label session=$sessionId owners=${existing.players.size}")
                return
            }
        }

        var visualizer: Visualizer? = null
        try {
            val effect = Visualizer(sessionId)
            visualizer = effect
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = minOf(range[1], maxOf(range[0], 4096))
            check(effect.setCaptureSize(captureSize) == Visualizer.SUCCESS) {
                "Visualizer rejected capture size $captureSize for session $sessionId"
            }
            runCatching { effect.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
            val state = SessionState(
                sessionId,
                visualizer,
                LuminousVisualizerSpectrumAnalyzer(),
                player,
                label
            )

            val listenerStatus = effect.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 8) return
                        val current = sessions[sessionId] ?: return
                        val now = SystemClock.elapsedRealtime()
                        val playing = synchronized(lock) {
                            current.players.any { owner ->
                                runCatching { owner.isPlaying }.getOrDefault(false)
                            }
                        }
                        current.callbacks++
                        current.lastCallbackMs = now
                        current.bands = if (playing) analyzeFft(fft, samplingRate) else Bands.ZERO
                        if (playing) {
                            val sampleRateHz = if (samplingRate > 100_000) samplingRate / 1000f else samplingRate.toFloat()
                            LuminousSpectrumBus.publishInternal(
                                "fractal:media:$sessionId",
                                current.spectrumAnalyzer.analyze(fft, sampleRateHz)
                            )
                        } else {
                            LuminousSpectrumBus.removeInternal("fractal:media:$sessionId")
                        }
                        synchronized(lock) { publishAggregateLocked(now) }
                        if (now - current.lastReportMs >= REPORT_INTERVAL_MS) {
                            current.lastReportMs = now
                            val owners = synchronized(lock) { current.players.size }
                            Log.i(
                                TAG,
                                "FFT_OK session=$sessionId playing=$playing owners=$owners " +
                                    "callbacks=${current.callbacks} bass=${current.bands.bass} " +
                                    "mids=${current.bands.mids} highs=${current.bands.highs}"
                            )
                        }
                    }
                },
                minOf(CAPTURE_RATE, Visualizer.getMaxCaptureRate()),
                false,
                true
            )
            check(listenerStatus == Visualizer.SUCCESS) {
                "Visualizer FFT listener registration failed for session $sessionId: $listenerStatus"
            }

            // Enable before publishing the session; a failed enable must not poison retries.
            check(effect.setEnabled(true) == Visualizer.SUCCESS) {
                "Visualizer enable failed for session $sessionId"
            }

            synchronized(lock) {
                val existing = sessions[sessionId]
                if (existing == null) {
                    sessions[sessionId] = state
                    pending.remove(player)
                    Log.i(TAG, "ATTACHED label=$label session=$sessionId enabled=true owners=1")
                    visualizer = null // ownership transferred to SessionState
                } else {
                    // Another player attached concurrently while this Visualizer was being built.
                    existing.players.add(player)
                    existing.labels.add(label)
                    pending.remove(player)
                    Log.i(TAG, "PLAYER_ADDED_AFTER_RACE label=$label session=$sessionId owners=${existing.players.size}")
                }
            }
        } catch (t: Throwable) {
            queueRetry(player, app, label, "ATTACH_RETRY session=$sessionId ${t.javaClass.simpleName}:${t.message}")
        } finally {
            // If a concurrent attach won, release this unused Visualizer. A published one
            // has been nulled above and remains owned by its SessionState.
            visualizer?.let { unused ->
                runCatching { unused.setDataCaptureListener(null, 0, false, false) }
                runCatching { unused.setEnabled(false) }
                runCatching { unused.release() }
            }
        }
    }

    private fun queueRetry(player: MediaPlayer, context: Context, label: String, reason: String) {
        val firstWait = pending.put(player, Pending(context.applicationContext, label)) == null
        if (firstWait) Log.w(TAG, "$reason label=$label; retrying")
        scheduleRetry()
    }

    /** Remove only this owner. Keep the session Visualizer while any sibling player remains. */
    fun detach(player: MediaPlayer?) {
        if (player == null) return
        pending.remove(player)
        var releaseState: SessionState? = null
        synchronized(lock) {
            val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
            val state = sessions[sessionId] ?: sessions.values.firstOrNull { it.players.contains(player) }
            if (state != null) {
                state.players.remove(player)
                if (state.players.isEmpty()) {
                    sessions.remove(state.sessionId, state)
                    releaseState = state
                    LuminousSpectrumBus.removeInternal("fractal:media:${state.sessionId}")
                    Log.i(TAG, "SESSION_EMPTY session=${state.sessionId}; releasing Visualizer")
                } else {
                    Log.d(TAG, "PLAYER_REMOVED session=${state.sessionId} remaining=${state.players.size}")
                }
            }
            publishAggregateLocked(SystemClock.elapsedRealtime())
        }
        releaseState?.let { state ->
            runCatching { state.visualizer.setDataCaptureListener(null, 0, false, false) }
            runCatching { state.visualizer.setEnabled(false) }
            runCatching { state.visualizer.release() }
            Log.i(TAG, "DETACHED session=${state.sessionId} callbacks=${state.callbacks}")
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

    /** Called under lock; a shared session is active when ANY registered player is playing. */
    private fun publishAggregateLocked(now: Long) {
        var bass = 0f; var mids = 0f; var highs = 0f
        sessions.values.forEach { state ->
            val active = state.players.any { owner ->
                runCatching { owner.isPlaying }.getOrDefault(false)
            }
            val fresh = now - state.lastCallbackMs in 0L..ACTIVE_FRESH_MS
            if (active && fresh) {
                bass = maxOf(bass, state.bands.bass)
                mids = maxOf(mids, state.bands.mids)
                highs = maxOf(highs, state.bands.highs)
            }
        }
        FractalAudioBus.publishMediaPlayer(bass, mids, highs)
        if (sessions.isEmpty()) FractalAudioBus.clearMediaPlayer()
    }
}
