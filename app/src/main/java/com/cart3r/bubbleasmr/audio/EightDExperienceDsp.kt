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
    private var droneA1Phase = 0.0
    private var droneA2Phase = 0.0
    private var droneE3Phase = 0.0

    // Five softly detuned chord voices. Each chord is built around the exact
    // requested melody note, with thirds, fifths, sevenths/ninths for a lush pad.
    private val amplitudes = doubleArrayOf(0.31, 0.22, 0.16, 0.105, 0.07)
    private val phaseBanks = Array(2) { DoubleArray(amplitudes.size) }
    private val detuneCents = doubleArrayOf(-1.15, 0.65, -0.45, 0.9, -0.6)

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
        (sampleRate * doubleArrayOf(0.083, 0.113, 0.149, 0.197)[i]).toInt().coerceAtLeast(64)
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
                phaseBanks[0].fill(0.0); phaseBanks[1].fill(0.0)
                droneA1Phase = 0.0; droneA2Phase = 0.0; droneE3Phase = 0.0
                lfoB = 0.0; lfoC = 0.0; lfoD = 0.0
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

            lfoB += lfoBInc; if (lfoB >= twoPi) lfoB -= twoPi
            lfoC += lfoCInc; if (lfoC >= twoPi) lfoC -= twoPi
            lfoD += lfoDInc; if (lfoD >= twoPi) lfoD -= twoPi
            val driftB = sin(lfoB + 1.17)
            val driftC = sin(lfoC + 2.31)
            val driftD = sin(lfoD + 0.61)

            // Four-chord ambient cycle. Each harmony lasts 18 seconds; during
            // the final four seconds, the next chord fades in while the current
            // chord fades out. Alternating phase banks keep both chord voicings
            // running continuously through the overlap, avoiding retriggered
            // attacks, pitch glides, or a gap at the chord boundary.
            val musicTime = (orbitSample.toDouble() / sampleRate) % MUSIC_LOOP_SECONDS
            val chordIndex = (musicTime / CHORD_DURATION_SECONDS).toInt()
                .coerceIn(0, CHORD_FREQUENCIES_HZ.lastIndex)
            val nextChordIndex = (chordIndex + 1) % CHORD_FREQUENCIES_HZ.size
            val chordElapsed = musicTime - chordIndex * CHORD_DURATION_SECONDS
            val crossfadeProgress = smoothStep(
                (chordElapsed - (CHORD_DURATION_SECONDS - CHORD_CROSSFADE_SECONDS)) /
                    CHORD_CROSSFADE_SECONDS
            )
            val currentWeight = cos(crossfadeProgress * PI * 0.5)
            val nextWeight = sin(crossfadeProgress * PI * 0.5)
            val currentBank = chordIndex % 2
            val nextBank = nextChordIndex % 2
            var voiceMix = 0.0
            for (voice in amplitudes.indices) {
                val voiceMotion = 1.0 + detuneCents[voice] * 0.00057762265
                val currentHz = CHORD_FREQUENCIES_HZ[chordIndex][voice]
                val nextHz = CHORD_FREQUENCIES_HZ[nextChordIndex][voice]
                phaseBanks[currentBank][voice] += twoPi * currentHz * voiceMotion / sampleRate
                phaseBanks[nextBank][voice] += twoPi * nextHz * voiceMotion / sampleRate
                if (phaseBanks[currentBank][voice] >= twoPi) phaseBanks[currentBank][voice] -= twoPi
                if (phaseBanks[nextBank][voice] >= twoPi) phaseBanks[nextBank][voice] -= twoPi
                val currentPhase = phaseBanks[currentBank][voice] / twoPi
                val nextPhase = phaseBanks[nextBank][voice] / twoPi
                val currentStep = currentHz * voiceMotion / sampleRate
                val nextStep = nextHz * voiceMotion / sampleRate
                val currentSaw = 2.0 * currentPhase - 1.0 - polyBlep(currentPhase, currentStep)
                val nextSaw = 2.0 * nextPhase - 1.0 - polyBlep(nextPhase, nextStep)
                val slowBalance = 1.0 + 0.045 * driftB * ((voice % 3) - 1) +
                    0.028 * driftC * ((voice % 2) * 2 - 1)
                voiceMix += amplitudes[voice] * slowBalance *
                    (currentSaw * currentWeight + nextSaw * nextWeight)
            }

            // A continuous A-based drone remains underneath every chord: a
            // restrained A1 foundation, A2 body and E3 fifth. It never resets
            // at chord boundaries, giving the progression a deep, unbroken bed.
            droneA1Phase += twoPi * 55.0 / sampleRate
            droneA2Phase += twoPi * 110.0 / sampleRate
            droneE3Phase += twoPi * 164.8138 / sampleRate
            if (droneA1Phase >= twoPi) droneA1Phase -= twoPi
            if (droneA2Phase >= twoPi) droneA2Phase -= twoPi
            if (droneE3Phase >= twoPi) droneE3Phase -= twoPi
            val droneSwell = 0.92 + 0.045 * driftC + 0.025 * driftD
            val drone = (sin(droneA1Phase) * 0.075 + sin(droneA2Phase) * 0.062 +
                sin(droneE3Phase) * 0.038) * droneSwell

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
            val rawPad = (voiceMix * slowSwell + drone) + breath + air

            // Two unmistakable full revolutions: first at the original radius,
            // then travel outward at the front, orbit once at the farther radius,
            // and return to the original front position. A brief front hold
            // makes the end position perceptible before the next repetition.
            val journeyTime = (orbitSample.toDouble() / sampleRate) % JOURNEY_SECONDS
            val nearOrbitEnd = ORBIT_SECONDS
            val farTravelEnd = nearOrbitEnd + DISTANCE_TRAVEL_SECONDS
            val farOrbitEnd = farTravelEnd + ORBIT_SECONDS
            val returnEnd = farOrbitEnd + DISTANCE_TRAVEL_SECONDS
            val azimuth = when {
                journeyTime < nearOrbitEnd -> twoPi * journeyTime / ORBIT_SECONDS
                journeyTime < farTravelEnd -> 0.0
                journeyTime < farOrbitEnd -> twoPi * (journeyTime - farTravelEnd) / ORBIT_SECONDS
                else -> 0.0
            }
            val far = when {
                journeyTime < nearOrbitEnd -> 0.0
                journeyTime < farTravelEnd -> smoothStep((journeyTime - nearOrbitEnd) / DISTANCE_TRAVEL_SECONDS)
                journeyTime < farOrbitEnd -> 1.0
                journeyTime < returnEnd -> 1.0 - smoothStep((journeyTime - farOrbitEnd) / DISTANCE_TRAVEL_SECONDS)
                else -> 0.0
            }
            val elevation = 0.045 * sin(azimuth * 2.0 + 0.42)
            val lateral = sin(azimuth) * cos(elevation)
            val frontBack = cos(azimuth) * cos(elevation)
            val near = 1.0 - far
            val dryGain = 1.0 - 0.80 * far
            // More audible diffuse space than the lean melody revision: keep
            // the source present nearby, but let the room bloom around it.
            val wetGain = 0.23 + 0.39 * far
            val cutoffAlpha = filterNearAlpha + (filterFarAlpha - filterNearAlpha) * far
            filterStage1 += cutoffAlpha * (rawPad - filterStage1)
            filterStage2 += filterStage2Alpha * (filterStage1 - filterStage2)
            val distanceFiltered = filterStage2

            sourceDelay[sourceWrite] = distanceFiltered
            val tapA = sourceDelay[(sourceWrite - earlyA + sourceDelay.size) % sourceDelay.size]
            val tapB = sourceDelay[(sourceWrite - earlyB + sourceDelay.size) % sourceDelay.size]
            val tapC = sourceDelay[(sourceWrite - earlyC + sourceDelay.size) % sourceDelay.size]
            val early = tapA * 0.018 + tapB * 0.013 + tapC * 0.009

            // Long, damped feedback lines create a fuller diffuse tail without
            // the sharp, metallic ringing of short resonant combs.
            var diffuse = 0.0
            for (comb in 0 until 4) {
                val index = combIndices[comb]
                val delayed = combBuffers[comb][index]
                combDamping[comb] += reverbDampAlpha * (delayed - combDamping[comb])
                val feedback = when (comb) { 0 -> 0.72; 1 -> 0.70; 2 -> 0.68; else -> 0.66 }
                combBuffers[comb][index] = distanceFiltered * 0.10 + combDamping[comb] * feedback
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

            val nearShadow = (0.08 + 0.30 * near) * abs(lateral)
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
        const val CHORD_DURATION_SECONDS = 18.0
        const val CHORD_CROSSFADE_SECONDS = 4.0
        const val MUSIC_LOOP_SECONDS = CHORD_DURATION_SECONDS * 4.0
        const val ORBIT_SECONDS = 24.0
        const val DISTANCE_TRAVEL_SECONDS = 8.0
        const val FRONT_HOLD_SECONDS = 4.0
        const val JOURNEY_SECONDS = ORBIT_SECONDS * 2.0 + DISTANCE_TRAVEL_SECONDS * 2.0 + FRONT_HOLD_SECONDS
        private val CHORD_FREQUENCIES_HZ = arrayOf(
            doubleArrayOf(220.0000, 261.6256, 329.6276, 493.8833, 659.2551), // A minor add9
            doubleArrayOf(174.6141, 220.0000, 261.6256, 329.6276, 391.9954), // Fmaj7 add9
            doubleArrayOf(261.6256, 329.6276, 391.9954, 493.8833, 587.3295), // Cmaj9
            doubleArrayOf(196.0000, 246.9417, 293.6648, 329.6276, 440.0000), // G6/9
        )
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5
    }
}
