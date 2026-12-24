package com.cart3r.bubbleasmr.audio

/** Adapter over the exact measured-KEMAR renderer already used by Stillwater 8D. */
class MitKemarCustomSongSpatialRenderer(
    dataset: MitKemarHrtfDataset,
    sampleRate: Int
) : CustomSongSpatialRenderer {
    private val delegate = HrtfBinauralRenderer(dataset, sampleRate)

    override val leftOutput: Double
        get() = delegate.leftOutput
    override val rightOutput: Double
        get() = delegate.rightOutput

    override fun updateDirection(azimuthRadians: Double, elevationRadians: Double, frameCount: Int) {
        delegate.updateDirection(azimuthRadians, elevationRadians, frameCount)
    }

    override fun processSample(input: Double) {
        delegate.processSample(input)
    }

    override fun reset() = delegate.reset()
}
