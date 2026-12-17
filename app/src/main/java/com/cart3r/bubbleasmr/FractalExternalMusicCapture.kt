package com.cart3r.bubbleasmr

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/** Launch only after explicit MediaProjection consent AND runtime RECORD_AUDIO permission. */
object FractalExternalMusicCapture {
    const val EXTRA_RESULT_CODE = "fractal_projection_result_code"
    const val EXTRA_RESULT_DATA = "fractal_projection_result_data"

    data class DiagnosticSnapshot(
        val serviceState: String = "Not started",
        val serviceRunning: Boolean = false,
        val frameworkSilenced: Boolean? = null,
        val lastPcmRms: Float = 0f,
        val lastPcmAtNanos: Long = 0L,
        val lastError: String? = null,
        val recorderState: String = "not created",
        val audioSessionId: Int? = null,
        val outputDevices: String = "not reported",
        val recordingConfig: String = "not reported",
        val readBlocks: Long = 0L,
        val lastReadCount: Int = 0,
        val lastReadError: Int? = null,
        val lastPcmPeak: Int = 0
    )

    @Volatile private var diagnostic = DiagnosticSnapshot()

    fun diagnosticSnapshot(): DiagnosticSnapshot = diagnostic

    @Synchronized
    internal fun reportServiceState(state: String, running: Boolean, error: String? = null) {
        diagnostic = diagnostic.copy(serviceState = state, serviceRunning = running, lastError = error)
    }

    @Synchronized
    internal fun reportFrameworkSilenced(silenced: Boolean) {
        diagnostic = diagnostic.copy(frameworkSilenced = silenced)
    }

    @Synchronized
    internal fun reportPcm(rms: Float, peak: Int, count: Int) {
        diagnostic = diagnostic.copy(
            lastPcmRms = rms,
            lastPcmAtNanos = System.nanoTime(),
            readBlocks = diagnostic.readBlocks + 1L,
            lastReadCount = count,
            lastReadError = null,
            lastPcmPeak = peak
        )
    }

    @Synchronized
    internal fun reportRecorder(state: String, sessionId: Int? = null) {
        diagnostic = diagnostic.copy(recorderState = state, audioSessionId = sessionId)
    }

    @Synchronized
    internal fun reportOutputDevices(signature: String) {
        diagnostic = diagnostic.copy(outputDevices = signature)
    }

    @Synchronized
    internal fun reportRecordingConfig(description: String, silenced: Boolean?) {
        diagnostic = diagnostic.copy(recordingConfig = description, frameworkSilenced = silenced)
    }

    @Synchronized
    internal fun reportReadError(code: Int) {
        diagnostic = diagnostic.copy(lastReadError = code, recorderState = "read error $code")
    }

    fun hasCapturePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start(context: Context, resultCode: Int, resultData: Intent): Boolean {
        diagnostic = DiagnosticSnapshot(serviceState = "Checking capture permission")
        if (Build.VERSION.SDK_INT < 29 || !hasCapturePermission(context)) {
            reportServiceState("Capture unavailable · permission or Android version", false)
            return false
        }
        reportServiceState("Consent received · starting capture service", false)
        val intent = Intent(context, FractalPlaybackCaptureService::class.java)
            .putExtra(EXTRA_RESULT_CODE, resultCode)
            .putExtra(EXTRA_RESULT_DATA, resultData)
        return try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            reportServiceState("Capture service start requested", false)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to start playback capture service", t)
            reportServiceState("Capture service failed to start", false, t.javaClass.simpleName)
            false
        }
    }

    fun stop(context: Context) {
        runCatching { context.stopService(Intent(context, FractalPlaybackCaptureService::class.java)) }
        reportServiceState("Capture stopped by user", false)
    }

    private const val TAG = "FractalDrift"
}

/** Foreground service for opt-in Android 10+ playback capture; never records the microphone. */
class FractalPlaybackCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private val running = AtomicBoolean(false)
    private val captureGeneration = AtomicInteger(0)
    private val restartInProgress = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    @Volatile private var routeCallbackRegistered = false
    @Volatile private var recordingCallbackRegistered = false
    @Volatile private var lastOutputSignature = ""
    @Volatile private var pendingRestartReason = "unspecified"
    @Volatile private var restartAttempts = 0
    @Volatile private var silenceRecoveryAttempted = false
    @Volatile private var lastNonSilentCaptureMs = 0L
    @Volatile private var silenceWatchGeneration = 0
    @Volatile private var captureStatus = "Waiting for eligible external music"
    @Volatile private var foregroundStarted = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "External playback capture permission was revoked")
            stopCaptureResources(stopProjection = false)
            stopSelf()
        }
    }

    private val recorderRestartRunnable = Runnable {
        restartCaptureRecorder(pendingRestartReason)
    }

    /** Output route changes can invalidate an AudioRecord's underlying capture track on some devices. */
    private val outputDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onOutputDevicesChanged("added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onOutputDevicesChanged("removed")
        }
    }

    /** Reports framework-side capture silencing and negotiated format changes. */
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val activeRecorder = recorder ?: return
            val sessionId = runCatching { activeRecorder.audioSessionId }.getOrDefault(0)
            val config = configs.firstOrNull { it.clientAudioSessionId == sessionId }
            if (config == null) {
                Log.w(
                    TAG,
                    "EXTERNAL_CAPTURE_CONFIG_MISSING session=$sessionId activeConfigs=${configs.size} " +
                        "availableOutputs=$lastOutputSignature"
                )
                FractalExternalMusicCapture.reportRecordingConfig(
                    "session $sessionId not found · active=${configs.size}", null
                )
                updateCaptureStatus("Capture config unavailable · awaiting external PCM")
                return
            }
            val inputType = runCatching { config.audioDevice.type }.getOrDefault(-1)
            val clientRate = runCatching { config.clientFormat.sampleRate }.getOrDefault(0)
            val deviceRate = runCatching { config.format.sampleRate }.getOrDefault(0)
            val clientChannels = runCatching { config.clientFormat.channelCount }.getOrDefault(0)
            val deviceChannels = runCatching { config.format.channelCount }.getOrDefault(0)
            val silenced = runCatching { config.isClientSilenced }.getOrDefault(false)
            FractalExternalMusicCapture.reportFrameworkSilenced(silenced)
            FractalExternalMusicCapture.reportRecordingConfig(
                "session=$sessionId input=$inputType client=${clientRate}Hz/${clientChannels}ch " +
                    "device=${deviceRate}Hz/${deviceChannels}ch silenced=$silenced",
                silenced
            )
            Log.i(
                TAG,
                "EXTERNAL_CAPTURE_CONFIG silenced=$silenced session=$sessionId " +
                    "inputType=$inputType clientRate=$clientRate " +
                    "deviceRate=$deviceRate clientChannels=$clientChannels deviceChannels=$deviceChannels " +
                    "availableOutputs=$lastOutputSignature"
            )
            updateCaptureStatus(
                if (silenced) "Android reports capture silenced · output-mix fallback"
                else "Framework not silencing capture · awaiting external PCM"
            )
            if (silenced && !silenceRecoveryAttempted) {
                silenceRecoveryAttempted = true
                scheduleRecorderRestart("recording-client-silenced", SILENCE_RECOVERY_DELAY_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < 29 || !FractalExternalMusicCapture.hasCapturePermission(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(FractalExternalMusicCapture.EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(FractalExternalMusicCapture.EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(FractalExternalMusicCapture.EXTRA_RESULT_DATA)
        }
        if (resultData == null || resultCode == 0) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        try {
            val notification = makeNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
            FractalExternalMusicCapture.reportServiceState("Foreground service running · initializing capture", true)

            stopCaptureResources(stopProjection = true)
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection was not granted")
            projection = mediaProjection
            mediaProjection.registerCallback(projectionCallback, mainHandler)
            beginCapture(mediaProjection)
        } catch (t: Throwable) {
            Log.e(TAG, "External playback capture failed to initialize", t)
            FractalExternalMusicCapture.reportServiceState(
                "Capture initialization failed", false, t.javaClass.simpleName
            )
            stopCaptureResources(stopProjection = true)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(mediaProjection: MediaProjection) {
        startRecorder(mediaProjection, reason = "initial-start")
        registerOutputDeviceCallback()
    }

    private fun createPlaybackRecorder(mediaProjection: MediaProjection): Pair<AudioRecord, Int> {
        val rate = SAMPLE_RATE
        val minBytes = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBytes > 0) { "AudioRecord returned invalid minimum buffer size: $minBytes" }
        val bufferBytes = maxOf(minBytes * 2, 8192)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val config = android.media.AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            // Android permits UNKNOWN, MEDIA and GAME. Including UNKNOWN covers eligible
            // players that do not explicitly label their usage as MEDIA or GAME.
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("AudioRecord initialization failed")
        }
        return record to bufferBytes
    }

    private fun startRecorder(mediaProjection: MediaProjection, reason: String) {
        // A new recorder generation must begin in fallback mode. External capture earns
        // priority only after several consecutive non-silent PCM blocks are confirmed.
        FractalAudioBus.setExternalCaptureActive(false)
        val (record, bufferBytes) = createPlaybackRecorder(mediaProjection)
        recorder = record
        FractalExternalMusicCapture.reportRecorder(
            "initialized · starting", runCatching { record.audioSessionId }.getOrNull()
        )
        try {
            // Register before startRecording so route/recording configuration changes
            // are visible from the first capture frame.
            if (Build.VERSION.SDK_INT >= 29) {
                record.registerAudioRecordingCallback(mainExecutor, recordingCallback)
                recordingCallbackRegistered = true
            }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "AudioRecord did not enter recording state"
            }
        } catch (t: Throwable) {
            if (Build.VERSION.SDK_INT >= 29) {
                runCatching { record.unregisterAudioRecordingCallback(recordingCallback) }
            }
            recordingCallbackRegistered = false
            runCatching { record.release() }
            recorder = null
            throw t
        }

        val generation = captureGeneration.incrementAndGet()
        FractalExternalMusicCapture.reportRecorder(
            "recording · state=${record.recordingState}", runCatching { record.audioSessionId }.getOrNull()
        )
        refreshRecordingConfiguration(record, "after-start")
        updateCaptureStatus("Listening for eligible music · output-mix fallback until signal confirmed")
        FractalExternalMusicCapture.reportServiceState("Recorder running · waiting for external PCM", true)
        lastNonSilentCaptureMs = SystemClock.elapsedRealtime()
        silenceWatchGeneration = generation
        running.set(true)
        Log.i(
            TAG,
            "EXTERNAL_CAPTURE_STARTED reason=$reason generation=$generation rate=$SAMPLE_RATE " +
                "bufferBytes=$bufferBytes availableOutputs=$lastOutputSignature session=${record.audioSessionId}"
        )

        worker = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ShortArray(2048)
            var reportAtMs = SystemClock.elapsedRealtime()
            var samplesSinceReport = 0L
            var nonZeroSinceReport = 0L
            var energySinceReport = 0.0
            var peakSinceReport = 0
            var externalSignalFrames = 0
            var externalSignalActive = false
            var lastExternalSignalMs = 0L

            while (running.get() && captureGeneration.get() == generation) {
                val count = try {
                    record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                } catch (t: Throwable) {
                    Log.w(TAG, "External playback capture read threw ${t.javaClass.simpleName}: ${t.message}")
                    AudioRecord.ERROR_DEAD_OBJECT
                }

                if (count > 0 && running.get() && captureGeneration.get() == generation) {
                    for (i in 0 until count) {
                        val sample = buffer[i].toInt()
                        val magnitude = kotlin.math.abs(sample)
                        if (magnitude > peakSinceReport) peakSinceReport = magnitude
                        if (sample != 0) nonZeroSinceReport++
                        val normalized = sample.toDouble() / 32768.0
                        energySinceReport += normalized * normalized
                    }
                    samplesSinceReport += count

                    val nowMs = SystemClock.elapsedRealtime()
                    var blockEnergy = 0.0
                    for (i in 0 until count) {
                        val normalized = buffer[i].toDouble() / 32768.0
                        blockEnergy += normalized * normalized
                    }
                    val blockRms = sqrt(blockEnergy / count.coerceAtLeast(1))
                    FractalExternalMusicCapture.reportPcm(blockRms.toFloat(), peakSinceBlock(buffer, count), count)
                    if (blockRms >= CAPTURE_SIGNAL_RMS) {
                        lastNonSilentCaptureMs = nowMs
                        silenceRecoveryAttempted = false
                    }

                    // Android can initialize AudioRecord successfully while delivering
                    // only silence. Do not let those zero blocks take priority away from
                    // the existing output-mix analyzer. Require three consecutive signal
                    // blocks before selecting this source, and release it after 900 ms
                    // without qualifying signal so output-mix fallback can resume.
                    if (blockRms >= EXTERNAL_SIGNAL_GATE_RMS) {
                        externalSignalFrames++
                        lastExternalSignalMs = nowMs
                        if (!externalSignalActive && externalSignalFrames >= EXTERNAL_SIGNAL_CONFIRM_FRAMES) {
                            externalSignalActive = true
                            FractalAudioBus.setExternalCaptureActive(true)
                            Log.i(
                                TAG,
                                "EXTERNAL_CAPTURE_SIGNAL_CONFIRMED generation=$generation " +
                                    "rms=${"%.6f".format(java.util.Locale.US, blockRms)} " +
                                    "frames=$externalSignalFrames"
                            )
                            updateCaptureStatus("External PCM confirmed · external input selected")
                            FractalExternalMusicCapture.reportServiceState("External PCM confirmed · capture active", true)
                        }
                    } else {
                        externalSignalFrames = 0
                    }

                    if (externalSignalActive) {
                        if (nowMs - lastExternalSignalMs >= EXTERNAL_SIGNAL_RELEASE_MS) {
                            externalSignalActive = false
                            FractalAudioBus.setExternalCaptureActive(false)
                            Log.i(
                                TAG,
                                "EXTERNAL_CAPTURE_SIGNAL_RELEASED generation=$generation " +
                                    "silentForMs=${nowMs - lastExternalSignalMs} action=output-mix-fallback"
                            )
                            updateCaptureStatus("External signal ended · output-mix fallback selected")
                            FractalExternalMusicCapture.reportServiceState("Recorder running · no recent external signal", true)
                        } else {
                            // publishPcm() is intentionally never called for unconfirmed
                            // or sustained-silent blocks; on older buses it implicitly
                            // marks external capture active even when the PCM is zero.
                            FractalAudioBus.publishPcm(buffer, count, SAMPLE_RATE)
                        }
                    }

                    if (
                        nowMs - lastNonSilentCaptureMs >= BLUETOOTH_SILENCE_WATCH_MS &&
                        !silenceRecoveryAttempted
                    ) {
                        // Playback capture taps eligible app playback, not the Bluetooth
                        // output endpoint. Do not gate recovery on a list of connected sinks:
                        // that list is not proof of the active route and can be incomplete.
                        // A single bounded restart handles a stale/silent capture track on
                        // any output route; persistent silence is then diagnosed, not looped.
                        silenceRecoveryAttempted = true
                        Log.w(
                            TAG,
                            "EXTERNAL_CAPTURE_SILENT_PCM generation=$generation " +
                                "availableOutputs=$lastOutputSignature " +
                                "rms=${"%.7f".format(java.util.Locale.US, blockRms)} " +
                                "silentForMs=${nowMs - lastNonSilentCaptureMs} " +
                                "action=single-recorder-restart"
                        )
                        updateCaptureStatus("No external PCM · output-mix fallback · one recovery")
                        mainHandler.post {
                            if (captureGeneration.get() == generation) {
                                scheduleRecorderRestart("bluetooth-silent-pcm", ROUTE_RESTART_DELAY_MS)
                            }
                        }
                    }
                    if (nowMs - reportAtMs >= DIAGNOSTIC_INTERVAL_MS) {
                        val rms = if (samplesSinceReport == 0L) 0.0
                            else sqrt(energySinceReport / samplesSinceReport)
                        Log.i(
                            TAG,
                            "EXTERNAL_CAPTURE_PCM generation=$generation rms=${"%.6f".format(java.util.Locale.US, rms)} " +
                                "peak=$peakSinceReport nonZero=$nonZeroSinceReport/$samplesSinceReport " +
                                "route=$lastOutputSignature"
                        )
                        reportAtMs = nowMs
                        samplesSinceReport = 0L
                        nonZeroSinceReport = 0L
                        energySinceReport = 0.0
                        peakSinceReport = 0
                    }
                } else if (count < 0) {
                    FractalExternalMusicCapture.reportReadError(count)
                    Log.w(TAG, "EXTERNAL_CAPTURE_READ_ERROR code=$count generation=$generation; recovery queued")
                    if (running.get() && captureGeneration.get() == generation) {
                        mainHandler.post {
                            if (captureGeneration.get() == generation) {
                                scheduleRecorderRestart("read-error:$count", nextRecoveryDelay())
                            }
                        }
                    }
                    break
                }
            }

            if (captureGeneration.get() == generation) running.set(false)
        }.apply {
            name = "Stillwater-FractalCapture"
            isDaemon = true
            start()
        }
    }

    /** Snapshot the framework recording configuration as well as listening for callbacks. */
    private fun refreshRecordingConfiguration(record: AudioRecord, reason: String) {
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            val sessionId = record.audioSessionId
            val configs = audioManager.activeRecordingConfigurations
            val config = configs.firstOrNull { it.clientAudioSessionId == sessionId }
            if (config == null) {
                FractalExternalMusicCapture.reportRecordingConfig(
                    "session $sessionId not found · active=${configs.size} · $reason", null
                )
                Log.w(TAG, "EXTERNAL_CAPTURE_CONFIG_SNAPSHOT_MISSING session=$sessionId active=${configs.size} reason=$reason")
            } else {
                val silenced = config.isClientSilenced
                val inputType = runCatching { config.audioDevice.type }.getOrDefault(-1)
                val clientRate = config.clientFormat.sampleRate
                val deviceRate = config.format.sampleRate
                val clientChannels = config.clientFormat.channelCount
                val deviceChannels = config.format.channelCount
                FractalExternalMusicCapture.reportRecordingConfig(
                    "session=$sessionId input=$inputType client=${clientRate}Hz/${clientChannels}ch " +
                        "device=${deviceRate}Hz/${deviceChannels}ch silenced=$silenced",
                    silenced
                )
                Log.i(TAG, "EXTERNAL_CAPTURE_CONFIG_SNAPSHOT reason=$reason silenced=$silenced session=$sessionId " +
                    "inputType=$inputType clientRate=$clientRate deviceRate=$deviceRate " +
                    "clientChannels=$clientChannels deviceChannels=$deviceChannels active=${configs.size}")
            }
        }.onFailure {
            FractalExternalMusicCapture.reportRecordingConfig("snapshot failed · ${it.javaClass.simpleName}", null)
            Log.w(TAG, "EXTERNAL_CAPTURE_CONFIG_SNAPSHOT_FAILED reason=$reason", it)
        }
    }

    private fun peakSinceBlock(samples: ShortArray, count: Int): Int {
        var peak = 0
        for (i in 0 until count.coerceAtMost(samples.size)) {
            val magnitude = kotlin.math.abs(samples[i].toInt())
            if (magnitude > peak) peak = magnitude
        }
        return peak
    }

    private fun registerOutputDeviceCallback() {
        if (routeCallbackRegistered) return
        lastOutputSignature = outputDeviceSignature()
        audioManager.registerAudioDeviceCallback(outputDeviceCallback, mainHandler)
        routeCallbackRegistered = true
        FractalExternalMusicCapture.reportOutputDevices(lastOutputSignature)
        Log.i(TAG, "EXTERNAL_CAPTURE_OUTPUT_DEVICES_INITIAL availableOutputs=$lastOutputSignature")
    }

    private fun onOutputDevicesChanged(event: String) {
        val nextSignature = outputDeviceSignature()
        if (nextSignature == lastOutputSignature) return
        val previous = lastOutputSignature
        lastOutputSignature = nextSignature
        FractalExternalMusicCapture.reportOutputDevices(nextSignature)
        restartAttempts = 0
        silenceRecoveryAttempted = false
        Log.i(TAG, "EXTERNAL_CAPTURE_OUTPUT_DEVICES_CHANGED event=$event oldAvailable=$previous newAvailable=$nextSignature")
        scheduleRecorderRestart("output-route-$event", ROUTE_RESTART_DELAY_MS)
    }

    private fun outputDeviceSignature(): String = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink }
            .map { deviceTypeLabel(it.type) }
            .distinct()
            .sorted()
            .joinToString(",")
    }.getOrDefault("unavailable")

    private fun deviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth-a2dp"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth-sco"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth-le-headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired-headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired-headphones"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb-headset"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "built-in-speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "built-in-earpiece"
        else -> "type-$type"
    }

    private fun scheduleRecorderRestart(reason: String, delayMs: Long) {
        if (projection == null) return
        pendingRestartReason = reason
        mainHandler.removeCallbacks(recorderRestartRunnable)
        mainHandler.postDelayed(recorderRestartRunnable, delayMs)
    }

    private fun nextRecoveryDelay(): Long {
        val delay = (250L shl restartAttempts.coerceIn(0, 4)).coerceAtMost(MAX_RECOVERY_DELAY_MS)
        restartAttempts = (restartAttempts + 1).coerceAtMost(4)
        return delay
    }

    private fun restartCaptureRecorder(reason: String) {
        val activeProjection = projection ?: return
        if (!restartInProgress.compareAndSet(false, true)) return
        try {
            Log.i(TAG, "EXTERNAL_CAPTURE_RESTART reason=$reason")
            updateCaptureStatus("Reconnecting external capture · output-mix fallback")
            stopRecorderOnly()
            try {
                startRecorder(activeProjection, reason)
                restartAttempts = 0
                Log.i(TAG, "EXTERNAL_CAPTURE_RECOVERED reason=$reason")
                updateCaptureStatus("Capture restarted · waiting for external PCM")
            } catch (t: Throwable) {
                FractalAudioBus.setExternalCaptureActive(false)
                if (restartAttempts >= MAX_RECOVERY_ATTEMPTS) {
                    Log.e(TAG, "EXTERNAL_CAPTURE_GIVE_UP attempts=$restartAttempts reason=$reason", t)
                    updateCaptureStatus("External capture unavailable · output-mix fallback")
                    return
                }
                val delay = nextRecoveryDelay()
                Log.e(TAG, "EXTERNAL_CAPTURE_RESTART_FAILED retryMs=$delay reason=$reason", t)
                updateCaptureStatus("External capture retrying · output-mix fallback")
                scheduleRecorderRestart("restart-failed", delay)
            }
        } finally {
            restartInProgress.set(false)
        }
    }

    private fun stopRecorderOnly() {
        captureGeneration.incrementAndGet()
        running.set(false)
        val activeRecorder = recorder
        recorder = null
        if (activeRecorder != null) {
            FractalExternalMusicCapture.reportRecorder("stopping", runCatching { activeRecorder.audioSessionId }.getOrNull())
            if (recordingCallbackRegistered) {
                if (Build.VERSION.SDK_INT >= 29) {
                    runCatching { activeRecorder.unregisterAudioRecordingCallback(recordingCallback) }
                }
                recordingCallbackRegistered = false
            }
            runCatching { activeRecorder.stop() }
            runCatching { activeRecorder.release() }
            FractalExternalMusicCapture.reportRecorder("stopped", null)
        }
        val activeWorker = worker
        worker = null
        activeWorker?.interrupt()
        if (activeWorker != null && activeWorker !== Thread.currentThread()) {
            runCatching { activeWorker.join(WORKER_JOIN_TIMEOUT_MS) }
        }
    }

    private fun unregisterOutputDeviceCallback() {
        if (!routeCallbackRegistered) return
        runCatching { audioManager.unregisterAudioDeviceCallback(outputDeviceCallback) }
        routeCallbackRegistered = false
    }

    /** Update the existing foreground notification only on meaningful capture-state transitions. */
    private fun updateCaptureStatus(status: String) {
        captureStatus = status
        if (!foregroundStarted) return
        mainHandler.post {
            if (!foregroundStarted) return@post
            runCatching {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(NOTIFICATION_ID, makeNotification())
            }.onFailure { Log.w(TAG, "Unable to update capture status notification", it) }
        }
    }

    private fun makeNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Luminous Realms music response",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("Stillwater · Luminous Realms")
            .setContentText(captureStatus)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    private fun stopCaptureResources(stopProjection: Boolean) {
        mainHandler.removeCallbacks(recorderRestartRunnable)
        stopRecorderOnly()
        unregisterOutputDeviceCallback()
        FractalAudioBus.setExternalCaptureActive(false)
        val activeProjection = projection
        projection = null
        if (activeProjection != null) {
            runCatching { activeProjection.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { activeProjection.stop() }
        }
    }

    override fun onDestroy() {
        foregroundStarted = false
        FractalExternalMusicCapture.reportServiceState("Capture service stopped", false)
        stopCaptureResources(stopProjection = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FractalDrift"
        private const val CHANNEL_ID = "fractal_drift_capture"
        private const val NOTIFICATION_ID = 4317
        private const val SAMPLE_RATE = 44_100
        private const val DIAGNOSTIC_INTERVAL_MS = 5_000L
        private const val BLUETOOTH_SILENCE_WATCH_MS = 2_500L
        private const val CAPTURE_SIGNAL_RMS = 0.000025
        private const val EXTERNAL_SIGNAL_GATE_RMS = 0.0005
        private const val EXTERNAL_SIGNAL_CONFIRM_FRAMES = 3
        private const val EXTERNAL_SIGNAL_RELEASE_MS = 900L
        private const val ROUTE_RESTART_DELAY_MS = 550L
        private const val SILENCE_RECOVERY_DELAY_MS = 900L
        private const val MAX_RECOVERY_DELAY_MS = 4_000L
        private const val MAX_RECOVERY_ATTEMPTS = 6
        private const val WORKER_JOIN_TIMEOUT_MS = 450L
    }
}
