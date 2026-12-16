package com.cart3r.bubbleasmr.audio

import android.os.SystemClock

/**
 * Monotonic Sleep Timer state. Duration is stored in minutes for the UI;
 * fade duration is stored in seconds so 30-second fades remain exact.
 */
class SleepTimerController {

    enum class State { IDLE, RUNNING, PAUSED, FINISHED }

    val supportedDurations = listOf(15, 30, 45, 60, 90, 120)

    @Volatile private var state = State.IDLE
    @Volatile private var deadlineMillis = 0L
    @Volatile private var fadeStartMillis = 0L
    @Volatile private var fadeDurationMillis = 0L
    @Volatile private var timerDurationMinutes = 0L
    @Volatile private var pausedRemainingMillis = 0L
    @Volatile private var pausedFadeProgress = 0f

    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { it() }
    }

    fun getState(): State = state
    fun getTimerDurationMinutes(): Long = timerDurationMinutes
    fun getFadeDurationSeconds(): Long = fadeDurationMillis / 1000L
    fun getFadeDurationMinutes(): Long = fadeDurationMillis / 60_000L

    fun getRemainingSeconds(): Long = (remainingMillis() ?: 0L).let { (it / 1000L).coerceAtLeast(0L) }

    fun getFadeRemainingSeconds(): Long {
        if (state != State.RUNNING || fadeDurationMillis <= 0L) return 0L
        val now = SystemClock.elapsedRealtime()
        val fadeEnd = deadlineMillis
        val fadeStart = fadeStartMillis
        if (now <= fadeStart) return (fadeEnd - fadeStart) / 1000L
        return ((fadeEnd - now).coerceAtLeast(0L) / 1000L)
    }

    fun getFadeProgress(): Float {
        if (state != State.RUNNING || fadeDurationMillis <= 0L) return 0f
        val now = SystemClock.elapsedRealtime()
        if (now <= fadeStartMillis) return 0f
        if (now >= deadlineMillis) return 1f
        return ((now - fadeStartMillis).toFloat() / fadeDurationMillis.toFloat()).coerceIn(0f, 1f)
    }

    fun isRunning(): Boolean = state == State.RUNNING
    fun isPaused(): Boolean = state == State.PAUSED

    fun remainingMillis(): Long? = when (state) {
        State.IDLE, State.FINISHED -> null
        State.PAUSED -> pausedRemainingMillis.coerceAtLeast(0L)
        State.RUNNING -> (deadlineMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    fun selectedDurationMinutes(): Int = timerDurationMinutes.toInt()
    fun selectedFadeSeconds(): Int = (fadeDurationMillis / 1000L).toInt()

    fun startTimer(durationMinutes: Long, fadeDurationSeconds: Long) {
        require(durationMinutes > 0L) { "Timer duration must be positive" }
        require(fadeDurationSeconds >= 0L) { "Fade duration cannot be negative" }
        val durationMs = durationMinutes * 60_000L
        val fadeMs = fadeDurationSeconds * 1000L
        require(fadeMs <= durationMs) { "Fade cannot exceed timer duration" }

        val now = SystemClock.elapsedRealtime()
        deadlineMillis = now + durationMs
        fadeDurationMillis = fadeMs
        fadeStartMillis = deadlineMillis - fadeMs
        timerDurationMinutes = durationMinutes
        pausedRemainingMillis = 0L
        pausedFadeProgress = 0f
        state = State.RUNNING
        notifyListeners()
    }

    fun pauseTimer() {
        if (state != State.RUNNING) return
        val now = SystemClock.elapsedRealtime()
        pausedRemainingMillis = (deadlineMillis - now).coerceAtLeast(0L)
        pausedFadeProgress = getFadeProgress()
        state = State.PAUSED
        notifyListeners()
    }

    fun resumeTimer() {
        if (state != State.PAUSED) return
        val now = SystemClock.elapsedRealtime()
        if (pausedRemainingMillis <= 0L) {
            state = State.FINISHED
            notifyListeners()
            return
        }
        deadlineMillis = now + pausedRemainingMillis
        fadeStartMillis = if (pausedFadeProgress > 0f && fadeDurationMillis > 0L) {
            now - (pausedFadeProgress * fadeDurationMillis).toLong()
        } else {
            deadlineMillis - fadeDurationMillis
        }
        state = State.RUNNING
        notifyListeners()
    }

    fun stopTimer() {
        state = State.IDLE
        deadlineMillis = 0L
        fadeStartMillis = 0L
        fadeDurationMillis = 0L
        timerDurationMinutes = 0L
        pausedRemainingMillis = 0L
        pausedFadeProgress = 0f
        notifyListeners()
    }

    /** Extend the existing deadline without resetting elapsed fade progress. */
    fun addMinutes(minutes: Long) {
        if (state == State.IDLE || state == State.FINISHED || minutes <= 0L) return
        val extension = minutes * 60_000L
        if (state == State.PAUSED) {
            pausedRemainingMillis += extension
            pausedFadeProgress = 0f
        } else {
            deadlineMillis += extension
            // Move the fade to the new deadline; the service restores group gain to 1.
            fadeStartMillis = deadlineMillis - fadeDurationMillis
        }
        timerDurationMinutes += minutes
        notifyListeners()
    }

    fun checkFinished(): Boolean {
        if (state == State.RUNNING && SystemClock.elapsedRealtime() >= deadlineMillis) {
            state = State.FINISHED
            notifyListeners()
            return true
        }
        return false
    }

    fun getStateString(): String = when (state) {
        State.IDLE -> "Idle"
        State.RUNNING -> "Running"
        State.PAUSED -> "Paused"
        State.FINISHED -> "Finished"
    }
}
