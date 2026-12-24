package com.cart3r.bubbleasmr.audio

import java.util.concurrent.atomic.AtomicLong

/**
 * Fixed-capacity single-producer/single-consumer stereo PCM queue.
 * Decoder thread is the only producer; the existing AudioTrack render thread is
 * the only consumer. No locks, allocations, blocking waits, or file/codec work
 * occur in the consumer methods.
 */
class StereoPcmRingBuffer(capacityFrames: Int) {
    private val capacityFrames: Int
    private val mask: Long
    private val samples: FloatArray
    private val readSequence = AtomicLong(0L)
    private val writeSequence = AtomicLong(0L)

    init {
        require(capacityFrames >= 2 && capacityFrames and (capacityFrames - 1) == 0) {
            "capacityFrames must be a power of two and at least two"
        }
        this.capacityFrames = capacityFrames
        mask = (capacityFrames - 1).toLong()
        samples = FloatArray(capacityFrames * CHANNELS)
    }

    val readableFrames: Int
        get() = (writeSequence.get() - readSequence.get()).coerceIn(0L, capacityFrames.toLong()).toInt()

    val writableFrames: Int
        get() = capacityFrames - readableFrames

    /** Writes as many complete stereo frames as fit; returns frames accepted. */
    fun write(source: FloatArray, sourceFrameOffset: Int, frameCount: Int): Int {
        require(sourceFrameOffset >= 0 && frameCount >= 0)
        require((sourceFrameOffset.toLong() + frameCount) * CHANNELS <= source.size.toLong())
        val writeAt = writeSequence.get()
        val readAt = readSequence.get()
        val free = (capacityFrames.toLong() - (writeAt - readAt)).coerceAtLeast(0L).toInt()
        val count = minOf(frameCount, free)
        for (frame in 0 until count) {
            val ringFrame = ((writeAt + frame) and mask).toInt() * CHANNELS
            val sourceSample = (sourceFrameOffset + frame) * CHANNELS
            samples[ringFrame] = source[sourceSample]
            samples[ringFrame + 1] = source[sourceSample + 1]
        }
        if (count > 0) writeSequence.lazySet(writeAt + count)
        return count
    }

    /**
     * Reads up to frameCount frames, zero-fills any shortage, and returns the
     * number of real frames read. The output array is caller-owned/reused.
     */
    fun readOrSilence(destination: FloatArray, frameCount: Int): Int {
        require(frameCount >= 0 && frameCount.toLong() * CHANNELS <= destination.size.toLong())
        val readAt = readSequence.get()
        val writeAt = writeSequence.get()
        val count = minOf(frameCount, (writeAt - readAt).coerceAtLeast(0L).toInt())
        for (frame in 0 until count) {
            val ringFrame = ((readAt + frame) and mask).toInt() * CHANNELS
            val destinationSample = frame * CHANNELS
            destination[destinationSample] = samples[ringFrame]
            destination[destinationSample + 1] = samples[ringFrame + 1]
        }
        for (frame in count until frameCount) {
            val destinationSample = frame * CHANNELS
            destination[destinationSample] = 0f
            destination[destinationSample + 1] = 0f
        }
        if (count > 0) readSequence.lazySet(readAt + count)
        return count
    }

    /** Discards queued frames. Call only from the consumer/audio thread. */
    fun discardBuffered() {
        readSequence.lazySet(writeSequence.get())
    }

    fun clear() {
        // Call only after producer and consumer have been stopped/quiesced.
        readSequence.set(0L)
        writeSequence.set(0L)
    }

    companion object {
        const val CHANNELS = 2
        const val DEFAULT_CAPACITY_SECONDS = 12
        const val DEFAULT_SAMPLE_RATE = 44_100
        const val DEFAULT_CAPACITY_FRAMES = 1 shl 19 // 524,288 frames (~11.89 s at 44.1 kHz)
    }
}
