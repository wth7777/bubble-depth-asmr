package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Procedural rolling egg-shaker with smooth binaural orbit and slow near/far travel.
 * Uses a PhISEM-inspired overlapping collision model (not a literal STK port).
 * Owns no AudioTrack; renderInto() is allocation-free after construction.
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
    private var shellLowState = 0.0
    private var shellBodyState = 0.0
    private var roomLowState = 0.0
    // One deliberate hand stroke per quarter-note beat. Each stroke contains
    // a small, irregular cluster of bead impacts followed by a natural shell tail.
    private var strokeCountdown = 0
    private var collisionCountdown = 0
    private var collisionsRemaining = 0
    private var strokeIndex = 0
    private var strokeTail = 0.0
    private var currentStrokeVelocity = 0.0
    private val voiceEnvelope = DoubleArray(16)
    private val voiceDecay = DoubleArray(16)
    private var nextVoice = 0

    private val delayLine = DoubleArray(2_048)
    private var delayWrite = 0
    private var shadowLeft = 0.0
    private var shadowRight = 0.0
    private var pinnaLowLeft = 0.0
    private var pinnaLowRight = 0.0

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
                strokeCountdown = 0
                collisionCountdown = 0
                collisionsRemaining = 0
                strokeIndex = 0
                strokeTail = 0.0
                voiceEnvelope.fill(0.0)
            }
            active = command.enabled
            targetGain = if (command.enabled) command.volume else 0.0
            gainRampRemaining = (sampleRate * FADE_SECONDS).toInt()
            gainStep = (targetGain - gain) / gainRampRemaining.coerceAtLeast(1)
        }

        val twoPi = 2.0 * PI
        val orbitPeriod = sampleRate.toDouble() * ORBIT_SECONDS
        val distancePeriod = orbitPeriod * DISTANCE_CYCLE_ORBITS
        val maxDelay = sampleRate * 0.00062
        val highPassCoeff = exp(-twoPi * 1_100.0 / sampleRate)
        val shellLowAlpha = 1.0 - exp(-twoPi * 3_100.0 / sampleRate)
        val shellBodyAlpha = 1.0 - exp(-twoPi * 780.0 / sampleRate)
        val nearAlpha = 1.0 - exp(-twoPi * 17_000.0 / sampleRate)
        val farAlpha = 1.0 - exp(-twoPi * 3_700.0 / sampleRate)
        val pinnaFrontAlpha = 1.0 - exp(-twoPi * 5_800.0 / sampleRate)
        val pinnaBackAlpha = 1.0 - exp(-twoPi * 8_100.0 / sampleRate)
        val reflectionA = (sampleRate * 0.017).toInt().coerceIn(1, delayLine.size - 1)
        val reflectionB = (sampleRate * 0.029).toInt().coerceIn(1, delayLine.size - 1)
        val strokePeriod = sampleRate * 60.0 / SHAKER_BPM
        val strokeTailDecay = exp(-1.0 / (sampleRate * STROKE_TAIL_SECONDS))

        for (frame in 0 until frameCount) {
            if (gainRampRemaining > 0) {
                gain += gainStep
                gainRampRemaining--
                if (gainRampRemaining == 0) gain = targetGain
            } else gain = targetGain

            // Human-scale rhythm: one hand stroke per beat at 72 BPM. The three-
            // stroke phrase has a clear lead, a softer return, and a gentle answer.
            // Random timing/velocity variation prevents a rigid machine-like loop.
            if (strokeCountdown <= 0) {
                val phraseAccent = when (strokeIndex % 3) {
                    0 -> 0.98 // CHICK
                    1 -> 0.57 // ahh — softer return stroke
                    else -> 0.79 // CHUH
                }
                currentStrokeVelocity = phraseAccent * (0.92 + nextRandom() * 0.16)
                strokeTail = max(strokeTail, currentStrokeVelocity)
                collisionsRemaining = 7 + (nextRandom() * 4.0).toInt()
                collisionCountdown = 0
                val timingJitter = 0.975 + nextRandom() * 0.05
                strokeCountdown = (strokePeriod * timingJitter).toInt().coerceAtLeast(1)
                strokeIndex++
            }
            strokeCountdown--

            // Each hand movement contains a compact group of 7–10 bead impacts.
            // Impacts are irregularly spaced over roughly 150–220 ms, not streamed
            // continuously at audio-rate. Their short decays overlap naturally.
            if (collisionsRemaining > 0 && collisionCountdown <= 0) {
                val voice = nextVoice
                nextVoice = (nextVoice + 1) % voiceEnvelope.size
                val duration = (sampleRate * (0.032 + nextRandom() * 0.016)).toInt().coerceAtLeast(1)
                val withinStroke = collisionsRemaining.toDouble() / 10.0
                val impactShape = 0.72 + 0.28 * withinStroke
                voiceEnvelope[voice] = currentStrokeVelocity * impactShape * (0.48 + nextRandom() * 0.28)
                voiceDecay[voice] = exp(-5.0 / duration.toDouble())
                collisionsRemaining--
                collisionCountdown = (sampleRate * (0.014 + nextRandom() * 0.012)).toInt().coerceAtLeast(1)
            }
            if (collisionCountdown > 0) collisionCountdown--
            strokeTail *= strokeTailDecay

            randomState = randomState xor (randomState shl 13)
            randomState = randomState xor (randomState ushr 17)
            randomState = randomState xor (randomState shl 5)
            val white = ((randomState ushr 8) and 0x00FFFFFF).toDouble() / 8_388_607.5 - 1.0
            highPassState = highPassCoeff * (highPassState + white - previousNoise)
            previousNoise = white
            shellLowState += shellLowAlpha * (highPassState - shellLowState)
            shellBodyState += shellBodyAlpha * (shellLowState - shellBodyState)

            var collisionEnvelope = 0.0
            for (voice in voiceEnvelope.indices) {
                val envelope = voiceEnvelope[voice]
                collisionEnvelope += envelope
                voiceEnvelope[voice] = if (envelope > 0.00001) envelope * voiceDecay[voice] else 0.0
            }
            // A restrained gesture-following grain bed and longer shell tail bridge
            // strokes without turning the instrument into a constant fast flutter.
            val shaker = (shellLowState * collisionEnvelope * 0.78 +
                shellBodyState * collisionEnvelope * 0.34 +
                shellLowState * strokeTail * 0.10) * gain

            val orbitPhase = twoPi * (orbitSample.toDouble() / orbitPeriod)
            val azimuth = orbitPhase
            val elevation = 0.105 * sin(orbitPhase * 2.0 + 0.35)
            val lateral = sin(azimuth) * cos(elevation)
            val frontBack = cos(azimuth) * cos(elevation)

            // One complete near -> far -> near journey spans two orbits.
            val distancePhase = twoPi * (orbitSample.toDouble() / distancePeriod)
            val far = (1.0 - cos(distancePhase)) * 0.5
            val distanceGain = 1.0 - 0.34 * far
            val distanceAlpha = nearAlpha + (farAlpha - nearAlpha) * far

            // Early reflections become slightly more audible as the source recedes.
            delayLine[delayWrite] = shaker
            val readA = (delayWrite - reflectionA + delayLine.size) % delayLine.size
            val readB = (delayWrite - reflectionB + delayLine.size) % delayLine.size
            val room = delayLine[readA] * (0.035 + 0.045 * far) +
                delayLine[readB] * (0.018 + 0.030 * far)
            delayWrite++
            if (delayWrite == delayLine.size) delayWrite = 0
            roomLowState += distanceAlpha * (room - roomLowState)
            val spatialSource = (shaker + roomLowState) * distanceGain

            val leftDelay = max(0.0, lateral) * maxDelay
            val rightDelay = max(0.0, -lateral) * maxDelay
            val leftDelayed = readDelay(delayLine, delayWrite, leftDelay)
            val rightDelayed = readDelay(delayLine, delayWrite, rightDelay)
            // Blend direct source and delayed ear signal for continuous ITD cues.
            val directLeft = spatialSource + (leftDelayed - shaker) * 0.12
            val directRight = spatialSource + (rightDelayed - shaker) * 0.12
            val farSide = abs(lateral)
            val sideAlpha = nearAlpha + (farAlpha - nearAlpha) * farSide * farSide * 0.72
            val leftAlpha = if (lateral > 0.0) sideAlpha else distanceAlpha
            val rightAlpha = if (lateral < 0.0) sideAlpha else distanceAlpha
            shadowLeft += leftAlpha * (directLeft - shadowLeft)
            shadowRight += rightAlpha * (directRight - shadowRight)

            val backBlend = (1.0 - frontBack) * 0.5
            val pinnaAlpha = pinnaFrontAlpha + (pinnaBackAlpha - pinnaFrontAlpha) * backBlend
            pinnaLowLeft += pinnaAlpha * (shadowLeft - pinnaLowLeft)
            pinnaLowRight += pinnaAlpha * (shadowRight - pinnaLowRight)
            val notchDepth = 0.075 + 0.045 * abs(frontBack)
            val pinnaLeft = shadowLeft - (shadowLeft - pinnaLowLeft) * notchDepth
            val pinnaRight = shadowRight - (shadowRight - pinnaLowRight) * notchDepth
            val leftLevel = 0.96 - 0.055 * max(0.0, lateral)
            val rightLevel = 0.96 - 0.055 * max(0.0, -lateral)
            interleavedStereo[frame * 2] += (pinnaLeft * leftLevel).toFloat()
            interleavedStereo[frame * 2 + 1] += (pinnaRight * rightLevel).toFloat()
            orbitSample++
        }
    }

    private fun readDelay(buffer: DoubleArray, writeIndex: Int, delaySamples: Double): Double {
        val whole = delaySamples.toInt()
        val fraction = delaySamples - whole
        val a = (writeIndex - 1 - whole + buffer.size) % buffer.size
        val b = (a - 1 + buffer.size) % buffer.size
        return buffer[a] * (1.0 - fraction) + buffer[b] * fraction
    }

    private fun nextRandom(): Double {
        randomState = randomState xor (randomState shl 13)
        randomState = randomState xor (randomState ushr 17)
        randomState = randomState xor (randomState shl 5)
        return ((randomState ushr 8) and 0x00FFFFFF).toDouble() / 16_777_215.0
    }

    companion object {
        const val ORBIT_SECONDS = 35.0
        const val DISTANCE_CYCLE_ORBITS = 2.0
        const val SHAKER_BPM = 72.0
        const val STROKE_TAIL_SECONDS = 0.42
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5
    }
}
