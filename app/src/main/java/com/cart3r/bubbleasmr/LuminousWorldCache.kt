package com.cart3r.bubbleasmr

import kotlin.math.max

/**
 * Bounded CPU-side cache for the current and upcoming realm.
 *
 * The renderer owns GPU uploads. This class only retains generated
 * CPU world data and never makes OpenGL calls.
 */
class LuminousWorldCache(
    private val maximumWorlds: Int = 2
) {
    data class WorldKey(
        val destinationId: Int,
        val seed: Int,
        val realm: LuminousJourneyDirector.Realm
    )

    data class WorldPair(
        val current: RealmWorld?,
        val next: RealmWorld?,
        val currentKey: WorldKey?,
        val nextKey: WorldKey?
    )

    private val worlds = LinkedHashMap<WorldKey, RealmWorld>()
    private var currentKey: WorldKey? = null
    private var nextKey: WorldKey? = null

    @Synchronized
    fun prepare(
        state: LuminousRealmTransition.State,
        prepareNext: Boolean = state.prepareNextWorld,
        buildWorld: (LuminousJourneyDirector.Realm, Int) -> RealmWorld
    ): WorldPair {
        val requestedCurrent = WorldKey(
            state.currentDestinationId,
            state.currentSeed,
            state.currentRealm.toJourneyRealm()
        )

        val requestedNext = if (state.transitionActive) {
            WorldKey(
                state.nextDestinationId,
                state.nextSeed,
                state.nextRealm.toJourneyRealm()
            )
        } else null

        val currentWorld = obtain(requestedCurrent, buildWorld)

        val nextWorld = if (prepareNext && requestedNext != null) {
            obtain(requestedNext, buildWorld)
        } else {
            requestedNext?.let { worlds[it] }
        }

        currentKey = requestedCurrent
        nextKey = if (nextWorld != null) requestedNext else null

        trimCache()

        return WorldPair(
            current = currentWorld,
            next = nextWorld,
            currentKey = currentKey,
            nextKey = nextKey
        )
    }

    private fun obtain(
        key: WorldKey,
        buildWorld: (LuminousJourneyDirector.Realm, Int) -> RealmWorld
    ): RealmWorld {
        worlds[key]?.let { return it }

        val world = buildWorld(key.realm, key.seed)
        worlds[key] = world
        return world
    }

    private fun trimCache() {
        val keep = HashSet<WorldKey>(2)
        currentKey?.let(keep::add)
        nextKey?.let(keep::add)

        val iterator = worlds.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() !in keep) iterator.remove()
        }

        val limit = maximumWorlds.coerceAtLeast(2)
        while (worlds.size > limit) {
            val removable = worlds.keys.firstOrNull {
                it != currentKey && it != nextKey
            } ?: break
            worlds.remove(removable)
        }
    }

    @Synchronized
    fun clear() {
        worlds.clear()
        currentKey = null
        nextKey = null
    }

    @Synchronized
    fun cachedWorldCount(): Int = worlds.size

    private fun LuminousRealmTransition.Realm.toJourneyRealm():
        LuminousJourneyDirector.Realm = when (this) {
        LuminousRealmTransition.Realm.LANDSCAPE ->
            LuminousJourneyDirector.Realm.LANDSCAPE
        LuminousRealmTransition.Realm.FOREST ->
            LuminousJourneyDirector.Realm.FOREST
        LuminousRealmTransition.Realm.GEOMETRY ->
            LuminousJourneyDirector.Realm.GEOMETRY
        LuminousRealmTransition.Realm.MANDELBULB ->
            LuminousJourneyDirector.Realm.MANDELBULB
    }
}
