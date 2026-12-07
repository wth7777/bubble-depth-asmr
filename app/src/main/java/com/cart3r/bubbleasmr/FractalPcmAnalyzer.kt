package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/** Allocation-light Goertzel band analyzer for mono PCM blocks. */
internal object FractalPcmAnalyzer {
    data class Bands(val bass: Float, val mids: Float, val highs: Float, val onset: Float)
    private val bassHz = intArrayOf(45, 60, 80, 100, 125, 160, 200)
    private val midHz = intArrayOf(300, 450, 650, 900, 1300, 1800, 2500, 3200)
    private val highHz = intArrayOf(4500, 6000, 8000, 10000, 12500)
    @Volatile private var previousBass = 0f
    @Volatile private var previousFlux = 0f

    @Synchronized fun analyze(samples: ShortArray, count: Int, sampleRate: Int): Bands {
        val n = minOf(count, samples.size)
        if (n < 128 || sampleRate < 8000) return Bands(0f, 0f, 0f, 0f)
        val bass = band(samples, n, sampleRate, bassHz)
        val mids = band(samples, n, sampleRate, midHz)
        val highs = band(samples, n, sampleRate, highHz)
        val flux = (bass - previousBass).coerceAtLeast(0f) * 0.78f + (mids - previousFlux).coerceAtLeast(0f) * 0.22f
        val onset = ((flux - 0.035f) * 7.5f).coerceIn(0f, 1f)
        previousBass = bass
        previousFlux = mids
        return Bands(bass, mids, highs, onset)
    }

    private fun band(x: ShortArray, n: Int, rate: Int, frequencies: IntArray): Float {
        var power = 0.0
        var used = 0
        for (frequency in frequencies) {
            if (frequency >= rate / 2) continue
            val omega = 2.0 * PI * frequency / rate
            val coeff = 2.0 * cos(omega)
            var s1 = 0.0; var s2 = 0.0
            for (i in 0 until n) {
                val window = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
                val sample = x[i].toDouble() / 32768.0 * window
                val s0 = sample + coeff * s1 - s2
                s2 = s1; s1 = s0
            }
            val p = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
            power += p / (n.toDouble() * n)
            used++
        }
        if (used == 0) return 0f
        // Log compression retains detail in quiet ambient tracks without hard clipping.
        val rms = sqrt(power / used).toFloat()
        return (ln(1.0 + rms * 190.0) / ln(1.0 + 190.0)).toFloat().coerceIn(0f, 1f)
    }
}
