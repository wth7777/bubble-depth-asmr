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
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.cart3r.bubbleasmr.R
import com.cart3r.bubbleasmr.MainActivity
import com.cart3r.bubbleasmr.audio.SleepAudioParticipant
import com.cart3r.bubbleasmr.audio.SleepParticipantRegistry
import kotlin.math.cos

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

    /** Local mirror of ID -> participant, so we can unregister by ID without re-entering the registry. */
    private val participantsById = HashMap<String, SleepAudioParticipant>()

    private var isHeadphoneRoute = false
    private var audioFocusGranted = false

    // Fade state: target gain, current gain, fade start time, fade duration ms
    @Volatile private var fadeTargetGain = 1.0f
    @Volatile private var fadeStartTime = 0L
    @Volatile private var fadeDurationMs = 0L

    /** Static reference for audio engines to self-register. */
    @Volatile var instance: StillwaterPlaybackService? = null
        private set

    /** Registry callback: receives registrations from SleepParticipantRegistry. */
    private val registryCallback = { id: String, participant: SleepAudioParticipant? ->
        if (participant != null) {
            this@StillwaterPlaybackService.registerParticipant(id, participant)
        } else {
            this@StillwaterPlaybackService.unregisterParticipant(id)
        }
        Unit
    }

    inner class LocalBinder : Binder() {
        fun getService(): StillwaterPlaybackService = this@StillwaterPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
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

        // Bind to the process-wide participant registry and import any existing
        // registrations (e.g. from audio engines created before this service started).
        SleepParticipantRegistry.bind(registryCallback).forEach { (id, participant) ->
            registerParticipant(id, participant)
        }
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
        // Unbind from the participant registry; do not unregister participants here,
        // because they are owned by their owners and may outlive this service.
        SleepParticipantRegistry.unbind(registryCallback)
        super.onDestroy()
    }

    // ---- Public API ----

    fun isPlaying(): Boolean = audioSession.isAnyActive()

    fun isPaused(): Boolean = timerController.isPaused()
    fun remainingMillis(): Long? = timerController.remainingMillis()
    fun selectedDurationMinutes(): Int = timerController.selectedDurationMinutes()
    fun selectedFadeSeconds(): Int = timerController.selectedFadeSeconds()

    fun startPlayback(durationMinutes: Int = 0, fadeSeconds: Int = 0) {
        if (audioSession.isAnyActive()) return
        requestAudioFocus()
        acquireWakeLock()
        audioSession.setMasterGain(1.0f)
        audioSession.startAll()
        startForeground(NOTIFICATION_ID, buildNotification())
        if (durationMinutes > 0) {
            timerController.startTimer(durationMinutes.toLong(), fadeSeconds.toLong() / 60)
        }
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
        audioSession.setMasterGain(1.0f)
        audioSession.startAll()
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
        fadeTargetGain = 1.0f
        fadeStartTime = SystemClock.elapsedRealtime()
        fadeDurationMs = fadeDurationMinutes * 60 * 1000
        // Start fade loop on a background thread
        fadeThread?.interrupt()
        fadeThread = Thread(fadeLoop, "StillwaterSleepFade").apply { start() }
    }

    fun pauseTimer() {
        timerController.pauseTimer()
        audioSession.pauseAll()
        stopForeground(false)
        fadeThread?.interrupt()
        fadeThread = null
    }

    fun resumeTimer() {
        timerController.resumeTimer()
        audioSession.startAll()
        startForeground(NOTIFICATION_ID, buildNotification())
        fadeThread?.interrupt()
        fadeThread = Thread(fadeLoop, "StillwaterSleepFade").apply { start() }
    }

    fun stopTimer() {
        timerController.stopTimer()
        audioSession.pauseAll()
        stopForeground(false)
        fadeThread?.interrupt()
        fadeThread = null
    }

    fun getTimerState(): SleepTimerController.State = timerController.getState()
    fun getRemainingSeconds(): Long = timerController.getRemainingSeconds()
    fun getFadeProgress(): Float = timerController.getFadeProgress()
    fun getTimerDurationMinutes(): Long = timerController.getTimerDurationMinutes()
    fun getFadeDurationMinutes(): Long = timerController.getFadeDurationMinutes()

    fun registerParticipant(participant: SleepAudioParticipant): Boolean {
        return audioSession.register(participant)
    }

    /** Keyed registration: idempotent by stable ID and object identity. */
    fun registerParticipant(id: String, participant: SleepAudioParticipant): Boolean {
        return audioSession.register(participant)
            .also { registered ->
                if (registered) {
                    participantsById[id] = participant
                    SleepParticipantRegistry.register(id, participant)
                }
            }
    }

    /** Keyed unregistration by participant object. */
    fun unregisterParticipant(id: String, participant: SleepAudioParticipant?) {
        participantsById.remove(id)
        if (participant != null) {
            audioSession.unregister(participant)
        }
        SleepParticipantRegistry.unregister(id, participant)
    }

    /** Keyed unregistration by ID only. */
    fun unregisterParticipant(id: String) {
        val participant = participantsById.remove(id)
        if (participant != null) {
            audioSession.unregister(participant)
        }
        SleepParticipantRegistry.unregister(id)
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
            // Fade out over the configured fade duration, then stop
            audioSession.setMasterGain(0.0f)
            stopPlayback()
            stopForeground(true)
        }
    }

    private var fadeThread: Thread? = null

    private val fadeLoop = {
        val startGain = 1.0f
        val endGain = 0.0f
        val startMs = SystemClock.elapsedRealtime()
        val totalMs = fadeDurationMs
        while (!Thread.currentThread().isInterrupted) {
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - startMs
            val progress = if (totalMs <= 0L) 1.0f else (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
            // Cosine fade curve: smooth perceptual fade
            val fadeFactor = 1f - cos(progress * kotlin.math.PI / 2f)
            val currentGain = (startGain * (1f - fadeFactor) + endGain * fadeFactor).toFloat()
            audioSession.setMasterGain(currentGain)
            if (progress >= 1f) break
            Thread.sleep(50)
        }
        // Ensure silence at end
        audioSession.setMasterGain(0.0f)
        stopPlayback()
        stopForeground(true)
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
        @Volatile var instance: StillwaterPlaybackService? = null
            private set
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