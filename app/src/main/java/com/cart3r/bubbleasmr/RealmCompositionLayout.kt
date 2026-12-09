package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Produces a deliberate spatial composition for a Luminous Realms world.
 *
 * This class creates placement data only. Existing world-generation code
 * remains responsible for turning these placements into actual mesh geometry.
 */
class RealmCompositionLayout {

    companion object {
        const val LANDSCAPE = 0
        const val FOREST = 1
        const val GEOMETRY = 2

        private const val TWO_PI = (PI * 2.0).toFloat()
    }

    data class LandscapeAxis(
        val valleyDirection: Float,
        val ridgeHeight: Float,
        val foregroundRise: Float,
        val focalDistance: Float,
        val secondaryOffset: Float,
        val routeWidth: Float,
        val asymmetry: Float
    )

    data class ForestTree(
        val rootX: Float,
        val rootZ: Float,
        val trunkHeight: Float,
        val trunkLeanX: Float,
        val trunkLeanZ: Float,
        val canopyRadius: Float,
        val branchSpread: Float,
        val rootSpread: Float,
        val focalWeight: Float
    )

    data class Formation(
        val x: Float,
        val y: Float,
        val z: Float,
        val scale: Float,
        val rotationY: Float,
        val focalWeight: Float
    )

    data class Layout(
        val seed: Int,
        val realm: Int,
        val landscape: LandscapeAxis?,
        val trees: List<ForestTree>,
        val formations: List<Formation>,
        val focalX: Float,
        val focalY: Float,
        val focalScale: Float,
        val foregroundWeight: Float,
        val middleWeight: Float,
        val horizonWeight: Float,
        val reveal: Float
    )

    /**
     * Build one stable layout for a destination.
     *
     * Call when a destination is generated, not every rendered frame.
     */
    fun build(
        composition: RealmCompositionDirector.Composition,
        realm: Int,
        detail: Float = 1f
    ): Layout {
        val safeRealm = realm.coerceIn(LANDSCAPE, GEOMETRY)
        val density = detail.coerceIn(0.5f, 1.5f)
        val seed = composition.seed

        val trees = if (safeRealm == FOREST) {
            buildForestTrees(composition, density, seed)
        } else {
            emptyList()
        }

        val formations = if (safeRealm == GEOMETRY) {
            buildGeometryFormations(composition, density, seed)
        } else {
            emptyList()
        }

        val landscape = if (safeRealm == LANDSCAPE) {
            buildLandscapeAxis(composition, seed)
        } else {
            null
        }

        return Layout(
            seed = seed,
            realm = safeRealm,
            landscape = landscape,
            trees = trees,
            formations = formations,
            focalX = composition.focalX,
            focalY = composition.focalY,
            focalScale = composition.focalScale,
            foregroundWeight = composition.foregroundWeight,
            middleWeight = composition.middleWeight,
            horizonWeight = composition.horizonWeight,
            reveal = composition.reveal
        )
    }

    private fun buildLandscapeAxis(
        composition: RealmCompositionDirector.Composition,
        seed: Int
    ): LandscapeAxis {
        val a = unit(seed xor 0x12A4B31)
        val b = unit(seed xor 0x5C71D29)
        val c = unit(seed xor 0x1F123BB)

        val direction = signed(a) * 0.42f +
            composition.focalX * 0.35f

        return LandscapeAxis(
            valleyDirection = direction.coerceIn(-0.65f, 0.65f),
            ridgeHeight = 3.5f + b * 4.5f,
            foregroundRise = 0.8f + c * 2.0f,
            focalDistance = 17f + a * 9f,
            secondaryOffset = signed(b) * 8f +
                composition.asymmetry * 4f,
            routeWidth = 5.5f + c * 3.5f,
            asymmetry = composition.asymmetry
        )
    }

    private fun buildForestTrees(
        composition: RealmCompositionDirector.Composition,
        density: Float,
        seed: Int
    ): List<ForestTree> {
        val count = (5 + (unit(seed xor 0x31A7) * 4f).toInt())
            .let { (it * density).toInt().coerceIn(4, 12) }

        val result = ArrayList<ForestTree>(count)

        for (i in 0 until count) {
            val treeSeed = mix(seed xor (i + 1) * 0x45D9F3B)
            val a = unit(treeSeed)
            val b = unit(treeSeed xor 0x2C9277B5)
            val c = unit(treeSeed xor 0x165667B1)

            val centered = if (count <= 1) {
                0f
            } else {
                (i.toFloat() / (count - 1).toFloat()) * 2f - 1f
            }

            // Keep a clear central viewing corridor.
            val corridor = if (kotlin.math.abs(centered) < 0.28f) {
                1.9f
            } else {
                0f
            }

            val side = if (centered < 0f) -1f else 1f
            val x = centered * (7.5f + a * 3.5f) +
                composition.focalX * 2.0f +
                side * corridor

            val z = -12f - b * 27f
            val isFocal = i == count / 2

            result.add(
                ForestTree(
                    rootX = x,
                    rootZ = z,
                    trunkHeight = if (isFocal) {
                        8.5f + c * 3.0f
                    } else {
                        5.0f + c * 5.0f
                    },
                    trunkLeanX = signed(a) * 0.65f,
                    trunkLeanZ = signed(b) * 0.28f,
                    canopyRadius = if (isFocal) {
                        3.0f + c * 1.2f
                    } else {
                        1.8f + c * 1.8f
                    },
                    branchSpread = 0.65f + a * 0.55f,
                    rootSpread = 1.0f + b * 1.2f,
                    focalWeight = if (isFocal) 1f else {
                        0.35f + c * 0.30f
                    }
                )
            )
        }

        return result
    }

    private fun buildGeometryFormations(
        composition: RealmCompositionDirector.Composition,
        density: Float,
        seed: Int
    ): List<Formation> {
        val satelliteCount = (
            3 + (unit(seed xor 0x6D2B79F5) * 4f).toInt()
        ).let { (it * density).toInt().coerceIn(2, 8) }

        val result = ArrayList<Formation>(satelliteCount + 1)

        // One dominant structure establishes the visual focal point.
        result.add(
            Formation(
                x = composition.focalX * 3f,
                y = composition.focalY * 2f,
                z = -25f,
                scale = 1.15f * composition.focalScale,
                rotationY = signed(unit(seed xor 0x12345)) * 0.35f,
                focalWeight = 1f
            )
        )

        // Supporting structures form an intentional loose orbital arrangement.
        val rotationOffset = unit(seed xor 0x5A17) * TWO_PI

        for (i in 0 until satelliteCount) {
            val itemSeed = mix(seed xor (i + 11) * 0x27D4EB2D)
            val a = unit(itemSeed)
            val b = unit(itemSeed xor 0x165667B1)

            val angle = rotationOffset +
                TWO_PI * i.toFloat() / satelliteCount.toFloat()

            val radius = 7.0f + a * 5.0f
            val x = cos(angle) * radius +
                composition.focalX * 1.5f
            val z = -25f + sin(angle) * radius * 0.65f

            result.add(
                Formation(
                    x = x,
                    y = -1.5f + b * 4.5f +
                        composition.focalY,
                    z = z,
                    scale = 0.35f + a * 0.48f,
                    rotationY = angle + signed(b) * 0.3f,
                    focalWeight = 0.35f + b * 0.25f
                )
            )
        }

        return result
    }

    private fun mix(value: Int): Int {
        var x = value
        x = (x xor (x ushr 16)) * 0x45D9F3B
        x = (x xor (x ushr 16)) * 0x45D9F3B
        return x xor (x ushr 16)
    }

    private fun unit(value: Int): Float {
        return (mix(value) and 0x7FFFFFFF).toFloat() /
            0x7FFFFFFF.toFloat()
    }

    private fun signed(value: Float): Float {
        return value * 2f - 1f
    }
}
