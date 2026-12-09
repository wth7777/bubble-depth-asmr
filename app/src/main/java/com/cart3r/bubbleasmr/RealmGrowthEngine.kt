package com.cart3r.bubbleasmr

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bounded procedural growth for Luminous Realms.
 *
 * Independent of Android and OpenGL.
 *
 * Realm IDs:
 * 0 = Landscape
 * 1 = Forest
 * 2 = Geometry
 * 3 = Special encounter
 */
class RealmGrowthEngine(
    private val maxBranches: Int = 96,
    private val maxForms: Int = 48
) {
    data class Point(
        val x: Float,
        val y: Float,
        val z: Float
    )

    data class Branch(
        val start: Point,
        val end: Point,
        val thickness: Float,
        val glow: Float,
        val age: Float,
        val depth: Int,
        val growth: Float = 0f
    )

    data class Form(
        val position: Point,
        val scale: Float,
        val rotation: Float,
        val glow: Float,
        val layer: Int,
        val age: Float
    )

    data class RealmGrowthSnapshot(
        val destinationId: Int,
        val seed: Int,
        val realm: Int,
        val branches: FloatArray,
        val branchCount: Int,
        val forms: FloatArray,
        val formCount: Int,
        val elapsedSeconds: Float,
        val randomState: Int
    )

    private class TouchAnchor {
        var active = false
        var held = false
        var realm = 0
        var position = Point(0f, 0f, 0f)
        var strength = 0f
        var holdTime = 0f
        var growthTimer = 0f
        var seed = 1
    }

    private val anchors = Array(8) { TouchAnchor() }
    private val branches = arrayOfNulls<Branch>(maxBranches)
    private val forms = arrayOfNulls<Form>(maxForms)

    private var branchCount = 0
    private var formCount = 0

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f

    private var elapsed = 0f
    private var elapsedSeconds = 0f
    private var geometryRevision = 0L
    private var randomState = 0x13579BDF

    /**
     * Register a touch or update its current world position.
     */
    @Synchronized
    fun touch(
        slot: Int,
        realm: Int,
        x: Float,
        y: Float,
        z: Float,
        strength: Float,
        held: Boolean
    ) {
        if (slot !in anchors.indices) return

        val anchor = anchors[slot]

        if (!anchor.active) {
            anchor.active = true
            anchor.realm = realm.coerceIn(0, 3)
            anchor.holdTime = 0f
            anchor.growthTimer = 0f
            anchor.seed = nextRandom()
            anchor.strength = strength.coerceIn(0f, 1f)

            anchor.position = Point(x, y, z)

            // A short touch creates an initial response.
            createInitialResponse(anchor)
        } else {
            anchor.position = Point(x, y, z)
            anchor.strength = strength.coerceIn(0f, 1f)
            anchor.realm = realm.coerceIn(0, 3)
        }

        anchor.held = held
    }

    /**
     * Release the pointer. Generated structures remain in the world.
     */
    @Synchronized
    fun release(slot: Int) {
        if (slot !in anchors.indices) return

        val anchor = anchors[slot]
        anchor.held = false

        // Preserve its generated result, but stop further growth.
        anchor.active = false
    }

    @Synchronized
    fun getGeometryRevision(): Long = geometryRevision

    /**
     * Audio bands must be normalized to 0..1 before submission.
     */
    @Synchronized
    fun setAudio(
        bassLevel: Float,
        midLevel: Float,
        highLevel: Float
    ) {
        bass = bassLevel.coerceIn(0f, 1f)
        mids = midLevel.coerceIn(0f, 1f)
        highs = highLevel.coerceIn(0f, 1f)
    }

    @Synchronized
    fun update(deltaSeconds: Float) {
        val safeDt = deltaSeconds.coerceIn(0f, 0.05f)
        elapsed += safeDt
        elapsedSeconds += safeDt

        for (anchor in anchors) {
            if (!anchor.active || !anchor.held) continue

            anchor.holdTime += safeDt
            anchor.growthTimer += safeDt

            // Give the user time to settle their finger.
            if (anchor.holdTime < 0.65f) continue

            val growthInterval = (
                0.62f - mids * 0.12f
            ).coerceIn(0.42f, 0.62f)

            if (anchor.growthTimer >= growthInterval) {
                anchor.growthTimer -= growthInterval
                growFrom(anchor)
            }
        }

        ageStructures(safeDt)
    }

    @Synchronized
    fun clearTouchAnchors() {
        for (anchor in anchors) {
            anchor.active = false
            anchor.held = false
        }
    }

    /**
     * Capture the current growth state as a snapshot.
     */
    @Synchronized
    fun createSnapshot(
        destinationId: Int,
        seed: Int,
        realm: Int
    ): RealmGrowthSnapshot {
        val branchData = FloatArray(branchCount * 12)
        val formData = FloatArray(formCount * 8)

        val savedBranchCount = copyBranchesTo(branchData)
        val savedFormCount = copyFormsTo(formData)

        return RealmGrowthSnapshot(
            destinationId = destinationId,
            seed = seed,
            realm = realm,
            branches = branchData,
            branchCount = savedBranchCount,
            forms = formData,
            formCount = savedFormCount,
            elapsedSeconds = elapsedSeconds,
            randomState = randomState
        )
    }

    /**
     * Restore a previously captured snapshot, reconstructing the
     * original branch and form data rather than generating new growth.
     */
    @Synchronized
    fun restoreSnapshot(snapshot: RealmGrowthSnapshot): Boolean {
        if (snapshot.branchCount > maxBranches) return false
        if (snapshot.formCount > maxForms) return false

        if (snapshot.branches.size < snapshot.branchCount * 12) {
            return false
        }

        if (snapshot.forms.size < snapshot.formCount * 8) {
            return false
        }

        for (i in branches.indices) branches[i] = null
        for (i in forms.indices) forms[i] = null

        branchCount = 0
        formCount = 0

        for (i in 0 until snapshot.branchCount) {
            val o = i * 12

            val start = Point(
                snapshot.branches[o],
                snapshot.branches[o + 1],
                snapshot.branches[o + 2]
            )

            val end = Point(
                snapshot.branches[o + 3],
                snapshot.branches[o + 4],
                snapshot.branches[o + 5]
            )

            branches[branchCount++] = Branch(
                start = start,
                end = end,
                thickness = snapshot.branches[o + 6],
                glow = snapshot.branches[o + 7],
                age = snapshot.branches[o + 8],
                depth = snapshot.branches[o + 9].toInt(),
                growth = snapshot.branches[o + 10]
            )
        }

        for (i in 0 until snapshot.formCount) {
            val o = i * 8

            forms[formCount++] = Form(
                position = Point(
                    snapshot.forms[o],
                    snapshot.forms[o + 1],
                    snapshot.forms[o + 2]
                ),
                scale = snapshot.forms[o + 3],
                rotation = snapshot.forms[o + 4],
                glow = snapshot.forms[o + 5],
                layer = snapshot.forms[o + 6].toInt(),
                age = snapshot.forms[o + 7]
            )
        }

        elapsedSeconds = snapshot.elapsedSeconds
        randomState = snapshot.randomState

        // Do not restore an active finger press.
        // Previously created structures remain intact.
        clearTouchAnchors()

        geometryRevision++
        return true
    }

    private fun createInitialResponse(anchor: TouchAnchor) {
        when (anchor.realm) {
            1 -> {
                // A tap awakens one small branch.
                createBranch(
                    anchor.position,
                    anchor.seed,
                    0,
                    anchor.strength
                )
            }

            2 -> {
                // A tap reveals the first geometric layer.
                revealForms(anchor, 1)
            }

            3 -> {
                // Special encounters respond more slowly.
                revealForms(anchor, 2)
            }
        }
    }

    private fun growFrom(anchor: TouchAnchor) {
        if (branchCount >= maxBranches) return

        when (anchor.realm) {
            1 -> {
                // Find recent branch tips to extend.
                val available = kotlin.math.min(branchCount, 5)
                if (available <= 0) {
                    createBranch(
                        anchor.position,
                        anchor.seed,
                        0,
                        anchor.strength
                    )
                    return
                }

                val children = if (mids > 0.58f) 3 else 2

                repeat(children) { child ->
                    if (branchCount >= maxBranches) return@repeat

                    // Select an existing branch, favoring newer growth.
                    val offset = child % available
                    val parentIndex = branchCount - 1 - offset
                    val parent = branches[parentIndex] ?: return@repeat

                    // New growth begins exactly at the parent tip.
                    val nextDepth = parent.depth + 1

                    if (nextDepth > 4) return@repeat

                    val seed = anchor.seed +
                        branchCount * 7919 +
                        child * 104729

                    createBranch(
                        origin = parent.end,
                        seed = seed,
                        depth = nextDepth,
                        strength = anchor.strength
                    )
                }
            }

            2 -> revealForms(anchor, 2)
            3 -> revealForms(anchor, 1)

            // Landscape changes remain handled by the GPU touch field.
            else -> Unit
        }
    }

    private fun createBranch(
        origin: Point,
        seed: Int,
        depth: Int,
        strength: Float
    ) {
        if (branchCount >= maxBranches) return

        val angle = randomAngle(seed)

        // Higher branches become progressively more delicate.
        val upward = (
            0.72f + random01(seed + 17) * 0.55f
        ).coerceIn(0.65f, 1.3f)

        val sideVariation = (
            0.65f + random01(seed + 37) * 0.65f
        )

        val length = (
            1.15f + strength * 0.85f + bass * 0.25f
        ) * (1f / (1f + depth * 0.42f))

        val horizontal = length * sideVariation * 0.48f

        val endpoint = Point(
            origin.x + cos(angle) * horizontal,
            origin.y + upward * length,
            origin.z + sin(angle) * horizontal
        )

        val thickness = (
            0.12f / (1f + depth * 0.65f)
        ).coerceAtLeast(0.025f)

        val glow = (
            0.45f + strength * 0.35f + highs * 0.2f
        ).coerceIn(0f, 1f)

        branches[branchCount++] = Branch(
            start = origin,
            end = endpoint,
            thickness = thickness,
            glow = glow,
            age = 0f,
            depth = depth.coerceAtMost(4),
            growth = 0f
        )

        geometryRevision++
    }

    private fun revealForms(
        anchor: TouchAnchor,
        layers: Int
    ) {
        repeat(layers) { layerOffset ->
            if (formCount >= maxForms) return

            val layer = formCount % 6
            val angle = randomAngle(
                anchor.seed + formCount * 97
            )

            val spread = 0.65f + layer * 0.32f
            val height = 0.3f + layer * 0.24f

            val position = Point(
                anchor.position.x + cos(angle) * spread,
                anchor.position.y + height,
                anchor.position.z + sin(angle) * spread
            )

            forms[formCount++] = Form(
                position = position,
                scale = 0.25f + layer * 0.13f,
                rotation = angle,
                glow = (
                    0.5f + anchor.strength * 0.3f +
                        highs * 0.2f
                ).coerceIn(0f, 1f),
                layer = layer + layerOffset,
                age = 0f
            )

            geometryRevision++
        }
    }

    private fun ageStructures(dt: Float) {
        var geometryChanged = false

        for (i in 0 until branchCount) {
            val item = branches[i] ?: continue

            val nextAge = item.age + dt
            val nextGrowth = (nextAge / 0.95f).coerceIn(0f, 1f)

            // Update geometry at discrete progress intervals.
            val oldStep = (item.growth * 12f).toInt()
            val newStep = (nextGrowth * 12f).toInt()

            if (oldStep != newStep) {
                geometryChanged = true
            }

            branches[i] = item.copy(
                age = nextAge,
                growth = nextGrowth
            )
        }

        for (i in 0 until formCount) {
            val item = forms[i] ?: continue

            forms[i] = item.copy(
                age = item.age + dt
            )
        }

        if (geometryChanged) {
            geometryRevision++
        }
    }

    /**
     * Output format: 12 floats per branch.
     *
     * start XYZ, end XYZ, thickness, glow, age, depth, growth, reserved
     */
    @Synchronized
    fun copyBranchesTo(output: FloatArray): Int {
        val stride = 12
        require(output.size >= maxBranches * stride)

        for (i in 0 until branchCount) {
            val branch = branches[i] ?: continue
            val o = i * stride

            output[o] = branch.start.x
            output[o + 1] = branch.start.y
            output[o + 2] = branch.start.z

            output[o + 3] = branch.end.x
            output[o + 4] = branch.end.y
            output[o + 5] = branch.end.z

            output[o + 6] = branch.thickness
            output[o + 7] = branch.glow
            output[o + 8] = branch.age
            output[o + 9] = branch.depth.toFloat()
            output[o + 10] = branch.growth
            output[o + 11] = 0f
        }

        return branchCount
    }

    /**
     * Output format: 8 floats per revealed form.
     *
     * position XYZ, scale, rotation, glow, layer, age
     */
    @Synchronized
    fun copyFormsTo(output: FloatArray): Int {
        val stride = 8
        require(output.size >= maxForms * stride)

        for (i in 0 until formCount) {
            val form = forms[i] ?: continue
            val o = i * stride

            output[o] = form.position.x
            output[o + 1] = form.position.y
            output[o + 2] = form.position.z
            output[o + 3] = form.scale
            output[o + 4] = form.rotation
            output[o + 5] = form.glow
            output[o + 6] = form.layer.toInt().toFloat()
            output[o + 7] = form.age
        }

        return formCount
    }

    @Synchronized
    fun clear() {
        for (i in branches.indices) branches[i] = null
        for (i in forms.indices) forms[i] = null

        branchCount = 0
        formCount = 0

        for (anchor in anchors) {
            anchor.active = false
            anchor.held = false
        }
    }

    private fun randomAngle(seed: Int): Float {
        return random01(seed) * 6.2831853f
    }

    private fun random01(seed: Int): Float {
        var value = seed xor randomState
        value = value xor (value shl 13)
        value = value xor (value ushr 17)
        value = value xor (value shl 5)

        return (value ushr 8).toFloat() / 16777215f
    }

    private fun nextRandom(): Int {
        randomState = randomState * 1664525 + 1013904223
        return randomState
    }
}
