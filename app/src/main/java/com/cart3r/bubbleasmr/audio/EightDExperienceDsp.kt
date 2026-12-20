package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Slowly evolving, non-percussive ambient synthesizer pad with binaural orbit
 * and psychoacoustic near/far travel. No AudioTrack ownership; renderInto is
 * allocation-free after construction.
 *
 * The pad is generated additively from a restrained open-fifth/add9 spectrum.
 * Independent slow amplitude/tuning/filter movements make its spectrum evolve
 * without a beat, arpeggio, obvious chord sequence, or FFT phase-vocoder smear.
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

    // A1/E2/A2/E3/A3/B3/E4/A4/B4/E5: open, consonant partials rather than
    // a conspicuous chord progression. Detuning is deliberately very small.
    private val frequencies = doubleArrayOf(55.0, 82.4069, 110.0, 164.8138, 220.0,
        246.9417, 329.6276, 440.0, 493.8833, 659.2551)
    private val amplitudes = doubleArrayOf(0.34, 0.16, 0.20, 0.12, 0.085,
        0.055, 0.040, 0.022, 0.012, 0.006)
    private val phases = DoubleArray(frequencies.size)
    private val detuneCents = doubleArrayOf(-1.8, 1.2, 0.7, -1.1, 1.6, -1.4, 0.9, -1.7, 1.3, -0.8)

    private var lfoA = 0.0
    private var lfoB = 0.0
    private var lfoC = 0.0
    private var lfoD = 0.0
    private var noiseState = 0x4B1D2A37
    private var noiseLow = 0.0
    private var noiseMid = 0.0
    private var noiseAirState = 0.0
    private var filterState = 0.0
    private var chorusStateL = 0.0
    private var chorusStateR = 0.0

    // A short source-history ring supplies continuous interaural time cues and
    // early reflections. The separate comb network supplies a diffuse tail.
    private val sourceDelay = DoubleArray(max(4096, (sampleRate * 0.11).toInt()))
    private var sourceWrite = 0
    private val combLengths = intArrayOf(0, 1, 2, 3).map { i ->
        (sampleRate * doubleArrayOf(0.0297, 0.0371, 0.0411, 0.0533)[i]).toInt().coerceAtLeast(32)
    }.toIntArray()
    private val combBuffers = Array(4) { DoubleArray(combLengths[it]) }
    private val combIndices = IntArray(4)
    private val combDamping = DoubleArray(4)
    private var reverbLow = 0.0
    private var pinnaLowL = 0.0
    private var pinnaLowR = 0.0
    private var earLowL = 0.0
    private var earLowR = 0.0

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
                filterState = 0.0; reverbLow = 0.0
                pinnaLowL = 0.0; pinnaLowR = 0.0
                earLowL = 0.0; earLowR = 0.0
            }
            active = command.enabled
            targetGain = if (command.enabled) command.volume else 0.0
            gainRampRemaining = (sampleRate * FADE_SECONDS).toInt()
            gainStep = (targetGain - gain) / gainRampRemaining.coerceAtLeast(1)
        }

        val twoPi = 2.0 * PI
        val orbitPeriod = sampleRate.toDouble() * ORBIT_SECONDS
        val distancePeriod = sampleRate.toDouble() * DISTANCE_CYCLE_SECONDS
        val lfoAInc = twoPi * 0.031 / sampleRate
        val lfoBInc = twoPi * 0.047 / sampleRate
        val lfoCInc = twoPi * 0.013 / sampleRate
        val lfoDInc = twoPi * 0.071 / sampleRate
        val filterNearAlpha = 1.0 - exp(-twoPi * 7_800.0 / sampleRate)
        val filterFarAlpha = 1.0 - exp(-twoPi * 2_650.0 / sampleRate)
        val reverbDampAlpha = 1.0 - exp(-twoPi * 4_200.0 / sampleRate)
        val reverbLowNearAlpha = 1.0 - exp(-twoPi * 2_000.0 / sampleRate)
        val reverbLowFarAlpha = 1.0 - exp(-twoPi * 1_300.0 / sampleRate)
        val pinnaFrontAlpha = 1.0 - exp(-twoPi * 5_600.0 / sampleRate)
        val pinnaBackAlpha = 1.0 - exp(-twoPi * 7_300.0 / sampleRate)
        val earlyA = (sampleRate * 0.019).toInt()
        val earlyB = (sampleRate * 0.031).toInt()
        val earlyC = (sampleRate * 0.047).toInt()
        val noiseLowAlpha = 1.0 - exp(-twoPi * 620.0 / sampleRate)
        val noiseMidAlpha = 1.0 - exp(-twoPi * 2_400.0 / sampleRate)
        val noiseAirAlpha = 1.0 - exp(-twoPi * 6_200.0 / sampleRate)

        for (frame in 0 until frameCount) {
            if (gainRampRemaining > 0) {
                gain += gainStep
                gainRampRemaining--
                if (gainRampRemaining == 0) gain = targetGain
            } else gain = targetGain

            // Four unsynchronised, very slow modulators move partial balance,
            // microtuning, filter openness and the barely audible air layer.
            lfoA += lfoAInc; if (lfoA >= twoPi) lfoA -= twoPi
            lfoB += lfoBInc; if (lfoB >= twoPi) lfoB -= twoPi
            lfoC += lfoCInc; if (lfoC >= twoPi) lfoC -= twoPi
            lfoD += lfoDInc; if (lfoD >= twoPi) lfoD -= twoPi
            val driftA = sin(lfoA)
            val driftB = sin(lfoB + 1.17)
            val driftC = sin(lfoC + 2.31)
            val driftD = sin(lfoD + 0.61)

            var pad = 0.0
            for (voice in frequencies.indices) {
                val voiceMotion = 1.0 + (0.00055 * driftA) +
                    (detuneCents[voice] * 0.00057762265) +
                    (0.00022 * driftB * ((voice % 3) - 1))
                phases[voice] += twoPi * frequencies[voice] * voiceMotion / sampleRate
                if (phases[voice] >= twoPi) phases[voice] -= twoPi
                val slowBalance = 1.0 + (0.10 * driftB * ((voice % 4) - 1.5) / 1.5) +
                    (0.045 * driftC * ((voice % 3) - 1))
                pad += sin(phases[voice]) * amplitudes[voice] * slowBalance
            }

            // A filtered, extremely quiet breath layer prevents the pad from
            // sounding like a static oscillator chord. It has no pulse or hits.
            noiseState = noiseState xor (noiseState shl 13)
            noiseState = noiseState xor (noiseState ushr 17)
            noiseState = noiseState xor (noiseState shl 5)
            val white = ((noiseState ushr 8) and 0x00FFFFFF).toDouble() / 8_388_607.5 - 1.0
            noiseLow += noiseLowAlpha * (white - noiseLow)
            noiseMid += noiseMidAlpha * (white - noiseMid)
            noiseAirState += noiseAirAlpha * (white - noiseAirState)
            val air = (noiseMid - noiseLow) * (0.010 + 0.006 * ((driftD + 1.0) * 0.5))
            val shimmerAir = (noiseAirState - noiseMid) * (0.0025 + 0.0015 * ((driftA + 1.0) * 0.5))
            val rawPad = pad * (0.88 + 0.055 * driftC) + air + shimmerAir

            val orbitPhase = twoPi * (orbitSample.toDouble() / orbitPeriod)
            val azimuth = orbitPhase
            val elevation = 0.12 * sin(orbitPhase * 2.0 + 0.42)
            val lateral = sin(azimuth) * cos(elevation)
            val frontBack = cos(azimuth) * cos(elevation)

            // A full near -> far -> near journey spans two complete orbits.
            // Distance is encoded with direct level, high-frequency rolloff,
            // dry/reverb ratio and a distance-dependent near-field ear shadow.
            val distancePhase = twoPi * (orbitSample.toDouble() / distancePeriod)
            val far = (1.0 - cos(distancePhase)) * 0.5
            val near = 1.0 - far
            val dryGain = 1.0 - 0.80 * far
            val wetGain = 0.075 + 0.43 * far
            val cutoffAlpha = filterNearAlpha + (filterFarAlpha - filterNearAlpha) * far
            filterState += cutoffAlpha * (rawPad - filterState)
            val distanceFiltered = filterState

            // Source history: direct binaural delay plus early room reflections.
            sourceDelay[sourceWrite] = distanceFiltered
            val tapA = sourceDelay[(sourceWrite - earlyA + sourceDelay.size) % sourceDelay.size]
            val tapB = sourceDelay[(sourceWrite - earlyB + sourceDelay.size) % sourceDelay.size]
            val tapC = sourceDelay[(sourceWrite - earlyC + sourceDelay.size) % sourceDelay.size]
            val early = tapA * 0.030 + tapB * 0.022 + tapC * 0.014

            // Four short, mutually-prime feedback combs form a soft diffuse tail.
            // The tail is always present, but its ratio rises as the source recedes.
            var diffuse = 0.0
            for (comb in 0 until 4) {
                val index = combIndices[comb]
                val delayed = combBuffers[comb][index]
                combDamping[comb] += reverbDampAlpha * (delayed - combDamping[comb])
                val feedback = when (comb) { 0 -> 0.70; 1 -> 0.73; 2 -> 0.68; else -> 0.72 }
                combBuffers[comb][index] = distanceFiltered * 0.17 + combDamping[comb] * feedback
                combIndices[comb] = if (index + 1 == combBuffers[comb].size) 0 else index + 1
                diffuse += delayed * 0.25
            }
            val reverbLowAlpha = reverbLowNearAlpha + (reverbLowFarAlpha - reverbLowNearAlpha) * far
            reverbLow += reverbLowAlpha * (diffuse - reverbLow)
            val room = early * (0.75 + 0.35 * far) + reverbLow
            val monoSpatial = distanceFiltered * dryGain + room * wetGain
            sourceWrite++; if (sourceWrite == sourceDelay.size) sourceWrite = 0

            // Interaural time difference grows modestly in the near field;
            // far-field direction remains audible without exaggerated ping-pong.
            val itdSeconds = (0.00016 + 0.00048 * near) * abs(lateral)
            val leftDelay = if (lateral > 0.0) itdSeconds * sampleRate else 0.0
            val rightDelay = if (lateral < 0.0) itdSeconds * sampleRate else 0.0
            val left = readDelay(sourceDelay, sourceWrite, leftDelay)
            val right = readDelay(sourceDelay, sourceWrite, rightDelay)
            val directLeft = monoSpatial + (left - distanceFiltered) * 0.20
            val directRight = monoSpatial + (right - distanceFiltered) * 0.20

            // Near-field head shadow: the far ear loses more level for a close,
            // lateral source. This is intentionally restrained for comfort.
            val nearShadow = (0.055 + 0.23 * near) * abs(lateral)
            val leftLevel = if (lateral > 0.0) 1.0 - nearShadow else 1.0 - nearShadow * 0.18
            val rightLevel = if (lateral < 0.0) 1.0 - nearShadow else 1.0 - nearShadow * 0.18
            val backBlend = (1.0 - frontBack) * 0.5
            val pinnaAlpha = pinnaFrontAlpha + (pinnaBackAlpha - pinnaFrontAlpha) * backBlend
            pinnaLowL += pinnaAlpha * (directLeft - pinnaLowL)
            pinnaLowR += pinnaAlpha * (directRight - pinnaLowR)
            val notch = 0.065 + 0.035 * backBlend
            val hrtfLeft = directLeft - (directLeft - pinnaLowL) * notch
            val hrtfRight = directRight - (directRight - pinnaLowR) * notch

            // Very restrained decorrelation gives the pad width without a
            // conspicuous chorus sweep or unstable mono cancellation.
            chorusStateL += 0.0022 * (hrtfLeft - chorusStateL)
            chorusStateR += 0.0022 * (hrtfRight - chorusStateR)
            val width = 0.035 + 0.015 * (1.0 - far)
            val outL = (hrtfLeft * leftLevel + (chorusStateR - chorusStateL) * width) * gain
            val outR = (hrtfRight * rightLevel + (chorusStateL - chorusStateR) * width) * gain
            interleavedStereo[frame * 2] += outL.toFloat()
            interleavedStereo[frame * 2 + 1] += outR.toFloat()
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

    companion object {
        const val ORBIT_SECONDS = 35.0
        const val DISTANCE_CYCLE_SECONDS = 70.0
        const val DEFAULT_VOLUME = 0.045
        const val MAX_VOLUME = 0.10
        private const val FADE_SECONDS = 2.5
    }
}
