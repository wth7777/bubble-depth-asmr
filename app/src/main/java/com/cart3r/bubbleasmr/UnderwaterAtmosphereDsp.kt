package com.cart3r.bubbleasmr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * NF Audios-style underwater post-processing chain for the dedicated ambience source.
 * 24 dB/octave low-pass, Q~2 pressure resonance, 0.35 Hz cutoff drift,
 * dark ~1.1 s reverberation at 22% wet, narrowed stereo, and low-end mono/high-pass.
 * Immersion automates all cues together: open/normal-width/dry at 0 to 600 Hz,
 * narrow/dark/reverberant at 1. Only the Underwater source may enter this processor.
 */
internal class UnderwaterAtmosphereDsp(private val sampleRate: Int) {
    init { require(sampleRate >= 8_000) }

    var outputLeft: Double = 0.0
        private set
    var outputRight: Double = 0.0
        private set

    private data class BiquadState(var x1: Double = 0.0, var x2: Double = 0.0,
                                   var y1: Double = 0.0, var y2: Double = 0.0)
    private class Coefficients {
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        fun lowPass(cutoff: Double, q: Double, rate: Int) {
            val w = 2.0 * PI * cutoff / rate
            val c = cos(w); val alpha = sin(w) / (2.0 * q); val inv = 1.0 / (1.0 + alpha)
            b0 = (1.0 - c) * 0.5 * inv; b1 = (1.0 - c) * inv; b2 = b0
            a1 = -2.0 * c * inv; a2 = (1.0 - alpha) * inv
        }
        fun bandPass(cutoff: Double, q: Double, rate: Int) {
            val w = 2.0 * PI * cutoff / rate
            val c = cos(w); val alpha = sin(w) / (2.0 * q); val inv = 1.0 / (1.0 + alpha)
            b0 = alpha * inv; b1 = 0.0; b2 = -alpha * inv
            a1 = -2.0 * c * inv; a2 = (1.0 - alpha) * inv
        }
        fun highPass(cutoff: Double, q: Double, rate: Int) {
            val w = 2.0 * PI * cutoff / rate
            val c = cos(w); val alpha = sin(w) / (2.0 * q); val inv = 1.0 / (1.0 + alpha)
            b0 = (1.0 + c) * 0.5 * inv; b1 = -(1.0 + c) * inv; b2 = b0
            a1 = -2.0 * c * inv; a2 = (1.0 - alpha) * inv
        }
    }
    private class DelayLine(size: Int, val feedback: Double) {
        private val data = FloatArray(size.coerceAtLeast(1))
        private var index = 0
        var damping = 0.0
        fun tick(input: Double, dampingAlpha: Double): Double {
            val delayed = data[index].toDouble()
            damping += dampingAlpha * (delayed - damping)
            data[index] = (input + damping * feedback).toFloat()
            if (++index == data.size) index = 0
            return delayed
        }
    }

    private val lp1L = BiquadState(); private val lp1R = BiquadState()
    private val lp2L = BiquadState(); private val lp2R = BiquadState()
    private val resL = BiquadState(); private val resR = BiquadState()
    private val hpL = BiquadState(); private val hpR = BiquadState()
    private val lp1 = Coefficients(); private val lp2 = Coefficients()
    private val resonance = Coefficients(); private val highPass = Coefficients()

    // Four non-harmonic short combs per channel form a diffuse, dark room/plate tail.
    // Feedback is derived from the requested ~1.1 s RT60, not used as a long echo delay.
    private fun comb(seconds: Double): DelayLine {
        val feedback = 10.0.pow((-3.0 * seconds) / 1.1)
        return DelayLine((sampleRate * seconds).toInt(), feedback)
    }
    private val combL = arrayOf(comb(0.0297), comb(0.0371), comb(0.0411), comb(0.0533))
    private val combR = arrayOf(comb(0.0311), comb(0.0359), comb(0.0437), comb(0.0509))
    private val dampingAlpha = (2.0 * PI * 430.0 / sampleRate).coerceIn(0.0001, 0.5)
    private val lowMonoAlpha = (2.0 * PI * 120.0 / sampleRate).coerceIn(0.0001, 0.5)
    private var lowL = 0.0; private var lowR = 0.0
    private var lfoPhase = 0.0
    private var coefficientCounter = 0
    private var currentImmersion = 0.0
    private var targetImmersion = 0.0
    private var smoothedImmersion = 0.0

    init { updateCoefficients(20_000.0) }

    /** Input is the unprocessed Underwater source; immersion follows its enable/disable envelope. */
    fun process(inputLeft: Double, inputRight: Double, immersion: Double) {
        targetImmersion = immersion.coerceIn(0.0, 1.0)
        // Smooth any small envelope discontinuity without delaying the intended transition.
        smoothedImmersion += (targetImmersion - smoothedImmersion) * 0.000025
        currentImmersion = smoothedImmersion.coerceIn(0.0, 1.0)

        lfoPhase += 2.0 * PI * 0.35 / sampleRate
        if (lfoPhase >= 2.0 * PI) lfoPhase -= 2.0 * PI
        if (++coefficientCounter >= 128) {
            coefficientCounter = 0
            val logarithmicSweep = exp(ln(20_000.0) + (ln(600.0) - ln(20_000.0)) * currentImmersion)
            val cutoff = (logarithmicSweep * (1.0 + 0.055 * sin(lfoPhase))).coerceIn(300.0, sampleRate * 0.45)
            updateCoefficients(cutoff)
        }

        val l1 = step(inputLeft, lp1L, lp1)
        val r1 = step(inputRight, lp1R, lp1)
        val l2 = step(l1, lp2L, lp2)
        val r2 = step(r1, lp2R, lp2)
        // A modest Q=2 band-pass bump around the moving cutoff supplies pressure resonance.
        val resonantL = l2 + step(l1, resL, resonance) * (0.075 * currentImmersion)
        val resonantR = r2 + step(r1, resR, resonance) * (0.075 * currentImmersion)
        // A gentle 28 Hz high-pass prevents subsonic energy from dominating after darkening.
        val trimmedL = step(resonantL, hpL, highPass)
        val trimmedR = step(resonantR, hpR, highPass)

        var wetL = 0.0; var wetR = 0.0
        for (i in 0..3) {
            wetL += combL[i].tick(trimmedL, dampingAlpha)
            wetR += combR[i].tick(trimmedR, dampingAlpha)
        }
        wetL *= 0.25; wetR *= 0.25
        val wetMix = 0.22 * currentImmersion
        val reverberantL = trimmedL * (1.0 - wetMix) + wetL * wetMix
        val reverberantR = trimmedR * (1.0 - wetMix) + wetR * wetMix

        // Stereo width moves from natural to 45%; content below 120 Hz is centred.
        lowL += lowMonoAlpha * (reverberantL - lowL)
        lowR += lowMonoAlpha * (reverberantR - lowR)
        val monoLow = (lowL + lowR) * 0.5
        val highL = reverberantL - lowL; val highR = reverberantR - lowR
        val mid = (highL + highR) * 0.5
        val side = (highL - highR) * 0.5 * (1.0 - 0.55 * currentImmersion)
        val compensation = 1.0 + 0.22 * currentImmersion
        outputLeft = (monoLow + mid + side) * compensation
        outputRight = (monoLow + mid - side) * compensation
    }

    private fun updateCoefficients(cutoff: Double) {
        lp1.lowPass(cutoff, 0.707, sampleRate)
        lp2.lowPass(cutoff, 0.707, sampleRate)
        resonance.bandPass(cutoff, 2.0, sampleRate)
        highPass.highPass(28.0, 0.707, sampleRate)
    }
    private fun step(x: Double, s: BiquadState, c: Coefficients): Double {
        val y = c.b0 * x + c.b1 * s.x1 + c.b2 * s.x2 - c.a1 * s.y1 - c.a2 * s.y2
        s.x2 = s.x1; s.x1 = x; s.y2 = s.y1; s.y1 = y
        return y
    }
}
