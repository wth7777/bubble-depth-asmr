package com.cart3r.bubbleasmr

import android.opengl.Matrix

/**
 * Converts Phase 6 procedural compositions into the existing renderer's
 * MeshPacket format.
 *
 * This class runs on the existing world-preparation worker.
 * It must never make OpenGL calls.
 */
object RealmCompositionPacketAdapter {

    fun buildOrNull(
        destinationId: Int,
        realm: Int
    ): List<LuminousSceneDriverImpl.MeshPacket>? {

        // Keep the existing special Mandelbulb implementation intact.
        if (realm !in 0..2) return null

        val profile = RealmVariationProfile.create(
            destinationId = destinationId,
            realm = realm
        )

        val generated = when (realm) {
            0 -> RealmCompositionGenerator.landscape(profile)
            1 -> RealmCompositionGenerator.forest(profile)
            2 -> RealmCompositionGenerator.geometry(profile)
            else -> return null
        }

        if (!generated.isValid()) {
            throw IllegalStateException(
                "Invalid procedural mesh: destination=$destinationId realm=$realm " +
                    "vertices=${generated.vertexCount} " +
                    "triangles=${generated.triangleCount}"
            )
        }

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)

        // Preserve the existing world spacing used by the journey camera.
        Matrix.translateM(
            model,
            0,
            0f,
            0f,
            -30f - destinationId.toFloat() * 44f
        )

        val key = when (realm) {
            0 -> "phase6_landscape_$destinationId"
            1 -> "phase6_forest_$destinationId"
            else -> "phase6_geometry_$destinationId"
        }

        val glow = profile.glow.coerceIn(0.35f, 1.0f)

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key = key,
                positions = generated.positions,
                colors = generated.colors,
                indices = generated.indices,
                modelMatrix = model,
                glow = glow,
                colorShift = 0f
            )
        )
    }
}
