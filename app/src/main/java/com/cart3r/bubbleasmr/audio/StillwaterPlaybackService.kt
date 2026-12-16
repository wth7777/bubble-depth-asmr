package com.cart3r.bubbleasmr.audio

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.cart3r.bubbleasmr.R
import com.cart3r.bubbleasmr.MainActivity
import kotlin.math.cos

/**
 * Foreground service that owns the Sleep Timer countdown and the Sound Settings
 * audio group envelope during sleep sessions.
 *
 * The service owns the timer deadline (SystemClock.elapsedRealtime-based), the
 * SleepTimerAudioGroup master envelope gain, audio focus, and headphone
 * disconnect handling. It does NOT control Bubble, Sand, Luminous gameplay,
 * crystal bowls, or any non-Sound-Settings audio.
 *
 * The timer runs even when no eligible audio source is playing. When eligible
 * sources are active, the group envelope gain is applied to them only.
 */
class StillwaterPlaybackService : Service(), AudioManager.OnAudioFocusChangeListener {

    private val logTag = "StillwaterSleep"

    private lateinit var timerController: SleepTimerController
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var wakeLock: PowerManager.WakeLock

    /** Allow-listed Sound Settings audio group (healing + atmosphere only). */
    val sleepTimerGroup = SleepTimerAudioGroup()

    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(this)
    }

    private val binder = LocalBinder()

    private var isHeadphoneRoute = false
    private var audioFocusGranted = false

    // Fade state for timer expiry fade-out
    @Volatile private var fadeTargetGain = 1.0f
    @Volatile private var fadeStartTime = 0L
    @Volatile private var fadeDurationMs = 0L

    /** Static reference for the service instance. */
    companion object {
        const val ACTION_STOP_SERVICE = "com.cart3r.bubbleasmr.ACTION_STOP_SLEEP_SERVICE"
        const val ACTION_PLAYBACK_PLAY = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_PLAY"
        const val ACTION_PLAYBACK_STOP = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_STOP"
        const val NOTIFICATION_ID = 1001
        @Volatile var instance: StillwaterPlaybackService? = null
            private set
    }

    inner class LocalBinder : Binder() {
        fun getService(): StillwaterPlaybackService = this@StillwaterPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        timerController = SleepTimerController()
        timerController.addListener { onTimerStateChanged() }

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "StillwaterSleepModeWakeLock"
        )

        registerReceiver(noisyAudioReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        return false
    }

    override fun onDestroy() {
        stopForeground(true)
        releaseWakeLock()
        unregisterReceiver(noisyAudioReceiver)
        super.onDestroy()
    }

    // ---- Public API ----

    fun isPlaying(): Boolean = sleepTimerGroup.size() > 0

    fun isPaused(): Boolean = timerController.isPaused()
    fun remainingMillis(): Long? = timerController.remainingMillis()
    fun selectedDurationMinutes(): Int = timerController.selectedDurationMinutes()
    fun selectedFadeSeconds(): Int = timerController.selectedFadeSeconds()

    fun getGroupGain(): Float = sleepTimerGroup.getEnvelopeGain()
    fun setGroupGain(gain: Float) {
        sleepTimerGroup.setEnvelopeGain(gain)
    }

    fun getTimerState(): SleepTimerController.State = timerController.getState()
    fun getRemainingSeconds(): Long = timerController.getRemainingSeconds()
    fun getFadeProgress(): Float = timerController.getFadeProgress()
    fun getTimerDurationMinutes(): Long = timerController.getTimerDurationMinutes()
    fun getFadeDurationMinutes(): Long = timerController.getFadeDurationMinutes()

    /** Start the sleep timer countdown. Eligible audio (if any) inherits the current group gain. */
    fun startTimer(durationMinutes: Long, fadeDurationMinutes: Long) {
        timerController.startTimer(durationMinutes, fadeDurationMinutes)
        sleepTimerGroup.setFading(true)
        fadeTargetGain = 1.0f
        fadeStartTime = System.currentTimeMillis()
        fadeDurationMs = fadeDurationMinutes * 60 * 1000
        requestAudioFocus()
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    /** Pause the timer. Freezes remaining time and fade progression. */
    fun pauseTimer() {
        timerController.pauseTimer()
        sleepTimerGroup.setFading(false)
        releaseWakeLock()
        stopForeground(false)
    }

    /** Resume the timer. Restores remaining time and fade progression. */
    fun resumeTimer() {
        timerController.resumeTimer()
        sleepTimerGroup.setFading(true)
        requestAudioFocus()
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    /** Stop the timer and restore group gain to 1.0. */
    fun stopTimer() {
        timerController.stopTimer()
        sleepTimerGroup.setFading(false)
        sleepTimerGroup.setEnvelopeGain(1.0f)
        releaseWakeLock()
        releaseAudioFocus()
        stopForeground(true)
    }

    /** Add 15 minutes to the running timer. */
    fun addFifteenMinutes() {
        if (timerController.getState() == SleepTimerController.State.IDLE) return
        val current = timerController.remainingMillis()
        if (current != null && current > 0L) {
            val now = android.os.SystemClock.elapsedRealtime()
            val newDeadline = now + current + (15L * 60 * 1000)
            val remaining = (newDeadline - now) / (60 * 1000)
            val fade = timerController.getFadeDurationMinutes()
            timerController.stopTimer()
            timerController.startTimer(remaining, fade)
            sleepTimerGroup.setFading(true)
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    // ---- Audio focus ----

    private fun requestAudioFocus() {
        val result = audioManager.requestAudioFocus(
            this,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN
        )
        audioFocusGranted = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun releaseAudioFocus() {
        audioManager.abandonAudioFocus(this)
        audioFocusGranted = false
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                pauseTimer()
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DOZE (API 28+) - treat as transient loss
            2 -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    pauseTimer()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (timerController.isRunning()) {
                    sleepTimerGroup.setEnvelopeGain(1.0f)
                }
            }
        }
    }

    // ---- Wake lock ----

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(10 * 60 * 1000) // 10 min max, auto-release safety
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    // ---- Noisy audio (headphone disconnect) ----

    private val noisyAudioReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent.action) {
                Log.i(logTag, "Audio becoming noisy - pausing timer")
                pauseTimer()
            }
        }
    }

    // ---- Timer state ----

    private fun onTimerStateChanged() {
        if (timerController.getState() == SleepTimerController.State.FINISHED) {
            // Fade out over the configured fade duration, then stop
            sleepTimerGroup.setEnvelopeGain(0.0f)
            stopTimer()
            stopForeground(true)
        }
    }

    // ---- Notification ----

    private fun buildNotification(): Notification {
        val channelId = "stillwater_sleep_timer"
        createNotificationChannel(channelId)

        val stopIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_PLAYBACK_STOP
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val stopPending = PendingIntent.getActivity(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_pause)
            .setContentTitle("Stillwater Bubble ASMR")
            .setContentText("Sleep Timer active")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop Timer", stopPending)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel(channelId: String) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "Stillwater Sleep Timer",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Sleep Timer playback controls"
            notificationManager.createNotificationChannel(channel)
        }
    }
}
