package com.cart3r.bubbleasmr.audio

/**
 * Shared audio session abstraction for Sleep Mode.
 *
 * Every audio source in Stillwater (ASMR engine, Sand drift, Luminous,
 * Crystal Singing Bowls) registers with the session so that a single
 * foreground service can control playback, master gain, and lifecycle
 * across all active sources regardless of which Compose view is visible.
 */
interface StillwaterAudioSession {

    /** Register a participant. Returns true if accepted. */
    fun register(participant: SleepAudioParticipant): Boolean

    /** Unregister a participant. */
    fun unregister(participant: SleepAudioParticipant)

    /** Start playback of all registered participants. */
    fun startAll()

    /** Pause playback of all registered participants. */
    fun pauseAll()

    /** Resume playback after pause or focus loss. */
    fun resumeAll()

    /** Release all participants and tear down the session. */
    fun releaseAll()

    /** Set master gain applied to every source (0.0 = silence, 1.0 = unity). */
    fun setMasterGain(gain: Float)

    /** True if any participant is currently active. */
    fun isAnyActive(): Boolean

    /** Current master gain (0.0-1.0). */
    fun getMasterGain(): Float
}

/**
 * Interface every audio engine must implement to participate in Sleep Mode.
 */
interface SleepAudioParticipant {

    /** Unique name for logging and session tracking. */
    val participantName: String

    /** Start or resume playback. */
    fun start()

    /** Pause playback (retain state for resume). */
    fun pause()

    /** Set master gain multiplier applied to this participant's output. */
    fun setMasterGain(gain: Float)

    /** Release all resources. Called when the session tears down. */
    fun release()

    /** True if this participant is currently producing sound. */
    fun isActive(): Boolean
}