package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight stereo binaural-beat oscillator.
 *
 * The caller supplies an interleaved Float PCM buffer [L, R, L, R...].
 * This class ADDS its signal to that buffer; it does not clear or play it.
 * Call renderInto() from the app's existing audio render thread.
 *
 * This is a DSP component. It must be integrated into the existing
 * audio engine rather than creating a competing AudioTrack or thread.
 */
class BinauralBeatSynthesizer(
    private val sampleRate: Int = 44_100
) {
    data class Settings(
        val enabled: Boolean = false,
        val carrierHz: Double = 400.0,
        val beatHz: Double = 6.0,
        /** Peak linear amplitude; not a calibrated SPL value. */
        val amplitude: Float = 0.06f,
        val fadeSeconds: Double = 2.0,
        val transitionSeconds: Double = 1.0
    ) {
        init {
            require(carrierHz > 0.0)
            require(beatHz in 0.1..30.0)
            require(carrierHz - beatHz / 2.0 > 0.0)
            require(amplitude in 0.0f..0.15f)
            require(fadeSeconds in 0.0..30.0)
            require(transitionSeconds in 0.0..60.0)
        }

        val leftHz: Double
            get() = carrierHz - beatHz / 2.0

        val rightHz: Double
            get() = carrierHz + beatHz / 2.0
    }

    private data class Command(
        val settings: Settings,
        val revision: Long
    )

    private val command = AtomicReference(
        Command(Settings(), 0L)
    )

    // Render-thread-owned state.
    private var seenRevision = -1L
    private var leftPhase = 0.0
    private var rightPhase = 0.0
    @Volatile private var channelTestMode = 0 // 0=off, 1=left-only, 2=right-only
    private var channelTestPhase = 0.0

    private var currentLeftHz = 397.0
    private var currentRightHz = 403.0
    private var currentGain = 0.0

    private var targetLeftHz = 397.0
    private var targetRightHz = 403.0
    private var targetGain = 0.0

    private var hzStepLeft = 0.0
    private var hzStepRight = 0.0
    private var gainStep = 0.0
    private var rampRemaining = 0

    init {
        require(sampleRate >= 8_000)
    }

    /** Safe to call from a UI/control thread. */
    fun setSettings(settings: Settings) {
        val previous = command.get()
        command.set(
            Command(settings, previous.revision + 1L)
        )
    }

    /** Fade out and disable the synthesizer. */
    fun fadeOut(seconds: Double = 2.0) {
        val previous = command.get().settings
        setSettings(
            previous.copy(
                enabled = false,
                fadeSeconds = seconds.coerceIn(0.0, 30.0)
            )
        )
    }

    /** Returns the last settings submitted via setSettings(). Safe to call from any thread. */
    fun currentSettings(): Settings = command.get().settings

    /** Brief diagnostic tone: 1 sends left only, 2 sends right only, 0 disables it. */
    fun setChannelTest(mode: Int) {
        channelTestMode = mode.coerceIn(0, 2)
    }

    /**
     * Adds stereo sine signals to the caller's interleaved Float buffer.
     *
     * frameOffset is measured in stereo frames, not float samples.
     * The buffer must contain [L, R, L, R...] samples.
     *
     * No per-sample allocations, locks, logging or callbacks.
     */
    fun renderInto(
        buffer: FloatArray,
        frameCount: Int,
        frameOffset: Int = 0
    ) {
        require(frameCount >= 0 && frameOffset >= 0)

        val first = frameOffset * 2
        val end = first + frameCount * 2
        require(end <= buffer.size)

        val latest = command.get()
        val channelTestAmplitude = minOf(latest.settings.amplitude.toDouble(), 0.03)

        if (latest.revision != seenRevision) {
            seenRevision = latest.revision

            val settings = latest.settings

            targetLeftHz = settings.leftHz
            targetRightHz = settings.rightHz
            targetGain =
                if (settings.enabled) settings.amplitude.toDouble()
                else 0.0
            val frequencyRamp =
                (settings.transitionSeconds * sampleRate).toInt()

            val gainRamp =
                (settings.fadeSeconds * sampleRate).toInt()

            rampRemaining = maxOf(frequencyRamp, gainRamp)

            if (rampRemaining <= 0) {
                currentLeftHz = targetLeftHz
                currentRightHz = targetRightHz
                currentGain = targetGain

                hzStepLeft = 0.0
                hzStepRight = 0.0
                gainStep = 0.0
            } else {
                hzStepLeft =
                    (targetLeftHz - currentLeftHz) / rampRemaining

                hzStepRight =
                    (targetRightHz - currentRightHz) / rampRemaining

                gainStep =
                    (targetGain - currentGain) / rampRemaining
            }
        }

        var index = first

        repeat(frameCount) {
            if (rampRemaining > 0) {
                currentLeftHz += hzStepLeft
                currentRightHz += hzStepRight
                currentGain += gainStep

                rampRemaining--

                if (rampRemaining == 0) {
                    currentLeftHz = targetLeftHz
                    currentRightHz = targetRightHz
                    currentGain = targetGain
                }
            }

            val testMode = channelTestMode
            if (testMode == 1) {
                buffer[index] += (sin(channelTestPhase) * channelTestAmplitude).toFloat()
            } else if (testMode == 2) {
                buffer[index + 1] += (sin(channelTestPhase) * channelTestAmplitude).toFloat()
            } else {
                buffer[index] += (sin(leftPhase) * currentGain).toFloat()
                buffer[index + 1] += (sin(rightPhase) * currentGain).toFloat()
            }

            channelTestPhase += 2.0 * PI * 440.0 / sampleRate
            if (channelTestPhase >= 2.0 * PI) channelTestPhase -= 2.0 * PI
            leftPhase += 2.0 * PI * currentLeftHz / sampleRate
            rightPhase += 2.0 * PI * currentRightHz / sampleRate

            if (leftPhase >= 2.0 * PI) {
                leftPhase -= 2.0 * PI
            }

            if (rightPhase >= 2.0 * PI) {
                rightPhase -= 2.0 * PI
            }

            index += 2
        }
    }
}
