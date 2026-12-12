package com.cart3r.bubbleasmr.audio

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pass-through Media3 processor: analyzes decoded PCM16 while preserving playback bytes. */
@OptIn(UnstableApi::class)
class LuminousPcmAudioProcessor(
    private val trackId: String,
    private val bus: LuminousAudioBus,
    private val spectrumBus: LuminousSpectrumBus = LuminousSpectrumBus,
    private val gainProvider: () -> Float = { 1f }
) : BaseAudioProcessor() {
    private var analyzer: PcmBandAnalyzer? = null
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        analyzer = PcmBandAnalyzer(
            inputAudioFormat.sampleRate, inputAudioFormat.channelCount,
            onSpectrumFrame = { spectrumBus.publishInternal(trackId, it, gainProvider()) }
        ) { bus.publishInternal(trackId, it, gainProvider()) }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val view = inputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val bytes = ByteArray(view.remaining())
        view.get(bytes)
        analyzer?.acceptPcm16(bytes)
        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        output.flip()
    }

    override fun onReset() {
        analyzer = null
        bus.removeInternal(trackId)
        spectrumBus.removeInternal(trackId)
    }
}
