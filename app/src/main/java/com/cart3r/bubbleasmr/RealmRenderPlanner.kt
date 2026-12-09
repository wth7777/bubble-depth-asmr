package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.Vec3
import kotlin.math.abs
import kotlin.math.sin

enum class RealmRenderPass {
    TERRAIN,
    TERRAIN_GLOW,
    FOREST_TRUNKS,
    FOREST_CANOPY,
    GEOMETRY_CORE,
    GEOMETRY_EDGES,
    SPECIAL_SCULPTURE,
    ATMOSPHERE,
    TOUCH_EFFECTS
}

data class RealmRenderSettings(
    val terrainDisplacement: Float,
    val terrainFlow: Float,
    val terrainGlow: Float,
    val branchGrowth: Float,
    val branchLight: Float,
    val geometryUnfold: Float,
    val geometryOrbit: Float,
    val geometryGlow: Float,
    val sculptureResonance: Float,
    val particleIntensity: Float,
    val ambientIntensity: Float,
    val colorShift: Float,
    val time: Float
)

data class RenderBranch(
    val start: Vec3,
    val end: Vec3,
    val thickness: Float,
    val glow: Float,
    val growth: Float
)

data class RenderGeometry(
    val kind: Int,
    val position: Vec3,
    val scale: Float,
    val rotation: Vec3,
    val glow: Float,
    val unfold: Float,
    val orbit: Float
)

data class RenderTouchEffect(
    val type: RealmInteractionType,
    val x: Float,
    val y: Float,
    val strength: Float,
    val age: Float,
    val duration: Float,
    val seed: Float,
    val direction: Float
)

data class RealmRenderPlan(
    val structure: WorldStructure,
    val palette: WorldPalette,
    val passes: List<RealmRenderPass>,
    val terrain: TerrainMesh?,
    val branches: List<RenderBranch>,
    val geometry: List<RenderGeometry>,
    val sculpture: SculptureMesh?,
    val touchEffects: List<RenderTouchEffect>,
    val settings: RealmRenderSettings,
    val qualityScale: Float
)

object RealmRenderPlanner {

    private const val MAX_RENDER_BRANCHES = 220
    private const val MAX_RENDER_GEOMETRY = 42
    private const val MAX_RENDER_EFFECTS = 32

    fun build(
        world: RealmWorld,
        audio: RealmAudioFrame,
        interaction: RealmInteractionFrame,
        worldTime: Float,
        qualityScale: Float
    ): RealmRenderPlan {
        val quality = qualityScale.coerceIn(0.45f, 1f)

        val settings = RealmRenderSettings(
            terrainDisplacement =
                audio.movement * 0.34f +
                    interaction.terrainBend * 0.42f,

            terrainFlow =
                audio.structuralGrowth * 0.5f +
                    interaction.terrainFlow * 0.65f,

            terrainGlow =
                audio.atmosphericGlow * 0.55f +
                    audio.bassPulse * 0.25f,

            branchGrowth =
                audio.structuralGrowth * 0.55f +
                    interaction.forestGrowth * 0.7f,

            branchLight =
                audio.detail * 0.45f +
                    interaction.forestLight * 0.8f,

            geometryUnfold =
                audio.structuralGrowth * 0.55f +
                    interaction.geometryUnfold * 0.8f,

            geometryOrbit =
                audio.movement * 0.4f +
                    interaction.geometryOrbit * 0.65f,

            geometryGlow =
                audio.detail * 0.55f +
                    audio.atmosphericGlow * 0.35f,

            sculptureResonance =
                audio.energy * 0.45f +
                    interaction.specialResonance * 0.8f,

            particleIntensity =
                audio.detail * 0.65f +
                    audio.highs * 0.2f,

            ambientIntensity =
                (0.25f + audio.atmosphericGlow * 0.45f)
                    .coerceIn(0.15f, 0.8f),

            colorShift = audio.colorShift,
            time = worldTime
        )

        val passes = buildPasses(world.structure)

        val branches = if (
            world.structure == WorldStructure.FOREST
        ) {
            buildBranches(
                world.branches,
                settings,
                quality
            )
        } else {
            emptyList()
        }

        val geometry = if (
            world.structure == WorldStructure.GEOMETRY
        ) {
            buildGeometry(
                world.geometry,
                settings,
                quality
            )
        } else {
            emptyList()
        }

        val effects = buildTouchEffects(
            interaction.effects,
            quality
        )

        return RealmRenderPlan(
            structure = world.structure,
            palette = world.palette,
            passes = passes,
            terrain = world.terrain,
            branches = branches,
            geometry = geometry,
            sculpture = world.specialSculpture,
            touchEffects = effects,
            settings = settings,
            qualityScale = quality
        )
    }

    private fun buildPasses(
        structure: WorldStructure
    ): List<RealmRenderPass> {
        return when (structure) {
            WorldStructure.LANDSCAPE -> listOf(
                RealmRenderPass.TERRAIN,
                RealmRenderPass.TERRAIN_GLOW,
                RealmRenderPass.ATMOSPHERE,
                RealmRenderPass.TOUCH_EFFECTS
            )

            WorldStructure.FOREST -> listOf(
                RealmRenderPass.FOREST_TRUNKS,
                RealmRenderPass.FOREST_CANOPY,
                RealmRenderPass.ATMOSPHERE,
                RealmRenderPass.TOUCH_EFFECTS
            )

            WorldStructure.GEOMETRY -> listOf(
                RealmRenderPass.GEOMETRY_CORE,
                RealmRenderPass.GEOMETRY_EDGES,
                RealmRenderPass.ATMOSPHERE,
                RealmRenderPass.TOUCH_EFFECTS
            )

            WorldStructure.MANDELBULB -> listOf(
                RealmRenderPass.SPECIAL_SCULPTURE,
                RealmRenderPass.ATMOSPHERE,
                RealmRenderPass.TOUCH_EFFECTS
            )
        }
    }

    private fun buildBranches(
        source: List<BranchSegment>,
        settings: RealmRenderSettings,
        quality: Float
    ): List<RenderBranch> {
        val limit = (
            MAX_RENDER_BRANCHES * quality
        ).toInt().coerceAtLeast(48)

        val count = minOf(source.size, limit)
        val result = ArrayList<RenderBranch>(count)

        for (i in 0 until count) {
            val branch = source[i]

            val depthFactor =
                (branch.depth / 4f).coerceIn(0f, 1f)

            val growth = (
                0.82f +
                    settings.branchGrowth * 0.18f +
                    depthFactor * settings.branchGrowth * 0.25f
            ).coerceIn(0.65f, 1.15f)

            val glow = (
                branch.glow * 0.55f +
                    settings.branchLight * 0.45f
            ).coerceIn(0f, 1f)

            result.add(
                RenderBranch(
                    start = branch.start,
                    end = branch.end,
                    thickness = branch.thickness,
                    glow = glow,
                    growth = growth
                )
            )
        }

        return result
    }

    private fun buildGeometry(
        source: List<GeometryInstance>,
        settings: RealmRenderSettings,
        quality: Float
    ): List<RenderGeometry> {
        val limit = (
            MAX_RENDER_GEOMETRY * quality
        ).toInt().coerceAtLeast(12)

        val count = minOf(source.size, limit)
        val result = ArrayList<RenderGeometry>(count)

        for (i in 0 until count) {
            val item = source[i]

            val pulse = 1f +
                sin(settings.time * 0.35f + i * 0.73f) *
                0.025f

            result.add(
                RenderGeometry(
                    kind = item.kind,
                    position = item.position,
                    scale = item.scale * pulse,
                    rotation = item.rotation,
                    glow = (
                        item.glow * 0.6f +
                            settings.geometryGlow * 0.4f
                    ).coerceIn(0f, 1f),
                    unfold = settings.geometryUnfold,
                    orbit = settings.geometryOrbit
                )
            )
        }

        return result
    }

    private fun buildTouchEffects(
        source: List<WorldInteractionEffect>,
        quality: Float
    ): List<RenderTouchEffect> {
        val limit = (
            MAX_RENDER_EFFECTS * quality
        ).toInt().coerceAtLeast(8)

        val start = (source.size - limit).coerceAtLeast(0)
        val result = ArrayList<RenderTouchEffect>(
            source.size - start
        )

        for (i in start until source.size) {
            val effect = source[i]

            if (!effect.alive) continue

            result.add(
                RenderTouchEffect(
                    type = effect.type,
                    x = effect.x,
                    y = effect.y,
                    strength = effect.strength *
                        effect.envelope,
                    age = effect.age,
                    duration = effect.duration,
                    seed = effect.seed,
                    direction = effect.direction
                )
            )
        }

        return result
    }
}
