package com.cart3r.bubbleasmr

/**
 * Serializes destination preparation, saving and activation.
 *
 * All methods run on the runtime/render thread.
 * World generation may run asynchronously behind LuminousWorldPort.
 */
class LuminousDestinationGate(
    private val worlds: LuminousWorldPort,
    private val growth: LuminousGrowthPort
) {
    data class Destination(
        val id: Int,
        val seed: Int,
        val realm: Int
    )

    enum class Result {
        UNCHANGED,
        PREPARING,
        ACTIVATED,
        FAILED
    }

    private var active: Destination? = null
    private var pending: Destination? = null
    private var savedActive: Destination? = null

    fun request(destination: Destination): Result {
        if (destination.id < 0) return Result.FAILED

        // Requesting the already-active world cancels a pending detour.
        if (active == destination) {
            pending = null
            savedActive = null
            worlds.protect(destination.id, -1)
            return Result.UNCHANGED
        }

        // Do not restart an identical preparation request.
        if (pending == destination) return poll()

        pending = destination
        savedActive = null

        worlds.protect(
            active?.id ?: -1,
            destination.id
        )

        worlds.prepare(
            destination.id,
            destination.seed,
            destination.realm
        )

        return poll()
    }

    /**
     * Call once per frame while a destination is pending.
     */
    fun poll(): Result {
        val target = pending ?: return Result.UNCHANGED

        if (!worlds.isReady(target.id)) {
            return Result.PREPARING
        }

        val outgoing = active

        // Save the outgoing world once, and only once.
        if (outgoing != null && savedActive != outgoing) {
            if (!growth.saveCurrentWorld()) {
                return Result.FAILED
            }
            savedActive = outgoing
        }

        // Restore the destination, or initialize it if never visited.
        val restored = growth.restoreWorld(
            target.id,
            target.seed,
            target.realm
        )

        if (!restored) {
            growth.setWorld(
                target.id,
                target.seed,
                target.realm
            )
        }

        worlds.activate(target.id)

        active = target
        pending = null
        savedActive = null

        worlds.protect(target.id, -1)

        return Result.ACTIVATED
    }

    fun saveBeforeContextLoss(): Boolean {
        return active?.let {
            growth.saveCurrentWorld()
        } ?: true
    }

    fun activeDestination(): Destination? = active

    fun pendingDestination(): Destination? = pending

    fun isPreparing(): Boolean = pending != null

    fun reset() {
        pending = null
        active = null
        savedActive = null
        worlds.protect(-1, -1)
    }
}
