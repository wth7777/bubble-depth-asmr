package com.cart3r.bubbleasmr

import android.opengl.Matrix
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Converts deterministic RealmWorldGenerator output into CPU-only mesh packets.
 *
 * Called by LuminousWorldSourceImpl on its worker thread.
 * This class must never make OpenGL calls.
 */
class LuminousWorldPacketBuilderImpl : LuminousWorldPacketBuilder {

    override fun build(
        destinationId: Int,
        realm: Int,
        composition: RealmCompositionDirector.Composition? = null
    ): List<LuminousSceneDriverImpl.MeshPacket> {

        // Mandelbulb realm (3) keeps its existing separate path.
        if (realm == 3) {
            return buildMandelbulb(destinationId, realm)
        }

        // For realms 0-2, require an immutable composition snapshot.
        val comp = composition ?: return emptyList()

        // Build the deterministic spatial layout from the composition.
        val layout = RealmCompositionLayout.build(comp, realm)

        return when (realm) {
            0 -> buildLandscape(layout, comp, destinationId)
            1 -> buildForest(layout, comp, destinationId)
            else -> buildGeometry(layout, comp, destinationId)
        }
    }

    private fun buildLandscape(
        layout: RealmCompositionLayout.Layout,
        comp: RealmCompositionDirector.Composition,
        destinationId: Int
    ): List<LuminousSceneDriverImpl.MeshPacket> {
        // Generate base terrain using existing terrain generator.
        val profile = RealmVariationProfile.create(destinationId, 0)
        val generated = RealmCompositionGenerator.landscape(profile)

        if (!generated.isValid()) return emptyList()

        val axis = layout.landscape ?: return emptyList()

        // Deform terrain Y values using layout.landscape values on the CPU.
        val positions = generated.positions.copyOf()
        for (i in positions.indices step 3) {
            val x = positions[i]
            val z = positions[i + 2]
            var height = positions[i + 1]

            val routeCenter = axis.valleyDirection * z + axis.secondaryOffset
            val routeDistance = abs(x - routeCenter)

            val valleyDepression =
                exp(-routeDistance / axis.routeWidth) * axis.ridgeHeight * 0.55f

            val broadRidge =
                abs(sin((x + axis.secondaryOffset) * 0.16f)) *
                    axis.ridgeHeight * 0.35f

            // Gentle foreground elevation.
            val foregroundContribution =
                exp(-routeDistance / (axis.routeWidth * 0.5f)) *
                    axis.foregroundRise * 0.3f

            height += broadRidge - valleyDepression + foregroundContribution

            // Keep deformation bounded.
            height = height.coerceIn(-12f, 12f)

            positions[i + 1] = height
        }

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(
            model, 0,
            0f, 0f,
            -30f - destinationId.toFloat() * 44f
        )
        Matrix.rotateM(
            model, 0,
            comp.compositionRotation * 57.29578f,
            0f, 1f, 0f
        )

        val horizontalScale = (
            profile.scale * profile.horizontalSpread
        ).coerceIn(0.65f, 1.45f)

        val verticalScale = (
            profile.scale * profile.verticalVariation
        ).coerceIn(0.65f, 1.55f)

        Matrix.scaleM(model, 0, horizontalScale, verticalScale, horizontalScale)

        val glow = profile.glow.coerceIn(0.35f, 1f)
        val colorShift = ((profile.paletteIndex % 5) - 2) * 0.12f

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key = "landscape_layout_$destinationId",
                positions = positions,
                colors = generated.colors.copyOf(),
                indices = generated.indices.copyOf(),
                modelMatrix = model,
                glow = glow,
                colorShift = colorShift
            )
        )
    }

    private fun buildForest(
        layout: RealmCompositionLayout.Layout,
        comp: RealmCompositionDirector.Composition,
        destinationId: Int
    ): List<LuminousSceneDriverImpl.MeshPacket> {
        val meshData = RealmCompositionMeshBuilder.buildForest(layout)

        if (meshData.positions.isEmpty() || meshData.indices.isEmpty()) {
            return emptyList()
        }

        if (!meshData.positions.all { it.isFinite() } ||
            !meshData.colors.all { it.isFinite() }) {
            return emptyList()
        }

        val vertexCount = meshData.positions.size / 3
        for (index in meshData.indices) {
            if (index < 0 || index >= vertexCount) return emptyList()
        }

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(
            model, 0,
            0f, 0f,
            -30f - destinationId.toFloat() * 44f
        )
        Matrix.rotateM(
            model, 0,
            comp.compositionRotation * 57.29578f,
            0f, 1f, 0f
        )

        val profile = RealmVariationProfile.create(destinationId, 1)
        val horizontalScale = (
            profile.scale * profile.horizontalSpread
        ).coerceIn(0.65f, 1.45f)
        val verticalScale = (
            profile.scale * profile.verticalVariation
        ).coerceIn(0.65f, 1.55f)
        Matrix.scaleM(model, 0, horizontalScale, verticalScale, horizontalScale)

        val glow = profile.glow.coerceIn(0.35f, 1f)
        val colorShift = ((profile.paletteIndex % 5) - 2) * 0.12f

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key = "forest_layout_$destinationId",
                positions = meshData.positions,
                colors = meshData.colors,
                indices = meshData.indices,
                modelMatrix = model,
                glow = glow,
                colorShift = colorShift
            )
        )
    }

    private fun buildGeometry(
        layout: RealmCompositionLayout.Layout,
        comp: RealmCompositionDirector.Composition,
        destinationId: Int
    ): List<LuminousSceneDriverImpl.MeshPacket> {
        val meshData = RealmCompositionMeshBuilder.buildGeometry(layout)

        if (meshData.positions.isEmpty() || meshData.indices.isEmpty()) {
            return emptyList()
        }

        if (!meshData.positions.all { it.isFinite() } ||
            !meshData.colors.all { it.isFinite() }) {
            return emptyList()
        }

        val vertexCount = meshData.positions.size / 3
        for (index in meshData.indices) {
            if (index < 0 || index >= vertexCount) return emptyList()
        }

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(
            model, 0,
            0f, 0f,
            -30f - destinationId.toFloat() * 44f
        )
        Matrix.rotateM(
            model, 0,
            comp.compositionRotation * 57.29578f,
            0f, 1f, 0f
        )

        val profile = RealmVariationProfile.create(destinationId, 2)
        val horizontalScale = (
            profile.scale * profile.horizontalSpread
        ).coerceIn(0.65f, 1.45f)
        val verticalScale = (
            profile.scale * profile.verticalVariation
        ).coerceIn(0.65f, 1.55f)
        Matrix.scaleM(model, 0, horizontalScale, verticalScale, horizontalScale)

        val glow = profile.glow.coerceIn(0.35f, 1f)
        val colorShift = ((profile.paletteIndex % 5) - 2) * 0.12f

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key = "geometry_layout_$destinationId",
                positions = meshData.positions,
                colors = meshData.colors,
                indices = meshData.indices,
                modelMatrix = model,
                glow = glow,
                colorShift = colorShift
            )
        )
    }

    private fun createPacket(
        key: String,
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray,
        model: FloatArray,
        glow: Float
    ): LuminousSceneDriverImpl.MeshPacket? {
        if (!validMesh(positions, colors, indices)) return null

        return LuminousSceneDriverImpl.MeshPacket(
            key = key,
            positions = positions.copyOf(),
            colors = colors.copyOf(),
            indices = indices.copyOf(),
            modelMatrix = model.copyOf(),
            glow = glow,
            colorShift = 0f
        )
    }

    private fun validMesh(
        positions: FloatArray,
        colors: FloatArray,
        indices: IntArray
    ): Boolean {
        if (positions.isEmpty() || positions.size % 3 != 0) return false
        if (colors.size != positions.size) return false
        if (indices.isEmpty() || indices.size % 3 != 0) return false

        val vertexCount = positions.size / 3

        if (positions.any { !it.isFinite() }) return false
        if (colors.any { !it.isFinite() }) return false

        for (index in indices) {
            if (index < 0 || index >= vertexCount) return false
        }

        return true
    }

    /**
     * Palette colors are ARGB integers. Blend the builder's existing
     * RGB variation with the generated world's primary/accent colors.
     */
    private fun paletteTint(
        source: FloatArray,
        palette: WorldPalette
    ): FloatArray {
        if (source.isEmpty() || source.size % 3 != 0) return FloatArray(0)

        val primary = argbToRgb(palette.primary)
        val accent = argbToRgb(palette.accent)
        val result = FloatArray(source.size)

        for (i in source.indices step 3) {
            val vertex = i / 3
            val useAccent = vertex % 7 == 0
            val tint = if (useAccent) accent else primary

            for (channel in 0..2) {
                val base = source[i + channel].coerceIn(0f, 1f)
                result[i + channel] = (
                    base * 0.58f + tint[channel] * 0.42f
                ).coerceIn(0f, 1f)
            }
        }

        return result
    }

    private fun sculptureColors(
        vertexCount: Int,
        palette: WorldPalette
    ): FloatArray {
        val primary = argbToRgb(palette.primary)
        val secondary = argbToRgb(palette.secondary)
        val accent = argbToRgb(palette.accent)

        val colors = FloatArray(vertexCount * 3)

        for (vertex in 0 until vertexCount) {
            val wave = (0.5f + 0.5f * sin(vertex * 0.071f))
            val alternate = vertex % 11 == 0

            val a = if (alternate) accent else primary
            val b = secondary
            val blend = wave * 0.42f

            val offset = vertex * 3
            colors[offset] = (a[0] * (1f - blend) + b[0] * blend)
                .coerceIn(0f, 1f)
            colors[offset + 1] = (a[1] * (1f - blend) + b[1] * blend)
                .coerceIn(0f, 1f)
            colors[offset + 2] = (a[2] * (1f - blend) + b[2] * blend)
                .coerceIn(0f, 1f)
        }

        return colors
    }

    private fun argbToRgb(color: Int): FloatArray {
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF

        return floatArrayOf(
            r / 255f,
            g / 255f,
            b / 255f
        )
    }

    private fun buildMandelbulb(
        destinationId: Int,
        realm: Int
    ): List<LuminousSceneDriverImpl.MeshPacket> {
        val seed = RealmSeedSequence.seedFor(
            destinationId = destinationId,
            realm = realm
        ).toLong()
        val world = RealmWorldGenerator.generate(
            WorldStructure.MANDELBULB, seed
        )

        val sculpture = world.specialSculpture ?: return emptyList()

        if (sculpture.vertices.isEmpty() ||
            sculpture.vertices.size % 3 != 0
        ) {
            return emptyList()
        }

        val colors = sculptureColors(
            vertexCount = sculpture.vertices.size / 3,
            palette = world.palette
        )

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(
            model, 0,
            0f, 0f,
            -30f - destinationId.toFloat() * 44f
        )

        return listOf(
            LuminousSceneDriverImpl.MeshPacket(
                key = "sculpture_$destinationId",
                positions = sculpture.vertices,
                colors = colors,
                indices = sculpture.indices,
                modelMatrix = model,
                glow = 1.12f
            )
        )
    }
}
