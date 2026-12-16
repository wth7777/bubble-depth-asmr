package com.cart3r.bubbleasmr

import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Seven distinct traditional metal-bowl modal voices.
 * Each bowl has its own inharmonic modal ratios, modal balance and decay profile.
 * Rim excitation is continuously driven with a bounded friction-like modulation;
 * strike events excite a short, brighter attack that settles into the bowl modes.
 */
internal class MetalBowlDsp(private val sampleRate: Int = 44_100) {
    private val fundamentals = doubleArrayOf(110.00, 123.47, 146.83, 164.81, 196.00, 220.00, 246.94)
    private val ratios = arrayOf(
        doubleArrayOf(.9968, 1.0034, 2.014, 2.973, 4.061, 5.118),
        doubleArrayOf(.9975, 1.0027, 2.021, 3.008, 3.947, 5.083),
        doubleArrayOf(.9961, 1.0042, 1.987, 3.026, 4.087, 4.941),
        doubleArrayOf(.9982, 1.0019, 2.033, 2.956, 4.112, 5.176),
        doubleArrayOf(.9959, 1.0045, 2.008, 3.041, 3.982, 5.094),
        doubleArrayOf(.9971, 1.0031, 1.979, 3.019, 4.073, 5.221),
        doubleArrayOf(.9965, 1.0038, 2.027, 2.984, 4.126, 5.047)
    )
    private val modalGains = arrayOf(
        doubleArrayOf(.28,.31,.16,.095,.052,.025),
        doubleArrayOf(.32,.29,.14,.105,.045,.022),
        doubleArrayOf(.25,.34,.17,.082,.061,.028),
        doubleArrayOf(.30,.27,.18,.11,.042,.031),
        doubleArrayOf(.35,.25,.13,.09,.055,.026),
        doubleArrayOf(.27,.33,.15,.10,.048,.035),
        doubleArrayOf(.31,.30,.12,.12,.052,.021)
    )
    private val decay = doubleArrayOf(13.5, 12.0, 10.8, 9.6, 8.7, 7.9, 7.1)
    private val phases = Array(7) { DoubleArray(6) }
    private val strikeEvents = AtomicLongArray(7)
    @Volatile private var rimTargets = FloatArray(7)
    @Volatile private var volumeTargets = FloatArray(7) { 1f }
    @Volatile private var masterTarget = 0.82f
    private val seenStrike = LongArray(7)
    private val strikeEnvelope = DoubleArray(7)
    private val attackBrightness = DoubleArray(7)
    private val rimEnergy = DoubleArray(7)
    private val rimPhase = DoubleArray(7)
    private var master = 0.82
    private var clock = 0L

    init { require(sampleRate >= 8_000) }

    fun strike(index: Int) { if (index in 0..6) strikeEvents.incrementAndGet(index) }

    fun setRim(index: Int, amount: Float) {
        if (index !in 0..6) return
        val next = rimTargets.copyOf()
        next[index] = amount.coerceIn(0f, 1f)
        rimTargets = next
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
        val volumes = volumeTargets
        val targetMaster = masterTarget.toDouble()
        var p = 0
        for (frame in 0 until frames) {
            master += (targetMaster - master) * .00010
            var left = 0.0
            var right = 0.0
            for (b in 0..6) {
                val event = strikeEvents.get(b)
                if (event != seenStrike[b]) {
                    seenStrike[b] = event
                    strikeEnvelope[b] = max(strikeEnvelope[b], .95)
                    attackBrightness[b] = 1.0
                }
                strikeEnvelope[b] *= exp(-1.0 / (sampleRate * decay[b]))
                attackBrightness[b] *= exp(-1.0 / (sampleRate * .19))

                val contact = rim[b].toDouble()
                val contactRate = if (contact > rimEnergy[b]) .00034 else .000055
                rimEnergy[b] += (contact - rimEnergy[b]) * contactRate
                // Slow stick-slip envelope: contact force and movement produce a gently
                // irregular excitation rather than an unchanging synthetic sine sustain.
                val friction = .70 + .22 * sin(rimPhase[b]) + .08 * sin(rimPhase[b] * 2.37 + b)
                rimPhase[b] += (2.0 * PI * (1.15 + b * .17) / sampleRate) * (1.0 + contact * .7)
                if (rimPhase[b] > 2.0 * PI) rimPhase[b] -= 2.0 * PI
                val rimDrive = rimEnergy[b] * max(0.0, friction) * .78
                val breath = 1.0 + .004 * sin(2.0 * PI * .17 * clock / sampleRate + b * .61)
                val amplitude = (strikeEnvelope[b] + rimDrive) * volumes[b] * breath
                if (amplitude > .0000005) {
                    var voice = 0.0
                    val base = fundamentals[b]
                    for (m in 0..5) {
                        val attackWeight = if (m >= 2) 1.0 + attackBrightness[b] * (1.55 - m * .12) else 1.0
                        voice += sin(phases[b][m]) * modalGains[b][m] * attackWeight
                        val microWander = 1.0 + (if (m < 2) .000025 else .000008) * sin(clock * .000009 + b * 1.31 + m)
                        phases[b][m] += 2.0 * PI * base * ratios[b][m] * microWander / sampleRate
                        if (phases[b][m] >= 2.0 * PI) phases[b][m] -= 2.0 * PI
                    }
                    // Gentle stereo placement across the seven bowls; never hard-panned.
                    val pan = (b - 3) / 3.0
                    left += voice * amplitude * (0.70 - pan * .085)
                    right += voice * amplitude * (0.70 + pan * .085)
                } else {
                    for (m in 0..5) {
                        phases[b][m] += 2.0 * PI * fundamentals[b] * ratios[b][m] / sampleRate
                        if (phases[b][m] >= 2.0 * PI) phases[b][m] -= 2.0 * PI
                    }
                }
            }
            out[p++] = limit(left * master).toFloat()
            out[p++] = limit(right * master).toFloat()
            clock++
        }
    }

    private fun limit(value: Double): Double = value / (1.0 + abs(value) * .68)
}
