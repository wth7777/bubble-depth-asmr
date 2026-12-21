package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Warm, continuously sustained ambient synthesizer pad with slow binaural orbit
 * and near/far travel. The source is a small, softly filtered analog-style voice
 * bank rather than a stack of exposed upper-register sine partials. No strikes,
 * plucks, bell modes, rhythmic gates, or short resonant envelopes are used.
 *
 * renderInto is allocation-free after construction and does not own an AudioTrack.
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

    // Five continuously sustained voices form a soft, evolving ambient chord.
    // The A-based source register is raised by two octaves (A1 -> A3), while
    // chord-specific voicings move smoothly through the progression below.
    private val frequencies = doubleArrayOf(220.0, 277.1826, 329.6276, 440.0, 493.8833)
    private val amplitudes = doubleArrayOf(0.34, 0.24, 0.19, 0.13, 0.085)
    private val phases = DoubleArray(frequencies.size)
    private val detuneCents = doubleArrayOf(-1.25, 0.8, -0.55, 1.1, -0.7)

    private var lfoA = 0.0
    private var lfoB = 0.0
    private var lfoC = 0.0
    private var lfoD = 0.0
    private var noiseState = 0x4B1D2A37
    private var noiseLow = 0.0
    private var noiseMid = 0.0
    private var noiseAirState = 0.0
    private var filterStage1 = 0.0
    private var filterStage2 = 0.0
    private var chorusStateL = 0.0
    private var chorusStateR = 0.0

    // Longer, lightly fed-back delay lines provide diffuse space without the
    // short, high-feedback comb resonances that can colour a pad like metal.
    private val sourceDelay = DoubleArray(max(8192, (sampleRate * 0.22).toInt()))
    private var sourceWrite = 0
    private val combLengths = intArrayOf(0, 1, 2, 3).map { i ->
        (sampleRate * doubleArrayOf(0.071, 0.097, 0.131, 0.173)[i]).toInt().coerceAtLeast(64)
    }.toIntArray()
    private val combBuffers = Array(4) { DoubleArray(combLengths[it]) }
    private val combIndices = IntArray(4)
    private val combDamping = DoubleArray(4)
    private var reverbLow = 0.0
    private var pinnaLowL = 0.0
    private var pinnaLowR = 0.0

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
                phases.fill(0.0)
                lfoA = 0.0; lfoB = 0.0; lfoC = 0.0; lfoD = 0.0
                sourceDelay.fill(0.0); sourceWrite = 0
                for (buffer in combBuffers) buffer.fill(0.0)
                combIndices.fill(0); combDamping.fill(0.0)
                filterStage1 = 0.0; filterStage2 = 0.0; reverbLow = 0.0
                pinnaLowL = 0.0; pinnaLowR = 0.0
                chorusStateL = 0.0; chorusStateR = 0.0
                noiseLow = 0.0; noiseMid = 0.0; noiseAirState = 0.0
            }
            active = command.enabled
            targetGain = if (command.enabled) command.volume else 0.0
            gainRampRemaining = (sampleRate * FADE_SECONDS).toInt()
            gainStep = (targetGain - gain) / gainRampRemaining.coerceAtLeast(1)
        }

        val twoPi = 2.0 * PI
        val lfoAInc = twoPi * 0.019 / sampleRate
        val lfoBInc = twoPi * 0.031 / sampleRate
        val lfoCInc = twoPi * 0.011 / sampleRate
        val lfoDInc = twoPi * 0.007 / sampleRate
        // The old 1.05 kHz near cutoff made even the close synth sound muffled.
        // Open the near field while retaining a softer, darker distant spectrum.
        val filterNearAlpha = 1.0 - exp(-twoPi * 5_200.0 / sampleRate)
        val filterFarAlpha = 1.0 - exp(-twoPi * 1_850.0 / sampleRate)
        val filterStage2Alpha = 1.0 - exp(-twoPi * 3_600.0 / sampleRate)
        val reverbDampAlpha = 1.0 - exp(-twoPi * 1_850.0 / sampleRate)
        val reverbLowNearAlpha = 1.0 - exp(-twoPi * 1_150.0 / sampleRate)
        val reverbLowFarAlpha = 1.0 - exp(-twoPi * 760.0 / sampleRate)
        val pinnaFrontAlpha = 1.0 - exp(-twoPi * 4_800.0 / sampleRate)
        val pinnaBackAlpha = 1.0 - exp(-twoPi * 6_200.0 / sampleRate)
        val earlyA = (sampleRate * 0.037).toInt()
        val earlyB = (sampleRate * 0.059).toInt()
        val earlyC = (sampleRate * 0.083).toInt()
        val noiseLowAlpha = 1.0 - exp(-twoPi * 420.0 / sampleRate)
        val noiseMidAlpha = 1.0 - exp(-twoPi * 1_450.0 / sampleRate)
        val noiseAirAlpha = 1.0 - exp(-twoPi * 3_800.0 / sampleRate)

        for (frame in 0 until frameCount) {
            if (gainRampRemaining > 0) {
                gain += gainStep
                gainRampRemaining--
                if (gainRampRemaining == 0) gain = targetGain
            } else gain = targetGain

            lfoA += lfoAInc; if (lfoA >= twoPi) lfoA -= twoPi
            lfoB += lfoBInc; if (lfoB >= twoPi) lfoB -= twoPi
            lfoC += lfoCInc; if (lfoC >= twoPi) lfoC -= twoPi
            lfoD += lfoDInc; if (lfoD >= twoPi) lfoD -= twoPi
            val driftA = sin(lfoA)
            val driftB = sin(lfoB + 1.17)
            val driftC = sin(lfoC + 2.31)
            val driftD = sin(lfoD + 0.61)

            // Four-chord progression spans the complete 108-second spatial
            // journey. Each chord holds, then voice-leads into the next over
            // its final 22%; frequencies are interpolated logarithmically so
            // pitch glides are smooth and phase remains continuous.
            val journeyPhase = (orbitSample.toDouble() / (sampleRate.toDouble() * JOURNEY_SECONDS)) % 1.0
            val chordPosition = journeyPhase * CHORDS.size
            val chordIndex = chordPosition.toInt().coerceIn(0, CHORDS.lastIndex)
            val chordProgress = chordPosition - chordIndex
            val chordBlend = smoothStep((chordProgress - 0.76) / 0.24)
            val nextChord = (chordIndex + 1) % CHORDS.size
            var voiceMix = 0.0
            for (voice in frequencies.indices) {
                val fromHz = CHORDS[chordIndex][voice]
                val toHz = CHORDS[nextChord][voice]
                val chordHz = exp(kotlin.math.ln(fromHz) +
                    (kotlin.math.ln(toHz) - kotlin.math.ln(fromHz)) * chordBlend)
                val voiceMotion = 1.0 + 0.00022 * driftA +
                    detuneCents[voice] * 0.00057762265 + 0.00009 * driftB * ((voice % 3) - 1)
                phases[voice] += twoPi * chordHz * voiceMotion / sampleRate
                if (phases[voice] >= twoPi) phases[voice] -= twoPi
                val phase = phases[voice] / twoPi
                val phaseStep = chordHz * voiceMotion / sampleRate
                val saw = 2.0 * phase - 1.0 - polyBlep(phase, phaseStep)
                val slowBalance = 1.0 + 0.045 * driftB * ((voice % 3) - 1) +
                    0.028 * driftC * ((voice % 2) * 2 - 1)
                voiceMix += saw * amplitudes[voice] * slowBalance
            }

            // Soft breath noise is filtered and kept well below the tonal bed.
            noiseState = noiseState xor (noiseState shl 13)
            noiseState = noiseState xor (noiseState ushr 17)
            noiseState = noiseState xor (noiseState shl 5)
            val white = ((noiseState ushr 8) and 0x00FFFFFF).toDouble() / 8_388_607.5 - 1.0
            noiseLow += noiseLowAlpha * (white - noiseLow)
            noiseMid += noiseMidAlpha * (white - noiseMid)
            noiseAirState += noiseAirAlpha * (white - noiseAirState)
            val breath = (noiseMid - noiseLow) * (0.0045 + 0.0025 * ((driftD + 1.0) * 0.5))
            val air = (noiseAirState - noiseMid) * 0.0012
            val slowSwell = 0.86 + 0.075 * driftC + 0.035 * driftD
            val rawPad = voiceMix * slowSwell + breath + air

            // One coordinated journey: depart from the front and recede during
            // the first 16%, remain distant while orbiting, then return toward
            // the front and finish close. There is no independent distance loop.
            val azimuth = twoPi * journeyPhase
            val elevation = 0.10 * sin(azimuth * 2.0 + 0.42)
            val lateral = sin(azimuth) * cos(elevation)
            val frontBack = cos(azimuth) * cos(elevation)
            val recede = smoothStep(journeyPhase / 0.16)
            val approach = smoothStep((journeyPhase - 0.70) / 0.30)
            val far = (recede * (1.0 - approach)).coerceIn(0.0, 1.0)
            val near = 1.0 - far
            val dryGain = 1.0 - 0.80 * far
            val wetGain = 0.075 + 0.36 * far
            val cutoffAlpha = filterNearAlpha + (filterFarAlpha - filterNearAlpha) * far
            filterStage1 += cutoffAlpha * (rawPad - filterStage1)
            filterStage2 += filterStage2Alpha * (filterStage1 - filterStage2)
            val distanceFiltered = filterStage2

            sourceDelay[sourceWrite] = distanceFiltered
            val tapA = sourceDelay[(sourceWrite - earlyA + sourceDelay.size) % sourceDelay.size]
            val tapB = sourceDelay[(sourceWrite - earlyB + sourceDelay.size) % sourceDelay.size]
            val tapC = sourceDelay[(sourceWrite - earlyC + sourceDelay.size) % sourceDelay.size]
            val early = tapA * 0.018 + tapB * 0.013 + tapC * 0.009

            // Longer delay times and lower feedback keep the room diffuse rather
            // than producing short metallic comb resonances.
            var diffuse = 0.0
            for (comb in 0 until 4) {
                val index = combIndices[comb]
                val delayed = combBuffers[comb][index]
                combDamping[comb] += reverbDampAlpha * (delayed - combDamping[comb])
                val feedback = when (comb) { 0 -> 0.43; 1 -> 0.39; 2 -> 0.41; else -> 0.36 }
                combBuffers[comb][index] = distanceFiltered * 0.105 + combDamping[comb] * feedback
                combIndices[comb] = if (index + 1 == combBuffers[comb].size) 0 else index + 1
                diffuse += delayed * 0.25
            }
            val reverbLowAlpha = reverbLowNearAlpha + (reverbLowFarAlpha - reverbLowNearAlpha) * far
            reverbLow += reverbLowAlpha * (diffuse - reverbLow)
            val room = early * (0.80 + 0.20 * far) + reverbLow
            val monoSpatial = distanceFiltered * dryGain + room * wetGain
            sourceWrite++; if (sourceWrite == sourceDelay.size) sourceWrite = 0

            // Slightly stronger, distance-dependent interaural timing and
            // level shadow help the near-field return feel physically closer.
            val itdSeconds = (0.00018 + 0.00052 * near) * abs(lateral)
            val leftDelay = if (lateral > 0.0) itdSeconds * sampleRate else 0.0
            val rightDelay = if (lateral < 0.0) itdSeconds * sampleRate else 0.0
            val left = readDelay(sourceDelay, sourceWrite, leftDelay)
            val right = readDelay(sourceDelay, sourceWrite, rightDelay)
            val directLeft = monoSpatial + (left - distanceFiltered) * 0.20
            val directRight = monoSpatial + (right - distanceFiltered) * 0.20

            val nearShadow = (0.055 + 0.22 * near) * abs(lateral)
            val leftLevel = if (lateral > 0.0) 1.0 - nearShadow else 1.0 - nearShadow * 0.18
            val rightLevel = if (lateral < 0.0) 1.0 - nearShadow else 1.0 - nearShadow * 0.18
            val backBlend = (1.0 - frontBack) * 0.5
            val pinnaAlpha = pinnaFrontAlpha + (pinnaBackAlpha - pinnaFrontAlpha) * backBlend
            pinnaLowL += pinnaAlpha * (directLeft - pinnaLowL)
            pinnaLowR += pinnaAlpha * (directRight - pinnaLowR)
            val notch = 0.045 + 0.025 * backBlend
            val hrtfLeft = directLeft - (directLeft - pinnaLowL) * notch
            val hrtfRight = directRight - (directRight - pinnaLowR) * notch

            chorusStateL += 0.0016 * (hrtfLeft - chorusStateL)
            chorusStateR += 0.0016 * (hrtfRight - chorusStateR)
            val width = 0.025 + 0.018 * near
            val outL = (hrtfLeft * leftLevel + (chorusStateR - chorusStateL) * width) * gain
            val outR = (hrtfRight * rightLevel + (chorusStateL - chorusStateR) * width) * gain
            interleavedStereo[frame * 2] += outL.toFloat()
            interleavedStereo[frame * 2 + 1] += outR.toFloat()
            orbitSample++
        }
    }

    private fun smoothStep(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    private fun polyBlep(phase: Double, phaseStep: Double): Double {
        if (phase < phaseStep) {
            val x = phase / phaseStep
            return x + x - x * x - 1.0
        }
        if (phase > 1.0 - phaseStep) {
            val x = (phase - 1.0) / phaseStep
            return x * x + x + x + 1.0
        }
        return 0.0
    }

    private fun readDelay(buffer: DoubleArray, writeIndex: Int, delaySamples: Double): Double {
        val whole = delaySamples.toInt()
        val fraction = delaySamples - whole
        val a = (writeIndex - 1 - whole + buffer.size) % buffer.size
        val b = (a - 1 + buffer.size) % buffer.size
        return buffer[a] * (1.0 - fraction) + buffer[b] * fraction
    }

    companion object {
        const val JOURNEY_SECONDS = 108.0
        private val CHORDS = arrayOf(
            doubleArrayOf(220.0000, 277.1826, 329.6276, 440.0000, 493.8833), // Aadd9
            doubleArrayOf(185.0000, 220.0000, 277.1826, 329.6276, 369.9944), // F#m7
            doubleArrayOf(146.8324, 184.9972, 220.0000, 277.1826, 329.6276), // Dmaj9
            doubleArrayOf(164.8138, 207.6523, 246.9417, 293.6648, 369.9944)  // E6/9
        )
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5
    }
}
