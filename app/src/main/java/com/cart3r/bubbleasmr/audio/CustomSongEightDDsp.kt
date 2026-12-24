package com.cart3r.bubbleasmr.audio

import kotlin.math.exp

/** Minimal adapter contract for the app's existing measured-KEMAR renderer. */
interface CustomSongSpatialRenderer {
    fun updateDirection(azimuthRadians: Double, elevationRadians: Double, frameCount: Int)
    fun processSample(input: Double)
    val leftOutput: Double
    val rightOutput: Double
    fun reset() {}
}

/**
 * Real-time spatializer for decoded user music. The existing KEMAR renderer is
 * reused; the built-in salsa experience retains its own DSP and journey clock.
 *
 * The stereo mid signal is spatialized as one coherent source. A restrained
 * mid/side component retains a little of the original song's stereo width.
 * Distance cues are intentionally subtle so retreat never makes the song vanish.
 * All state and scratch storage are retained; renderInto allocates nothing.
 */
class CustomSongEightDDsp(
    private val sampleRate: Int,
    private val renderer: CustomSongSpatialRenderer,
    private val journey: CustomSongEightDJourneyModel = CustomSongEightDJourneyModel()
) {
    private val position = CustomSongEightDJourneyModel.MutablePosition()
    private var elapsedFrames = 0L
    private var lowPassState = 0.0
    private var gain = DEFAULT_VOLUME.toDouble()
    private var targetGain = DEFAULT_VOLUME.toDouble()
    private var gainRampFrames = 0
    private var gainStep = 0.0
    @Volatile private var resetRequested = false

    init { require(sampleRate >= 8_000) }

    /** UI-thread safe; applied as a smooth ramp by the render thread. */
    @Volatile private var requestedVolume = DEFAULT_VOLUME
    fun setVolume(volume: Float) {
        requestedVolume = volume.coerceIn(0f, MAX_VOLUME)
    }

    /** Reset only when a new song is selected or playback is explicitly restarted. */
    fun resetJourney() {
        resetRequested = true
    }

    /**
     * Processes valid decoded stereo frames into binaural stereo output.
     * input/output arrays are reusable engine-owned buffers. No blocking or I/O.
     */
    fun renderInto(inputStereo: FloatArray, outputStereo: FloatArray, validFrames: Int) {
        require(validFrames >= 0 && validFrames * 2 <= inputStereo.size && validFrames * 2 <= outputStereo.size)
        if (resetRequested) {
            elapsedFrames = 0L
            lowPassState = 0.0
            renderer.reset()
            resetRequested = false
        }
        val commandVolume = requestedVolume
        if (commandVolume.toDouble() != targetGain) {
            targetGain = commandVolume.toDouble()
            gainRampFrames = (sampleRate * VOLUME_RAMP_SECONDS).toInt().coerceAtLeast(1)
            gainStep = (targetGain - gain) / gainRampFrames
        }

        val elapsedSeconds = elapsedFrames.toDouble() / sampleRate
        journey.writePositionAt(elapsedSeconds, position)
        renderer.updateDirection(position.azimuthRadians, position.elevationRadians, validFrames)

        val nearCutoffHz = 10_500.0
        val farCutoffHz = 7_600.0
        val cutoffHz = nearCutoffHz + (farCutoffHz - nearCutoffHz) * position.distance
        val lowPassAlpha = 1.0 - exp(-TWO_PI * cutoffHz / sampleRate)
        val distanceGain = 1.0 - 0.12 * position.distance
        val sideGain = STEREO_SIDE_PRESERVATION

        for (frame in 0 until validFrames) {
            if (gainRampFrames > 0) {
                gain += gainStep
                gainRampFrames--
                if (gainRampFrames == 0) gain = targetGain
            }
            val sampleIndex = frame * 2
            val left = inputStereo[sampleIndex].toDouble()
            val right = inputStereo[sampleIndex + 1].toDouble()
            val mid = (left + right) * 0.5
            val side = (left - right) * 0.5
            lowPassState += lowPassAlpha * (mid - lowPassState)
            renderer.processSample(lowPassState * distanceGain)
            val spatialLeft = renderer.leftOutput
            val spatialRight = renderer.rightOutput
            outputStereo[sampleIndex] = ((spatialLeft + side * sideGain) * gain).toFloat()
            outputStereo[sampleIndex + 1] = ((spatialRight - side * sideGain) * gain).toFloat()
        }

        val writtenSamples = validFrames * 2
        for (i in writtenSamples until outputStereo.size) outputStereo[i] = 0f
        elapsedFrames += validFrames.toLong()
    }

    companion object {
        const val DEFAULT_VOLUME = 0.045f
        const val MAX_VOLUME = 0.10f
        const val VOLUME_RAMP_SECONDS = 0.08
        const val STEREO_SIDE_PRESERVATION = 0.20
        private const val TWO_PI = 6.283185307179586
    }
}
