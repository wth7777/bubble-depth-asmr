package com.cart3r.bubbleasmr.audio

import android.util.Log

/**
 * Allow-listed Sound Settings audio group for the Sleep Timer.
 *
 * The Sleep Timer controls ONLY Sound Settings audio:
 *   - healing-frequencies (healing frequency channels, including 432 Hz)
 *   - sound-settings-atmosphere:<stable-layer-id> (OGG ambience players)
 *   - binaural-beats (future extension point; not implemented in this task)
 *
 * All other IDs (Bubble, Sand, Luminous gameplay, crystal bowls, metal bowls,
 * generic ASMR/mixed engines) are rejected and logged.
 *
 * The group maintains a master envelope gain (0.0-1.0) that multiplies each
 * eligible submix's existing user volume without overwriting it. The Sleep
 * Timer drives this envelope; pause freezes it, resume restores it, stop
 * resets it to 1.0.
 */
class SleepTimerAudioGroup {

    private val logTag = "SleepTimerGroup"

    /** Stable IDs that the timer is allowed to control. */
    private val eligibleIds = mutableSetOf<String>()

    /** ID -> participant for eligible members. */
    private val participants = LinkedHashMap<String, SleepAudioParticipant>()

    /** Master envelope gain applied to all eligible participants. */
    @Volatile private var envelopeGain = 1.0f

    /** Whether the group is currently fading (timer active). */
    @Volatile private var isFading = false

    init {
        eligibleIds.add("healing-frequencies")
    }

    /** Returns true if the given ID is on the allow-list. */
    fun isEligible(id: String): Boolean {
        return id == "healing-frequencies" ||
            id.startsWith("sound-settings-atmosphere:") ||
            id == "binaural-beats"
    }

    /**
     * Register a participant if its ID is allow-listed. Returns true if accepted.
     * Unknown IDs are logged and rejected.
     */
    fun register(id: String, participant: SleepAudioParticipant): Boolean {
        if (!isEligible(id)) {
            Log.w(logTag, "SleepTimerAudioGroup rejected non-eligible participant: $id")
            return false
        }
        eligibleIds.add(id)
        participants[id] = participant
        participant.setMasterGain(envelopeGain)
        Log.i(logTag, "SleepTimerAudioGroup registered: $id")
        return true
    }

    /** Unregister a participant by ID. */
    fun unregister(id: String) {
        participants.remove(id)
        Log.i(logTag, "SleepTimerAudioGroup unregistered: $id")
    }

    /** Set the master envelope gain (0.0-1.0). Applied to all eligible participants. */
    fun setEnvelopeGain(gain: Float) {
        envelopeGain = gain.coerceIn(0f, 1f)
        participants.values.distinct().forEach { it.setMasterGain(envelopeGain) }
    }

    /** Current envelope gain. */
    fun getEnvelopeGain(): Float = envelopeGain

    /** Mark the group as fading (timer active). */
    fun setFading(fading: Boolean) {
        isFading = fading
    }

    /** Whether the group is fading. */
    fun isFading(): Boolean = isFading

    /** Number of eligible participants currently registered. */
    fun size(): Int = participants.size

    /** Whether no eligible participants are registered. */
    fun isEmpty(): Boolean = participants.isEmpty()

    /** All registered eligible IDs. */
    fun registeredIds(): Set<String> = participants.keys

    /** Release unique participants only when the owning service is actually destroyed. */
    fun releaseAll() {
        participants.values.distinct().forEach { participant ->
            runCatching { participant.release() }
        }
        participants.clear()
        eligibleIds.clear()
    }
}
