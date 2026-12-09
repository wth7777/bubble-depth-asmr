package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

enum class WorldStructure {
    LANDSCAPE,
    FOREST,
    GEOMETRY,
    MANDELBULB
}

data class WorldPalette(
    val deep: Int,
    val shadow: Int,
    val primary: Int,
    val secondary: Int,
    val highlight: Int,
    val accent: Int
)

data class TerrainMesh(
    val positions: FloatArray,
    val colors: FloatArray,
    val indices: IntArray,
    val width: Int,
    val depth: Int
)

data class BranchSegment(
    val start: Vec3,
    val end: Vec3,
    val thickness: Float,
    val depth: Int,
    val glow: Float
)

data class GeometryInstance(
    val kind: Int,
    val position: Vec3,
    val scale: Float,
    val rotation: Vec3,
    val glow: Float
)

data class SculptureMesh(
    val vertices: FloatArray,
    val indices: IntArray
)

data class RealmWorld(
    val seed: Long,
    val structure: WorldStructure,
    val palette: WorldPalette,
    val terrain: TerrainMesh?,
    val branches: List<BranchSegment>,
    val geometry: List<GeometryInstance>,
    val specialSculpture: SculptureMesh?
)

object RealmWorldGenerator {

    private const val TERRAIN_SIZE = 49
    private const val TERRAIN_EXTENT = 24f
    private const val MAX_BRANCHES = 220
    private const val MAX_GEOMETRY = 42

    fun generate(
        structure: WorldStructure,
        seed: Long
    ): RealmWorld {
        val random = Random(seed)
        val palette = paletteFor(structure, random)

        return when (structure) {
            WorldStructure.LANDSCAPE -> RealmWorld(
                seed, structure, palette,
                generateTerrain(seed),
                emptyList(), emptyList(), null
            )

            WorldStructure.FOREST -> RealmWorld(
                seed, structure, palette,
                null,
                generateForest(random),
                emptyList(), null
            )

            WorldStructure.GEOMETRY -> RealmWorld(
                seed, structure, palette,
                null,
                emptyList(),
                generateGeometry(random),
                null
            )

            WorldStructure.MANDELBULB -> RealmWorld(
                seed, structure, palette,
                null,
                emptyList(),
                emptyList(),
                generateSculpture()
            )
        }
    }

    private fun paletteFor(
        structure: WorldStructure,
        random: Random
    ): WorldPalette {
        val variations = arrayOf(
            intArrayOf(0x173C52, 0x277C83, 0x69C9B8),
            intArrayOf(0x29234F, 0x62549C, 0xB18BD9),
            intArrayOf(0x183D45, 0x438C83, 0xA4C9A1),
            intArrayOf(0x46344D, 0xA16D87, 0xD8B28C)
        )

        val choice = variations[random.nextInt(variations.size)]

        return when (structure) {
            WorldStructure.LANDSCAPE -> WorldPalette(
                0x071522, 0x102B3D,
                choice[0], choice[1], choice[2], 0xD6C69A
            )

            WorldStructure.FOREST -> WorldPalette(
                0x071A1A, 0x102D2A,
                0x225A4B, choice[1], 0x8DD5A8, 0xC1DFA0
            )

            WorldStructure.GEOMETRY -> WorldPalette(
                0x100F27, 0x211D43,
                0x514A91, choice[1], 0xA69AE8, 0xD6C49C
            )

            WorldStructure.MANDELBULB -> WorldPalette(
                0x090D20, 0x211C3C,
                0x57458A, 0x9874C5, 0xE2B9D6, 0xE5D09B
            )
        }
    }

    // ---------------------------------------------------------
    // LANDSCAPE
    // ---------------------------------------------------------

    private fun generateTerrain(seed: Long): TerrainMesh {
        val random = Random(seed)
        val size = TERRAIN_SIZE
        val vertexCount = size * size
        val positions = FloatArray(vertexCount * 3)
        val colors = FloatArray(vertexCount * 3)
        val indices = IntArray((size - 1) * (size - 1) * 6)

        val riverOffset = random.nextFloat() * 12f
        val ridgeOffset = random.nextFloat() * 20f

        var vertex = 0

        for (z in 0 until size) {
            for (x in 0 until size) {
                val worldX =
                    (x.toFloat() / (size - 1) - 0.5f) *
                        TERRAIN_EXTENT * 2f

                val worldZ =
                    (z.toFloat() / (size - 1) - 0.5f) *
                        TERRAIN_EXTENT * 2f

                val height = terrainHeight(
                    worldX, worldZ, riverOffset, ridgeOffset
                )

                val p = vertex * 3
                positions[p] = worldX
                positions[p + 1] = height
                positions[p + 2] = worldZ

                val elevation = ((height + 3f) / 9f)
                    .coerceIn(0f, 1f)

                val riverDistance = abs(
                    worldX -
                        sin(worldZ * 0.09f + riverOffset) * 5.2f
                )

                val riverGlow =
                    (1f - riverDistance / 2.7f)
                        .coerceIn(0f, 1f)

                val variation =
                    (sin(worldX * 0.12f + worldZ * 0.07f) + 1f) *
                        0.035f

                colors[p] =
                    (0.10f + elevation * 0.20f +
                        riverGlow * 0.08f + variation)
                        .coerceIn(0f, 1f)

                colors[p + 1] =
                    (0.18f + elevation * 0.36f +
                        riverGlow * 0.28f)
                        .coerceIn(0f, 1f)

                colors[p + 2] =
                    (0.23f + elevation * 0.35f +
                        riverGlow * 0.38f)
                        .coerceIn(0f, 1f)

                vertex++
            }
        }

        var index = 0

        for (z in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val a = z * size + x
                val b = a + 1
                val c = a + size
                val d = c + 1

                indices[index++] = a
                indices[index++] = c
                indices[index++] = b

                indices[index++] = b
                indices[index++] = c
                indices[index++] = d
            }
        }

        return TerrainMesh(
            positions, colors, indices, size, size
        )
    }

    private fun terrainHeight(
        x: Float,
        z: Float,
        riverOffset: Float,
        ridgeOffset: Float
    ): Float {
        val broad =
            sin(x * 0.105f + ridgeOffset) *
                cos(z * 0.075f) * 3.2f

        val secondary =
            sin(x * 0.22f + z * 0.12f) * 0.85f +
                cos(z * 0.19f - x * 0.08f) * 0.65f

        val ridgeWave =
            abs(sin(x * 0.14f + z * 0.045f))

        val ridges = (1f - ridgeWave) * 1.8f

        val riverCenter =
            sin(z * 0.09f + riverOffset) * 5.2f

        val riverDistance = abs(x - riverCenter)

        val riverCut =
            1.8f * (1f - (riverDistance / 4.5f)
                .coerceIn(0f, 1f))

        return broad + secondary + ridges - riverCut
    }

    // ---------------------------------------------------------
    // FRACTAL FOREST
    // ---------------------------------------------------------

    private data class BranchTask(
        val start: Vec3,
        val direction: Vec3,
        val length: Float,
        val thickness: Float,
        val depth: Int,
        val seed: Float
    )

    private fun generateForest(
        random: Random
    ): List<BranchSegment> {
        val result = ArrayList<BranchSegment>(MAX_BRANCHES)
        val stack = ArrayList<BranchTask>()

        for (tree in 0 until 13) {
            val x = (random.nextFloat() - 0.5f) * 25f
            val z = (random.nextFloat() - 0.5f) * 27f

            val height = 5.5f + random.nextFloat() * 4.5f
            stack.add(
                BranchTask(
                    Vec3(x, 0f, z),
                    Vec3(
                        (random.nextFloat() - 0.5f) * 0.12f,
                        1f,
                        (random.nextFloat() - 0.5f) * 0.12f
                    ),
                    height,
                    0.24f + random.nextFloat() * 0.12f,
                    0,
                    random.nextFloat() * 100f
                )
            )
        }

        while (stack.isNotEmpty() && result.size < MAX_BRANCHES) {
            val task = stack.removeAt(stack.lastIndex)

            val end = Vec3(
                task.start.x + task.direction.x * task.length,
                task.start.y + task.direction.y * task.length,
                task.start.z + task.direction.z * task.length
            )

            val glow = (
                0.25f + task.depth * 0.13f +
                    sin(task.seed) * 0.08f
                ).coerceIn(0.15f, 0.85f)

            result.add(
                BranchSegment(
                    task.start,
                    end,
                    task.thickness,
                    task.depth,
                    glow
                )
            )

            if (task.depth >= 4) continue

            val childCount =
                if (task.depth < 2) 3 else 2

            for (child in 0 until childCount) {
                if (stack.size + result.size >= MAX_BRANCHES) {
                    break
                }

                val side =
                    if (child % 2 == 0) -1f else 1f

                val variation =
                    (random.nextFloat() - 0.5f) * 0.34f

                val angle =
                    side * (0.38f + task.depth * 0.11f) +
                        variation

                val vertical =
                    (0.72f + random.nextFloat() * 0.38f)
                        .coerceIn(0.65f, 1.05f)

                val direction = Vec3(
                    task.direction.x +
                        sin(angle) * (1f - vertical),

                    vertical,

                    task.direction.z +
                        cos(angle) * (1f - vertical)
                )

                stack.add(
                    BranchTask(
                        end,
                        direction,
                        task.length *
                            (0.62f + random.nextFloat() * 0.12f),
                        task.thickness * 0.68f,
                        task.depth + 1,
                        task.seed + child * 1.73f
                    )
                )
            }
        }

        return result
    }

    // ---------------------------------------------------------
    // LIVING GEOMETRY
    // ---------------------------------------------------------

    private fun generateGeometry(
        random: Random
    ): List<GeometryInstance> {
        val result = ArrayList<GeometryInstance>(MAX_GEOMETRY)

        for (i in 0 until MAX_GEOMETRY) {
            val angle = i * (PI.toFloat() * 2f / MAX_GEOMETRY)

            val ring = when (i % 3) {
                0 -> 4.5f
                1 -> 8f
                else -> 12f
            }

            val y = (random.nextFloat() - 0.5f) * 7f

            result.add(
                GeometryInstance(
                    kind = i % 5,
                    position = Vec3(
                        cos(angle) * ring,
                        y,
                        sin(angle) * ring - 8f
                    ),
                    scale = 0.65f + random.nextFloat() * 1.25f,
                    rotation = Vec3(
                        random.nextFloat() * 6.28f,
                        angle,
                        random.nextFloat() * 6.28f
                    ),
                    glow = 0.35f + random.nextFloat() * 0.6f
                )
            )
        }

        return result
    }

    // ---------------------------------------------------------
    // RARE MANDELBULB SCULPTURE
    // A bounded polygon mesh, not a screen-filling raymarch.
    // ---------------------------------------------------------

    private fun generateSculpture(): SculptureMesh {
        val latitudeSteps = 20
        val longitudeSteps = 32

        val vertices = FloatArray(
            (latitudeSteps + 1) *
                (longitudeSteps + 1) * 3
        )

        val indices = IntArray(
            latitudeSteps * longitudeSteps * 6
        )

        var vertex = 0

        for (lat in 0..latitudeSteps) {
            val theta = PI.toFloat() * lat / latitudeSteps

            for (lon in 0..longitudeSteps) {
                val phi =
                    2f * PI.toFloat() * lon / longitudeSteps

                val bulbPower = 0.34f +
                    0.13f * sin(theta * 5f) *
                    cos(phi * 4f)

                val radius = 2.6f *
                    (1f + bulbPower *
                        sin(theta * 7f + phi * 3f))

                val p = vertex * 3

                vertices[p] =
                    radius * sin(theta) * cos(phi)

                vertices[p + 1] =
                    radius * cos(theta)

                vertices[p + 2] =
                    radius * sin(theta) * sin(phi)

                vertex++
            }
        }

        var index = 0
        val row = longitudeSteps + 1

        for (lat in 0 until latitudeSteps) {
            for (lon in 0 until longitudeSteps) {
                val a = lat * row + lon
                val b = a + row
                val c = a + 1
                val d = b + 1

                indices[index++] = a
                indices[index++] = b
                indices[index++] = c

                indices[index++] = c
                indices[index++] = b
                indices[index++] = d
            }
        }

        return SculptureMesh(vertices, indices)
    }
}
