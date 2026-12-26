package com.cart3r.bubbleasmr.audio

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Owns the Sound Settings Sleep Timer and keeps active Stillwater playback alive
 * across screen-off/background transitions. It never changes Bubble, Sand,
 * Luminous, or singing-bowl audio levels.
 */
class StillwaterPlaybackService : Service() {

    private val logTag = "StillwaterSleep"
    private lateinit var timerController: SleepTimerController
    private lateinit var powerManager: PowerManager
    private lateinit var wakeLock: PowerManager.WakeLock
    val sleepTimerGroup = SleepTimerAudioGroup()

    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(this)
    }
    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var playbackActive = false
    @Volatile private var serviceStarted = false
    @Volatile private var foregroundActive = false

    companion object {
        const val ACTION_STOP_SERVICE = "com.cart3r.bubbleasmr.ACTION_STOP_SLEEP_SERVICE"
        const val ACTION_PLAYBACK_PLAY = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_PLAY"
        const val ACTION_PLAYBACK_STOP = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_STOP"
        const val ACTION_TIMER_STOP = "com.cart3r.bubbleasmr.ACTION_TIMER_STOP"
        const val NOTIFICATION_ID = 1001
        @Volatile var instance: StillwaterPlaybackService? = null
            private set
    }

    inner class LocalBinder : Binder() {
        fun getService(): StillwaterPlaybackService = this@StillwaterPlaybackService
    }

    private val timerTick = object : Runnable {
        override fun run() {
            if (timerController.getState() != SleepTimerController.State.RUNNING) return
            if (timerController.checkFinished()) return
            val gain = 1f - timerController.getFadeProgress()
            sleepTimerGroup.setEnvelopeGain(gain.coerceIn(0f, 1f))
            mainHandler.postDelayed(this, 100L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        timerController = SleepTimerController()
        timerController.addListener { onTimerStateChanged() }
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "StillwaterPlayback:Audio"
        )
        registerReceiver(noisyAudioReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceStarted = true
        if (intent?.action == ACTION_STOP_SERVICE) {
            setPlaybackActive(false)
            stopTimer()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TIMER_STOP) {
            stopTimer()
            return START_NOT_STICKY
        }
        if (playbackActive ||
            timerController.getState() == SleepTimerController.State.RUNNING ||
            timerController.getState() == SleepTimerController.State.PAUSED
        ) {
            ensureForeground()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean = false

    override fun onDestroy() {
        mainHandler.removeCallbacks(timerTick)
        runCatching { unregisterReceiver(noisyAudioReceiver) }
        releaseWakeLock()
        sleepTimerGroup.releaseAll()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun isPlaying(): Boolean = playbackActive ||
        timerController.getState() == SleepTimerController.State.RUNNING

    fun isPaused(): Boolean = timerController.isPaused()
    fun remainingMillis(): Long? = timerController.remainingMillis()
    fun selectedDurationMinutes(): Int = timerController.selectedDurationMinutes()
    fun selectedFadeSeconds(): Int = timerController.selectedFadeSeconds()
    fun getGroupGain(): Float = sleepTimerGroup.getEnvelopeGain()
    fun setGroupGain(gain: Float) = sleepTimerGroup.setEnvelopeGain(gain)
    fun getTimerState(): SleepTimerController.State = timerController.getState()
    fun getRemainingSeconds(): Long = timerController.getRemainingSeconds()
    fun getFadeProgress(): Float = timerController.getFadeProgress()
    fun getTimerDurationMinutes(): Long = timerController.getTimerDurationMinutes()
    fun getFadeDurationMinutes(): Long = timerController.getFadeDurationMinutes()

    /** Called by the host while a drift or Sound Settings source is actually in use. */
    fun setPlaybackActive(active: Boolean) {
        playbackActive = active
        if (active) {
            promoteToStartedService()
            acquireWakeLock()
            ensureForeground()
        } else when (timerController.getState()) {
            SleepTimerController.State.RUNNING -> {
                acquireWakeLock()
                ensureForeground()
            }
            SleepTimerController.State.PAUSED -> {
                releaseWakeLock()
                ensureForeground()
            }
            else -> {
                releaseWakeLock()
                leaveForeground()
                stopStartedService()
            }
        }
    }

    fun startTimer(durationMinutes: Long, fadeDurationSeconds: Long) {
        promoteToStartedService()
        timerController.startTimer(durationMinutes, fadeDurationSeconds)
        sleepTimerGroup.setEnvelopeGain(1.0f)
        sleepTimerGroup.setFading(true)
        mainHandler.removeCallbacks(timerTick)
        mainHandler.post(timerTick)
        acquireWakeLock()
        ensureForeground()
    }

    fun pauseTimer() {
        timerController.pauseTimer()
        mainHandler.removeCallbacks(timerTick)
        sleepTimerGroup.setFading(false)
        when {
            playbackActive -> {
                acquireWakeLock()
                ensureForeground()
            }
            timerController.getState() == SleepTimerController.State.PAUSED -> {
                releaseWakeLock()
                ensureForeground()
            }
            else -> {
                releaseWakeLock()
                leaveForeground()
                stopStartedService()
            }
        }
    }

    fun resumeTimer() {
        timerController.resumeTimer()
        if (timerController.getState() == SleepTimerController.State.RUNNING) {
            sleepTimerGroup.setFading(true)
            mainHandler.removeCallbacks(timerTick)
            mainHandler.post(timerTick)
            acquireWakeLock()
            promoteToStartedService()
            ensureForeground()
        }
    }

    /** Manual stop restores the group gain without changing any channel's saved volume. */
    fun stopTimer() {
        mainHandler.removeCallbacks(timerTick)
        timerController.stopTimer()
        sleepTimerGroup.setFading(false)
        sleepTimerGroup.setEnvelopeGain(1.0f)
        if (playbackActive) {
            acquireWakeLock()
            ensureForeground()
        } else {
            releaseWakeLock()
            leaveForeground()
            stopStartedService()
        }
    }

    fun addFifteenMinutes() {
        if (timerController.getState() == SleepTimerController.State.IDLE ||
            timerController.getState() == SleepTimerController.State.FINISHED) return
        timerController.addMinutes(15L)
        sleepTimerGroup.setEnvelopeGain(1.0f)
        if (timerController.getState() == SleepTimerController.State.RUNNING) {
            mainHandler.removeCallbacks(timerTick)
            mainHandler.post(timerTick)
        }
    }

    // No audio-focus request is made, so starting the tone generator does not
    // interrupt third-party music merely because the Sleep Timer is started.

    private fun promoteToStartedService() {
        if (!serviceStarted) {
            // This service may initially exist only because the Activity bound to it.
            // Starting it lets playback/timer continue after the Activity unbinds.
            startService(Intent(this, StillwaterPlaybackService::class.java))
            serviceStarted = true
        }
    }

    private fun stopStartedService() {
        if (serviceStarted) {
            serviceStarted = false
            stopSelf()
        }
    }

    private fun ensureForeground() {
        if (!foregroundActive) {
            startForeground(NOTIFICATION_ID, buildNotification())
            foregroundActive = true
        } else {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun leaveForeground() {
        if (foregroundActive) {
            stopForeground(true)
            foregroundActive = false
        }
    }

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) wakeLock.acquire()
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    private val noisyAudioReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent.action) {
                Log.i(logTag, "Audio route became noisy; pausing Sound Settings timer")
                pauseTimer()
            }
        }
    }

    private fun onTimerStateChanged() {
        if (timerController.getState() == SleepTimerController.State.FINISHED) {
            // At expiry, keep eligible channels silent. Do not restore gain here:
            // that would make still-selected channels audible again.
            sleepTimerGroup.setEnvelopeGain(0.0f)
            sleepTimerGroup.setFading(false)
            mainHandler.removeCallbacks(timerTick)
            if (playbackActive) {
                acquireWakeLock()
                ensureForeground()
            } else {
                releaseWakeLock()
                leaveForeground()
                stopStartedService()
            }
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "stillwater_sleep_timer"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "Stillwater Playback",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Stillwater playback and Sleep Timer controls"
            notificationManager.createNotificationChannel(channel)
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(com.cart3r.bubbleasmr.R.string.app_name))
            .setContentText(
                when (timerController.getState()) {
                    SleepTimerController.State.RUNNING -> "Sleep Timer active"
                    SleepTimerController.State.PAUSED -> "Sleep Timer paused"
                    else -> "Stillwater audio playing"
                }
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (timerController.getState() == SleepTimerController.State.RUNNING ||
            timerController.getState() == SleepTimerController.State.PAUSED) {
            val stopIntent = Intent(this, StillwaterPlaybackService::class.java).apply {
                action = ACTION_TIMER_STOP
            }
            val stopPending = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Stop Timer", stopPending)
        }
        return builder.build()
    }
}
