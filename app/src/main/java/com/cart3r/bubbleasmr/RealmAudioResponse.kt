package com.cart3r.bubbleasmr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Converts incoming audio levels into stable visual controls.
 *
 * All values are normalized to 0..1.
 * Call update() once per rendered frame.
 */
class RealmAudioResponse {

    data class Frame(
        val bass: Float,
        val mids: Float,
        val highs: Float,
        val bassPulse: Float,
        val growth: Float,
        val detail: Float,
        val expansion: Float,
        val glow: Float,
        val beatAccent: Float
    )

    private var bassSmooth = 0f
    private var midsSmooth = 0f
    private var highsSmooth = 0f

    private var previousBass = 0f
    private var beatEnvelope = 0f

    private var bassPulse = 0f
    private var growth = 0f
    private var detail = 0f
    private var expansion = 0f
    private var glow = 0f

    private var lastFrame = Frame(
        bass = 0f,
        mids = 0f,
        highs = 0f,
        bassPulse = 0f,
        growth = 0f,
        detail = 0f,
        expansion = 0f,
        glow = 0f,
        beatAccent = 0f
    )

    /**
     * Feed the audio values obtained from FractalAudioBus.
     *
     * dtSeconds is the elapsed frame time.
     */
    @Synchronized
    fun update(
        bassInput: Float,
        midsInput: Float,
        highsInput: Float,
        dtSeconds: Float
    ): Frame {
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)

        val bass = normalize(bassInput)
        val mids = normalize(midsInput)
        val highs = normalize(highsInput)

        // Fast attack, slower release keeps movement musical but calm.
        bassSmooth = smooth(bassSmooth, bass, dt, 0.075f, 0.42f)
        midsSmooth = smooth(midsSmooth, mids, dt, 0.11f, 0.52f)
        highsSmooth = smooth(highsSmooth, highs, dt, 0.045f, 0.32f)

        // Detect meaningful bass rises rather than every tiny fluctuation.
        val bassRise = max(0f, bassSmooth - previousBass)
        previousBass = bassSmooth

        val beatTrigger = ((bassRise - 0.055f) * 4.2f)
            .coerceIn(0f, 1f)

        beatEnvelope = max(
            beatTrigger,
            beatEnvelope * kotlin.math.exp(-dt * 3.8f)
        )

        // Slow, restrained visual response.
        bassPulse = smooth(
            bassPulse,
            bassSmooth,
            dt,
            0.18f,
            0.48f
        )

        growth = smooth(
            growth,
            midsSmooth,
            dt,
            0.28f,
            0.62f
        )

        detail = smooth(
            detail,
            highsSmooth,
            dt,
            0.10f,
            0.38f
        )

        expansion = (bassPulse * 0.72f +
            beatEnvelope * 0.28f).coerceIn(0f, 1f)

        glow = (
            bassPulse * 0.30f +
            midsSmooth * 0.24f +
            highsSmooth * 0.46f
        ).coerceIn(0f, 1f)

        lastFrame = Frame(
            bass = bassSmooth,
            mids = midsSmooth,
            highs = highsSmooth,
            bassPulse = bassPulse,
            growth = growth,
            detail = detail,
            expansion = expansion,
            glow = glow,
            beatAccent = beatEnvelope
        )

        return lastFrame
    }

    @Synchronized
    fun snapshot(): Frame = lastFrame

    @Synchronized
    fun reset() {
        bassSmooth = 0f
        midsSmooth = 0f
        highsSmooth = 0f
        previousBass = 0f
        beatEnvelope = 0f
        bassPulse = 0f
        growth = 0f
        detail = 0f
        expansion = 0f
        glow = 0f

        lastFrame = Frame(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f
        )
    }

    private fun normalize(value: Float): Float {
        if (!value.isFinite()) return 0f
        return abs(value).coerceIn(0f, 1f)
    }

    private fun smooth(
        current: Float,
        target: Float,
        dt: Float,
        attack: Float,
        release: Float
    ): Float {
        val timeConstant =
            if (target > current) attack else release

        val alpha = 1f - kotlin.math.exp(-dt / timeConstant)

        return (current + (target - current) * alpha)
            .coerceIn(0f, 1f)
    }
}
