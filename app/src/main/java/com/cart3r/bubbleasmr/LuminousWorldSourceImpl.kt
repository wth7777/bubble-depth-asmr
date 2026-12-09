package com.cart3r.bubbleasmr

import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs CPU-side world preparation away from the OpenGL thread.
 *
 * This class never creates GL objects or uploads GPU buffers.
 */
class LuminousWorldSourceImpl(
    private val packetBuilder: LuminousWorldPacketBuilder,
    private val onError: (String) -> Unit
) : LuminousWorldSource, AutoCloseable {

    private val closed = AtomicBoolean(false)

    private val worker = Executors.newSingleThreadExecutor(
        ThreadFactory { runnable ->
            Thread(runnable, "Luminous-WorldBuilder").apply {
                isDaemon = true
            }
        }
    )

    override fun prepareDestination(
        destinationId: Int,
        realm: Int,
        composition: RealmCompositionDirector.Composition?,
        onReady: (List<LuminousSceneDriverImpl.MeshPacket>) -> Unit,
        onError: (String) -> Unit
    ) {
        if (closed.get()) return

        worker.execute {
            if (closed.get()) return@execute

            try {
                val packets = packetBuilder.build(
                    destinationId,
                    realm,
                    composition
                )

                if (!closed.get()) {
                    onReady(packets)
                }
            } catch (error: Throwable) {
                onError(
                    "World $destinationId preparation failed: " +
                        (error.message ?: error.javaClass.simpleName)
                )
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            worker.shutdownNow()
        }
    }
}

/**
 * Converts generated CPU world data into renderable mesh packets.
 *
 * The implementation of this interface is where the existing
 * RealmWorldGenerator and RealmStructureBuilder are connected.
 */
fun interface LuminousWorldPacketBuilder {
    fun build(
        destinationId: Int,
        realm: Int,
        composition: RealmCompositionDirector.Composition? = null
    ): List<LuminousSceneDriverImpl.MeshPacket>
}
