package com.cart3r.bubbleasmr

/**
 * Connects procedural growth state to the persistent CPU world cache.
 *
 * Saving and restoring are CPU-side operations. GPU uploads remain
 * the responsibility of the renderer on its GL thread.
 */
class LuminousGrowthPersistence(
    private val cache: LuminousWorldStateCache
) {
    /**
     * Save the current growth state for a destination.
     * Call when leaving a world or at a deliberate save checkpoint.
     */
    fun save(
        engine: RealmGrowthEngine,
        destinationId: Int,
        seed: Int,
        realm: Int
    ): Boolean {
        if (destinationId < 0) return false

        val state = engine.createSnapshot(
            destinationId = destinationId,
            seed = seed,
            realm = realm
        )

        val snapshot = LuminousWorldStateCache.Snapshot(
            destinationId = state.destinationId,
            seed = state.seed,
            realm = state.realm,
            branches = state.branches,
            branchCount = state.branchCount,
            forms = state.forms,
            formCount = state.formCount,
            elapsedSeconds = state.elapsedSeconds,
            randomState = state.randomState
        )

        return cache.save(snapshot)
    }

    /**
     * Restore a previously visited destination.
     *
     * Returns false when no valid saved world exists.
     */
    fun restore(
        engine: RealmGrowthEngine,
        destinationId: Int,
        expectedSeed: Int,
        expectedRealm: Int
    ): Boolean {
        val saved = cache.restore(destinationId) ?: return false

        if (saved.seed != expectedSeed) return false
        if (saved.realm != expectedRealm) return false
        if (!saved.isValid()) return false

        val growthSnapshot = RealmGrowthEngine.RealmGrowthSnapshot(
            destinationId = saved.destinationId,
            seed = saved.seed,
            realm = saved.realm,
            branches = saved.branches,
            branchCount = saved.branchCount,
            forms = saved.forms,
            formCount = saved.formCount,
            elapsedSeconds = saved.elapsedSeconds,
            randomState = saved.randomState
        )

        return engine.restoreSnapshot(growthSnapshot)
    }

    /**
     * Protect the worlds currently involved in a journey transition.
     */
    fun protectWorlds(
        currentDestinationId: Int,
        incomingDestinationId: Int
    ) {
        cache.protect(
            current = currentDestinationId,
            incoming = incomingDestinationId
        )
    }

    /**
     * Retire saved CPU data only when the destination is no longer active.
     */
    fun retire(destinationId: Int): Boolean {
        return cache.retire(destinationId)
    }
}
