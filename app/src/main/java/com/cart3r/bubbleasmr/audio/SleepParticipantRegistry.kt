package com.cart3r.bubbleasmr.audio

/**
 * Process-wide registry for existing audio engines/players that participate in Sleep Mode.
 *
 * Register audio owners here even when StillwaterPlaybackService has not been created yet.
 * The service binds a listener and imports the current snapshot when it starts. Later
 * registrations/unregistrations are forwarded to the bound service. Registration is keyed
 * and idempotent so Activity recreation cannot create duplicate participants.
 *
 * IMPORTANT: the service must make registerParticipant(id, participant) idempotent too.
 * Owners must unregister only when their audio object is genuinely released; do not release
 * a service-owned participant merely because its Compose/View surface is disposed.
 */
object SleepParticipantRegistry {
    private val lock = Any()
    private val participants = LinkedHashMap<String, SleepAudioParticipant>()
    private var listener: ((String, SleepAudioParticipant?) -> Unit)? = null

    fun register(id: String, participant: SleepAudioParticipant) {
        require(id.isNotBlank()) { "Participant id must not be blank" }
        val callback: ((String, SleepAudioParticipant?) -> Unit)?
        synchronized(lock) {
            participants[id] = participant
            callback = listener
        }
        callback?.invoke(id, participant)
    }

    fun unregister(id: String, participant: SleepAudioParticipant? = null) {
        val callback: ((String, SleepAudioParticipant?) -> Unit)?
        val removed: Boolean
        synchronized(lock) {
            val current = participants[id]
            removed = current != null && (participant == null || current === participant)
            if (removed) participants.remove(id)
            callback = if (removed) listener else null
        }
        if (removed) callback?.invoke(id, null)
    }

    /**
     * Bind the active service and return a snapshot. The callback may receive an update
     * immediately after this method returns; service-side registration must therefore be
     * idempotent by id.
     */
    fun bind(
        onChanged: (id: String, participant: SleepAudioParticipant?) -> Unit
    ): List<Pair<String, SleepAudioParticipant>> = synchronized(lock) {
        listener = onChanged
        participants.entries.map { it.key to it.value }
    }

    fun unbind(onChanged: (id: String, participant: SleepAudioParticipant?) -> Unit) {
        synchronized(lock) {
            if (listener === onChanged) listener = null
        }
    }

    fun snapshot(): List<Pair<String, SleepAudioParticipant>> = synchronized(lock) {
        participants.entries.map { it.key to it.value }
    }
}
