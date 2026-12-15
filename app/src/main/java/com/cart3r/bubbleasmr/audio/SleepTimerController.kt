package com.cart3r.bubbleasmr.audio

import android.os.SystemClock

/**
 * Sleep timer controller.
 *
 * Tracks the session deadline using SystemClock.elapsedRealtime() so that
 * wall-clock changes and system reboots do not corrupt the countdown.
 * If the service is recreated, the remaining time is restored from the
 * persisted monotonic deadline only when it is still valid in the current boot.
 */
class SleepTimerController {

    enum class State { IDLE, RUNNING, PAUSED, FINISHED }

    /** Supported timer durations in minutes. */
    val supportedDurations = listOf(0, 15, 30, 45, 60, 90, 120)

    @Volatile private var state = State.IDLE
    @Volatile private var deadlineMillis = 0L
    @Volatile private var fadeStartMillis = 0L
    @Volatile private var fadeDurationMinutes = 0L
    @Volatile private var timerDurationMinutes = 0L

    private val listeners: MutableList<() -> Unit> = mutableListOf<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (l in listeners) l()
    }

    fun getState(): State = state
    fun getTimerDurationMinutes(): Long = timerDurationMinutes
    fun getFadeDurationMinutes(): Long = fadeDurationMinutes
    fun getRemainingSeconds(): Long {
        if (state != State.RUNNING) return 0L
        val remaining = (deadlineMillis - SystemClock.elapsedRealtime()) / 1000
        return remaining.coerceAtLeast(0)
    }

    fun getFadeRemainingSeconds(): Long {
        if (state != State.RUNNING || fadeStartMillis == 0L) return 0L
        val fadeEnd = fadeStartMillis + (fadeDurationMinutes * 60 * 1000)
        val remaining = (fadeEnd - SystemClock.elapsedRealtime()) / 1000
        return remaining.coerceAtLeast(0)
    }

    fun getFadeProgress(): Float {
        if (state != State.RUNNING || fadeStartMillis == 0L || fadeDurationMinutes <= 0) return 0f
        val now = SystemClock.elapsedRealtime()
        val fadeStart = fadeStartMillis
        val fadeEnd = fadeStart + (fadeDurationMinutes * 60 * 1000)
        if (now <= fadeStart) return 0f
        if (now >= fadeEnd) return 1f
        return ((now - fadeStart).toFloat() / (fadeEnd - fadeStart).toFloat()).coerceIn(0f, 1f)
    }

    fun isRunning(): Boolean = state == State.RUNNING
    fun isPaused(): Boolean = state == State.PAUSED
    fun remainingMillis(): Long? {
        if (state == State.IDLE || state == State.FINISHED) return null
        val remaining = deadlineMillis - SystemClock.elapsedRealtime()
        return remaining.coerceAtLeast(0)
    }
    fun selectedDurationMinutes(): Int = timerDurationMinutes.toInt()
    fun selectedFadeSeconds(): Int = (fadeDurationMinutes * 60).toInt()

    fun startTimer(durationMinutes: Long, fadeDurationMinutes: Long) {
        require(fadeDurationMinutes <= durationMinutes) { "Fade cannot exceed timer duration" }

        val now = SystemClock.elapsedRealtime()
        deadlineMillis = now + (durationMinutes * 60 * 1000)
        fadeStartMillis = deadlineMillis - (fadeDurationMinutes * 60 * 1000)
        this.timerDurationMinutes = durationMinutes
        this.fadeDurationMinutes = fadeDurationMinutes
        state = State.RUNNING
        notifyListeners()
    }

    fun pauseTimer() {
        if (state == State.RUNNING) {
            // Freeze remaining time by converting deadline into a remaining offset
            val remaining = deadlineMillis - SystemClock.elapsedRealtime()
            deadlineMillis = SystemClock.elapsedRealtime() + remaining
            fadeStartMillis = deadlineMillis - (fadeDurationMinutes * 60 * 1000)
            state = State.PAUSED
            notifyListeners()
        }
    }

    fun resumeTimer() {
        if (state == State.PAUSED) {
            val now = SystemClock.elapsedRealtime()
            val remaining = deadlineMillis - now
            if (remaining <= 0L) {
                // Timer already expired while paused
                state = State.FINISHED
                notifyListeners()
                return
            }
            deadlineMillis = now + remaining
            fadeStartMillis = deadlineMillis - (fadeDurationMinutes * 60 * 1000)
            state = State.RUNNING
            notifyListeners()
        }
    }

    fun stopTimer() {
        state = State.IDLE
        deadlineMillis = 0L
        fadeStartMillis = 0L
        timerDurationMinutes = 0L
        fadeDurationMinutes = 0L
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