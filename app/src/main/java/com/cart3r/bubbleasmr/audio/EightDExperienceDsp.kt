package com.cart3r.bubbleasmr.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.util.concurrent.atomic.AtomicReference
import android.media.AudioFormat
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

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

    fun directGain(distance: Double): Double = 1.04 - 0.88 * distance.coerceIn(0.0, 1.0)

    fun wetGain(distance: Double): Double = 0.16 + 0.84 * distance.coerceIn(0.0, 1.0)

    fun firstStageCutoffHz(distance: Double): Double =
        12_500.0 - 9_000.0 * distance.coerceIn(0.0, 1.0)

    fun secondStageCutoffHz(distance: Double): Double =
        10_500.0 - 5_300.0 * distance.coerceIn(0.0, 1.0)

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

class EightDExperienceDsp(
    private val sampleRate: Int = 44_100,
    hrtfDataset: MitKemarHrtfDataset,
    context: android.content.Context
) {
    private val hrtfRenderer = HrtfBinauralRenderer(hrtfDataset, sampleRate)
    private val musicPcm: FloatArray
    private var musicReadIndex = 0L

    private data class Command(
        val enabled: Boolean,
        val volume: Double
    )

    private val pending = AtomicReference<Command?>(
        Command(false, DEFAULT_VOLUME)
    )
    private var active = false
    private var gain = 0.0
    private var targetGain = 0.0
    private var gainRampRemaining = 0
    private var gainStep = 0.0
    private var orbitSample = 0L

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
        musicPcm = decodeOggLoop(context)
        check(musicPcm.isNotEmpty()) {
            "8D Experience music loop decoded to an empty PCM buffer"
        }
    }

    private fun decodeOggLoop(context: Context): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
        context.resources.openRawResourceFd(
            com.cart3r.bubbleasmr.R.raw.seed_loop
        ).use { asset ->
            extractor.setDataSource(
                asset.fileDescriptor,
                asset.startOffset,
                asset.length
            )
        }

        val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index)
                .getString(MediaFormat.KEY_MIME)
                ?.startsWith("audio/") == true
        } ?: throw IllegalStateException(
            "No audio track found in seed_loop.ogg"
        )

        extractor.selectTrack(trackIndex)
        val inputFormat = extractor.getTrackFormat(trackIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalStateException("Missing audio MIME type")

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        val decoded = ArrayList<Float>()
        val info = MediaCodec.BufferInfo()

        var inputEos = false
        var outputEos = false
        var outputSampleRate = sampleRate
        var outputChannels = 1
        var outputEncoding = AudioFormat.ENCODING_PCM_16BIT
        var idleIterations = 0

        while (!outputEos) {
            var madeProgress = false

            if (!inputEos) {
                val inputIndex = codec.dequeueInputBuffer(10_000)

                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException(
                            "Decoder returned a null input buffer"
                        )

                    inputBuffer.clear()
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)

                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputEos = true
                    } else {
                        val presentationTime = extractor.sampleTime

                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            sampleSize,
                            presentationTime,
                            0
                        )

                        extractor.advance()
                    }

                    madeProgress = true
                }
            }

            when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat

                    outputSampleRate = format.getInteger(
                        MediaFormat.KEY_SAMPLE_RATE
                    )

                    outputChannels = format.getInteger(
                        MediaFormat.KEY_CHANNEL_COUNT
                    )

                    outputEncoding =
                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }

                    check(outputSampleRate in 8_000..192_000)
                    check(outputChannels in 1..8)
                    check(
                        outputEncoding == AudioFormat.ENCODING_PCM_16BIT ||
                        outputEncoding == AudioFormat.ENCODING_PCM_FLOAT
                    ) {
                        "Unsupported decoded PCM encoding: $outputEncoding"
                    }

                    madeProgress = true
                }

                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    madeProgress = true
                }

                else -> {
                    if (outputIndex >= 0) {
                        try {
                            if (info.size > 0) {
                                val outputBuffer = codec.getOutputBuffer(outputIndex)
                                    ?: throw IllegalStateException(
                                        "Decoder returned a null output buffer"
                                    )

                                val bytesPerSample =
                                    if (outputEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                        4
                                    } else {
                                        2
                                    }

                                val frameBytes = bytesPerSample * outputChannels

                                check(info.size % frameBytes == 0) {
                                    "Decoded PCM contains an incomplete audio frame"
                                }

                                val buffer = outputBuffer.duplicate()
                                    .order(ByteOrder.LITTLE_ENDIAN)

                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)

                                val frameCount = info.size / frameBytes

                                check(decoded.size.toLong() + frameCount <=
                                    outputSampleRate.toLong() * 30L) {
                                    "Decoded 8D loop exceeds 30 seconds"
                                }

                                repeat(frameCount) {
                                    var mixed = 0.0
                                    repeat(outputChannels) {
                                        val value =
                                            if (outputEncoding ==
                                                AudioFormat.ENCODING_PCM_FLOAT
                                            ) {
                                                buffer.float.toDouble()
                                            } else {
                                                buffer.short.toDouble() / 32768.0
                                            }

                                        mixed += value
                                    }

                                    decoded.add(
                                        (mixed / outputChannels)
                                            .coerceIn(-1.0, 1.0)
                                            .toFloat()
                                    )
                                }
                            }

                            if ((info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            ) {
                                outputEos = true
                            }

                            madeProgress = true
                        } finally {
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (madeProgress) {
                idleIterations = 0
            } else {
                idleIterations++
                check(idleIterations < 1_000) {
                    "Timed out while decoding seed_loop.ogg"
                }
            }
        }

        check(decoded.isNotEmpty()) {
            "seed_loop.ogg produced no decoded audio"
        }

        // Convert decoder output to the engine's sample rate.
        if (outputSampleRate == sampleRate) {
            return FloatArray(decoded.size) { decoded[it] }
        }

        val outputCount = (
            decoded.size.toLong() * sampleRate / outputSampleRate
        ).toInt()

        check(outputCount > 0)

        return FloatArray(outputCount) { index ->
            val sourcePosition =
                index.toDouble() * outputSampleRate / sampleRate

            val first = sourcePosition.toInt()
                .coerceIn(0, decoded.lastIndex)

            val second = (first + 1).coerceAtMost(decoded.lastIndex)
            val fraction = sourcePosition - first

            (
                decoded[first] * (1.0 - fraction) +
                decoded[second] * fraction
            ).toFloat()
        }
    } finally {
        try {
            codec?.stop()
        } catch (_: Exception) {
            // Decoder may not have reached the started state.
        }

        try {
            codec?.release()
        } catch (_: Exception) {
            // Continue releasing the extractor.
        }

        extractor.release()
    }
}

    private fun nextMusicSample(): Double {
        val size = musicPcm.size
        if (size == 0) return 0.0

        val crossfadeFrames = minOf(
            (sampleRate * 0.020).toInt(),
            size / 4
        )

        val index = musicReadIndex.toInt().coerceIn(0, size - 1)
        val tailStart = size - crossfadeFrames

        val sample = if (
            crossfadeFrames > 1 &&
            index >= tailStart
        ) {
            val fadePosition = index - tailStart
            val progress = fadePosition.toDouble() /
                (crossfadeFrames - 1).toDouble()

            val tail = musicPcm[index].toDouble()
            val head = musicPcm[fadePosition].toDouble()
            tail * (1.0 - progress) + head * progress
        } else {
            musicPcm[index].toDouble()
        }

        musicReadIndex++

        if (musicReadIndex >= size) {
            musicReadIndex = crossfadeFrames.toLong()
        }

        return sample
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

            val pcmSample = nextMusicSample()

            val journeyTime = (orbitSample.toDouble() / sampleRate) % JOURNEY_SECONDS
            val far = EightDDistanceModel.envelope(journeyTime)
            val dryGain = EightDDistanceModel.directGain(far)
            val wetGain = EightDDistanceModel.wetGain(far)
            val cutoffAlpha = filterNearAlpha + (filterFarAlpha - filterNearAlpha) * far
            val cutoffStage2Alpha = filterStage2NearAlpha + (filterStage2FarAlpha - filterStage2NearAlpha) * far
            val reverbDampAlpha = reverbDampNearAlpha + (reverbDampFarAlpha - reverbDampNearAlpha) * far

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
        private const val ELEVATION_SWING_RADIANS = 0.13962634016
        const val JOURNEY_SECONDS = ORBIT_SECONDS * 2.0 + DISTANCE_TRAVEL_SECONDS * 2.0 + FRONT_HOLD_SECONDS
    }
}
