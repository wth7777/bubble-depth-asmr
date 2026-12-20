package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Standalone 8D seed-shaker source for Stillwater's existing stereo render thread.
 * Uses an analytical binaural model (interaural delay, frequency-dependent head
 * shadow and restrained pinna coloration). It owns no AudioTrack and never alters
 * the independent binaural-tone synthesizer or its presets. A measured HRIR data
 * set can replace this filter stage without changing the control surface.
 *
 * renderInto() is block-based and allocation-free after construction.
 */
class EightDExperienceDsp(private val sampleRate: Int = 44_100) {
    private data class Command(val enabled: Boolean, val volume: Double)
    private val pending = AtomicReference<Command?>(Command(false, DEFAULT_VOLUME))
    private var active = false
    private var gain = 0.0
    private var targetGain = 0.0
    private var gainRampRemaining = 0
    private var gainStep = 0.0
    private var orbitSample = 0L
    private var randomState = 0x61C88647
    private var previousNoise = 0.0
    private var highPassState = 0.0
    private var noiseLow = 0.0
    private var grainSamplesRemaining = 0
    private var grainEnvelope = 0.0
    private var grainDurationSamples = 0
    private var grainAgeSamples = 0
    private var grainLevel = 0.0
    private var grainsRemainingInStroke = 0
    private var samplesUntilGrain = 0
    private var samplesUntilStroke = (sampleRate * 1.15).toInt()
    private val delayLeft = DoubleArray(64)
    private val delayRight = DoubleArray(64)
    private var delayWrite = 0
    private var shadowLeft = 0.0
    private var shadowRight = 0.0
    private var pinnaLowLeft = 0.0
    private var pinnaLowRight = 0.0
    private var lastAzimuth = 0.0
    private var lastElevation = 0.0

    init { require(sampleRate >= 8_000) }

    fun setEnabled(enabled: Boolean, volume: Float = DEFAULT_VOLUME.toFloat()) {
        pending.set(Command(enabled, volume.toDouble().coerceIn(0.0, MAX_VOLUME)))
    }

    fun renderInto(interleavedStereo: FloatArray, frameCount: Int) {
        require(frameCount >= 0 && frameCount * 2 <= interleavedStereo.size)
        val command = pending.getAndSet(null)
        if (command != null) {
            if (command.enabled && !active) {
                orbitSample = 0L
                samplesUntilStroke = (sampleRate * 0.85).toInt()
                grainsRemainingInStroke = 0
            }
            active = command.enabled
            targetGain = if (command.enabled) command.volume else 0.0
            gainRampRemaining = (sampleRate * FADE_SECONDS).toInt()
            gainStep = (targetGain - gain) / gainRampRemaining.coerceAtLeast(1)
        }

        val twoPi = 2.0 * PI
        val orbitPeriod = sampleRate.toDouble() * ORBIT_SECONDS
        val maxDelay = sampleRate * 0.00062
        val noiseHighPassCoeff = exp(-twoPi * 1_350.0 / sampleRate)
        val noiseLowPass = 1.0 - exp(-twoPi * 7_800.0 / sampleRate)
        val pinnaFrontAlpha = 1.0 - exp(-twoPi * 5_800.0 / sampleRate)
        val pinnaBackAlpha = 1.0 - exp(-twoPi * 8_100.0 / sampleRate)
        val nearAlpha = 1.0 - exp(-twoPi * 18_000.0 / sampleRate)
        val farAlphaAt6500 = 1.0 - exp(-twoPi * 6_500.0 / sampleRate)

        for (frame in 0 until frameCount) {
            if (gainRampRemaining > 0) {
                gain += gainStep
                gainRampRemaining--
                if (gainRampRemaining == 0) gain = targetGain
            } else gain = targetGain

            if (samplesUntilStroke <= 0) {
                grainsRemainingInStroke = 5 + nextRandomInt(5)
                samplesUntilGrain = 0
                samplesUntilStroke = (sampleRate * (1.35 + nextRandom() * 1.05)).toInt()
            }
            samplesUntilStroke--
            if (grainsRemainingInStroke > 0 && samplesUntilGrain <= 0 && grainSamplesRemaining <= 0) {
                grainSamplesRemaining = (sampleRate * (0.018 + nextRandom() * 0.026)).toInt()
                grainEnvelope = 0.0
                grainDurationSamples = grainSamplesRemaining.coerceAtLeast(1)
                grainAgeSamples = 0
                grainLevel = 0.30 + nextRandom() * 0.25
                grainsRemainingInStroke--
                samplesUntilGrain = (sampleRate * (0.012 + nextRandom() * 0.024)).toInt()
            }
            samplesUntilGrain--

            randomState = randomState xor (randomState shl 13)
            randomState = randomState xor (randomState ushr 17)
            randomState = randomState xor (randomState shl 5)
            val white = ((randomState ushr 8) and 0x00FFFFFF).toDouble() / 8_388_607.5 - 1.0
            highPassState = noiseHighPassCoeff * (highPassState + white - previousNoise)
            previousNoise = white
            noiseLow += noiseLowPass * (highPassState - noiseLow)
            val grain = if (grainSamplesRemaining > 0) {
                val attack = (grainAgeSamples.toDouble() / (sampleRate * 0.002)).coerceIn(0.0, 1.0)
                val release = exp(-5.0 * grainAgeSamples / grainDurationSamples.toDouble())
                grainEnvelope = attack * release
                val value = noiseLow * grainEnvelope * grainLevel
                grainAgeSamples++
                grainSamplesRemaining--
                value
            } else 0.0
            val source = grain * gain * 1.0

            val phase = twoPi * (orbitSample.toDouble() / orbitPeriod)
            val azimuth = phase
            val elevation = 0.105 * sin(phase * 2.0 + 0.35)
            lastAzimuth += (azimuth - lastAzimuth) * 0.0008
            lastElevation += (elevation - lastElevation) * 0.0008
            val lateral = sin(lastAzimuth) * cos(lastElevation)
            val frontBack = cos(lastAzimuth) * cos(lastElevation)
            val leftDelay = max(0.0, lateral) * maxDelay
            val rightDelay = max(0.0, -lateral) * maxDelay

            delayLeft[delayWrite] = source
            delayRight[delayWrite] = source
            val delayedLeft = readDelay(delayLeft, delayWrite, leftDelay)
            val delayedRight = readDelay(delayRight, delayWrite, rightDelay)
            delayWrite++
            if (delayWrite == delayLeft.size) delayWrite = 0

            val farSide = abs(lateral)
            val farAlpha = nearAlpha + (farAlphaAt6500 - nearAlpha) * farSide * farSide
            val leftAlpha = if (lateral > 0.0) farAlpha else nearAlpha
            val rightAlpha = if (lateral < 0.0) farAlpha else nearAlpha
            shadowLeft += leftAlpha * (delayedLeft - shadowLeft)
            shadowRight += rightAlpha * (delayedRight - shadowRight)

            val backBlend = (1.0 - frontBack) * 0.5
            val pinnaAlpha = pinnaFrontAlpha + (pinnaBackAlpha - pinnaFrontAlpha) * backBlend
            pinnaLowLeft += pinnaAlpha * (shadowLeft - pinnaLowLeft)
            pinnaLowRight += pinnaAlpha * (shadowRight - pinnaLowRight)
            val notchDepth = 0.075 + 0.045 * abs(frontBack)
            val pinnaLeft = shadowLeft - (shadowLeft - pinnaLowLeft) * notchDepth
            val pinnaRight = shadowRight - (shadowRight - pinnaLowRight) * notchDepth
            val leftLevel = 0.94 - 0.045 * max(0.0, lateral)
            val rightLevel = 0.94 - 0.045 * max(0.0, -lateral)
            interleavedStereo[frame * 2] += (pinnaLeft * leftLevel).toFloat()
            interleavedStereo[frame * 2 + 1] += (pinnaRight * rightLevel).toFloat()
            orbitSample++
        }
    }

    private fun readDelay(buffer: DoubleArray, writeIndex: Int, delaySamples: Double): Double {
        val whole = delaySamples.toInt()
        val fraction = delaySamples - whole
        val a = (writeIndex - whole + buffer.size) % buffer.size
        val b = (a - 1 + buffer.size) % buffer.size
        return buffer[a] * (1.0 - fraction) + buffer[b] * fraction
    }

    private fun nextRandom(): Double {
        randomState = randomState xor (randomState shl 13)
        randomState = randomState xor (randomState ushr 17)
        randomState = randomState xor (randomState shl 5)
        return ((randomState ushr 8) and 0x00FFFFFF).toDouble() / 16_777_215.0
    }

    private fun nextRandomInt(bound: Int): Int = (nextRandom() * bound).toInt().coerceIn(0, bound - 1)

    companion object {
        const val ORBIT_SECONDS = 35.0
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5
    }
}
