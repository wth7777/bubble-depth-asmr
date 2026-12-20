package com.cart3r.bubbleasmr

/**
 * Lightweight, stateful underwater post-processor for the dedicated ambience source.
 *
 * Processing chain: gently moving 4-pole low-pass (two cascaded biquads), a very
 * restrained pressure resonance, dark damped comb reflections, narrowed stereo,
 * and a mono low-frequency foundation. No allocations occur in process().
 * This processor must only receive the Underwater source, never the shared app mix.
 */
internal class UnderwaterAtmosphereDsp(private val sampleRate: Int) {
    init { require(sampleRate >= 8_000) }

    var outputLeft: Double = 0.0
        private set
    var outputRight: Double = 0.0
        private set

    private data class BiquadState(var x1: Double = 0.0, var x2: Double = 0.0,
                                   var y1: Double = 0.0, var y2: Double = 0.0)
    private class BiquadCoefficients {
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        fun lowPass(cutoff: Double, q: Double, rate: Int) {
            val w = 2.0 * Math.PI * cutoff / rate
            val c = kotlin.math.cos(w); val alpha = kotlin.math.sin(w) / (2.0 * q)
            val inv = 1.0 / (1.0 + alpha)
            b0 = (1.0 - c) * 0.5 * inv; b1 = (1.0 - c) * inv; b2 = b0
            a1 = -2.0 * c * inv; a2 = (1.0 - alpha) * inv
        }
        fun bandPass(cutoff: Double, q: Double, rate: Int) {
            val w = 2.0 * Math.PI * cutoff / rate
            val c = kotlin.math.cos(w); val alpha = kotlin.math.sin(w) / (2.0 * q)
            val inv = 1.0 / (1.0 + alpha)
            b0 = alpha * inv; b1 = 0.0; b2 = -alpha * inv
            a1 = -2.0 * c * inv; a2 = (1.0 - alpha) * inv
        }
    }

    private val lp1L = BiquadState(); private val lp1R = BiquadState()
    private val lp2L = BiquadState(); private val lp2R = BiquadState()
    private val resonL = BiquadState(); private val resonR = BiquadState()
    private val lp1 = BiquadCoefficients(); private val lp2 = BiquadCoefficients()
    private val resonance = BiquadCoefficients()

    private val delayAL = FloatArray((sampleRate * 0.109).toInt().coerceAtLeast(1))
    private val delayBL = FloatArray((sampleRate * 0.149).toInt().coerceAtLeast(1))
    private val delayAR = FloatArray((sampleRate * 0.127).toInt().coerceAtLeast(1))
    private val delayBR = FloatArray((sampleRate * 0.163).toInt().coerceAtLeast(1))
    private var indexAL = 0; private var indexBL = 0; private var indexAR = 0; private var indexBR = 0
    private var dampAL = 0.0; private var dampBL = 0.0; private var dampAR = 0.0; private var dampBR = 0.0
    private var lowL = 0.0; private var lowR = 0.0
    private var phase = 0.0
    private var samplesUntilCoefficientUpdate = 0
    private val lowAlpha = (2.0 * Math.PI * 155.0 / sampleRate).coerceIn(0.0001, 0.5)
    private val dampingAlpha = (2.0 * Math.PI * 680.0 / sampleRate).coerceIn(0.0001, 0.5)
    private val feedback = 0.58

    init { updateCoefficients(560.0) }

    /** Feed one stereo sample. Zero input is valid and lets reflection tails decay. */
    fun process(inputLeft: Double, inputRight: Double) {
        phase += 2.0 * Math.PI * 0.27 / sampleRate
        if (phase >= 2.0 * Math.PI) phase -= 2.0 * Math.PI
        if (++samplesUntilCoefficientUpdate >= 256) {
            samplesUntilCoefficientUpdate = 0
            val cutoff = (560.0 + 42.0 * kotlin.math.sin(phase) +
                14.0 * kotlin.math.sin(phase * 0.37 + 0.8)).coerceIn(470.0, 650.0)
            updateCoefficients(cutoff)
        }

        val l1 = step(inputLeft, lp1L, lp1)
        val r1 = step(inputRight, lp1R, lp1)
        val l2 = step(l1, lp2L, lp2)
        val r2 = step(r1, lp2R, lp2)
        // Q≈1.35 resonance is mixed quietly in parallel: a pressure cue, not a whistle.
        val filteredL = l2 + step(inputLeft, resonL, resonance) * 0.045
        val filteredR = r2 + step(inputRight, resonR, resonance) * 0.045

        val readAL = delayAL[indexAL].toDouble(); val readBL = delayBL[indexBL].toDouble()
        val readAR = delayAR[indexAR].toDouble(); val readBR = delayBR[indexBR].toDouble()
        dampAL += dampingAlpha * (readAL - dampAL); dampBL += dampingAlpha * (readBL - dampBL)
        dampAR += dampingAlpha * (readAR - dampAR); dampBR += dampingAlpha * (readBR - dampBR)
        delayAL[indexAL] = (filteredL + dampAL * feedback).toFloat()
        delayBL[indexBL] = (filteredL + dampBL * feedback).toFloat()
        delayAR[indexAR] = (filteredR + dampAR * feedback).toFloat()
        delayBR[indexBR] = (filteredR + dampBR * feedback).toFloat()
        if (++indexAL == delayAL.size) indexAL = 0
        if (++indexBL == delayBL.size) indexBL = 0
        if (++indexAR == delayAR.size) indexAR = 0
        if (++indexBR == delayBR.size) indexBR = 0

        val wetL = (readAL + readBL) * 0.5
        val wetR = (readAR + readBR) * 0.5
        val reverberantL = filteredL * 0.86 + wetL * 0.14
        val reverberantR = filteredR * 0.86 + wetR * 0.14

        // Centre the low foundation; retain only 42% of the high-frequency side image.
        lowL += lowAlpha * (reverberantL - lowL)
        lowR += lowAlpha * (reverberantR - lowR)
        val monoLow = (lowL + lowR) * 0.5
        val highL = reverberantL - lowL
        val highR = reverberantR - lowR
        val mid = (highL + highR) * 0.5
        val side = (highL - highR) * 0.5 * 0.42
        outputLeft = monoLow + mid + side
        outputRight = monoLow + mid - side
    }

    private fun updateCoefficients(cutoff: Double) {
        // Two Butterworth-ish low-pass sections provide a 24 dB/octave roll-off.
        lp1.lowPass(cutoff, 0.707, sampleRate)
        lp2.lowPass(cutoff, 0.707, sampleRate)
        resonance.bandPass(cutoff, 1.35, sampleRate)
    }

    private fun step(x: Double, s: BiquadState, c: BiquadCoefficients): Double {
        val y = c.b0 * x + c.b1 * s.x1 + c.b2 * s.x2 - c.a1 * s.y1 - c.a2 * s.y2
        s.x2 = s.x1; s.x1 = x; s.y2 = s.y1; s.y1 = y
        return y
    }
}
