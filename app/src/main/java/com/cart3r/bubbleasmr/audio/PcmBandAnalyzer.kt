package com.cart3r.bubbleasmr.audio

/**
 * Backwards-compatible adapter: existing callers continue receiving the original
 * bass/mids/highs/beat frame, while the same FFT pass also emits the 24-band frame.
 */
class PcmBandAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
    fftSize: Int = 2048,
    private val onSpectrumFrame: ((LuminousSpectrumFrame) -> Unit)? = null,
    private val onFrame: (LuminousAudioFrame) -> Unit
) {
    private val delegate = LuminousSpectrumAnalyzer(
        sampleRate = sampleRate,
        channels = channels,
        fftSize = maxOf(4096, fftSize),
        hopSize = maxOf(1024, maxOf(4096, fftSize) / 4),
        onFrame = { spectrum ->
            onSpectrumFrame?.invoke(spectrum)
            onFrame(
                LuminousAudioFrame(
                    bass = spectrum.bass,
                    mids = (spectrum.lowMids * 0.42f + spectrum.mids * 0.58f),
                    highs = spectrum.highs,
                    beat = spectrum.beat,
                    timestampNanos = spectrum.timestampNanos
                )
            )
        }
    )

    fun acceptPcm16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) =
        delegate.acceptPcm16(bytes, offset, length)

    fun acceptShorts(pcm: ShortArray, length: Int = pcm.size) = delegate.acceptShorts(pcm, length)
}
