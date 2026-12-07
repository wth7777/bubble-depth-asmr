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

/**
 * Reads the FFT of Stillwater's own MediaPlayer ambience sessions.
 * This is playback analysis only; it never opens or records the microphone.
 *
 * Instances are attached to active MediaPlayer audio sessions by AsmrAudioEngine.
 * They are enabled only while Luminous Realms is visible.
 */
internal object FractalMediaPlayerAnalyzer {
    private const val TAG = "FractalMediaPlayer"
    private const val TARGET_CAPTURE_RATE = 20_000
    private const val SOURCE_SAMPLE_RATE_HZ = 44_100f

    private data class Bands(val bass: Float, val mids: Float, val highs: Float)

    private val lock = Any()
    private val visualizers = ConcurrentHashMap<Int, Visualizer>()
    private val levels = HashMap<Int, Bands>()

    @Volatile private var enabled = false

    fun attach(context: Context, player: MediaPlayer) {
        if (Build.VERSION.SDK_INT < 23) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "RECORD_AUDIO not granted; MediaPlayer FFT analysis remains unavailable")
            return
        }

        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0 || visualizers.containsKey(sessionId)) return

        var visualizer: Visualizer? = null
        try {
            visualizer = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = minOf(range[1], maxOf(range[0], 1024))
            visualizer.captureSize = captureSize
            visualizer.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) = Unit

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (!enabled || !visualizers.containsKey(sessionId) || fft == null || fft.size < 8) return
                        val sampleRateHz = if (samplingRate > 100_000) {
                            samplingRate / 1000f
                        } else {
                            SOURCE_SAMPLE_RATE_HZ
                        }
                        val bands = analyzeFft(fft, sampleRateHz)
                        synchronized(lock) {
                            levels[sessionId] = bands
                            publishAggregateLocked()
                        }
                    }
                },
                minOf(TARGET_CAPTURE_RATE, Visualizer.getMaxCaptureRate()),
                false,
                true
            )
            visualizer.enabled = enabled
            val installed = visualizers.putIfAbsent(sessionId, visualizer)
            if (installed != null) {
                runCatching { visualizer.release() }
            } else {
                Log.i(TAG, "Attached playback FFT analyzer to audio session $sessionId")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not attach playback analyzer to session $sessionId", t)
            runCatching { visualizer?.release() }
        }
    }

    fun detach(player: MediaPlayer?) {
        if (player == null) return
        val sessionId = runCatching { player.audioSessionId }.getOrDefault(0)
        val visualizer = visualizers.remove(sessionId) ?: return
        synchronized(lock) {
            levels.remove(sessionId)
            publishAggregateLocked()
        }
        runCatching { visualizer.enabled = false }
        runCatching { visualizer.release() }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        visualizers.values.forEach { visualizer ->
            runCatching { visualizer.enabled = value }
                .onFailure { Log.w(TAG, "Could not change Visualizer state", it) }
        }
        if (!value) {
            synchronized(lock) {
                levels.clear()
                FractalAudioBus.publishInternal(0f, 0f, 0f)
            }
        }
    }

    private fun analyzeFft(fft: ByteArray, sampleRateHz: Float): Bands {
        val half = fft.size / 2
        val binHz = sampleRateHz / fft.size.toFloat()
        var bassPower = 0.0
        var midPower = 0.0
        var highPower = 0.0
        var bassCount = 0
        var midCount = 0
        var highCount = 0

        for (bin in 1 until half) {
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
            val rms = sqrt(power / count) / 128.0
            return (rms.toFloat() * gain).coerceIn(0f, 1f)
        }

        return Bands(
            normalized(bassPower, bassCount, 3.2f),
            normalized(midPower, midCount, 4.2f),
            normalized(highPower, highCount, 5.0f)
        )
    }

    private fun publishAggregateLocked() {
        if (!enabled || levels.isEmpty()) return
        val count = levels.size.toFloat()
        val bass = levels.values.sumOf { it.bass.toDouble() }.toFloat() / count
        val mids = levels.values.sumOf { it.mids.toDouble() }.toFloat() / count
        val highs = levels.values.sumOf { it.highs.toDouble() }.toFloat() / count
        FractalAudioBus.publishInternal(bass, mids, highs)
    }
}
