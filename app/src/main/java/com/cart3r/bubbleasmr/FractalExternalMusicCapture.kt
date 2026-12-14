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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Launch only after explicit MediaProjection consent AND runtime RECORD_AUDIO permission. */
object FractalExternalMusicCapture {
    const val EXTRA_RESULT_CODE = "fractal_projection_result_code"
    const val EXTRA_RESULT_DATA = "fractal_projection_result_data"

    fun hasCapturePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 23 || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start(context: Context, resultCode: Int, resultData: Intent): Boolean {
        if (Build.VERSION.SDK_INT < 29 || !hasCapturePermission(context)) return false
        val intent = Intent(context, FractalPlaybackCaptureService::class.java)
            .putExtra(EXTRA_RESULT_CODE, resultCode)
            .putExtra(EXTRA_RESULT_DATA, resultData)
        return try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            true
        } catch (t: Throwable) {
            Log.w("FractalDrift", "Unable to start playback capture service", t)
            false
        }
    }

    fun stop(context: Context) {
        runCatching { context.stopService(Intent(context, FractalPlaybackCaptureService::class.java)) }
    }
}

/** Foreground service for opt-in Android 10+ playback capture; never records the microphone. */
class FractalPlaybackCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i("FractalDrift", "External playback capture permission was revoked")
            stopCaptureResources(stopProjection = false)
            stopSelf()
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
            // Promote immediately; Android requires a foreground service for this capture type.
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

            stopCaptureResources(stopProjection = true)
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection was not granted")
            projection = mediaProjection
            mediaProjection.registerCallback(projectionCallback, mainHandler)
            beginCapture(mediaProjection)
        } catch (t: Throwable) {
            Log.e("FractalDrift", "External playback capture failed to initialize", t)
            stopCaptureResources(stopProjection = true)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(mediaProjection: MediaProjection) {
        val rate = 44100
        val minBytes = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBytes > 0) { "AudioRecord returned invalid minimum buffer size: $minBytes" }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val config = android.media.AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBytes * 2, 8192))
            .setAudioPlaybackCaptureConfig(config)
            .build()
        check(record.state == AudioRecord.STATE_INITIALIZED) {
            record.release()
            "AudioRecord initialization failed"
        }
        recorder = record
        FractalAudioBus.setExternalCaptureActive(true)
        running.set(true)
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            "AudioRecord did not enter recording state"
        }

        Log.i(
            "FractalDrift",
            "EXTERNAL_CAPTURE_STARTED rate=$rate bufferBytes=${maxOf(minBytes * 2, 8192)}"
        )

        worker = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ShortArray(2048)
            while (running.get()) {
                val count = try {
                    record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                } catch (t: Throwable) {
                    Log.w("FractalDrift", "Playback capture read failed", t)
                    -1
                }
                if (count > 0 && running.get()) {
                    FractalAudioBus.publishPcm(buffer, count, rate)
                } else if (count < 0) {
                    Log.w("FractalDrift", "Playback capture stopped with AudioRecord error $count")
                    break
                }
            }
            running.set(false)
        }.apply {
            name = "Stillwater-FractalCapture"
            isDaemon = true
            start()
        }
    }

    private fun makeNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Fractal Drift audio response",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("Stillwater · Fractal Drift")
            .setContentText("Responding to music from other apps")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    private fun stopCaptureResources(stopProjection: Boolean) {
        // Stop the producer before changing source arbitration. Otherwise one final
        // blocking read could publish after OFF and reassert external-source priority.
        running.set(false)
        val activeRecorder = recorder
        recorder = null
        if (activeRecorder != null) {
            runCatching { activeRecorder.stop() }
            runCatching { activeRecorder.release() }
        }
        val activeWorker = worker
        activeWorker?.interrupt()
        if (activeWorker != null && activeWorker !== Thread.currentThread()) {
            runCatching { activeWorker.join(350) }
        }
        worker = null
        FractalAudioBus.setExternalCaptureActive(false)
        val activeProjection = projection
        projection = null
        if (activeProjection != null) {
            runCatching { activeProjection.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { activeProjection.stop() }
        }
    }

    override fun onDestroy() {
        stopCaptureResources(stopProjection = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "fractal_drift_capture"
        private const val NOTIFICATION_ID = 4317
    }
}
