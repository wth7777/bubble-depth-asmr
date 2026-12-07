package com.cart3r.bubbleasmr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Launch only after the user explicitly approves Android's MediaProjection consent dialog. */
object FractalExternalMusicCapture {
    const val EXTRA_RESULT_CODE = "fractal_projection_result_code"
    const val EXTRA_RESULT_DATA = "fractal_projection_result_data"

    fun start(context: Context, resultCode: Int, resultData: Intent): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val intent = Intent(context, FractalPlaybackCaptureService::class.java)
            .putExtra(EXTRA_RESULT_CODE, resultCode)
            .putExtra(EXTRA_RESULT_DATA, resultData)
        return try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
            true
        } catch (t: Throwable) {
            Log.w("FractalDrift", "Unable to start playback capture service", t)
            false
        }
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, FractalPlaybackCaptureService::class.java))
    }
}

/** Foreground service is required for reliable MediaProjection operation on modern Android. */
class FractalPlaybackCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private val running = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < 29) { stopSelf(); return START_NOT_STICKY }
        val resultCode = intent?.getIntExtra(FractalExternalMusicCapture.EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(FractalExternalMusicCapture.EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(FractalExternalMusicCapture.EXTRA_RESULT_DATA)
        }
        if (resultData == null) { stopSelf(); return START_NOT_STICKY }
        try {
            val notification = makeNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else startForeground(NOTIFICATION_ID, notification)
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            beginCapture(projection ?: run { stopSelf(); return START_NOT_STICKY })
        } catch (t: Throwable) {
            Log.w("FractalDrift", "Playback capture could not start", t)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(mp: MediaProjection) {
        val rate = 44100
        val minBytes = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val config = android.media.AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()
        val record = AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(minBytes * 2).setAudioPlaybackCaptureConfig(config).build()
        if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); throw IllegalStateException("AudioRecord initialization failed") }
        recorder = record
        running.set(true)
        record.startRecording()
        worker = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ShortArray(2048)
            while (running.get()) {
                val count = try { record.read(buffer, 0, buffer.size) } catch (_: Throwable) { -1 }
                if (count > 0) FractalAudioBus.publishPcm(buffer, count, rate) else if (count < 0) break
            }
        }.apply { name = "Stillwater-FractalCapture"; isDaemon = true; start() }
    }

    private fun makeNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Fractal Drift audio response", NotificationManager.IMPORTANCE_LOW))
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("Stillwater · Fractal Drift")
            .setContentText("Responding to music from other apps")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true).build()
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        worker?.interrupt(); worker = null
        runCatching { projection?.stop() }
        projection = null
        super.onDestroy()
    }

    companion object { private const val CHANNEL_ID = "fractal_drift_capture"; private const val NOTIFICATION_ID = 4317 }
}
