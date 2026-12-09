package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts generated realm structures into bounded triangle meshes.
 *
 * All output is ordinary CPU-side mesh data. Upload it only when
 * the active world changes, not on every animation frame.
 */
object RealmStructureBuilder {

    private const val BRANCH_SIDES = 5
    private const val MAX_BRANCHES = 220
    private const val MAX_GEOMETRY_OBJECTS = 42

    private class MeshAccumulator(
        initialVertices: Int = 1024,
        initialIndices: Int = 2048
    ) {
        private val positions = ArrayList<Float>(initialVertices * 3)
        private val colors = ArrayList<Float>(initialVertices * 3)
        private val indices = ArrayList<Int>(initialIndices)

        fun vertex(p: Vec3, color: FloatArray): Int {
            val index = positions.size / 3
            positions.add(p.x)
            positions.add(p.y)
            positions.add(p.z)
            colors.add(color[0])
            colors.add(color[1])
            colors.add(color[2])
            return index
        }

        fun triangle(a: Int, b: Int, c: Int) {
            indices.add(a)
            indices.add(b)
            indices.add(c)
        }

        fun toMesh(): RealmMeshData {
            return RealmMeshData(
                positions = positions.toFloatArray(),
                colors = colors.toFloatArray(),
                indices = indices.toIntArray()
            )
        }
    }

    fun buildForest(
        branches: List<BranchSegment>,
        growth: Float = 1f,
        light: Float = 0.5f
    ): RealmMeshData {
        val mesh = MeshAccumulator(
            initialVertices = 6000,
            initialIndices = 12000
        )

        val count = minOf(branches.size, MAX_BRANCHES)
        for (i in 0 until count) {
            val branch = branches[i]
            val end = lerp(branch.start, branch.end, growth.coerceIn(0.65f, 1.15f))

            val color = forestColor(
                branch.glow,
                light,
                branch.depth
            )

            addTaperedBranch(
                mesh = mesh,
                start = branch.start,
                end = end,
                startRadius = max(0.006f, branch.thickness),
                endRadius = max(0.0025f, branch.thickness * 0.48f),
                color = color
            )
        }

        return mesh.toMesh()
    }

    fun buildGeometry(
        objects: List<GeometryInstance>,
        unfold: Float = 0f,
        glow: Float = 0.5f,
        time: Float = 0f
    ): RealmMeshData {
        val mesh = MeshAccumulator(
            initialVertices = 10000,
            initialIndices = 20000
        )

        val count = minOf(objects.size, MAX_GEOMETRY_OBJECTS)

        for (i in 0 until count) {
            val item = objects[i]
            val scale = item.scale.coerceIn(0.04f, 8f)
            val expansion = 1f + unfold.coerceIn(0f, 1f) * 0.16f

            val color = geometryColor(
                item.kind,
                item.glow,
                glow
            )

            val points = shapePoints(
                kind = item.kind,
                scale = scale * expansion,
                phase = time * 0.08f + i * 0.31f
            )

            val edges = shapeEdges(item.kind, points.size)

            for (edge in edges) {
                val a = transform(
                    points[edge.first],
                    item.position,
                    item.rotation
                )
                val b = transform(
                    points[edge.second],
                    item.position,
                    item.rotation
                )

                addTaperedBranch(
                    mesh = MeshAccumulator(),
                    start = a,
                    end = b,
                    startRadius = max(0.004f, scale * 0.009f),
                    endRadius = max(0.004f, scale * 0.009f),
                    color = color
                )
            }

            // A restrained inner form makes each structure feel solid.
            addCoreOctahedron(
                MeshAccumulator(),
                item.position,
                scale * (0.10f + unfold.coerceIn(0f, 1f) * 0.035f),
                color
            )
        }

        return mesh.toMesh()
    }

    private fun addTaperedBranch(
        mesh: MeshAccumulator,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        color: FloatArray
    ) {
        val axis = normalize(sub(end, start))
        if (length(axis) < 0.0001f) return

        val reference = if (abs(axis.y) < 0.88f) {
            Vec3(0f, 1f, 0f)
        } else {
            Vec3(1f, 0f, 0f)
        }

        val u = normalize(cross(axis, reference))
        val v = normalize(cross(axis, u))

        val startRing = IntArray(BRANCH_SIDES)
        val endRing = IntArray(BRANCH_SIDES)

        for (side in 0 until BRANCH_SIDES) {
            val angle = 2.0 * PI * side / BRANCH_SIDES
            val c = cos(angle).toFloat()
            val s = sin(angle).toFloat()
            val radial = add(
                mul(u, c),
                mul(v, s)
            )

            val p0 = add(start, mul(radial, startRadius))
            val p1 = add(end, mul(radial, endRadius))

            startRing[side] = mesh.vertex(p0, color)
            endRing[side] = mesh.vertex(p1, color)
        }

        for (side in 0 until BRANCH_SIDES) {
            val next = (side + 1) % BRANCH_SIDES

            val a = startRing[side]
            val b = startRing[next]
            val c = endRing[next]
            val d = endRing[side]

            mesh.triangle(a, b, c)
            mesh.triangle(a, c, d)
        }
    }

    private fun shapePoints(
        kind: Int,
        scale: Float,
        phase: Float
    ): List<Vec3> {
        return when (kind.mod(5)) {
            0 -> tetrahedron(scale)
            1 -> cube(scale)
            2 -> octahedron(scale)
            3 -> bipyramid(scale, 5)
            else -> ringStructure(scale, 8, phase)
        }
    }

    private fun shapeEdges(
        kind: Int,
        pointCount: Int
    ): List<Pair<Int, Int>> {
        val edges = LinkedHashSet<Pair<Int, Int>>()

        fun addEdge(a: Int, b: Int) {
            if (a == b || a !in 0 until pointCount || b !in 0 until pointCount) return
            edges.add(if (a < b) a to b else b to a)
        }

        when (kind.mod(5)) {
            0 -> {
                for (a in 0 until pointCount) {
                    for (b in a + 1 until pointCount) addEdge(a, b)
                }
            }

            1 -> {
                for (i in 0 until 8) {
                    addEdge(i, i xor 1)
                    addEdge(i, i xor 2)
                    addEdge(i, i xor 4)
                }
            }

            2 -> {
                for (i in 0 until 6) {
                    for (j in 0 until 6) {
                        if (i < j && (i / 2 != j / 2)) addEdge(i, j)
                    }
                }
            }

            3 -> {
                val ringCount = pointCount - 2
                for (i in 0 until ringCount) {
                    addEdge(i, (i + 1) % ringCount)
                    addEdge(i, ringCount)
                    addEdge(i, ringCount + 1)
                }
            }

            else -> {
                for (i in 0 until pointCount) {
                    addEdge(i, (i + 1) % pointCount)
                    addEdge(i, (i + 3) % pointCount)
                    addEdge(i, (i + pointCount / 2) % pointCount)
                }
            }
        }

        return edges.toList()
    }

    private fun tetrahedron(s: Float) = listOf(
        Vec3(0f, s, 0f),
        Vec3(-s, -s * 0.65f, s * 0.7f),
        Vec3(s, -s * 0.65f, s * 0.7f),
        Vec3(0f, -s * 0.65f, -s)
    )

    private fun cube(s: Float): List<Vec3> {
        val points = ArrayList<Vec3>(8)
        for (i in 0 until 8) {
            points.add(
                Vec3(
                    if (i and 1 == 0) -s else s,
                    if (i and 2 == 0) -s else s,
                    if (i and 4 == 0) -s else s
                )
            )
        }
        return points
    }

    private fun octahedron(s: Float) = listOf(
        Vec3(s, 0f, 0f),
        Vec3(-s, 0f, 0f),
        Vec3(0f, s, 0f),
        Vec3(0f, -s, 0f),
        Vec3(0f, 0f, s),
        Vec3(0f, 0f, -s)
    )

    private fun bipyramid(s: Float, sides: Int): List<Vec3> {
        val points = ArrayList<Vec3>(sides + 2)
        for (i in 0 until sides) {
            val a = 2.0 * PI * i / sides
            points.add(
                Vec3(
                    cos(a).toFloat() * s,
                    0f,
                    sin(a).toFloat() * s
                )
            )
        }
        points.add(Vec3(0f, s, 0f))
        points.add(Vec3(0f, -s, 0f))
        return points
    }

    private fun ringStructure(
        s: Float,
        sides: Int,
        phase: Float
    ): List<Vec3> {
        val points = ArrayList<Vec3>(sides * 2)
        for (layer in 0..1) {
            val radius = if (layer == 0) s else s * 0.72f
            val y = if (layer == 0) -s * 0.24f else s * 0.24f

            for (i in 0 until sides) {
                val a = 2.0 * PI * i / sides + phase
                points.add(
                    Vec3(
                        cos(a).toFloat() * radius,
                        y,
                        sin(a).toFloat() * radius
                    )
                )
            }
        }
        return points
    }

    private fun addCoreOctahedron(
        mesh: MeshAccumulator,
        center: Vec3,
        radius: Float,
        color: FloatArray
    ) {
        val points = listOf(
            Vec3(radius, 0f, 0f),
            Vec3(-radius, 0f, 0f),
            Vec3(0f, radius, 0f),
            Vec3(0f, -radius, 0f),
            Vec3(0f, 0f, radius),
            Vec3(0f, 0f, -radius)
        ).map { add(center, it) }

        val faces = arrayOf(
            intArrayOf(0, 2, 4), intArrayOf(2, 1, 4),
            intArrayOf(1, 3, 4), intArrayOf(3, 0, 4),
            intArrayOf(2, 0, 5), intArrayOf(1, 2, 5),
            intArrayOf(3, 1, 5), intArrayOf(0, 3, 5)
        )

        for (face in faces) {
            val a = mesh.vertex(points[face[0]], color)
            val b = mesh.vertex(points[face[1]], color)
            val c = mesh.vertex(points[face[2]], color)
            mesh.triangle(a, b, c)
        }
    }

    private fun transform(
        p: Vec3,
        position: Vec3,
        rotation: Vec3
    ): Vec3 {
        val cx = cos(rotation.x)
        val sx = sin(rotation.x)
        val cy = cos(rotation.y)
        val sy = sin(rotation.y)
        val cz = cos(rotation.z)
        val sz = sin(rotation.z)

        val y1 = p.y * cx - p.z * sx
        val z1 = p.y * sx + p.z * cx
        val x1 = p.x

        val x2 = x1 * cy + z1 * sy
        val z2 = -x1 * sy + z1 * cy
        val y2 = y1

        val x3 = x2 * cz - y2 * sz
        val y3 = x2 * sz + y2 * cz

        return Vec3(
            x3 + position.x,
            y3 + position.y,
            z2 + position.z
        )
    }

    private fun forestColor(
        sourceGlow: Float,
        light: Float,
        depth: Int
    ): FloatArray {
        val d = (depth / 5f).coerceIn(0f, 1f)
        val glow = (sourceGlow * 0.55f + light * 0.45f).coerceIn(0f, 1f)
        return floatArrayOf(
            0.025f + glow * 0.055f,
            0.12f + glow * 0.34f + d * 0.035f,
            0.11f + glow * 0.25f
        )
    }

    private fun geometryColor(
        kind: Int,
        sourceGlow: Float,
        audioGlow: Float
    ): FloatArray {
        val glow = (sourceGlow * 0.55f + audioGlow * 0.45f).coerceIn(0f, 1f)
        val base = when (kind.mod(5)) {
            0 -> floatArrayOf(0.20f, 0.46f, 0.66f)
            1 -> floatArrayOf(0.39f, 0.23f, 0.65f)
            2 -> floatArrayOf(0.10f, 0.48f, 0.43f)
            3 -> floatArrayOf(0.55f, 0.36f, 0.22f)
            else -> floatArrayOf(0.32f, 0.37f, 0.70f)
        }

        return floatArrayOf(
            base[0] * (0.75f + glow * 0.35f),
            base[1] * (0.75f + glow * 0.35f),
            base[2] * (0.75f + glow * 0.35f)
        )
    }

    private fun lerp(a: Vec3, b: Vec3, t: Float) = Vec3(
        a.x + (b.x - a.x) * t,
        a.y + (b.y - a.y) * t,
        a.z + (b.z - a.z) * t
    )

    private fun add(a: Vec3, b: Vec3) =
        Vec3(a.x + b.x, a.y + b.y, a.z + b.z)

    private fun sub(a: Vec3, b: Vec3) =
        Vec3(a.x - b.x, a.y - b.y, a.z - b.z)

    private fun mul(a: Vec3, s: Float) =
        Vec3(a.x * s, a.y * s, a.z * s)

    private fun dot(a: Vec3, b: Vec3) =
        a.x * b.x + a.y * b.y + a.z * b.z

    private fun cross(a: Vec3, b: Vec3) = Vec3(
        a.y * b.z - a.z * b.y,
        a.z * b.x - a.x * b.z,
        a.x * b.y - a.y * b.x
    )

    private fun length(v: Vec3) = sqrt(dot(v, v))

    private fun normalize(v: Vec3): Vec3 {
        val len = length(v)
        return if (len < 0.000001f) Vec3(0f, 0f, 0f)
        else mul(v, 1f / len)
    }

    private fun abs(value: Float) = kotlin.math.abs(value)
}
