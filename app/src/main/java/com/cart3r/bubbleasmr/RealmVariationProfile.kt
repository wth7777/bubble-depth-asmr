package com.cart3r.bubbleasmr

import kotlin.random.Random

enum class LandscapeFamily {
    DEEP_VALLEY,
    BRANCHING_RIDGE,
    FRACTAL_CANYON,
    ROLLING_PLATEAU,
    TERRACED_BASIN,
    CRYSTAL_HIGHLANDS
}

enum class ForestFamily {
    CATHEDRAL_CANOPY,
    TWISTED_GROVE,
    LUMINOUS_ROOTWOOD,
    TOWERING_FRACTAL,
    CRYSTAL_ORCHARD,
    ANCIENT_BRANCHING
}

enum class GeometryFamily {
    NESTED_ARCHES,
    ORBITAL_SANCTUARY,
    CRYSTAL_LATTICE,
    FRACTAL_TEMPLE,
    INTERLOCKING_RINGS,
    FLOATING_MONOLITHS
}

/**
 * All values are generated once per destination.
 * Generators must consume this profile instead of making
 * unrelated random decisions during mesh construction.
 */
data class RealmVariationProfile(
    val seed: Int,
    val familyIndex: Int,
    val paletteIndex: Int,
    val density: Float,
    val scale: Float,
    val verticalVariation: Float,
    val horizontalSpread: Float,
    val asymmetry: Float,
    val detail: Float,
    val glow: Float,
    val secondaryFormationCount: Int,
    val compositionRotation: Float,
    val horizonHeight: Float
) {
    companion object {
        private const val CHANNEL_PROFILE = 1

        fun create(
            destinationId: Int,
            realm: Int
        ): RealmVariationProfile {
            val seed = RealmSeedSequence.seedFor(
                destinationId,
                realm
            )
            val random = Random(
                RealmSeedSequence.subSeed(
                    destinationId,
                    realm,
                    CHANNEL_PROFILE
                )
            )

            fun range(min: Float, max: Float): Float =
                min + random.nextFloat() * (max - min)

            return RealmVariationProfile(
                seed = seed,
                familyIndex = RealmFamilySelector.indexFor(
                    destinationId,
                    realm
                ),
                paletteIndex = random.nextInt(0, 8),
                density = range(0.62f, 1.0f),
                scale = range(0.78f, 1.28f),
                verticalVariation = range(0.72f, 1.35f),
                horizontalSpread = range(0.78f, 1.30f),
                asymmetry = range(0.08f, 0.42f),
                detail = range(0.55f, 1.0f),
                glow = range(0.48f, 0.88f),
                secondaryFormationCount = random.nextInt(2, 7),
                compositionRotation = range(-0.32f, 0.32f),
                horizonHeight = range(-2.0f, 3.0f)
            )
        }
    }
}

object RealmFamilySelector {

    private const val FAMILY_COUNT = 6

    fun landscape(destinationId: Int): LandscapeFamily =
        LandscapeFamily.values()[indexFor(destinationId, 0)]

    fun forest(destinationId: Int): ForestFamily =
        ForestFamily.values()[indexFor(destinationId, 1)]

    fun geometry(destinationId: Int): GeometryFamily =
        GeometryFamily.values()[indexFor(destinationId, 2)]

    fun indexFor(destinationId: Int, realm: Int): Int {
        require(destinationId >= 0) {
            "destinationId must not be negative"
        }

        // This seed is constant for this realm throughout the session.
        val sessionRandom = Random(
            RealmSeedSequence.seedFor(0, realm)
        )

        val offset = sessionRandom.nextInt(FAMILY_COUNT)

        // Both strides are coprime with six, so all six families
        // are visited before the sequence repeats.
        val stride = if (sessionRandom.nextBoolean()) 1 else 5

        return (offset + destinationId * stride)
            .mod(FAMILY_COUNT)
    }
}
