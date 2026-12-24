package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Audio-thread half of custom-song playback. The decoder worker writes to the
 * ring and publishes readiness/EOS; this class consumes fixed blocks and feeds
 * the dedicated 8D DSP. It never performs I/O, waits, or allocates in renderInto.
 */
class CustomSong8DPlaybackCore(
    private val sampleRate: Int,
    private val ring: StereoPcmRingBuffer,
    private val dsp: CustomSongEightDDsp,
    private val maximumBlockFrames: Int = 512
) {
    private val decodedBlock = FloatArray(maximumBlockFrames * 2)
    private val playing = AtomicBoolean(false)
    private val prepared = AtomicBoolean(false)
    private val decoderFinished = AtomicBoolean(false)
    private val completed = AtomicBoolean(false)
    private val resumeAfterSeek = AtomicBoolean(false)
    private val consumedFrames = AtomicLong(0L)
    private val seekPositionMs = AtomicLong(0L)
    private val seekVersion = AtomicLong(0L)
    private val acknowledgedSeekVersion = AtomicLong(0L)
    private val producerQuiescedSeekVersion = AtomicLong(0L)

    init {
        require(sampleRate >= 8_000)
        require(maximumBlockFrames > 0)
    }

    fun markPrepared() { prepared.set(true) }
    fun markPreparing() { prepared.set(false) }
    fun markDecoderFinished() { decoderFinished.set(true) }

    fun play(): Boolean {
        if (!prepared.get() || completed.get()) return false
        playing.set(true)
        return true
    }

    fun pause() {
        playing.set(false)
        resumeAfterSeek.set(false)
    }

    /** Decoder-worker seek handshake. Audio thread acknowledges after discarding the old PCM. */
    fun requestSeek(positionMs: Long, resumePlayback: Boolean = playing.get()): Long {
        resumeAfterSeek.set(resumePlayback)
        playing.set(false)
        prepared.set(false)
        seekPositionMs.set(positionMs.coerceAtLeast(0L))
        return seekVersion.incrementAndGet()
    }

    fun latestSeekVersion(): Long = seekVersion.get()
    /** Decoder calls this only after it has stopped writing old-track PCM. */
    fun markProducerQuiesced(version: Long) {
        producerQuiescedSeekVersion.lazySet(version)
    }
    fun isSeekAcknowledged(version: Long): Boolean = acknowledgedSeekVersion.get() == version
    fun seekTargetUs(): Long = seekPositionMs.get() * 1_000L

    /** Call from decoder thread only after seek and prebuffer have completed. */
    fun completeSeek(version: Long, sourceFinished: Boolean = false) {
        check(isSeekAcknowledged(version))
        consumedFrames.set(seekPositionMs.get() * sampleRate / 1_000L)
        completed.set(false)
        decoderFinished.set(sourceFinished)
        prepared.set(true)
        dsp.resetJourney()
        if (resumeAfterSeek.getAndSet(false)) playing.set(true)
        // The journey is tied to the song's play time, not its absolute media
        // position. A seek starts a fresh smooth movement cycle at the new point.
    }

    /** Called once per block by the existing shared AudioTrack render thread. */
    fun renderInto(outputStereo: FloatArray, frameCount: Int): Int {
        require(frameCount in 0..maximumBlockFrames)
        require(frameCount * 2 <= outputStereo.size)
        val requestedSeek = seekVersion.get()
        if (requestedSeek != acknowledgedSeekVersion.get()) {
            // Two-phase seek barrier: decoder must first quiesce the SPSC
            // producer. Only then may the audio-thread consumer discard old PCM.
            if (producerQuiescedSeekVersion.get() >= requestedSeek) {
                ring.discardBuffered()
                acknowledgedSeekVersion.lazySet(requestedSeek)
            }
            zero(outputStereo, frameCount)
            return 0
        }
        if (!playing.get() || !prepared.get()) {
            zero(outputStereo, frameCount)
            return 0
        }

        val validFrames = ring.readOrSilence(decodedBlock, frameCount)
        dsp.renderInto(decodedBlock, outputStereo, validFrames)
        if (validFrames > 0) consumedFrames.addAndGet(validFrames.toLong())
        if (validFrames < frameCount && !decoderFinished.get()) underruns.incrementAndGet()
        if (decoderFinished.get() && ring.readableFrames == 0 && validFrames == 0) {
            playing.set(false)
            completed.set(true)
        }
        return validFrames
    }

    val isPlaying: Boolean get() = playing.get()
    val isPrepared: Boolean get() = prepared.get()
    val isComplete: Boolean get() = completed.get()
    val bufferedFrames: Int get() = ring.readableFrames
    val underrunCount: Long get() = underruns.get()
    val positionMs: Long get() = consumedFrames.get() * 1_000L / sampleRate

    private val underruns = AtomicLong(0L)

    private fun zero(output: FloatArray, frameCount: Int) {
        val sampleCount = frameCount * 2
        for (i in 0 until sampleCount) output[i] = 0f
    }
}
