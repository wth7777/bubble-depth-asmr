package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import java.util.concurrent.atomic.AtomicLongArray

/** Pure Kotlin modal voice bank; independently testable without Android classes. */
internal class CrystalBowlDsp(private val sampleRate: Int = 44_100) {
    private val frequencies = doubleArrayOf(130.8128, 146.8324, 164.8138, 174.6141, 195.9977, 220.0, 246.9417)
    private val strikeEvents = AtomicLongArray(7)
    @Volatile private var rimTargets = FloatArray(7)
    @Volatile private var volumeTargets = FloatArray(7) { 1f }
    @Volatile private var masterVolumeTarget = 1.0f
    private val phases = Array(7) { DoubleArray(6) }
    private val strikeEnvelope = DoubleArray(7)
    private val strikeAttack = DoubleArray(7)
    private val rimContact = DoubleArray(7)
    private val rimRing = DoubleArray(7)
    private val lastStrike = LongArray(7)
    private val ratios = doubleArrayOf(.9978, 1.0021, 2.006, 3.013, 4.021, 5.034)
    private val gains = doubleArrayOf(.39, .39, .105, .035, .014, .006)
    private val decaySeconds = doubleArrayOf(8.2, 8.0, 6.3, 5.4, 4.7, 4.2, 3.8)
    private var masterVolume = 1.0
    private var sampleClock = 0L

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

    fun setMasterVolume(amount: Float) { masterVolumeTarget = amount.coerceIn(0f, 1.5f) }

    /** Writes interleaved stereo float PCM into a caller-owned buffer; no per-sample allocation. */
    fun render(out: FloatArray, frames: Int) {
        require(frames >= 0 && out.size >= frames * 2)
        val targets = rimTargets
        val volumes = volumeTargets
        val targetMaster = masterVolumeTarget.toDouble()
        var p = 0
        for (frame in 0 until frames) {
            masterVolume += (targetMaster - masterVolume) * .00012
            var left = 0.0
            var right = 0.0
            for (b in 0..6) {
                val event = strikeEvents.get(b)
                if (event != lastStrike[b]) {
                    lastStrike[b] = event
                    strikeEnvelope[b] = max(strikeEnvelope[b], .92)
                    strikeAttack[b] = 0.0
                }
                strikeEnvelope[b] *= exp(-1.0 / (sampleRate * decaySeconds[b]))
                strikeAttack[b] += (1.0 - strikeAttack[b]) * .0018
                val target = targets[b].toDouble()
                val contactCoeff = if (target > rimContact[b]) .00042 else .000045
                rimContact[b] += (target - rimContact[b]) * contactCoeff
                rimRing[b] = max(rimRing[b] * exp(-1.0 / (sampleRate * decaySeconds[b] * .82)), rimContact[b] * .72)
                val slowBreath = 1.0 + .012 * sin(2.0 * PI * .23 * sampleClock / sampleRate + b * .71)
                val amplitude = (strikeEnvelope[b] * strikeAttack[b] + rimRing[b]) * slowBreath * volumes[b]
                if (amplitude > .000001) {
                    val base = frequencies[b]
                    var voice = 0.0
                    for (m in 0..5) {
                        val phase = phases[b][m]
                        val wobble = if (m < 2) 1.0 + .00008 * sin(sampleClock * .000013 + b) else 1.0
                        voice += sin(phase) * gains[m]
                        phases[b][m] = phase + 2.0 * PI * base * ratios[m] * wobble / sampleRate
                        if (phases[b][m] > 2.0 * PI) phases[b][m] -= 2.0 * PI
                    }
                    val pan = (b - 3) / 3.0
                    left += voice * amplitude * (0.72 - pan * .10)
                    right += voice * amplitude * (0.72 + pan * .10)
                } else {
                    for (m in 0..5) {
                        phases[b][m] += 2.0 * PI * frequencies[b] * ratios[m] / sampleRate
                        if (phases[b][m] > 2.0 * PI) phases[b][m] -= 2.0 * PI
                    }
                }
            }
            // More than 3x the previous default output drive, with the same modal tone structure.
            // A smooth saturator preserves headroom when several modes overlap.
            out[p++] = softLimit(left * .88 * masterVolume).toFloat()
            out[p++] = softLimit(right * .88 * masterVolume).toFloat()
            sampleClock++
        }
    }

    private fun softLimit(x: Double): Double = x / (1.0 + abs(x) * .72)
}
