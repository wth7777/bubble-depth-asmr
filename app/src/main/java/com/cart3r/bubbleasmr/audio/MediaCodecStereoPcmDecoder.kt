package com.cart3r.bubbleasmr.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Streaming Android decoder for user-selected audio documents.
 *
 * All extractor/codec calls and PCM conversion run on one worker thread. The only
 * interaction with the real-time audio thread is the non-blocking SPSC ring write.
 * No converted song is written to disk or exposed as an exportable file.
 */
class MediaCodecStereoPcmDecoder(
    context: Context,
    private val uri: Uri,
    private val ring: StereoPcmRingBuffer,
    private val playbackCore: CustomSong8DPlaybackCore,
    private val outputSampleRate: Int = 44_100,
    private val listener: Listener
) : Closeable {

    interface Listener {
        fun onPreparing()
        fun onPrepared(durationMs: Long, seekPositionMs: Long)
        fun onProgress(decodedPositionMs: Long)
        fun onCompleted()
        fun onError(message: String, cause: Throwable? = null)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val seekVersion = AtomicLong(0L)
    private val seekTargetUs = AtomicLong(0L)
    private val publishedReadyVersion = AtomicLong(-1L)
    private val worker = Thread(::decodeLoop, "Stillwater-CustomSong-Decoder").apply {
        priority = Thread.NORM_PRIORITY
        isDaemon = true
    }

    @Volatile private var durationMs: Long = 0L

    init {
        require(outputSampleRate in 8_000..192_000)
        worker.start()
    }

    /**
     * Pair this with the token returned by CustomSong8DPlaybackCore.requestSeek().
     * Sharing the token prevents producer/audio-consumer seek barriers drifting apart.
     */
    fun requestSeek(positionMs: Long, seekToken: Long) {
        require(seekToken > 0L)
        val bounded = positionMs.coerceAtLeast(0L).let {
            if (durationMs > 0L) it.coerceAtMost(durationMs) else it
        }
        seekTargetUs.set(bounded * 1_000L)
        seekVersion.set(seekToken)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.interrupt()
        // Codec and extractor are released by their owning worker thread.
    }

    private fun decodeLoop() {
        var localExtractor: MediaExtractor? = null
        var localCodec: MediaCodec? = null
        try {
            post { listener.onPreparing() }
            localExtractor = MediaExtractor()
            localExtractor.setDataSource(appContext, uri, null)

            var audioTrack = -1
            var inputFormat: MediaFormat? = null
            for (index in 0 until localExtractor.trackCount) {
                val format = localExtractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = index
                    inputFormat = format
                    break
                }
            }
            check(audioTrack >= 0 && inputFormat != null) { "The selected file contains no supported audio track." }
            val selectedInputFormat: MediaFormat = inputFormat
            val mime = selectedInputFormat.getString(MediaFormat.KEY_MIME)
                ?: error("The selected audio format is not recognized.")
            durationMs = selectedInputFormat.longOrZero(MediaFormat.KEY_DURATION) / 1_000L
            localExtractor.selectTrack(audioTrack)
            localCodec = MediaCodec.createDecoderByType(mime)
            localCodec.configure(selectedInputFormat, null, null, 0)
            localCodec.start()

            var sourceRate = selectedInputFormat.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44_100)
            var sourceChannels = selectedInputFormat.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var resampler = StreamingStereoResampler(sourceRate, outputSampleRate)
            val sourceScratch = FloatArray(MAX_INPUT_FRAMES * 2)
            val outputScratch = FloatArray(MAX_OUTPUT_FRAMES * 2)
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var decoderEosPublished = false
            var playbackCompletionPublished = false
            var processedSeekVersion = 0L
            var activeSeekTargetUs = 0L
            var trimToTarget = false
            var lastProgressMs = 0L

            while (!closed.get()) {
                if (outputEos) {
                    if (!decoderEosPublished) {
                        playbackCore.markDecoderFinished()
                        decoderEosPublished = true
                    }
                    while (!closed.get() && seekVersion.get() == processedSeekVersion) {
                        if (!playbackCompletionPublished && playbackCore.isComplete) {
                            playbackCompletionPublished = true
                            post { listener.onCompleted() }
                        }
                        try { Thread.sleep(20L) } catch (_: InterruptedException) { if (closed.get()) break }
                    }
                    if (closed.get()) break
                }

                val requestedSeek = seekVersion.get()
                if (requestedSeek != processedSeekVersion) {
                    // Stop producing old-track PCM before asking the audio thread to discard it.
                    // Coalesce rapid slider seeks to the newest token so producer/consumer
                    // acknowledgements cannot deadlock on an obsolete intermediate request.
                    var barrierVersion = requestedSeek
                    playbackCore.markProducerQuiesced(barrierVersion)
                    while (!closed.get()) {
                        val newestVersion = seekVersion.get()
                        if (newestVersion != barrierVersion) {
                            barrierVersion = newestVersion
                            playbackCore.markProducerQuiesced(barrierVersion)
                        }
                        if (playbackCore.isSeekAcknowledged(barrierVersion)) break
                        try { Thread.sleep(2L) } catch (_: InterruptedException) { if (closed.get()) break }
                    }
                    if (closed.get()) break
                    activeSeekTargetUs = seekTargetUs.get()
                    localExtractor.seekTo(activeSeekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    localCodec.flush()
                    inputEos = false
                    outputEos = false
                    decoderEosPublished = false
                    playbackCompletionPublished = false
                    trimToTarget = true
                    lastProgressMs = activeSeekTargetUs / 1_000L
                    resampler = StreamingStereoResampler(sourceRate, outputSampleRate)
                    processedSeekVersion = barrierVersion
                    post { listener.onPreparing() }
                }

                if (!inputEos) {
                    val inputIndex = localCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = localCodec.getInputBuffer(inputIndex)
                            ?: error("Decoder did not provide an input buffer.")
                        inputBuffer.clear()
                        val sampleSize = localExtractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            localCodec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val pts = localExtractor.sampleTime.coerceAtLeast(0L)
                            localCodec.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0)
                            localExtractor.advance()
                        }
                    }
                }

                val outputIndex = localCodec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val changedFormat = localCodec.outputFormat
                        sourceRate = changedFormat.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sourceRate)
                        sourceChannels = changedFormat.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, sourceChannels)
                        pcmEncoding = changedFormat.integerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        require(sourceRate in 8_000..192_000) { "This audio sample rate is not supported." }
                        require(sourceChannels in 1..8) { "This audio channel layout is not supported." }
                        require(pcmEncoding == AudioFormat.ENCODING_PCM_16BIT ||
                            pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT ||
                            pcmEncoding == AudioFormat.ENCODING_PCM_8BIT) { "The decoder returned an unsupported PCM format." }
                        resampler = StreamingStereoResampler(sourceRate, outputSampleRate)
                    }
                    outputIndex >= 0 -> {
                        val outputBuffer = localCodec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val channels = sourceChannels
                            val bytesPerSample = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                else -> 2
                            }
                            val frameBytes = channels * bytesPerSample
                            val totalFrames = info.size / frameBytes
                            val boundedOutput = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            boundedOutput.position(info.offset)
                            boundedOutput.limit(info.offset + totalFrames * frameBytes)
                            val byteBuffer = boundedOutput.slice().order(ByteOrder.LITTLE_ENDIAN)
                            var sourceFrameOffset = 0
                            var remainingFrames = totalFrames
                            if (trimToTarget) {
                                val outputPts = info.presentationTimeUs.coerceAtLeast(0L)
                                val endUs = outputPts + totalFrames.toLong() * 1_000_000L / sourceRate
                                if (endUs <= activeSeekTargetUs) {
                                    remainingFrames = 0
                                } else {
                                    val skip = if (outputPts < activeSeekTargetUs) {
                                        ((activeSeekTargetUs - outputPts) * sourceRate / 1_000_000L).toInt()
                                    } else 0
                                    sourceFrameOffset = skip.coerceIn(0, totalFrames)
                                    remainingFrames -= sourceFrameOffset
                                    trimToTarget = false
                                }
                            }

                            while (remainingFrames > 0 && !closed.get()) {
                                val chunkFrames = min(remainingFrames, MAX_INPUT_FRAMES)
                                downmixToStereo(byteBuffer, sourceFrameOffset, chunkFrames, channels, pcmEncoding, sourceScratch)
                                val outFrames = resampler.process(sourceScratch, 0, chunkFrames, outputScratch)
                                if (!writeAll(outputScratch, outFrames, processedSeekVersion)) break
                                sourceFrameOffset += chunkFrames
                                remainingFrames -= chunkFrames
                            }
                            val progressUs = info.presentationTimeUs + totalFrames.toLong() * 1_000_000L / sourceRate
                            val progressMs = progressUs / 1_000L
                            if (progressMs - lastProgressMs >= PROGRESS_INTERVAL_MS) {
                                lastProgressMs = progressMs
                                post { listener.onProgress(progressMs) }
                            }
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            val finalFrames = resampler.finish(outputScratch)
                            if (writeAll(outputScratch, finalFrames, processedSeekVersion)) outputEos = true
                        }
                        localCodec.releaseOutputBuffer(outputIndex, false)
                    }
                }

                if (outputEos) {
                    if (ring.readableFrames > 0 || processedSeekVersion > 0L) {
                        publishPrepared(processedSeekVersion, sourceFinished = true)
                    } else if (!playbackCore.isPrepared) {
                        error("The selected file did not contain decodable audio samples.")
                    }
                }
            }

        } catch (failure: Throwable) {
            if (!closed.get()) {
                Log.e(TAG, "Custom-song decode failed", failure)
                post { listener.onError(failure.message ?: "Unable to decode this audio file.", failure) }
            }
        } finally {
            playbackCore.pause()
            runCatching { localCodec?.stop() }
            runCatching { localCodec?.release() }
            runCatching { localExtractor?.release() }
        }
    }

    private fun downmixToStereo(
        input: ByteBuffer,
        sourceFrameOffset: Int,
        frameCount: Int,
        channels: Int,
        encoding: Int,
        destination: FloatArray
    ) {
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        val frameBytes = channels * bytesPerSample
        for (frame in 0 until frameCount) {
            val base = (sourceFrameOffset + frame) * frameBytes
            var left: Float
            var right: Float
            when (channels) {
                1 -> {
                    val mono = readPcm(input, base, encoding)
                    left = mono
                    right = mono
                }
                2 -> {
                    left = readPcm(input, base, encoding)
                    right = readPcm(input, base + bytesPerSample, encoding)
                }
                else -> {
                    // Standard decoded PCM layouts: 3.0 (L,R,C), quad (L,R,LS,RS),
                    // 5.0 (L,R,C,LS,RS), 5.1 (L,R,C,LFE,LS,RS), 6.1 and 7.1.
                    // LFE is deliberately omitted; centre/back-centre feed both ears.
                    left = readPcm(input, base, encoding)
                    right = readPcm(input, base + bytesPerSample, encoding)
                    var normalization = 1.0f
                    if (channels == 3 || channels >= 5) {
                        val centre = readPcm(input, base + 2 * bytesPerSample, encoding) * 0.7071f
                        left += centre
                        right += centre
                        normalization += 0.7071f
                    }
                    when (channels) {
                        4 -> {
                            left += readPcm(input, base + 2 * bytesPerSample, encoding) * 0.5f
                            right += readPcm(input, base + 3 * bytesPerSample, encoding) * 0.5f
                            normalization += 0.5f
                        }
                        5 -> {
                            left += readPcm(input, base + 3 * bytesPerSample, encoding) * 0.5f
                            right += readPcm(input, base + 4 * bytesPerSample, encoding) * 0.5f
                            normalization += 0.5f
                        }
                        6 -> {
                            left += readPcm(input, base + 4 * bytesPerSample, encoding) * 0.5f
                            right += readPcm(input, base + 5 * bytesPerSample, encoding) * 0.5f
                            normalization += 0.5f
                        }
                        7 -> {
                            val backCentre = readPcm(input, base + 4 * bytesPerSample, encoding) * 0.35f
                            left += backCentre + readPcm(input, base + 5 * bytesPerSample, encoding) * 0.5f
                            right += backCentre + readPcm(input, base + 6 * bytesPerSample, encoding) * 0.5f
                            normalization += 0.85f
                        }
                        8 -> {
                            left += readPcm(input, base + 4 * bytesPerSample, encoding) * 0.35f
                            right += readPcm(input, base + 5 * bytesPerSample, encoding) * 0.35f
                            left += readPcm(input, base + 6 * bytesPerSample, encoding) * 0.5f
                            right += readPcm(input, base + 7 * bytesPerSample, encoding) * 0.5f
                            normalization += 1.7f
                        }
                    }
                    left = (left / normalization).coerceIn(-1f, 1f)
                    right = (right / normalization).coerceIn(-1f, 1f)
                }
            }
            destination[frame * 2] = left
            destination[frame * 2 + 1] = right
        }
    }

    private fun readPcm(buffer: ByteBuffer, byteOffset: Int, encoding: Int): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> buffer.getFloat(byteOffset).coerceIn(-1f, 1f)
        AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get(byteOffset).toInt() and 0xff) - 128) / 128f
        else -> buffer.getShort(byteOffset) / 32768f
    }


    private fun publishPrepared(version: Long, sourceFinished: Boolean = false) {
        if (seekVersion.get() != version) return
        if (publishedReadyVersion.get() == version) {
            if (sourceFinished) playbackCore.markDecoderFinished()
            return
        }
        if (!publishedReadyVersion.compareAndSet(publishedReadyVersion.get(), version)) return
        if (version > 0L) playbackCore.completeSeek(version, sourceFinished) else playbackCore.markPrepared()
        if (version == 0L && sourceFinished) playbackCore.markDecoderFinished()
        val seekMs = seekTargetUs.get() / 1_000L
        post { if (seekVersion.get() == version) listener.onPrepared(durationMs, seekMs) }
    }

    /** Decoder worker may wait for ring space; the audio consumer never waits for this producer. */
    private fun writeAll(samples: FloatArray, frameCount: Int, expectedSeekVersion: Long): Boolean {
        var offset = 0
        while (offset < frameCount && !closed.get()) {
            // A seek stops production immediately, even if the ring is full and
            // the audio consumer has paused. This prevents a producer/consumer deadlock.
            if (seekVersion.get() != expectedSeekVersion) return false
            val written = ring.write(samples, offset, frameCount - offset)
            if (written > 0) {
                offset += written
                if (ring.readableFrames >= PREBUFFER_FRAMES) publishPrepared(expectedSeekVersion)
            }
            else {
                try { Thread.sleep(2L) } catch (_: InterruptedException) { if (closed.get()) return false }
            }
        }
        return offset == frameCount && !closed.get()
    }

    private fun post(action: () -> Unit) {
        mainHandler.post {
            if (!closed.get()) action()
        }
    }

    private fun MediaFormat.integerOrDefault(key: String, fallback: Int): Int =
        if (containsKey(key)) getInteger(key) else fallback

    private fun MediaFormat.longOrZero(key: String): Long =
        if (containsKey(key)) getLong(key) else 0L

    companion object {
        private const val TAG = "StillwaterCustom8D"
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val MAX_INPUT_FRAMES = 4_096
        // Covers the worst supported upsample ratio (8 kHz -> 44.1 kHz) with headroom.
        private const val MAX_OUTPUT_FRAMES = 24_000
        private const val PREBUFFER_FRAMES = 66_150 // 1.5 seconds at 44.1 kHz.
        private const val PROGRESS_INTERVAL_MS = 250L
    }
}
