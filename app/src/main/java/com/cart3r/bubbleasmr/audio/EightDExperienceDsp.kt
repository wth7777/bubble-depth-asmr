package com.cart3r.bubbleasmr.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Perceptual distance envelope for the 68-second 8D journey.
 *
 * The orbit remains unchanged: 24 s close orbit, 8 s recession, 24 s distant
 * orbit, 8 s approach, and a 4 s front hold. The envelope drives independent
 * direct-level, air-absorption and room-field cues; it is not a volume fade.
 */
internal object EightDDistanceModel {
    private const val ORBIT_SECONDS = 24.0
    private const val TRAVEL_SECONDS = 8.0
    private const val FAR_ORBIT_SECONDS = 24.0
    private const val FRONT_HOLD_SECONDS = 4.0
    const val JOURNEY_SECONDS = ORBIT_SECONDS * 2.0 + TRAVEL_SECONDS * 2.0 + FRONT_HOLD_SECONDS

    fun envelope(timeSeconds: Double): Double {
        val t = ((timeSeconds % JOURNEY_SECONDS) + JOURNEY_SECONDS) % JOURNEY_SECONDS
        return when {
            t < ORBIT_SECONDS -> 0.0
            t < ORBIT_SECONDS + TRAVEL_SECONDS ->
                smoothStep((t - ORBIT_SECONDS) / TRAVEL_SECONDS)
            t < ORBIT_SECONDS + TRAVEL_SECONDS + FAR_ORBIT_SECONDS -> 1.0
            t < ORBIT_SECONDS + TRAVEL_SECONDS + FAR_ORBIT_SECONDS + TRAVEL_SECONDS ->
                1.0 - smoothStep((t - ORBIT_SECONDS - TRAVEL_SECONDS - FAR_ORBIT_SECONDS) / TRAVEL_SECONDS)
            else -> 0.0
        }
    }

    /** Near-field direct sound remains clear; the distant direct path is ~16% level. */
    fun directGain(distance: Double): Double = 1.04 - 0.88 * distance.coerceIn(0.0, 1.0)

    /** The room field becomes dominant as the source recedes. */
    fun wetGain(distance: Double): Double = 0.16 + 0.84 * distance.coerceIn(0.0, 1.0)

    /** Two cascaded low-pass stages model progressive high-frequency air absorption. */
    fun firstStageCutoffHz(distance: Double): Double =
        12_500.0 - 9_000.0 * distance.coerceIn(0.0, 1.0)

    fun secondStageCutoffHz(distance: Double): Double =
        10_500.0 - 5_300.0 * distance.coerceIn(0.0, 1.0)

    /** Longer, darker late-field decay as the source moves farther away. */
    fun reverbFeedback(distance: Double, line: Int): Double {
        val index = line.coerceIn(0, 3)
        val near = when (index) { 0 -> 0.66; 1 -> 0.64; 2 -> 0.62; else -> 0.60 }
        val far = when (index) { 0 -> 0.76; 1 -> 0.74; 2 -> 0.72; else -> 0.70 }
        return near + (far - near) * distance.coerceIn(0.0, 1.0)
    }

    private fun smoothStep(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }
}

/**
 * Luminous Seed Diversity audio renderer.
 *
 * Decodes the seeded OGG Vorbis loop and routes it through the same
 * distance/reverb/HRTF pipeline as the previous synthesizer. The music loop
 * repeats independently of the camera orbit; the orbit only drives spatial
 * positioning (azimuth, elevation, distance) and the distance-dependent
 * filtering/reverb.
 *
 * renderInto is allocation-free after construction and does not own an
 * AudioTrack.
 */
class EightDExperienceDsp(
    private val sampleRate: Int = 44_100,
    hrtfDataset: MitKemarHrtfDataset,
    context: android.content.Context
) {
    private val hrtfRenderer = HrtfBinauralRenderer(hrtfDataset, sampleRate)
    private data class Command(val enabled: Boolean, val volume: Double)
    private val pending = AtomicReference<Command?>(Command(false, DEFAULT_VOLUME))
    private var active = false
    private var gain = 0.0
    private var targetGain = 0.0
    private var gainRampRemaining = 0
    private var gainStep = 0.0
    private var orbitSample = 0L

    // Decoded OGG loop (mono, 44.1 kHz) and read cursor.
    private val musicPcm = FloatArray(0)
    private var musicReadIndex = 0L

    // Filter/reverb state (unchanged from previous implementation).
    private var filterStage1 = 0.0
    private var filterStage2 = 0.0
    private var reverbLow = 0.0
    private val sourceDelay = DoubleArray(max(8192, (sampleRate * 0.22).toInt()))
    private var sourceWrite = 0
    private val combLengths = intArrayOf(0, 1, 2, 3).map { i ->
        (sampleRate * doubleArrayOf(0.083, 0.113, 0.149, 0.197)[i]).toInt().coerceAtLeast(64)
    }.toIntArray()
    private val combBuffers = Array(4) { DoubleArray(combLengths[it]) }
    private val combIndices = IntArray(4)
    private val combDamping = DoubleArray(4)

    init {
        require(sampleRate >= 8_000)
        decodeOggLoop(context)
    }

    /** Decode the bundled Ogg Vorbis loop into a mono FloatArray at 44.1 kHz. */
    private fun decodeOggLoop(context: android.content.Context) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context.resources.openRawResource(R.raw.seed_loop))

        val trackIndex = extractor.trackCount.indices.firstOrNull { i ->
            extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) == "audio/vorbis"
        } ?: throw IllegalStateException("No Vorbis track found in seed_loop.ogg")

        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)

        val codec = MediaCodec.createDecoderByType("audio/vorbis")
        codec.configure(format, null, null, 0)
        codec.start()

        val inputBuffers = codec.getInputBuffers()
        val outputBuffers = codec.getOutputBuffers()

        // 11 seconds @ 44.1 kHz mono = ~485,100 samples; allocate generously.
        val pcmBuffer = FloatArray(44100 * 12)
        var pcmIndex = 0
        var sawEos = false

        while (!sawEos) {
            val inputIndex = codec.dequeueInputBuffer(10000)
            if (inputIndex >= 0) {
                val inputBuffer = inputBuffers[inputIndex]
                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                if (sampleSize < 0) {
                    codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sawEos = true
                } else {
                    inputBuffer.queueSample(sampleSize, extractor.sampleTime)
                    codec.releaseInputBuffer(inputIndex, false)
                    extractor.advance()
                }
            }

            val outputIndex = codec.dequeueOutputBuffer(10000)
            if (outputIndex >= 0) {
                val outputBuffer = outputBuffers[outputIndex]
                val byteCount = outputBuffer.size()
                val byteArray = ByteArray(byteCount)
                outputBuffer.get(byteArray)

                // Convert 16-bit PCM to float.
                for (i in 0 until byteCount / 2) {
                    val sample = byteArray[i * 2].toInt() or (byteArray[i * 2 + 1] shl 8)
                    val signed = if (sample > 32767) sample - 65536 else sample
                    pcmBuffer[pcmIndex] = signed / 32768.0f
                    pcmIndex++
                }

                codec.releaseOutputBuffer(outputIndex, false)
                if ((outputBuffer.flags() and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    sawEos = true
                }
            }

            if (sawEos && outputIndex < 0) break
        }

        codec.stop()
        codec.release()
        extractor.release()

        // Trim to actual decoded length.
        musicPcm = pcmBuffer.copyOf(pcmIndex)
    }

    fun setEnabled(enabled: Boolean, volume: Float = DEFAULT_VOLUME.toFloat()) {
        pending.set(Command(enabled, volume.toDouble().coerceIn(0.0, MAX_VOLUME)))
    }

    fun renderInto(interleavedStereo: FloatArray, frameCount: Int) {
        require(frameCount >= 0 && frameCount * 2 <= interleavedStereo.size)
        val command = pending.getAndSet(null)
        if (command != null) {
            if (command.enabled && !active) {
                orbitSample = 0L
                musicReadIndex = 0
                sourceDelay.fill(0.0); sourceWrite = 0
                for (buffer in combBuffers) buffer.fill(0.0)
                combIndices.fill(0); combDamping.fill(0.0)
                filterStage1 = 0.0; filterStage2 = 0.0; reverbLow = 0.0
                hrtfRenderer.reset()
            }
            active = command.enabled
            targetGain = if (command.enabled) command.volume else 0.0
            gainRampRemaining = (sampleRate * FADE_SECONDS).toInt()
            gainStep = (targetGain - gain) / gainRampRemaining.coerceAtLeast(1)
        }

        val twoPi = 2.0 * PI
        val filterNearAlpha = 1.0 - exp(-twoPi * EightDDistanceModel.firstStageCutoffHz(0.0) / sampleRate)
        val filterFarAlpha = 1.0 - exp(-twoPi * EightDDistanceModel.firstStageCutoffHz(1.0) / sampleRate)
        val filterStage2NearAlpha = 1.0 - exp(-twoPi * EightDDistanceModel.secondStageCutoffHz(0.0) / sampleRate)
        val filterStage2FarAlpha = 1.0 - exp(-twoPi * EightDDistanceModel.secondStageCutoffHz(1.0) / sampleRate)
        val reverbDampNearAlpha = 1.0 - exp(-twoPi * 4_200.0 / sampleRate)
        val reverbDampFarAlpha = 1.0 - exp(-twoPi * 1_900.0 / sampleRate)
        val reverbLowNearAlpha = 1.0 - exp(-twoPi * 2_800.0 / sampleRate)
        val reverbLowFarAlpha = 1.0 - exp(-twoPi * 1_100.0 / sampleRate)
        val earlyA = (sampleRate * 0.037).toInt()
        val earlyB = (sampleRate * 0.059).toInt()
        val earlyC = (sampleRate * 0.083).toInt()

        // Select and smoothly morph measured KEMAR HRIRs once per PCM block.
        // The trajectory is head-relative: front=0, right=+90°, rear=180°.
        val blockJourneyTime = (orbitSample.toDouble() / sampleRate) % JOURNEY_SECONDS
        val blockFarTravelEnd = ORBIT_SECONDS + DISTANCE_TRAVEL_SECONDS
        val blockFarOrbitEnd = blockFarTravelEnd + ORBIT_SECONDS
        val blockAzimuth = when {
            blockJourneyTime < ORBIT_SECONDS -> twoPi * blockJourneyTime / ORBIT_SECONDS
            blockJourneyTime < blockFarTravelEnd -> 0.0
            blockJourneyTime < blockFarOrbitEnd -> twoPi * (blockJourneyTime - blockFarTravelEnd) / ORBIT_SECONDS
            else -> 0.0
        }
        val blockElevation = ELEVATION_SWING_RADIANS * sin(blockAzimuth * 2.0)
        hrtfRenderer.updateDirection(blockAzimuth, blockElevation, frameCount)

        for (frame in 0 until frameCount) {
            if (gainRampRemaining > 0) {
                gain += gainStep
                gainRampRemaining--
                if (gainRampRemaining == 0) gain = targetGain
            } else gain = targetGain

            // Read PCM sample from the seeded OGG loop.
            val pcmSample = musicPcm[musicReadIndex.toInt()]
            musicReadIndex = (musicReadIndex + 1) % musicPcm.size

            // Distance/reverb filter chain (unchanged from previous implementation).
            filterStage1 += cutoffAlpha * (pcmSample - filterStage1)
            filterStage2 += cutoffStage2Alpha * (filterStage1 - filterStage2)
            val distanceFiltered = filterStage2

            sourceDelay[sourceWrite] = distanceFiltered
            val tapA = sourceDelay[(sourceWrite - earlyA + sourceDelay.size) % sourceDelay.size]
            val tapB = sourceDelay[(sourceWrite - earlyB + sourceDelay.size) % sourceDelay.size]
            val tapC = sourceDelay[(sourceWrite - earlyC + sourceDelay.size) % sourceDelay.size]
            val early = tapA * 0.028 + tapB * 0.020 + tapC * 0.014

            var diffuse = 0.0
            for (comb in 0 until 4) {
                val index = combIndices[comb]
                val delayed = combBuffers[comb][index]
                combDamping[comb] += reverbDampAlpha * (delayed - combDamping[comb])
                val feedback = EightDDistanceModel.reverbFeedback(far, comb)
                val roomSend = 0.075 + 0.035 * far
                combBuffers[comb][index] = distanceFiltered * roomSend + combDamping[comb] * feedback
                combIndices[comb] = if (index + 1 == combBuffers[comb].size) 0 else index + 1
                diffuse += delayed * 0.25
            }
            val reverbLowAlpha = reverbLowNearAlpha + (reverbLowFarAlpha - reverbLowNearAlpha) * far
            reverbLow += reverbLowAlpha * (diffuse - reverbLow)
            val room = early * (0.85 + 0.30 * far) + reverbLow
            val monoSpatial = distanceFiltered * dryGain + room * wetGain
            sourceWrite++; if (sourceWrite == sourceDelay.size) sourceWrite = 0

            // Measured 128-tap KEMAR HRIR convolution supplies the actual
            // direction-dependent ITD, ILD and pinna spectral cues.
            hrtfRenderer.processSample(monoSpatial)
            val outL = hrtfRenderer.leftOutput * gain
            val outR = hrtfRenderer.rightOutput * gain
            interleavedStereo[frame * 2] += outL.toFloat()
            interleavedStereo[frame * 2 + 1] += outR.toFloat()
            orbitSample++
        }
    }

    companion object {
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5

        const val ORBIT_SECONDS = 24.0
        const val DISTANCE_TRAVEL_SECONDS = 8.0
        const val FRONT_HOLD_SECONDS = 4.0
        private const val ELEVATION_SWING_RADIANS = 0.13962634016 // ±8°
        const val JOURNEY_SECONDS = ORBIT_SECONDS * 2.0 + DISTANCE_TRAVEL_SECONDS * 2.0 + FRONT_HOLD_SECONDS
    }
}
