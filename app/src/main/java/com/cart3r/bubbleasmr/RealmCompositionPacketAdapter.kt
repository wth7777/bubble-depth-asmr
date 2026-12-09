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
            destinationId,
            realm
        )

        val generated = when (realm) {
            0 -> RealmCompositionGenerator.landscape(profile)
            1 -> RealmCompositionGenerator.forest(profile)
            2 -> RealmCompositionGenerator.geometry(profile)
            else -> return null
        }

        if (!generated.isValid()) {
            throw IllegalStateException(
                "Invalid generated realm mesh: destination=$destinationId realm=$realm"
            )
        }

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)

        // Place this destination along the journey.
        Matrix.translateM(
            model,
            0,
            0f,
            0f,
            -30f - destinationId.toFloat() * 44f
        )

        // Give each destination its own stable orientation.
        Matrix.rotateM(
            model,
            0,
            profile.compositionRotation * 57.29578f,
            0f,
            1f,
            0f
        )

        // Preserve the family silhouette while varying proportions.
        val horizontalScale = (
            profile.scale * profile.horizontalSpread
        ).coerceIn(0.65f, 1.45f)

        val verticalScale = (
            profile.scale * profile.verticalVariation
        ).coerceIn(0.65f, 1.55f)

        Matrix.scaleM(
            model,
            0,
            horizontalScale,
            verticalScale,
            horizontalScale
        )

        val glow = profile.glow.coerceIn(0.35f, 1f)

        // Subtle palette variation, not an overpowering color shift.
        val colorShift = (
            (profile.paletteIndex % 5) - 2
        ) * 0.12f

        val familyName = when (realm) {
            0 -> "landscape"
            1 -> "forest"
            else -> "geometry"
        }

        val key = "living_${familyName}_${profile.familyIndex}_${destinationId}"

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key,
                generated.positions,
                generated.colors,
                generated.indices,
                model,
                glow,
                colorShift
            )
        )
    }
}
