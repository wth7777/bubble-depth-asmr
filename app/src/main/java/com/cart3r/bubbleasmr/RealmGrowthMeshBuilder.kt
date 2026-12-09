package com.cart3r.bubbleasmr

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts RealmGrowthEngine output into GPU-ready triangle meshes.
 *
 * Branch input: 12 floats per branch.
 * Form input: 8 floats per form.
 *
 * This builder is called only when growth changes, never as a
 * continuous per-frame operation.
 */
object RealmGrowthMeshBuilder {

    private const val BRANCH_STRIDE = 12
    private const val FORM_STRIDE = 8
    private const val BRANCH_SIDES = 6

    private const val MAX_BRANCHES = 96
    private const val MAX_FORMS = 48

    data class GrowthMeshes(
        val branches: RealmMeshData?,
        val forms: RealmMeshData?
    )

    fun build(
        branchData: FloatArray,
        branchCount: Int,
        formData: FloatArray,
        formCount: Int
    ): GrowthMeshes {
        val safeBranches = branchCount.coerceIn(0, MAX_BRANCHES)
        val safeForms = formCount.coerceIn(0, MAX_FORMS)

        require(branchData.size >= safeBranches * BRANCH_STRIDE)
        require(formData.size >= safeForms * FORM_STRIDE)

        val branchBuilder = MeshAccumulator()
        val formBuilder = MeshAccumulator()

        for (i in 0 until safeBranches) {
            val o = i * BRANCH_STRIDE

            val sx = branchData[o]
            val sy = branchData[o + 1]
            val sz = branchData[o + 2]

            val ex = branchData[o + 3]
            val ey = branchData[o + 4]
            val ez = branchData[o + 5]

            val thickness = branchData[o + 6]
                .coerceIn(0.015f, 0.35f)

            val glow = branchData[o + 7]
                .coerceIn(0f, 1f)

            val growth = branchData[o + 10].coerceIn(0f, 1f)
            if (growth < 0.015f) continue

            if (!finite(sx, sy, sz, ex, ey, ez)) continue

            val visibleEndX = sx + (ex - sx) * growth
            val visibleEndY = sy + (ey - sy) * growth
            val visibleEndZ = sz + (ez - sz) * growth

            addBranch(
                branchBuilder,
                sx, sy, sz,
                visibleEndX, visibleEndY, visibleEndZ,
                thickness,
                glow
            )
        }

        for (i in 0 until safeForms) {
            val o = i * FORM_STRIDE

            val x = formData[o]
            val y = formData[o + 1]
            val z = formData[o + 2]

            val scale = formData[o + 3].coerceIn(0.08f, 2f)
            val rotation = formData[o + 4]
            val glow = formData[o + 5].coerceIn(0f, 1f)
            val layer = formData[o + 6].toInt().coerceIn(0, 12)

            if (!finite(x, y, z, scale, rotation)) continue

            addForm(
                formBuilder,
                x, y, z,
                scale,
                rotation,
                glow,
                layer
            )
        }

        return GrowthMeshes(
            branches = branchBuilder.finish(),
            forms = formBuilder.finish()
        )
    }

    private fun addBranch(
        mesh: MeshAccumulator,
        sx: Float, sy: Float, sz: Float,
        ex: Float, ey: Float, ez: Float,
        thickness: Float,
        glow: Float
    ) {
        var dx = ex - sx
        var dy = ey - sy
        var dz = ez - sz

        val length = sqrt(dx * dx + dy * dy + dz * dz)
        if (length < 0.001f) return

        dx /= length
        dy /= length
        dz /= length

        // Construct a stable pair of perpendicular vectors.
        var ax = -dy
        var ay = dx
        var az = 0f

        var al = sqrt(ax * ax + ay * ay + az * az)

        if (al < 0.001f) {
            ax = 1f
            ay = 0f
            az = 0f
            al = 1f
        }

        ax /= al
        ay /= al
        az /= al

        val bx = dy * az - dz * ay
        val by = dz * ax - dx * az
        val bz = dx * ay - dy * ax

        val start = mesh.vertexCount
        val rootRadius = thickness
        val tipRadius = thickness * 0.48f

        val baseColor = floatArrayOf(
            0.12f + glow * 0.12f,
            0.40f + glow * 0.36f,
            0.48f + glow * 0.42f
        )

        // Two rings create a tapered six-sided branch.
        for (ring in 0..1) {
            val px = if (ring == 0) sx else ex
            val py = if (ring == 0) sy else ey
            val pz = if (ring == 0) sz else ez

            val radius = if (ring == 0) rootRadius else tipRadius

            for (side in 0 until BRANCH_SIDES) {
                val angle = side * (6.2831853f / BRANCH_SIDES)
                val c = cos(angle)
                val s = sin(angle)

                val ox = (ax * c + bx * s) * radius
                val oy = (ay * c + by * s) * radius
                val oz = (az * c + bz * s) * radius

                val light = if (ring == 0) 0.78f else 1f

                mesh.vertex(
                    px + ox,
                    py + oy,
                    pz + oz,
                    baseColor[0] * light,
                    baseColor[1] * light,
                    baseColor[2] * light
                )
            }
        }

        for (side in 0 until BRANCH_SIDES) {
            val next = (side + 1) % BRANCH_SIDES

            val a = start + side
            val b = start + next
            val c = start + BRANCH_SIDES + side
            val d = start + BRANCH_SIDES + next

            mesh.triangle(a, b, c)
            mesh.triangle(b, d, c)
        }

        // Close the root with a small cap.
        val center = mesh.vertex(
            sx, sy, sz,
            baseColor[0] * 0.65f,
            baseColor[1] * 0.65f,
            baseColor[2] * 0.65f
        )

        for (side in 0 until BRANCH_SIDES) {
            mesh.triangle(
                center,
                start + (side + 1) % BRANCH_SIDES,
                start + side
            )
        }
    }

    private fun addForm(
        mesh: MeshAccumulator,
        x: Float,
        y: Float,
        z: Float,
        scale: Float,
        rotation: Float,
        glow: Float,
        layer: Int
    ) {
        val c = cos(rotation)
        val s = sin(rotation)

        val radius = scale * (1f + layer * 0.035f)

        val points = arrayOf(
            floatArrayOf(0f, 1f, 0f),
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0f, 0f, 1f),
            floatArrayOf(-1f, 0f, 0f),
            floatArrayOf(0f, 0f, -1f),
            floatArrayOf(0f, -1f, 0f)
        )

        val base = mesh.vertexCount

        for (point in points) {
            val px = point[0] * radius
            val py = point[1] * radius
            val pz = point[2] * radius

            val rx = px * c - pz * s
            val rz = px * s + pz * c

            val brightness = 0.75f + glow * 0.25f

            mesh.vertex(
                x + rx,
                y + py,
                z + rz,
                0.34f * brightness,
                0.30f * brightness,
                0.82f * brightness
            )
        }

        // Eight triangular faces of an octahedron.
        val faces = intArrayOf(
            0, 1, 2,
            0, 2, 3,
            0, 3, 4,
            0, 4, 1,
            5, 2, 1,
            5, 3, 2,
            5, 4, 3,
            5, 1, 4
        )

        for (i in faces.indices step 3) {
            mesh.triangle(
                base + faces[i],
                base + faces[i + 1],
                base + faces[i + 2]
            )
        }
    }

    private fun finite(vararg values: Float): Boolean {
        return values.all { it.isFinite() }
    }

    private class MeshAccumulator {
        private val positions = ArrayList<Float>()
        private val colors = ArrayList<Float>()
        private val indices = ArrayList<Int>()

        val vertexCount: Int
            get() = positions.size / 3

        fun vertex(
            x: Float,
            y: Float,
            z: Float,
            r: Float,
            g: Float,
            b: Float
        ): Int {
            positions.add(x)
            positions.add(y)
            positions.add(z)

            colors.add(r.coerceIn(0f, 1.5f))
            colors.add(g.coerceIn(0f, 1.5f))
            colors.add(b.coerceIn(0f, 1.5f))
            return vertexCount - 1
        }

        fun triangle(a: Int, b: Int, c: Int) {
            indices.add(a)
            indices.add(b)
            indices.add(c)
        }

        fun finish(): RealmMeshData? {
            if (positions.isEmpty() || indices.isEmpty()) return null

            return RealmMeshData(
                positions = positions.toFloatArray(),
                colors = colors.toFloatArray(),
                indices = indices.toIntArray()
            )
        }
    }
}
