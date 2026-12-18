package com.cart3r.bubbleasmr

import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Lightweight modal model for seven individual hand-hammered metal-bowl voices.
 * Each shell mode is represented by a close frequency pair. The partials are
 * deliberately inharmonic, and every mode has its own decay envelope.
 * Strikes excite the full modal set; rim contact continuously drives mainly
 * the fundamental pair and a small amount of the next mode.
 */
internal class MetalBowlDsp(private val sampleRate: Int = 44_100) {
    private val fundamentals = doubleArrayOf(110.00, 123.47, 146.83, 164.81, 196.00, 220.00, 246.94)

    // Typical measured-bowl-like starting ranges, not universal constants.
    private val ratios = arrayOf(
        doubleArrayOf(1.000, 2.78, 5.18, 8.34, 11.62),
        doubleArrayOf(1.000, 2.84, 5.32, 8.61, 11.84),
        doubleArrayOf(1.000, 2.73, 5.44, 8.28, 11.73),
        doubleArrayOf(1.000, 2.88, 5.27, 8.72, 11.51),
        doubleArrayOf(1.000, 2.81, 5.12, 8.48, 11.96),
        doubleArrayOf(1.000, 2.76, 5.39, 8.39, 11.68),
        doubleArrayOf(1.000, 2.86, 5.21, 8.66, 11.91)
    )

    // Total gain per mode; each member of a split pair receives half.
    private val modalGains = arrayOf(
        doubleArrayOf(.38, .34, .20, .105, .048),
        doubleArrayOf(.34, .38, .22, .125, .052),
        doubleArrayOf(.40, .31, .23, .095, .055),
        doubleArrayOf(.35, .36, .19, .13, .060),
        doubleArrayOf(.43, .29, .18, .105, .050),
        doubleArrayOf(.37, .35, .21, .115, .058),
        doubleArrayOf(.33, .39, .22, .12, .054)
    )

    // Split-note separation in cents for each mode. The first mode is the
    // audible slow warble; upper pairs are allowed slightly wider separation.
    private val splitCents = arrayOf(
        doubleArrayOf(13.0, 8.0, 10.0, 12.0, 14.0),
        doubleArrayOf(17.0, 9.0, 12.0, 13.0, 15.0),
        doubleArrayOf(10.0, 7.0, 11.0, 12.0, 14.0),
        doubleArrayOf(21.0, 10.0, 12.0, 14.0, 16.0),
        doubleArrayOf(8.0, 7.0, 9.0, 11.0, 13.0),
        doubleArrayOf(15.0, 9.0, 11.0, 13.0, 15.0),
        doubleArrayOf(18.0, 10.0, 12.0, 14.0, 16.0)
    )

    private val baseDecaySeconds = doubleArrayOf(9.2, 5.1, 3.15, 1.85, 1.15)
    private val bowlDecayScale = doubleArrayOf(1.12, 1.04, .96, 1.00, 1.18, 1.08, .92)
    private val frequencies = Array(7) { bowl ->
        Array(5) { mode ->
            val center = fundamentals[bowl] * ratios[bowl][mode]
            val halfCents = splitCents[bowl][mode] * .5
            doubleArrayOf(center / 2.0.pow(halfCents / 1200.0), center * 2.0.pow(halfCents / 1200.0))
        }
    }

    private val strikeDecay = Array(7) { bowl -> Array(5) { mode ->
        DoubleArray(2) { pair ->
            val tau = baseDecaySeconds[mode] * bowlDecayScale[bowl] * if (pair == 0) 1.0 else .965
            exp(-1.0 / (sampleRate * tau))
        }
    } }
    private val rimDecay = Array(7) { bowl -> Array(2) { mode ->
        DoubleArray(2) { pair ->
            val tau = baseDecaySeconds[mode] * bowlDecayScale[bowl] *
                (if (mode == 0) .92 else .92) * (if (pair == 0) 1.0 else .967)
            exp(-1.0 / (sampleRate * tau))
        }
    } }
    private val attackDecay = exp(-1.0 / (sampleRate * .28))
    private val rimSpatialScratch = DoubleArray(7)
    private val phases = Array(7) { Array(5) { DoubleArray(2) } }
    private val strikeEnvelopes = Array(7) { Array(5) { DoubleArray(2) } }
    private val rimReleaseEnvelopes = Array(7) { Array(2) { DoubleArray(2) } }
    private val strikeEvents = AtomicLongArray(7)
    @Volatile private var strikeStrengths = FloatArray(7) { .82f }
    @Volatile private var rimTargets = FloatArray(7)
    @Volatile private var rimAngleTargets = FloatArray(7)
    @Volatile private var volumeTargets = FloatArray(7) { 1f }
    @Volatile private var masterTarget = .82f

    private val seenStrike = LongArray(7)
    private val attackBrightness = DoubleArray(7)
    private val rimEnergy = DoubleArray(7)
    private val rimPhase = DoubleArray(7)
    private val rimWasActive = BooleanArray(7)
    private var master = .82

    init { require(sampleRate >= 8_000) }

    fun strike(index: Int, intensity: Float = .82f) {
        if (index !in 0..6) return
        val next = strikeStrengths.copyOf()
        next[index] = intensity.coerceIn(.18f, 1f)
        strikeStrengths = next
        strikeEvents.incrementAndGet(index)
    }

    fun setRim(index: Int, amount: Float, angleRadians: Float = 0f) {
        if (index !in 0..6) return
        val nextAmounts = rimTargets.copyOf()
        val nextAngles = rimAngleTargets.copyOf()
        nextAmounts[index] = amount.coerceIn(0f, 1f)
        nextAngles[index] = angleRadians
        rimTargets = nextAmounts
        rimAngleTargets = nextAngles
    }

    fun setVolume(index: Int, amount: Float) {
        if (index !in 0..6) return
        val next = volumeTargets.copyOf()
        next[index] = amount.coerceIn(0f, 1f)
        volumeTargets = next
    }

    fun setMasterVolume(amount: Float) { masterTarget = amount.coerceIn(0f, 1.25f) }

    fun render(out: FloatArray, frames: Int) {
        require(frames >= 0 && out.size >= frames * 2)
        val rim = rimTargets
        val rimAngles = rimAngleTargets
        val volumes = volumeTargets
        val strikeLevels = strikeStrengths
        val targetMaster = masterTarget.toDouble()
        for (b in 0..6) {
            rimSpatialScratch[b] = if (rim[b] > .006f || rimEnergy[b] > 0.000001) {
                .84 + .16 * cos(4.0 * rimAngles[b])
            } else 1.0
        }
        var p = 0

        for (frame in 0 until frames) {
            master += (targetMaster - master) * .00010
            var left = 0.0
            var right = 0.0

            for (b in 0..6) {
                val event = strikeEvents.get(b)
                if (event != seenStrike[b]) {
                    seenStrike[b] = event
                    val strength = strikeLevels[b].toDouble()
                    for (mode in 0..4) {
                        val modeWeight = if (mode >= 2) .66 + strength * .34 else .88 + strength * .12
                        for (pair in 0..1) strikeEnvelopes[b][mode][pair] = modeWeight
                    }
                    attackBrightness[b] = strength
                }

                val contact = rim[b].toDouble()
                val wasActive = rimWasActive[b]
                val isActive = contact > .006
                if (isActive && !wasActive) {
                    for (mode in 0..1) for (pair in 0..1) rimReleaseEnvelopes[b][mode][pair] = 0.0
                } else if (!isActive && wasActive) {
                    // When the finger lifts, preserve the energy already built in the
                    // shell and let it ring out with the bowl's natural modal decay.
                    for (mode in 0..1) for (pair in 0..1) {
                        rimReleaseEnvelopes[b][mode][pair] = rimEnergy[b] * if (mode == 0) .82 else .12
                    }
                }
                rimWasActive[b] = isActive

                val riseRate = if (contact > rimEnergy[b]) .000040 else .000115
                rimEnergy[b] += (contact - rimEnergy[b]) * riseRate
                var rimDrive = 0.0
                if (contact > .006 || rimEnergy[b] > 0.000001) {
                    val friction = .72 + .18 * sin(rimPhase[b]) + .10 * sin(rimPhase[b] * 2.31 + b * .73)
                    rimPhase[b] += 2.0 * PI * (1.12 + b * .105) / sampleRate * (1.0 + contact * .55)
                    if (rimPhase[b] >= 2.0 * PI) rimPhase[b] -= 2.0 * PI
                    rimDrive = rimEnergy[b] * max(.12, friction) * rimSpatialScratch[b]
                }
                attackBrightness[b] *= attackDecay

                var voice = 0.0
                for (mode in 0..4) {
                    val rimModeDrive = when (mode) { 0 -> rimDrive; 1 -> rimDrive * .115; else -> 0.0 }
                    for (pair in 0..1) {
                        strikeEnvelopes[b][mode][pair] *= strikeDecay[b][mode][pair]
                        var envelope = strikeEnvelopes[b][mode][pair]
                        if (mode <= 1) {
                            rimReleaseEnvelopes[b][mode][pair] *= rimDecay[b][mode][pair]
                            envelope += rimReleaseEnvelopes[b][mode][pair]
                        }
                        envelope += rimModeDrive
                        val brightness = if (mode >= 2) 1.0 + attackBrightness[b] * .72 else 1.0
                        if (envelope > 0.00000001) {
                            val gain = modalGains[b][mode] * .5 * volumes[b]
                            voice += sin(phases[b][mode][pair]) * gain * envelope * brightness
                            phases[b][mode][pair] += 2.0 * PI * frequencies[b][mode][pair] / sampleRate
                            if (phases[b][mode][pair] >= 2.0 * PI) phases[b][mode][pair] -= 2.0 * PI
                        }
                    }
                }

                if (abs(voice) > 0.0000001) {
                    val bowlPan = (b - 3) / 3.0
                    val rimPan = if (isActive) sin(rimAngles[b]) * .035 else 0.0
                    left += voice * (0.70 - bowlPan * .075 - rimPan)
                    right += voice * (0.70 + bowlPan * .075 + rimPan)
                }
            }

            out[p++] = limit(left * master).toFloat()
            out[p++] = limit(right * master).toFloat()
        }
    }

    private fun limit(value: Double): Double = value / (1.0 + abs(value) * .72)
}
