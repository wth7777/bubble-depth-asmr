package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts RealmCompositionLayout placements into bounded triangle meshes.
 *
 * CPU-only. The existing Luminous mesh renderer remains responsible for
 * uploading and drawing the resulting RealmMeshData.
 */
class RealmCompositionMeshBuilder {

    private class MeshAccumulator {
        val positions = ArrayList<Float>(12000)
        val colors = ArrayList<Float>(12000)
        val indices = ArrayList<Int>(18000)

        fun vertex(
            x: Float,
            y: Float,
            z: Float,
            r: Float,
            g: Float,
            b: Float
        ): Int {
            val index = positions.size / 3
            positions.add(x)
            positions.add(y)
            positions.add(z)
            colors.add(r.coerceIn(0f, 1f))
            colors.add(g.coerceIn(0f, 1f))
            colors.add(b.coerceIn(0f, 1f))
            return index
        }

        fun triangle(a: Int, b: Int, c: Int) {
            indices.add(a)
            indices.add(b)
            indices.add(c)
        }

        fun finish(): RealmMeshData {
            return RealmMeshData(
                positions = positions.toFloatArray(),
                colors = colors.toFloatArray(),
                indices = indices.toIntArray()
            )
        }
    }

    companion object {
        private const val SIDES = 7
        private const val MAX_TREES = 12
        private const val MAX_FORMATIONS = 9
        private const val TWO_PI = (PI * 2.0).toFloat()
    }

    /**
     * Build complete trees with connected trunks and branches.
     * Canopy clusters are attached around the upper branch structure.
     */
    fun buildForest(
        layout: RealmCompositionLayout.Layout
    ): RealmMeshData {
        val mesh = MeshAccumulator()

        val trees = layout.trees.take(MAX_TREES)

        for ((treeIndex, tree) in trees.withIndex()) {
            val seed = layout.seed xor (treeIndex + 1) * 0x45D9F3B

            val root = Point3(
                tree.rootX,
                0f,
                tree.rootZ
            )

            val trunkTop = Point3(
                tree.rootX + tree.trunkLeanX,
                tree.trunkHeight,
                tree.rootZ + tree.trunkLeanZ
            )

            val focal = tree.focalWeight.coerceIn(0.2f, 1f)

            // Main trunk is continuous from its root to its crown.
            addTube(
                mesh,
                root,
                trunkTop,
                0.34f * focal + 0.12f,
                0.15f, 0.55f, 0.48f
            )

            // Exposed roots grow outward from the trunk base.
            val rootDirections = 4
            for (i in 0 until rootDirections) {
                val angle = TWO_PI * i / rootDirections
                val end = Point3(
                    root.x + cos(angle) * tree.rootSpread,
                    -0.12f,
                    root.z + sin(angle) * tree.rootSpread
                )

                addTube(
                    mesh, root, end,
                    0.14f, 0.12f, 0.42f, 0.38f
                )
            }

            // Three primary branches connect directly to the upper trunk.
            val branchCount = 3
            val branchEnds = ArrayList<Point3>(branchCount)

            for (i in 0 until branchCount) {
                val direction = TWO_PI * i / branchCount +
                    signed(seed xor (i * 7919)) * 0.24f

                val heightFactor = 0.48f + i * 0.13f
                val start = interpolate(
                    root, trunkTop, heightFactor
                )

                val length = tree.branchSpread *
                    (1.5f + random01(seed xor (i * 104729)))

                val end = Point3(
                    start.x + cos(direction) * length +
                        tree.trunkLeanX * 0.35f,
                    start.y + tree.trunkHeight *
                        (0.10f + random01(seed xor (i * 3571)) * 0.12f),
                    start.z + sin(direction) * length
                )

                addTube(
                    mesh,
                    start,
                    end,
                    0.13f,
                    0.12f, 0.48f, 0.43f
                )

                branchEnds.add(end)

                // Secondary twigs grow from the primary branch itself.
                val twigDirection = direction + 0.85f
                val twigEnd = Point3(
                    start.x + cos(twigDirection) * length * 0.82f,
                    end.y + tree.trunkHeight * 0.13f,
                    start.z + sin(twigDirection) * length * 0.82f
                )

                addTube(
                    mesh,
                    interpolate(start, end, 0.55f),
                    twigEnd,
                    0.065f,
                    0.18f, 0.57f, 0.48f
                )
            }

            // Canopies sit at the branch tips, not as disconnected objects.
            for ((branchIndex, branchEnd) in branchEnds.withIndex()) {
                val radius = tree.canopyRadius *
                    (0.55f + random01(seed xor (branchIndex * 1237)) * 0.35f)

                addCanopy(
                    mesh,
                    branchEnd,
                    radius,
                    0.17f, 0.66f, 0.57f
                )
            }

            // A smaller crown fills the junction above the main trunk.
            addCanopy(
                mesh,
                Point3(
                    trunkTop.x,
                    trunkTop.y + 0.45f,
                    trunkTop.z
                ),
                tree.canopyRadius * 0.68f,
                0.20f, 0.72f, 0.61f
            )
        }

        return mesh.finish()
    }

    /**
     * Build a dominant central geometric structure with orbital supports.
     */
    fun buildGeometry(
        layout: RealmCompositionLayout.Layout
    ): RealmMeshData {
        val mesh = MeshAccumulator()
        val formations = layout.formations.take(MAX_FORMATIONS)

        if (formations.isEmpty()) {
            return mesh.finish()
        }

        val focal = formations.first()

        // Main structure: a tall, faceted crystal-like form.
        addCrystal(
            mesh,
            Point3(focal.x, focal.y, focal.z),
            3.1f * focal.scale,
            1.25f * focal.scale,
            focal.rotationY,
            0.20f, 0.55f, 0.85f
        )

        // Two interlocking orbital rings frame the focal structure.
        addRing(
            mesh,
            Point3(focal.x, focal.y, focal.z),
            4.4f * focal.scale,
            0.105f,
            focal.rotationY,
            0.18f, 0.78f, 0.76f
        )

        addRing(
            mesh,
            Point3(focal.x, focal.y, focal.z),
            3.3f * focal.scale,
            0.075f,
            focal.rotationY + 0.9f,
            0.52f, 0.38f, 0.88f
        )

        // Supporting formations remain smaller than the central structure.
        for (i in 1 until formations.size) {
            val formation = formations[i]
            val center = Point3(
                formation.x,
                formation.y,
                formation.z
            )

            val scale = formation.scale.coerceIn(0.25f, 0.9f)

            when (i % 3) {
                0 -> addCrystal(
                    mesh, center,
                    1.7f * scale,
                    0.75f * scale,
                    formation.rotationY,
                    0.22f, 0.58f, 0.82f
                )

                1 -> addRing(
                    mesh, center,
                    1.9f * scale,
                    0.075f,
                    formation.rotationY,
                    0.48f, 0.38f, 0.82f
                )
                else -> addOctahedron(
                    mesh, center,
                    1.1f * scale,
                    0.16f, 0.64f, 0.70f
                )
            }
        }

        return mesh.finish()
    }

    private data class Point3(
        val x: Float,
        val y: Float,
        val z: Float
    )

    private fun addTube(
        mesh: MeshAccumulator,
        start: Point3,
        end: Point3,
        radius: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z

        val length = sqrt(dx * dx + dy * dy + dz * dz)
        if (length < 0.0001f) return

        val inverseLength = 1f / length
        val ux = dx * inverseLength
        val uy = dy * inverseLength
        val uz = dz * inverseLength

        // Build a stable perpendicular basis.
        var ax = -uy
        var ay = ux
        var az = 0f

        var basisLength = sqrt(ax * ax + ay * ay + az * az)

        if (basisLength < 0.0001f) {
            ax = 1f
            ay = 0f
            az = 0f
            basisLength = 1f
        }

        ax /= basisLength
        ay /= basisLength
        az /= basisLength

        val bx = uy * az - uz * ay
        val by = uz * ax - ux * az
        val bz = ux * ay - uy * ax

        val first = IntArray(SIDES)
        val second = IntArray(SIDES)

        for (i in 0 until SIDES) {
            val angle = TWO_PI * i / SIDES
            val ca = cos(angle)
            val sa = sin(angle)

            val ox = (ax * ca + bx * sa) * radius
            val oy = (ay * ca + by * sa) * radius
            val oz = (az * ca + bz * sa) * radius

            first[i] = mesh.vertex(
                start.x + ox, start.y + oy, start.z + oz,
                r, g, b
            )

            second[i] = mesh.vertex(
                end.x + ox * 0.72f,
                end.y + oy * 0.72f,
                end.z + oz * 0.72f,
                r * 1.08f, g * 1.08f, b * 1.08f
            )
        }

        for (i in 0 until SIDES) {
            val next = (i + 1) % SIDES

            mesh.triangle(first[i], first[next], second[i])
            mesh.triangle(first[next], second[next], second[i])
        }
    }

    private fun addCanopy(
        mesh: MeshAccumulator,
        center: Point3,
        radius: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        // Overlapping low-poly lobes produce an organic crown silhouette.
        val offsets = arrayOf(
            Point3(0f, 0f, 0f),
            Point3(-0.45f, 0.18f, 0.08f),
            Point3(0.42f, 0.14f, -0.10f),
            Point3(0.05f, 0.30f, 0.38f)
        )

        for (i in offsets.indices) {
            val offset = offsets[i]
            val lobeCenter = Point3(
                center.x + offset.x * radius,
                center.y + offset.y * radius,
                center.z + offset.z * radius
            )

            addOctahedron(
                mesh,
                lobeCenter,
                radius * if (i == 0) 0.78f else 0.58f,
                r, g, b
            )
        }
    }

    private fun addCrystal(
        mesh: MeshAccumulator,
        center: Point3,
        height: Float,
        radius: Float,
        rotation: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        val bottom = mesh.vertex(
            center.x, center.y - height * 0.5f, center.z,
            r * 0.55f, g * 0.65f, b * 0.85f
        )

        val top = mesh.vertex(
            center.x, center.y + height * 0.5f, center.z,
            r * 1.15f, g * 1.15f, b * 1.15f
        )

        val ring = IntArray(6)

        for (i in 0 until 6) {
            val angle = rotation + TWO_PI * i / 6
            ring[i] = mesh.vertex(
                center.x + cos(angle) * radius,
                center.y + sin(angle * 2f) * height * 0.08f,
                center.z + sin(angle) * radius,
                r * (0.75f + i * 0.035f),
                g * (0.80f + i * 0.025f),
                b
            )
        }

        for (i in 0 until 6) {
            val next = (i + 1) % 6
            mesh.triangle(bottom, ring[next], ring[i])
            mesh.triangle(top, ring[i], ring[next])
        }
    }

    private fun addRing(
        mesh: MeshAccumulator,
        center: Point3,
        radius: Float,
        tubeRadius: Float,
        rotation: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        val segments = 28
        val sides = 5
        val vertices = Array(segments) { IntArray(sides) }

        for (i in 0 until segments) {
            val angle = TWO_PI * i / segments + rotation

            val x = cos(angle) * radius
            val z = sin(angle) * radius

            for (j in 0 until sides) {
                val tubeAngle = TWO_PI * j / sides

                val radial = radius +
                    cos(tubeAngle) * tubeRadius

                val y = sin(tubeAngle) * tubeRadius

                vertices[i][j] = mesh.vertex(
                    center.x + cos(angle) * radial,
                    center.y + y,
                    center.z + sin(angle) * radial,
                    r, g, b
                )
            }
        }

        for (i in 0 until segments) {
            val next = (i + 1) % segments

            for (j in 0 until sides) {
                val nextSide = (j + 1) % sides

                val a = vertices[i][j]
                val b0 = vertices[next][j]
                val c = vertices[next][nextSide]
                val d = vertices[i][nextSide]

                mesh.triangle(a, b0, d)
                mesh.triangle(b0, c, d)
            }
        }
    }

    private fun addOctahedron(
        mesh: MeshAccumulator,
        center: Point3,
        radius: Float,
        r: Float,
        g: Float,
        b: Float
    ) {
        val top = mesh.vertex(
            center.x, center.y + radius, center.z,
            r, g, b
        )
        val bottom = mesh.vertex(
            center.x, center.y - radius, center.z,
            r * 0.65f, g * 0.75f, b
        )

        val ring = intArrayOf(
            mesh.vertex(center.x + radius, center.y, center.z, r, g, b),
            mesh.vertex(center.x, center.y, center.z + radius, r, g, b),
            mesh.vertex(center.x - radius, center.y, center.z, r, g, b),
            mesh.vertex(center.x, center.y, center.z - radius, r, g, b)
        )

        for (i in 0 until 4) {
            val next = (i + 1) % 4
            mesh.triangle(top, ring[i], ring[next])
            mesh.triangle(bottom, ring[next], ring[i])
        }
    }

    private fun interpolate(
        a: Point3,
        b: Point3,
        amount: Float
    ): Point3 {
        val t = amount.coerceIn(0f, 1f)
        return Point3(
            a.x + (b.x - a.x) * t,
            a.y + (b.y - a.y) * t,
            a.z + (b.z - a.z) * t
        )
    }

    private fun random01(value: Int): Float {
        var x = value
        x = (x xor (x ushr 16)) * 0x45D9F3B
        x = (x xor (x ushr 16)) * 0x45D9F3B
        x = x xor (x ushr 16)
        return (x and 0x7FFFFFFF).toFloat() /
            0x7FFFFFFF.toFloat()
    }

    private fun signed(value: Int): Float {
        return random01(value) * 2f - 1f
    }
}
