package com.cart3r.bubbleasmr

import android.opengl.Matrix
import kotlin.math.abs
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
        realm: Int
    ): List<LuminousSceneDriverImpl.MeshPacket> {
        val structure = when (realm) {
            0 -> WorldStructure.LANDSCAPE
            1 -> WorldStructure.FOREST
            2 -> WorldStructure.GEOMETRY
            3 -> WorldStructure.MANDELBULB
            else -> WorldStructure.LANDSCAPE
        }

        val seed = deterministicSeed(destinationId, realm)
        val world = RealmWorldGenerator.generate(structure, seed)

        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)

        // Match the destination center used by LuminousSceneDriverImpl.updateCamera().
        Matrix.translateM(
            model, 0,
            0f, 0f,
            -30f - destinationId * 44f
        )

        val packet = when (structure) {
            WorldStructure.LANDSCAPE -> {
                val terrain = world.terrain ?: return emptyList()
                createPacket(
                    key = "landscape_$destinationId",
                    positions = terrain.positions,
                    colors = terrain.colors,
                    indices = terrain.indices,
                    model = model,
                    glow = 0.9f
                )
            }

            WorldStructure.FOREST -> {
                val mesh = RealmStructureBuilder.buildForest(
                    branches = world.branches,
                    growth = 1f,
                    light = 0.58f
                )
                createPacket(
                    key = "forest_$destinationId",
                    positions = mesh.positions,
                    colors = paletteTint(mesh.colors, world.palette),
                    indices = mesh.indices,
                    model = model,
                    glow = 1.05f
                )
            }

            WorldStructure.GEOMETRY -> {
                val mesh = RealmStructureBuilder.buildGeometry(
                    objects = world.geometry,
                    unfold = 0.35f,
                    glow = 0.62f,
                    time = destinationId * 1.7f
                )
                createPacket(
                    key = "geometry_$destinationId",
                    positions = mesh.positions,
                    colors = paletteTint(mesh.colors, world.palette),
                    indices = mesh.indices,
                    model = model,
                    glow = 0.95f
                )
            }

            WorldStructure.MANDELBULB -> {
                val sculpture = world.specialSculpture ?: return emptyList()

                // SculptureMesh.vertices must be XYZ triples.
                // Verified against RealmWorldGenerator.generateSculpture():
                // vertices[p], vertices[p+1], vertices[p+2] = x, y, z
                if (sculpture.vertices.isEmpty() ||
                    sculpture.vertices.size % 3 != 0
                ) {
                    return emptyList()
                }

                val colors = sculptureColors(
                    vertexCount = sculpture.vertices.size / 3,
                    palette = world.palette
                )

                createPacket(
                    key = "sculpture_$destinationId",
                    positions = sculpture.vertices,
                    colors = colors,
                    indices = sculpture.indices,
                    model = model,
                    glow = 1.12f
                )
            }
        }

        return if (packet == null) emptyList() else listOf(packet)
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

    private fun deterministicSeed(
        destinationId: Int,
        realm: Int
    ): Long {
        var value = destinationId.toLong() xor
            (realm.toLong() shl 32)
        value = value xor (value ushr 30)
        value *= -4658895280553007687L
        value = value xor (value ushr 27)
        value *= -7723592293110705685L
        value = value xor (value ushr 31)

        return value
    }
}
