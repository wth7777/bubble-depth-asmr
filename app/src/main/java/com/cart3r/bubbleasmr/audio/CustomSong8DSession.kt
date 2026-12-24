package com.cart3r.bubbleasmr.audio

import android.content.Context
import android.net.Uri
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One custom-song playback session. The owning ASMR engine calls renderInto from
 * its existing shared AudioTrack render loop; this class never creates an AudioTrack.
 * Construct it off the audio thread after the current 8D source has been stopped.
 */
class CustomSong8DSession(
    context: Context,
    uri: Uri,
    hrtfDataset: MitKemarHrtfDataset,
    listener: MediaCodecStereoPcmDecoder.Listener,
    ringCapacityFrames: Int = StereoPcmRingBuffer.DEFAULT_CAPACITY_FRAMES
) : Closeable {
    private val sampleRate = hrtfDataset.sampleRate.also { require(it == 44_100) }
    private val closed = AtomicBoolean(false)
    private val ring = StereoPcmRingBuffer(ringCapacityFrames)
    private val spatialRenderer = MitKemarCustomSongSpatialRenderer(hrtfDataset, sampleRate)
    private val dsp = CustomSongEightDDsp(sampleRate, spatialRenderer)
    private val core = CustomSong8DPlaybackCore(sampleRate, ring, dsp)
    private val decoder = MediaCodecStereoPcmDecoder(
        context = context,
        uri = uri,
        ring = ring,
        playbackCore = core,
        outputSampleRate = sampleRate,
        listener = listener
    )

    fun play(): Boolean = !closed.get() && core.play()
    fun pause() = core.pause()
    fun setVolume(volume: Float) = dsp.setVolume(volume)

    /** Called once per block from the engine's existing audio render thread. */
    fun renderInto(destinationStereo: FloatArray, frameCount: Int): Int {
        if (closed.get()) {
            val samples = (frameCount * 2).coerceAtMost(destinationStereo.size)
            for (index in 0 until samples) destinationStereo[index] = 0f
            return 0
        }
        return core.renderInto(destinationStereo, frameCount)
    }

    /** Call from the control/UI thread; the shared token coordinates both SPSC endpoints. */
    fun seekTo(positionMs: Long): Long {
        check(!closed.get()) { "Playback session is closed" }
        val token = core.requestSeek(positionMs)
        decoder.requestSeek(positionMs, token)
        return token
    }

    /** Replay from the beginning after completion, automatically resuming after prebuffer. */
    fun replayFromStart(): Long {
        check(!closed.get()) { "Playback session is closed" }
        val token = core.requestSeek(0L, resumePlayback = true)
        decoder.requestSeek(0L, token)
        return token
    }

    val isPrepared: Boolean get() = core.isPrepared
    val isPlaying: Boolean get() = core.isPlaying
    val isComplete: Boolean get() = core.isComplete
    val positionMs: Long get() = core.positionMs
    val bufferedFrames: Int get() = core.bufferedFrames
    val underrunCount: Long get() = core.underrunCount

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        core.pause()
        decoder.close()
    }
}
