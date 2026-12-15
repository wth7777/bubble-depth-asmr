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

/**
 * Foreground service that owns all Stillwater audio playback during Sleep Mode.
 *
 * The service retains every active audio engine through the shared session,
 * so playback continues when the Activity is backgrounded, the screen is off,
 * or the user switches apps. It owns the audio focus, master gain fade, and
 * sleep timer, and exposes Play/Pause/Stop through a media session and
 * persistent notification.
 */
class StillwaterPlaybackService : Service(), AudioManager.OnAudioFocusChangeListener {

    private val logTag = "StillwaterSleep"

    private lateinit var audioSession: StillwaterAudioSessionImpl
    private lateinit var timerController: SleepTimerController
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var wakeLock: PowerManager.WakeLock

    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(this)
    }

    private val binder = LocalBinder()

    private var isHeadphoneRoute = false
    private var audioFocusGranted = false

    inner class LocalBinder : Binder() {
        fun getService(): StillwaterPlaybackService = this@StillwaterPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        audioSession = StillwaterAudioSessionImpl(this)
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
        audioSession.releaseAll()
        unregisterReceiver(noisyAudioReceiver)
        super.onDestroy()
    }

    // ---- Public API ----

    fun isPlaying(): Boolean = audioSession.isAnyActive()

    fun startPlayback() {
        if (audioSession.isAnyActive()) return
        requestAudioFocus()
        acquireWakeLock()
        audioSession.startAll()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    fun pausePlayback() {
        audioSession.pauseAll()
        releaseWakeLock()
        stopForeground(false)
    }

    fun resumePlayback() {
        if (!audioSession.isAnyActive()) return
        requestAudioFocus()
        acquireWakeLock()
        audioSession.resumeAll()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    fun stopPlayback() {
        audioSession.pauseAll()
        releaseAudioFocus()
        releaseWakeLock()
        stopForeground(true)
        timerController.stopTimer()
    }

    fun setMasterGain(gain: Float) {
        audioSession.setMasterGain(gain)
    }

    fun getMasterGain(): Float = audioSession.getMasterGain()

    fun startTimer(durationMinutes: Long, fadeDurationMinutes: Long) {
        timerController.startTimer(durationMinutes, fadeDurationMinutes)
    }

    fun pauseTimer() {
        timerController.pauseTimer()
        audioSession.pauseAll()
        stopForeground(false)
    }

    fun resumeTimer() {
        timerController.resumeTimer()
        audioSession.startAll()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    fun stopTimer() {
        timerController.stopTimer()
        audioSession.pauseAll()
        stopForeground(false)
    }

    fun getTimerState(): SleepTimerController.State = timerController.getState()
    fun getRemainingSeconds(): Long = timerController.getRemainingSeconds()
    fun getFadeProgress(): Float = timerController.getFadeProgress()
    fun getTimerDurationMinutes(): Long = timerController.getTimerDurationMinutes()
    fun getFadeDurationMinutes(): Long = timerController.getFadeDurationMinutes()

    fun registerParticipant(participant: SleepAudioParticipant): Boolean {
        return audioSession.register(participant)
    }

    fun unregisterParticipant(participant: SleepAudioParticipant) {
        audioSession.unregister(participant)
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
                pausePlayback()
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DOZE (API 28+) - treat as transient loss
            2 -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    pausePlayback()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (timerController.isRunning()) {
                    audioSession.setMasterGain(1.0f)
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
                Log.i(logTag, "Audio becoming noisy - pausing playback")
                pausePlayback()
            }
        }
    }

    // ---- Timer state ----

    private fun onTimerStateChanged() {
        if (timerController.getState() == SleepTimerController.State.FINISHED) {
            // Fade out and stop
            audioSession.setMasterGain(0.0f)
            stopPlayback()
            stopForeground(true)
        }
    }

    // ---- Notification ----

    private fun buildNotification(): Notification {
        val channelId = "stillwater_sleep_mode"
        createNotificationChannel(channelId)

        val playIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_PLAYBACK_PLAY
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val stopIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_PLAYBACK_STOP
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val playPending = PendingIntent.getActivity(
            this, 0, playIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPending = PendingIntent.getActivity(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Stillwater Bubble ASMR")
            .setContentText("Sleep Mode active")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Pause", playPending)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel(channelId: String) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "Stillwater Sleep Mode",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Sleep Mode playback controls"
            notificationManager.createNotificationChannel(channel)
        }
    }

    // ---- Actions ----

    companion object {
        const val ACTION_STOP_SERVICE = "com.cart3r.bubbleasmr.ACTION_STOP_SLEEP_SERVICE"
        const val ACTION_PLAYBACK_PLAY = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_PLAY"
        const val ACTION_PLAYBACK_STOP = "com.cart3r.bubbleasmr.ACTION_PLAYBACK_STOP"
        const val NOTIFICATION_ID = 1001
    }
}

/**
 * Concrete session implementation. Holds registered participants and
 * forwards session-level operations to them.
 */
class StillwaterAudioSessionImpl(private val context: Context) : StillwaterAudioSession {

    private val participants = mutableListOf<SleepAudioParticipant>()
    @Volatile private var masterGain = 1.0f

    override fun register(participant: SleepAudioParticipant): Boolean {
        if (participant in participants) return false
        participants.add(participant)
        participant.setMasterGain(masterGain)
        return true
    }

    override fun unregister(participant: SleepAudioParticipant) {
        participants.remove(participant)
    }

    override fun startAll() {
        participants.filter { !it.isActive() }.forEach { it.start() }
    }

    override fun pauseAll() {
        participants.forEach { it.pause() }
    }

    override fun resumeAll() {
        participants.filter { it.isActive() }.forEach { it.start() }
    }

    override fun releaseAll() {
        participants.forEach { it.release() }
        participants.clear()
    }

    override fun setMasterGain(gain: Float) {
        masterGain = gain.coerceIn(0f, 1f)
        participants.forEach { it.setMasterGain(masterGain) }
    }

    override fun isAnyActive(): Boolean = participants.any { it.isActive() }

    override fun getMasterGain(): Float = masterGain
}