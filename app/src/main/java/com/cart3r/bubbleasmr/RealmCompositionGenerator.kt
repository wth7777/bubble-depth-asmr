package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

data class RealmGeneratedMesh(
    val positions: FloatArray,
    val colors: FloatArray,
    val indices: IntArray
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = indices.size / 3

    fun isValid(): Boolean {
        if (positions.isEmpty() || positions.size % 3 != 0) return false
        if (colors.size != positions.size) return false
        if (indices.isEmpty() || indices.size % 3 != 0) return false
        val count = vertexCount
        return indices.all { it in 0 until count } &&
            positions.all { it.isFinite() } &&
            colors.all { it.isFinite() }
    }
}

private class RealmMeshAccumulator(
    private val maxVertices: Int = 90_000,
    private val maxIndices: Int = 360_000
) {
    private val p = ArrayList<Float>()
    private val c = ArrayList<Float>()
    private val ix = ArrayList<Int>()

    val vertexCount: Int get() = p.size / 3

    fun vertex(
        x: Float, y: Float, z: Float,
        r: Float, g: Float, b: Float
    ): Int {
        if (vertexCount >= maxVertices) return -1
        val index = vertexCount
        p.add(x)
        p.add(y)
        p.add(z)
        c.add(r.coerceIn(0f, 1.8f))
        c.add(g.coerceIn(0f, 1.8f))
        c.add(b.coerceIn(0f, 1.8f))
        return index
    }

    fun triangle(a: Int, b: Int, c: Int) {
        if (ix.size + 3 > maxIndices) return
        if (a < 0 && b < 0 && c < 0) return
        ix.add(a)
        ix.add(b)
        ix.add(c)
    }

    fun quad(a: Int, b: Int, c: Int, d: Int) {
        triangle(a, b, c)
        triangle(a, c, d)
    }

    fun build(): RealmGeneratedMesh {
        return RealmGeneratedMesh(
            positions = p.toFloatArray(),
            colors = c.toFloatArray(),
            indices = ix.toIntArray()
        )
    }
}

private data class RealmRgb(
    val r: Float,
    val g: Float,
    val b: Float
) {
    fun scaled(amount: Float) = RealmRgb(
        (r * amount).coerceIn(0f, 1.8f),
        (g * amount).coerceIn(0f, 1.8f),
        (b * amount).coerceIn(0f, 1.8f)
    )
}

object RealmCompositionGenerator {

    fun landscape(profile: RealmVariationProfile): RealmGeneratedMesh {
        val random = Random(profile.seed xor 0x41A73)
        val mesh = RealmMeshAccumulator(
            maxVertices = 12_000,
            maxIndices = 70_000
        )

        val divisions = 64
        val extent = 25f
        val palette = palette(profile.paletteIndex)
        val rotation = profile.compositionRotation
        val cosR = cos(rotation)
        val sinR = sin(rotation)

        fun height(x: Float, z: Float): Float {
            val broad =
                sin(x * 0.115f + profile.seed * 0.00013f) *
                cos(z * 0.092f) * 2.8f

            val ridgeA = ridge(
                x * 0.105f + profile.seed * 0.00021f,
                z * 0.075f
            ) * 5.5f * profile.verticalVariation

            val ridgeB = ridge(
                x * 0.22f - 1.7f,
                z * 0.16f + 2.1f
            ) * 1.8f

            val valley = expFalloff(
                x - sin(z * 0.075f) * 5f,
                2.8f
            )

            val canyon = expFalloff(
                x + sin(z * 0.045f + 1.2f) * 7f,
                1.25f
            )

            val terraces = when (profile.familyIndex) {
                4 -> {
                    val raw = broad + ridgeA
                    floor(raw * 1.35f) / 1.35f
                }
                else -> 0f
            }

            var h = when (profile.familyIndex) {
                0 -> broad + ridgeA * 0.72f - valley * 3.7f
                1 -> broad * 0.55f + ridgeA * 1.2f + ridgeB
                2 -> broad + ridgeA * 0.55f - canyon * 7.2f
                3 -> broad * 0.45f + ridgeA * 0.35f
                4 -> terraces
                else -> broad * 0.7f + ridgeA * 1.45f + ridgeB * 1.2f
            }

            val fine = (
                sin(x * 0.43f + z * 0.19f) *
                cos(z * 0.38f - x * 0.12f)
            ) * profile.detail * 0.34f

            h += fine + (random.nextFloat() - 0.5f) * 0.045f

            val routeX =
                sin(z * 0.055f + profile.seed * 0.0003f) * 3.2f
            val route = expFalloff(x - routeX, 1.65f)
            h -= route * 0.85f

            return h.coerceIn(-8.5f, 12f)
        }

        val start = mesh.vertexCount

        for (iz in 0..divisions) {
            val z0 =
                -extent + (iz.toFloat() / divisions) * extent * 2f

            for (ix in 0..divisions) {
                val x0 =
                    -extent + (ix.toFloat() / divisions) * extent * 2f

                val x = x0 * cosR - z0 * sinR
                val z = x0 * sinR + z0 * cosR
                val y = height(x, z)

                val elevation = ((y + 5f) / 17f).coerceIn(0f, 1f)
                val variation = 0.84f + elevation * 0.38f

                val channel = expFalloff(
                    x - sin(z * 0.055f) * 3.2f,
                    1.5f
                )

                val color = mixColor(
                    palette.low,
                    palette.high,
                    elevation
                ).scaled(variation * (1f - channel * 0.18f))

                mesh.vertex(
                    x,
                    y + profile.horizonHeight * 0.15f,
                    z,
                    color.r,
                    color.g,
                    color.b
                )
            }
        }

        for (z in 0 until divisions) {
            for (x in 0 until divisions) {
                val a = start + z * (divisions + 1) + x
                val b = a + 1
                val d = a + divisions + 1
                val c = d + 1
                mesh.quad(a, d, c, b)
            }
        }

        return mesh.build()
    }

    fun forest(profile: RealmVariationProfile): RealmGeneratedMesh {
        val random = Random(profile.seed xor 0x72B19)
        val mesh = RealmMeshAccumulator(
            maxVertices = 48_000,
            maxIndices = 180_000
        )
        val colors = palette(profile.paletteIndex)

        val treeCount = (5 + profile.secondaryFormationCount)
            .coerceIn(6, 11)

        for (tree in 0 until treeCount) {
            val angle =
                (tree.toFloat() / treeCount) * (PI.toFloat() * 2f) +
                profile.compositionRotation

            val ring = 5.5f + random.nextFloat() * 8.5f
            val x = cos(angle) * ring
            val z = -8f - sin(angle) * ring * 0.62f

            val height =
                (8.5f + random.nextFloat() * 7.5f) *
                profile.scale * profile.verticalVariation

            val rootSpread = 1.15f + random.nextFloat() * 0.9f
            val trunkRadius = 0.22f + random.nextFloat() * 0.16f

            // Exposed roots spread from each trunk base.
            for (root in 0 until 4) {
                val a = root * (PI.toFloat() / 2f) + angle
                val endX = x + cos(a) * rootSpread
                val endZ = z + sin(a) * rootSpread

                addTube(
                    mesh,
                    x, 0.18f, z,
                    endX, 0.05f, endZ,
                    trunkRadius * 0.52f, 0.035f,
                    colors.branch.scaled(0.72f)
                )
            }

            // Main trunk.
            addTube(
                mesh,
                x, 0f, z,
                x + (random.nextFloat() - 0.5f) * 0.65f,
                height, z,
                trunkRadius, trunkRadius * 0.48f,
                colors.branch
            )

            val firstY = height * 0.48f
            val secondY = height * 0.70f
            val thirdY = height * 0.86f

            // Five primary limbs around the trunk.
            for (side in 0 until 5) {
                val a = angle +
                    side * (PI.toFloat() * 2f / 5f) +
                    random.nextFloat() * 0.28f

                val length =
                    height * (0.28f + random.nextFloat() * 0.10f)

                val endX = x + cos(a) * length
                val endZ = z + sin(a) * length

                addTube(
                    mesh,
                    x, firstY, z,
                    endX, firstY + height * 0.22f, endZ,
                    trunkRadius * 0.48f, 0.075f,
                    colors.branch.scaled(0.9f)
                )

                // Two smaller forks from each main limb.
                for (fork in 0 until 2) {
                    val forkT = 0.48f + fork * 0.25f
                    val forkX = x + (endX - x) * forkT
                    val forkZ = z + (endZ - z) * forkT
                    val forkY = firstY + height * 0.22f * forkT

                    val forkAngle =
                        a + if (fork == 0) 0.72f else -0.72f

                    val forkLength = length * 0.48f

                    addTube(
                        mesh,
                        forkX, forkY, forkZ,
                        forkX + cos(forkAngle) * forkLength,
                        forkY + height * 0.12f,
                        forkZ + sin(forkAngle) * forkLength,
                        trunkRadius * 0.24f, 0.025f,
                        colors.branch.scaled(0.82f)
                    )
                }

                addOrb(
                    mesh,
                    endX, firstY + height * 0.22f, endZ,
                    0.75f + random.nextFloat() * 0.55f,
                    colors.leaf.scaled(0.72f + profile.glow * 0.48f)
                )
            }

            // Upper crown branches.
            for (side in 0 until 4) {
                val a = angle + side * (PI.toFloat() / 2f) + 0.4f
                val len = height * 0.19f
                val endX = x + cos(a) * len
                val endZ = z + sin(a) * len

                addTube(
                    mesh,
                    x, secondY, z,
                    endX, thirdY, endZ,
                    trunkRadius * 0.31f, 0.035f,
                    colors.branch.scaled(0.88f)
                )

                addOrb(
                    mesh,
                    endX, thirdY, endZ,
                    0.62f,
                    colors.leaf.scaled(0.85f + profile.glow * 0.4f)
                )
            }

            addOrb(
                mesh,
                x, height * 0.96f, z,
                0.9f,
                colors.highlight.scaled(0.8f + profile.glow * 0.5f)
            )
        }

        // Luminous paths across the forest floor.
        for (path in 0 until 5) {
            val a = path * (PI.toFloat() * 2f / 5f)
            val x1 = cos(a) * 2.5f
            val z1 = -11f + sin(a) * 2.5f
            val x2 = cos(a + 0.65f) * 10f
            val z2 = -13f + sin(a + 0.65f) * 7f

            addTube(
                mesh,
                x1, 0.12f, z1,
                x2, 0.08f, z2,
                0.12f, 0.025f,
                colors.glow.scaled(0.65f)
            )
        }

        return mesh.build()
    }

    fun geometry(profile: RealmVariationProfile): RealmGeneratedMesh {
        val random = Random(profile.seed xor 0x19D35)
        val mesh = RealmMeshAccumulator(
            maxVertices = 42_000,
            maxIndices = 160_000
        )
        val colors = palette(profile.paletteIndex)

        val baseY = 1.8f
        val radius = 4.2f * profile.scale
        val height = 6.8f * profile.verticalVariation
        val ringSegments = 36

        when (profile.familyIndex) {
            // Nested arches.
            0 -> {
                addArch(
                    mesh, 0f, baseY, -13f,
                    radius, height, colors.primary
                )
                addArch(
                    mesh, -5.3f, baseY - 0.2f, -14f,
                    radius * 0.55f, height * 0.65f,
                    colors.secondary
                )
                addArch(
                    mesh, 5.3f, baseY - 0.2f, -14f,
                    radius * 0.55f, height * 0.65f,
                    colors.secondary
                )
                addRing(
                    mesh, 0f, baseY + height * 0.46f, -13f,
                    radius * 0.68f, ringSegments, colors.glow
                )
            }

            // Orbital sanctuary.
            1 -> {
                for (ring in 0 until 4) {
                    val r = radius * (0.65f + ring * 0.28f)

                    addEllipticalRing(
                        mesh,
                        0f, baseY + height * 0.45f, -13f,
                        r, r * (0.62f + ring * 0.08f),
                        ring * 0.42f,
                        colors.secondary.scaled(0.75f + ring * 0.12f)
                    )
                }

                addOrb(
                    mesh,
                    0f, baseY + height * 0.45f, -13f,
                    1.15f,
                    colors.highlight.scaled(1.15f)
                )

                addPillar(
                    mesh, 0f, baseY, -13f,
                    0.28f, height * 0.42f,
                    colors.primary
                )
            }

            // Crystal lattice.
            2 -> {
                val half = radius * 0.72f
                val y0 = baseY
                val y1 = baseY + height
                val z = -13f

                val corners = arrayOf(
                    floatArrayOf(-half, y0, -half),
                    floatArrayOf(half, y0, -half),
                    floatArrayOf(half, y0, half),
                    floatArrayOf(-half, y0, half),
                    floatArrayOf(-half, y1, -half),
                    floatArrayOf(half, y1, -half),
                    floatArrayOf(half, y1, half),
                    floatArrayOf(-half, y1, half)
                )

                val edges = arrayOf(
                    intArrayOf(0,1), intArrayOf(1,2),
                    intArrayOf(2,3), intArrayOf(3,0),
                    intArrayOf(4,5), intArrayOf(5,6),
                    intArrayOf(6,7), intArrayOf(7,4),
                    intArrayOf(0,4), intArrayOf(1,5),
                    intArrayOf(2,6), intArrayOf(3,7),
                    intArrayOf(0,5), intArrayOf(1,6),
                    intArrayOf(2,7), intArrayOf(3,4)
                )

                for (edge in edges) {
                    val a = corners[edge[0]]
                    val b = corners[edge[1]]

                    addTube(
                        mesh,
                        a[0], a[1], a[2] + z,
                        b[0], b[1], b[2] + z,
                        0.105f, 0.105f,
                        colors.primary
                    )
                }

                addOrb(
                    mesh, 0f, baseY + height * 0.5f, z,
                    0.72f, colors.glow
                )
            }

            // Fractal temple.
            3 -> {
                addPlatform(
                    mesh, 0f, baseY, -13f,
                    radius * 1.45f, 0.42f,
                    colors.secondary
                )
                addPlatform(
                    mesh, 0f, baseY + 0.48f, -13f,
                    radius * 1.08f, 0.34f,
                    colors.primary
                )

                for (i in 0 until 8) {
                    val a = i * (PI.toFloat() / 4f)
                    val x = cos(a) * radius
                    val z = -13f + sin(a) * radius

                    addPillar(
                        mesh,
                        x, baseY + 0.7f, z,
                        0.22f, height * 0.66f,
                        colors.primary.scaled(
                            0.82f + (i % 2) * 0.18f
                        )
                    )
                }

                addRing(
                    mesh,
                    0f, baseY + height * 0.72f, -13f,
                    radius * 1.08f, ringSegments,
                    colors.glow
                )
            }

            // Interlocking rings.
            4 -> {
                addEllipticalRing(
                    mesh, 0f, baseY + height * 0.48f, -13f,
                    radius, radius, 0f, colors.primary
                )
                addEllipticalRing(
                    mesh, 0f, baseY + height * 0.48f, -13f,
                    radius, radius, PI.toFloat() / 2f,
                    colors.secondary
                )
                addVerticalRing(
                    mesh, 0f, baseY + height * 0.48f, -13f,
                    radius, colors.glow
                )
                addOrb(
                    mesh, 0f, baseY + height * 0.48f, -13f,
                    0.55f, colors.highlight
                )
            }

            // Floating monoliths.
            else -> {
                val count = 7

                for (i in 0 until count) {
                    val a = i * (PI.toFloat() * 2f / count)
                    val r = radius * (0.72f + random.nextFloat() * 0.34f)
                    val x = cos(a) * r
                    val z = -13f + sin(a) * r
                    val h = height * (0.48f + random.nextFloat() * 0.52f)

                    addPillar(
                        mesh,
                        x, baseY + random.nextFloat() * 1.5f, z,
                        0.32f + random.nextFloat() * 0.22f,
                        h,
                        if (i % 2 == 0) colors.primary
                        else colors.secondary
                    )

                    addOrb(
                        mesh, x, baseY + h + 0.2f, z,
                        0.32f, colors.glow
                    )
                }

                addRing(
                    mesh, 0f, baseY + 0.25f, -13f,
                    radius * 0.62f, ringSegments,
                    colors.secondary
                )
            }
        }

        return mesh.build()
    }

    private data class Palette(
        val low: RealmRgb,
        val high: RealmRgb,
        val branch: RealmRgb,
        val leaf: RealmRgb,
        val primary: RealmRgb,
        val secondary: RealmRgb,
        val glow: RealmRgb,
        val highlight: RealmRgb
    )

    private fun palette(index: Int): Palette {
        val palettes = arrayOf(
            Palette(
                RealmRgb(0.025f,0.075f,0.16f),
                RealmRgb(0.08f,0.52f,0.62f),
                RealmRgb(0.10f,0.30f,0.36f),
                RealmRgb(0.08f,0.55f,0.48f),
                RealmRgb(0.12f,0.62f,0.72f),
                RealmRgb(0.32f,0.25f,0.72f),
                RealmRgb(0.16f,0.72f,0.82f),
                RealmRgb(0.56f,0.76f,0.88f)
            ),
            Palette(
                RealmRgb(0.045f,0.035f,0.13f),
                RealmRgb(0.34f,0.20f,0.62f),
                RealmRgb(0.20f,0.13f,0.38f),
                RealmRgb(0.12f,0.43f,0.48f),
                RealmRgb(0.45f,0.25f,0.78f),
                RealmRgb(0.12f,0.62f,0.68f),
                RealmRgb(0.56f,0.36f,0.86f),
                RealmRgb(0.80f,0.66f,0.92f)
            ),
            Palette(
                RealmRgb(0.025f,0.09f,0.12f),
                RealmRgb(0.22f,0.46f,0.38f),
                RealmRgb(0.13f,0.27f,0.23f),
                RealmRgb(0.25f,0.62f,0.40f),
                RealmRgb(0.20f,0.60f,0.52f),
                RealmRgb(0.52f,0.43f,0.20f),
                RealmRgb(0.30f,0.78f,0.56f),
                RealmRgb(0.76f,0.84f,0.61f)
            ),
            Palette(
                RealmRgb(0.055f,0.045f,0.15f),
                RealmRgb(0.38f,0.30f,0.68f),
                RealmRgb(0.20f,0.17f,0.40f),
                RealmRgb(0.38f,0.34f,0.70f),
                RealmRgb(0.45f,0.34f,0.82f),
                RealmRgb(0.16f,0.57f,0.72f),
                RealmRgb(0.62f,0.48f,0.94f),
                RealmRgb(0.86f,0.78f,0.98f)
            ),
            Palette(
                RealmRgb(0.035f,0.075f,0.15f),
                RealmRgb(0.36f,0.42f,0.56f),
                RealmRgb(0.18f,0.24f,0.34f),
                RealmRgb(0.20f,0.48f,0.56f),
                RealmRgb(0.32f,0.53f,0.70f),
                RealmRgb(0.56f,0.42f,0.28f),
                RealmRgb(0.48f,0.70f,0.82f),
                RealmRgb(0.86f,0.82f,0.70f)
            ),
            Palette(
                RealmRgb(0.04f,0.055f,0.16f),
                RealmRgb(0.28f,0.36f,0.68f),
                RealmRgb(0.17f,0.19f,0.39f),
                RealmRgb(0.20f,0.45f,0.66f),
                RealmRgb(0.36f,0.48f,0.86f),
                RealmRgb(0.18f,0.70f,0.72f),
                RealmRgb(0.46f,0.64f,0.98f),
                RealmRgb(0.78f,0.88f,1.0f)
            ),
            Palette(
                RealmRgb(0.055f,0.045f,0.12f),
                RealmRgb(0.48f,0.27f,0.50f),
                RealmRgb(0.28f,0.16f,0.32f),
                RealmRgb(0.54f,0.25f,0.48f),
                RealmRgb(0.66f,0.32f,0.62f),
                RealmRgb(0.18f,0.60f,0.62f),
                RealmRgb(0.76f,0.42f,0.72f),
                RealmRgb(0.92f,0.72f,0.84f)
            ),
            Palette(
                RealmRgb(0.035f,0.08f,0.13f),
                RealmRgb(0.34f,0.46f,0.54f),
                RealmRgb(0.16f,0.27f,0.32f),
                RealmRgb(0.18f,0.52f,0.54f),
                RealmRgb(0.25f,0.58f,0.66f),
                RealmRgb(0.54f,0.45f,0.30f),
                RealmRgb(0.38f,0.76f,0.78f),
                RealmRgb(0.88f,0.82f,0.66f)
            )
        )

        return palettes[index.mod(palettes.size)]
    }

    private fun mixColor(
        a: RealmRgb,
        b: RealmRgb,
        t: Float
    ) = RealmRgb(
        a.r + (b.r - a.r) * t,
        a.g + (b.g - a.g) * t,
        a.b + (b.b - a.b) * t
    )

    private fun ridge(x: Float, z: Float): Float {
        val v =
            sin(x * 2.1f + cos(z * 1.7f)) *
            cos(z * 1.8f - sin(x * 1.3f))
        return 1f - abs(v)
    }

    private fun expFalloff(
        distance: Float,
        width: Float
    ): Float {
        val q = distance / max(0.001f, width)
        return kotlin.math.exp(-(q * q))
    }

    private fun floor(v: Float): Float =
        kotlin.math.floor(v.toDouble()).toFloat()

    private fun addTube(
        mesh: RealmMeshAccumulator,
        ax: Float, ay: Float, az: Float,
        bx: Float, by: Float, bz: Float,
        radiusA: Float, radiusB: Float,
        color: RealmRgb,
        sides: Int = 6
    ) {
        val dx = bx - ax
        val dy = by - ay
        val dz = bz - az
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        if (length < 0.0001f) return

        var ux = -dy
        var uy = dx
        var uz = 0f
        var uLength = sqrt(ux * ux + uy * uy + uz * uz)

        if (uLength < 0.0001f) {
            ux = 1f
            uy = 0f
            uz = 0f
            uLength = 1f
        }

        ux /= uLength
        uy /= uLength
        uz /= uLength

        var vx = dy * uz - dz * uy
        var vy = dz * ux - dx * uz
        var vz = dx * uy - dy * ux

        val vLength = sqrt(vx * vx + vy * vy + vz * vz)
        if (vLength < 0.0001f) return

        vx /= vLength
        vy /= vLength
        vz /= vLength

        val base = mesh.vertexCount

        for (ring in 0..1) {
            val cx = if (ring == 0) ax else bx
            val cy = if (ring == 0) ay else by
            val cz = if (ring == 0) az else bz
            val radius = if (ring == 0) radiusA else radiusB

            for (side in 0 until sides) {
                val a = side * (PI.toFloat() * 2f / sides)
                val ca = cos(a)
                val sa = sin(a)

                val x = cx + (ux * ca + vx * sa) * radius
                val y = cy + (uy * ca + vy * sa) * radius
                val z = cz + (uz * ca + vz * sa) * radius

                mesh.vertex(
                    x, y, z,
                    color.r, color.g, color.b
                )
            }
        }

        for (side in 0 until sides) {
            val next = (side + 1) % sides
            mesh.quad(
                base + side,
                base + next,
                base + sides + next,
                base + sides + side
            )
        }
    }

    private fun addOrb(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float,
        color: RealmRgb
    ) {
        val base = mesh.vertexCount

        val points = arrayOf(
            floatArrayOf(0f, radius, 0f),
            floatArrayOf(radius, 0f, 0f),
            floatArrayOf(0f, 0f, radius),
            floatArrayOf(-radius, 0f, 0f),
            floatArrayOf(0f, 0f, -radius),
            floatArrayOf(0f, -radius, 0f)
        )

        for (p in points) {
            mesh.vertex(
                x + p[0],
                y + p[1],
                z + p[2],
                color.r, color.g, color.b
            )
        }

        val faces = arrayOf(
            intArrayOf(0,1,2),
            intArrayOf(0,2,3),
            intArrayOf(0,3,4),
            intArrayOf(0,4,1),
            intArrayOf(5,2,1),
            intArrayOf(5,3,2),
            intArrayOf(5,4,3),
            intArrayOf(5,1,4)
        )

        for (f in faces) {
            mesh.triangle(
                base + f[0],
                base + f[1],
                base + f[2]
            )
        }
    }

    private fun addPillar(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float, height: Float,
        color: RealmRgb
    ) {
        addTube(
            mesh,
            x, y, z,
            x * 0.94f, y + height, z * 0.94f,
            radius, radius * 0.72f,
            color,
            sides = 8
        )
    }

    private fun addPlatform(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float, height: Float,
        color: RealmRgb
    ) {
        val segments = 32
        val base = mesh.vertexCount
        for (ring in 0..1) {
            val r = if (ring == 0) radius else radius * 0.94f
            val yy = if (ring == 0) y else y + height

            for (i in 0 until segments) {
                val a = i * (PI.toFloat() * 2f / segments)

                mesh.vertex(
                    x + cos(a) * r,
                    yy,
                    z + sin(a) * r,
                    color.r, color.g, color.b
                )
            }
        }

        for (i in 0 until segments) {
            val n = (i + 1) % segments
            mesh.quad(
                base + i,
                base + n,
                base + segments + n,
                base + segments + i
            )
        }
    }

    private fun addRing(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float,
        segments: Int,
        color: RealmRgb
    ) {
        addEllipticalRing(
            mesh,
            x, y, z,
            radius, radius,
            0f, color,
            segments
        )
    }

    private fun addEllipticalRing(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radiusX: Float, radiusZ: Float,
        tilt: Float,
        color: RealmRgb,
        segments: Int = 36
    ) {
        val tubeRadius = 0.095f

        var previousX = x + radiusX
        var previousY = y
        var previousZ = z

        for (i in 1..segments) {
            val a = i * (PI.toFloat() * 2f / segments)

            val nextX = x + cos(a) * radiusX
            val nextY = y + sin(a) * radiusX * sin(tilt)
            val nextZ = z + sin(a) * radiusZ

            addTube(
                mesh,
                previousX, previousY, previousZ,
                nextX, nextY, nextZ,
                tubeRadius, tubeRadius,
                color,
                sides = 5
            )

            previousX = nextX
            previousY = nextY
            previousZ = nextZ
        }
    }

    private fun addVerticalRing(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float,
        color: RealmRgb
    ) {
        val segments = 36
        var previousY = y + radius
        var previousZ = z

        for (i in 1..segments) {
            val a = i * (PI.toFloat() * 2f / segments)
            val nextY = y + cos(a) * radius
            val nextZ = z + sin(a) * radius

            addTube(
                mesh,
                x, previousY, previousZ,
                x, nextY, nextZ,
                0.09f, 0.09f,
                color,
                sides = 5
            )

            previousY = nextY
            previousZ = nextZ
        }
    }

    private fun addArch(
        mesh: RealmMeshAccumulator,
        x: Float, y: Float, z: Float,
        radius: Float, height: Float,
        color: RealmRgb
    ) {
        val segments = 28
        var lastX = x - radius
        var lastY = y

        for (i in 1..segments) {
            val a = PI.toFloat() - i * (PI.toFloat() / segments)
            val nextX = x + cos(a) * radius
            val nextY = y + sin(a) * height

            addTube(
                mesh,
                lastX, lastY, z,
                nextX, nextY, z,
                0.17f, 0.17f,
                color,
                sides = 6
            )

            lastX = nextX
            lastY = nextY
        }

        addPillar(
            mesh, x - radius, y - 0.1f, z,
            0.17f, 0.5f, color
        )
        addPillar(
            mesh, x + radius, y - 0.1f, z,
            0.17f, 0.5f, color
        )
    }
}
