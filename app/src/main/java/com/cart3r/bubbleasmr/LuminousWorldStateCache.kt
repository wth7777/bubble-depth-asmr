package com.cart3r.bubbleasmr

import java.util.LinkedHashMap

/**
 * Retains CPU-side world state independently of GPU resources.
 *
 * All methods are synchronized. Snapshots are copied when stored
 * and restored, so callers cannot mutate cached data accidentally.
 */
class LuminousWorldStateCache(
    private val maxWorlds: Int = 3,
    private val maxBytes: Long = 8L * 1024L * 1024L
) {
    data class Snapshot(
        val destinationId: Int,
        val seed: Int,
        val realm: Int,
        val branches: FloatArray,
        val branchCount: Int,
        val forms: FloatArray,
        val formCount: Int,
        val elapsedSeconds: Float,
        val randomState: Int
    ) {
        init {
            require(branchCount >= 0)
            require(formCount >= 0)
            require(branches.size >= branchCount * BRANCH_STRIDE)
            require(forms.size >= formCount * FORM_STRIDE)
            require(elapsedSeconds.isFinite())
        }

        fun byteSize(): Long =
            (branches.size.toLong() + forms.size.toLong()) * 4L

        fun isValid(
            maxBranches: Int = 96,
            maxForms: Int = 48
        ): Boolean {
            return destinationId >= 0 &&
                branchCount in 0..maxBranches &&
                formCount in 0..maxForms &&
                branches.size >= branchCount * BRANCH_STRIDE &&
                forms.size >= formCount * FORM_STRIDE &&
                elapsedSeconds.isFinite() &&
                elapsedSeconds >= 0f &&
                branches.all { it.isFinite() } &&
                forms.all { it.isFinite() }
        }

        companion object {
            const val BRANCH_STRIDE = 12
            const val FORM_STRIDE = 8
        }
    }

    private val entries =
        LinkedHashMap<Int, Snapshot>(8, 0.75f, true)

    private var currentId = INVALID_ID
    private var incomingId = INVALID_ID
    private var storedBytes = 0L

    init {
        require(maxWorlds >= 2)
        require(maxBytes > 0L)
    }

    @Synchronized
    fun protect(current: Int, incoming: Int = INVALID_ID) {
        currentId = current
        incomingId = if (incoming == current) INVALID_ID else incoming
        trim()
    }

    @Synchronized
    fun save(snapshot: Snapshot): Boolean {
        if (!snapshot.isValid()) return false

        val copy = snapshot.copy(
            branches = snapshot.branches.copyOf(),
            forms = snapshot.forms.copyOf()
        )

        val size = copy.byteSize()

        // An individual world must fit within the memory budget.
        if (size > maxBytes) return false

        val previous = entries.remove(copy.destinationId)
        if (previous != null) {
            storedBytes -= previous.byteSize()
        }

        entries[copy.destinationId] = copy
        storedBytes += size

        trim()
        return entries.containsKey(copy.destinationId)
    }

    @Synchronized
    fun restore(destinationId: Int): Snapshot? {
        val saved = entries[destinationId] ?: return null

        return saved.copy(
            branches = saved.branches.copyOf(),
            forms = saved.forms.copyOf()
        )
    }

    @Synchronized
    fun contains(destinationId: Int): Boolean =
        entries.containsKey(destinationId)

    @Synchronized
    fun retire(destinationId: Int): Boolean {
        if (isProtected(destinationId)) return false

        val removed = entries.remove(destinationId) ?: return true
        storedBytes -= removed.byteSize()
        return true
    }

    @Synchronized
    fun clearUnprotected() {
        val iterator = entries.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()

            if (!isProtected(entry.key)) {
                storedBytes -= entry.value.byteSize()
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun memoryBytes(): Long = storedBytes

    @Synchronized
    private fun trim() {
        while (
            entries.size > maxWorlds ||
            storedBytes > maxBytes
        ) {
            val iterator = entries.entries.iterator()
            var removed = false

            while (iterator.hasNext()) {
                val entry = iterator.next()

                if (!isProtected(entry.key)) {
                    storedBytes -= entry.value.byteSize()
                    iterator.remove()
                    removed = true
                    break
                }
            }

            // Never discard a world currently in a transition.
            if (!removed) break
        }
    }

    private fun isProtected(id: Int): Boolean =
        id == currentId || id == incomingId

    companion object {
        const val INVALID_ID = -1
    }
}
