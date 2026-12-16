package com.cart3r.bubbleasmr.audio

/**
 * Starter binaural-beat preset catalogue.
 *
 * These are frequency presets, not promises of clinical or medical effects.
 */
object BinauralBeatPresets {

    enum class Band(val displayName: String) {
        DELTA("Delta"),
        THETA("Theta"),
        ALPHA("Alpha"),
        BETA("Beta")
    }

    data class Preset(
        val id: String,
        val name: String,
        val band: Band,
        val beatHz: Double,
        val carrierHz: Double = 400.0,
        val description: String
    )

    val all: List<Preset> = listOf(

        // DELTA: approximately 0.5–4 Hz
        Preset(
            "delta_05", "Deep Delta", Band.DELTA, 0.5,
            description = "Very slow beat"
        ),
        Preset(
            "delta_1", "Delta 1 Hz", Band.DELTA, 1.0,
            description = "Slow beat"
        ),
        Preset(
            "delta_2", "Delta 2 Hz", Band.DELTA, 2.0,
            description = "Slow beat"
        ),
        Preset(
            "delta_3", "Delta 3 Hz", Band.DELTA, 3.0,
            description = "Slow beat"
        ),
        Preset(
            "delta_4", "Delta 4 Hz", Band.DELTA, 4.0,
            description = "Upper delta edge"
        ),

        // THETA: approximately 4–8 Hz
        // This band receives the most preset variety.
        Preset(
            "theta_4", "Theta 4 Hz", Band.THETA, 4.0,
            description = "Lower theta edge"
        ),
        Preset(
            "theta_45", "Theta 4.5 Hz", Band.THETA, 4.5,
            description = "Gentle theta"
        ),
        Preset(
            "theta_5", "Theta 5 Hz", Band.THETA, 5.0,
            description = "Theta"
        ),
        Preset(
            "theta_6", "Theta Drift", Band.THETA, 6.0,
            description = "Default theta preset"
        ),
        Preset(
            "theta_5_low_220", "Theta 5 Hz · 220 Hz carrier", Band.THETA, 5.0,
            carrierHz = 220.0,
            description = "Lower carrier tone"
        ),
        Preset(
            "theta_6_low_220", "Theta 6 Hz · 220 Hz carrier", Band.THETA, 6.0,
            carrierHz = 220.0,
            description = "Lower carrier tone"
        ),
        Preset(
            "theta_7_low_220", "Theta 7 Hz · 220 Hz carrier", Band.THETA, 7.0,
            carrierHz = 220.0,
            description = "Lower carrier tone"
        ),
        Preset(
            "theta_65", "Theta 6.5 Hz", Band.THETA, 6.5,
            description = "Theta"
        ),
        Preset(
            "theta_75", "Theta 7.5 Hz", Band.THETA, 7.5,
            description = "Upper theta"
        ),

        // ALPHA: approximately 8–12 Hz
        Preset(
            "alpha_8", "Alpha 8 Hz", Band.ALPHA, 8.0,
            description = "Lower alpha edge"
        ),
        Preset(
            "alpha_10", "Alpha 10 Hz", Band.ALPHA, 10.0,
            description = "Mid alpha"
        ),
        Preset(
            "alpha_12", "Alpha 12 Hz", Band.ALPHA, 12.0,
            description = "Upper alpha edge"
        ),

        // BETA: approximately 12–30 Hz
        Preset(
            "beta_14", "Beta 14 Hz", Band.BETA, 14.0,
            description = "Low beta"
        ),
        Preset(
            "beta_16", "Beta 16 Hz", Band.BETA, 16.0,
            description = "Beta"
        ),
        Preset(
            "beta_20", "Beta 20 Hz", Band.BETA, 20.0,
            description = "Beta"
        ),
        Preset(
            "beta_26", "Beta 26 Hz", Band.BETA, 26.0,
            description = "High beta"
        ),
        Preset(
            "beta_30", "Beta 30 Hz", Band.BETA, 30.0,
            description = "Upper supported edge"
        )
    )

    val default: Preset
        get() = all.first { it.id == "theta_6" }
}
