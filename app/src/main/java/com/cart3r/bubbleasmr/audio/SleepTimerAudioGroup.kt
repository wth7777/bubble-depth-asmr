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
    private val lock = Any()

    /** Stable IDs that the timer is allowed to control. */
    private val eligibleIds = mutableSetOf<String>()

    /** ID -> participant for eligible members. One engine may own several IDs. */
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
     * Register an allow-listed participant. If an old participant loses its final
     * ID during replacement, release it exactly once. Replacing one of several IDs
     * owned by the same participant must not release it prematurely.
     */
    fun register(id: String, participant: SleepAudioParticipant): Boolean {
        if (!isEligible(id)) {
            Log.w(logTag, "SleepTimerAudioGroup rejected non-eligible participant: $id")
            return false
        }

        val orphaned = synchronized(lock) {
            eligibleIds.add(id)
            val previous = participants.put(id, participant)
            if (previous != null && previous !== participant &&
                participants.values.none { it === previous }) previous else null
        }

        // Apply gain and release outside the map lock; participant methods may block.
        participant.setMasterGain(envelopeGain)
        orphaned?.let { old -> runCatching { old.release() } }
        Log.i(logTag, "SleepTimerAudioGroup registered: $id")
        return true
    }

    /** Return the current participant for an ID, if registered. */
    fun getParticipant(id: String): SleepAudioParticipant? = synchronized(lock) {
        participants[id]
    }

    /**
     * Unregister an ID. When expectedParticipant is supplied, a stale owner cannot
     * remove a newer registration. Release only after the participant loses its
     * final registered ID.
     */
    fun unregister(id: String, expectedParticipant: SleepAudioParticipant? = null) {
        val orphaned = synchronized(lock) {
            val current = participants[id] ?: return
            if (expectedParticipant != null && current !== expectedParticipant) return
            participants.remove(id)
            if (participants.values.none { it === current }) current else null
        }
        orphaned?.let { participant -> runCatching { participant.release() } }
        Log.i(logTag, "SleepTimerAudioGroup unregistered: $id")
    }

    /** Remove every ID owned by this exact participant and release it once. */
    fun unregisterParticipant(participant: SleepAudioParticipant): Boolean {
        val removed = synchronized(lock) {
            val matchingIds = participants.filterValues { it === participant }.keys.toList()
            matchingIds.forEach { participants.remove(it) }
            matchingIds.isNotEmpty()
        }
        if (removed) runCatching { participant.release() }
        return removed
    }

    /** Set the master envelope gain (0.0-1.0). Applied to all eligible participants. */
    fun setEnvelopeGain(gain: Float) {
        envelopeGain = gain.coerceIn(0f, 1f)
        val snapshot = synchronized(lock) { participants.values.distinct() }
        snapshot.forEach { it.setMasterGain(envelopeGain) }
    }

    /** Current master envelope gain. */
    fun getEnvelopeGain(): Float = envelopeGain

    /** Mark the group as fading (timer active). */
    fun setFading(fading: Boolean) {
        isFading = fading
    }

    /** Whether the group is fading. */
    fun isFading(): Boolean = isFading

    /** Number of eligible IDs currently registered. */
    fun size(): Int = synchronized(lock) { participants.size }

    /** Whether no eligible participants are registered. */
    fun isEmpty(): Boolean = synchronized(lock) { participants.isEmpty() }

    /** All registered eligible IDs. */
    fun registeredIds(): Set<String> = synchronized(lock) { participants.keys.toSet() }

    /** Release unique participants only when the owning service is destroyed. */
    fun releaseAll() {
        val snapshot = synchronized(lock) {
            participants.values.distinct().also {
                participants.clear()
                eligibleIds.clear()
            }
        }
        snapshot.forEach { participant -> runCatching { participant.release() } }
    }
}
