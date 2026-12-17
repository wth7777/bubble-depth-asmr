package com.cart3r.bubbleasmr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.cart3r.bubbleasmr.audio.LuminousSpectrumBus
import com.cart3r.bubbleasmr.audio.LuminousVisualizerSpectrumAnalyzer
import kotlin.math.sqrt
import kotlin.math.log10

/**
 * Reads Android's playback output mix for visualisation only. This avoids depending on
 * individual MediaPlayer session IDs or gapless-player handoff timing. It does not open
 * the microphone or create an AudioRecord.
 */
internal object FractalOutputMixAnalyzer {
    private const val TAG = "FractalOutputMix"
    private const val CAPTURE_RATE_MILLI_HZ = 20_000
    private const val REQUESTED_CAPTURE_SIZE = 4096
    private const val ROUTE_REATTACH_DELAY_MS = 500L
    private val spectrumAnalyzer = LuminousVisualizerSpectrumAnalyzer()
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var enabled = false
    @Volatile private var configuredContext: Context? = null
    @Volatile private var configuredAudioManager: AudioManager? = null
    @Volatile private var visualizer: Visualizer? = null
    @Volatile private var routeCallbackRegistered = false
    @Volatile private var lastOutputSignature = ""
    @Volatile private var retryScheduled = false
    @Volatile private var retryDelayMs = 900L
    private var lastLogNs = 0L
    private var lastFailureLogNs = 0L
    @Volatile private var fftCallbackCount = 0L

    private val routeReattach = Runnable {
        if (enabled) ensureAttached()
    }

    private val outputDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onOutputDevicesChanged("added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onOutputDevicesChanged("removed")
        }
    }

    private val retry = object : Runnable {
        override fun run() {
            retryScheduled = false
            if (enabled) ensureAttached()
        }
    }

    fun configure(context: Context) {
        val appContext = context.applicationContext
        configuredContext = appContext
        configuredAudioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (enabled) registerOutputDeviceCallback()
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            unregisterOutputDeviceCallback()
            handler.removeCallbacks(retry)
            handler.removeCallbacks(routeReattach)
            retryScheduled = false
            retryDelayMs = 900L
            synchronized(lock) {
                val old = visualizer
                visualizer = null
                runCatching { old?.setDataCaptureListener(null, 0, false, false) }
                runCatching { old?.enabled = false }
                runCatching { old?.release() }
            }
            FractalAudioBus.clearOutputMix()
            LuminousSpectrumBus.removeInternal("fractal:output_mix")
        } else {
            registerOutputDeviceCallback()
            ensureAttached()
        }
    }

    private fun registerOutputDeviceCallback() {
        val manager = configuredAudioManager ?: return
        if (routeCallbackRegistered) return
        lastOutputSignature = outputDeviceSignature(manager)
        manager.registerAudioDeviceCallback(outputDeviceCallback, handler)
        routeCallbackRegistered = true
        Log.i(TAG, "OUTPUT_ROUTE_INITIAL outputs=$lastOutputSignature")
    }

    private fun unregisterOutputDeviceCallback() {
        val manager = configuredAudioManager ?: return
        if (!routeCallbackRegistered) return
        runCatching { manager.unregisterAudioDeviceCallback(outputDeviceCallback) }
        routeCallbackRegistered = false
    }

    private fun onOutputDevicesChanged(event: String) {
        val manager = configuredAudioManager ?: return
        val nextSignature = outputDeviceSignature(manager)
        if (nextSignature == lastOutputSignature) return
        val previous = lastOutputSignature
        lastOutputSignature = nextSignature
        Log.i(TAG, "OUTPUT_ROUTE_CHANGED event=$event old=$previous new=$nextSignature")
        if (!enabled) return

        synchronized(lock) {
            val old = visualizer
            visualizer = null
            runCatching { old?.setDataCaptureListener(null, 0, false, false) }
            runCatching { old?.enabled = false }
            runCatching { old?.release() }
        }
        FractalAudioBus.clearOutputMix()
        LuminousSpectrumBus.removeInternal("fractal:output_mix")
        handler.removeCallbacks(retry)
        handler.removeCallbacks(routeReattach)
        retryScheduled = false
        retryDelayMs = 900L
        handler.postDelayed(routeReattach, ROUTE_REATTACH_DELAY_MS)
    }

    private fun outputDeviceSignature(manager: AudioManager): String = runCatching {
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink }
            .map { device ->
                when (device.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth-a2dp"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth-sco"
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth-le-headset"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired-headset"
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired-headphones"
                    AudioDeviceInfo.TYPE_USB_HEADSET -> "usb-headset"
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "built-in-speaker"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "built-in-earpiece"
                    else -> "type-${device.type}"
                }
            }
            .distinct()
            .sorted()
            .joinToString(",")
    }.getOrDefault("unavailable")

    private fun ensureAttached() {
        if (!enabled || visualizer != null) return
        val context = configuredContext ?: return
        if (Build.VERSION.SDK_INT >= 23 &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            scheduleRetry()
            return
        }
        synchronized(lock) {
            if (!enabled || visualizer != null) return
            var candidate: Visualizer? = null
            try {
                // Session 0 is Android's output mix, so the analyzer follows every built-in
                // MediaPlayer track through setNextMediaPlayer handoffs without reattachment.
                val effect = Visualizer(0)
                candidate = effect
                val range = Visualizer.getCaptureSizeRange()
                val size = nearestSupportedPowerOfTwo(REQUESTED_CAPTURE_SIZE, range[0], range[1])
                check(effect.setCaptureSize(size) == Visualizer.SUCCESS) {
                    "Visualizer rejected capture size $size"
                }
                runCatching { effect.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) }
                val listenerStatus = effect.setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                        override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                            if (!enabled || fft == null || fft.size < 16) return
                            val sampleRateHz = if (samplingRate > 100_000) samplingRate / 1000f else samplingRate.toFloat()
                            fftCallbackCount++
                            var rawPeak = 0
                            var nonZeroBytes = 0
                            for (value in fft) {
                                val magnitude = kotlin.math.abs(value.toInt())
                                if (magnitude > rawPeak) rawPeak = magnitude
                                if (magnitude != 0) nonZeroBytes++
                            }
                            val bands = analyzeFft(fft, sampleRateHz)
                            FractalAudioBus.publishOutputMix(bands.first, bands.second, bands.third)
                            LuminousSpectrumBus.publishInternal(
                                "fractal:output_mix",
                                spectrumAnalyzer.analyze(fft, sampleRateHz)
                            )
                            val now = System.nanoTime()
                            if (now - lastLogNs > 5_000_000_000L) {
                                lastLogNs = now
                                Log.i(
                                    TAG,
                                    "OUTPUT_MIX_FFT callbacks=$fftCallbackCount peak=$rawPeak " +
                                        "nonZeroBytes=$nonZeroBytes/${fft.size} sampleRateHz=$sampleRateHz " +
                                        "bass=${bands.first} mids=${bands.second} highs=${bands.third}"
                                )
                            }
                        }
                    },
                    minOf(CAPTURE_RATE_MILLI_HZ, Visualizer.getMaxCaptureRate()),
                    false,
                    true
                )
                check(listenerStatus == Visualizer.SUCCESS) {
                    "Visualizer FFT listener registration failed: status=$listenerStatus"
                }
                val enableStatus = effect.setEnabled(true)
                check(enableStatus == Visualizer.SUCCESS) {
                    "Output-mix Visualizer enable failed: status=$enableStatus"
                }
                visualizer = effect
                retryDelayMs = 900L
                Log.i(TAG, "Attached output-mix Visualizer session 0, captureSize=$size")
            } catch (t: Throwable) {
                val now = System.nanoTime()
                if (now - lastFailureLogNs > 10_000_000_000L) {
                    lastFailureLogNs = now
                    Log.w(TAG, "Output-mix Visualizer unavailable; per-player fallback remains active", t)
                }
                runCatching { candidate?.setDataCaptureListener(null, 0, false, false) }
                runCatching { candidate?.setEnabled(false) }
                runCatching { candidate?.release() }
                scheduleRetry()
            }
        }
    }

    private fun scheduleRetry() {
        if (!enabled || retryScheduled) return
        retryScheduled = true
        val delay = retryDelayMs
        retryDelayMs = (retryDelayMs * 3L / 2L).coerceAtMost(5_000L)
        handler.postDelayed(retry, delay)
    }

    private fun nearestSupportedPowerOfTwo(requested: Int, minimum: Int, maximum: Int): Int {
        var value = 1
        while (value < requested && value <= (1 shl 29)) value = value shl 1
        while (value > maximum && value > 1) value = value shr 1
        while (value < minimum) value = value shl 1
        return value.coerceIn(minimum, maximum)
    }

    /** Android Visualizer supplies an 8-bit complex FFT in interleaved real/imaginary bins. */
    private fun analyzeFft(fft: ByteArray, sampleRateHz: Float): Triple<Float, Float, Float> {
        if (sampleRateHz <= 0f) return Triple(0f, 0f, 0f)
        val binHz = sampleRateHz / fft.size.toFloat()
        var bassPower = 0.0
        var midsPower = 0.0
        var highsPower = 0.0
        var bassCount = 0
        var midsCount = 0
        var highsCount = 0
        for (bin in 1 until fft.size / 2) {
            val frequency = bin * binHz
            val real = fft[bin * 2].toInt()
            val imaginary = fft[bin * 2 + 1].toInt()
            val magnitudeSquared = (real * real + imaginary * imaginary).toDouble()
            when {
                frequency in 32f..220f -> { bassPower += magnitudeSquared; bassCount++ }
                frequency > 220f && frequency <= 3_500f -> { midsPower += magnitudeSquared; midsCount++ }
                frequency > 3_500f && frequency <= 14_000f -> { highsPower += magnitudeSquared; highsCount++ }
            }
        }
        fun level(power: Double, count: Int): Float {
            if (count == 0) return 0f
            val rms = sqrt(power / count).toFloat()
            // The previous 1.35-byte RMS cutoff discarded quiet/normalized playback
            // before it could reach the fallback bus. Keep a modest noise floor while
            // allowing ordinary phone-speaker music to produce visible band activity.
            if (rms < 0.35f) return 0f
            // Log-like expansion makes quiet lofi detail visible without allowing peaks to snap.
            return ((20f * log10((rms / 128f).coerceAtLeast(0.00001f)) + 55f) / 39f)
                .coerceIn(0f, 1f)
        }
        return Triple(level(bassPower, bassCount), level(midsPower, midsCount), level(highsPower, highsCount))
    }
}
