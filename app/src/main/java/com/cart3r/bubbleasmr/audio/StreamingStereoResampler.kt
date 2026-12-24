package com.cart3r.bubbleasmr.audio

/**
 * Stateful linear stereo resampler for the decoder worker (never the audio thread).
 * Accepts bounded input chunks and preserves interpolation continuity at chunk edges.
 */
class StreamingStereoResampler(
    private val inputSampleRate: Int,
    private val outputSampleRate: Int
) {
    private val step = inputSampleRate.toDouble() / outputSampleRate
    private var nextInputPosition = 0.0
    private var totalInputFrames = 0L
    private var previousLeft = 0f
    private var previousRight = 0f
    private var hasPrevious = false
    private var finished = false

    init {
        require(inputSampleRate in 8_000..192_000)
        require(outputSampleRate in 8_000..192_000)
    }

    /** Returns output frames written. Destination capacity must cover the chunk's rate ratio. */
    fun process(
        inputStereo: FloatArray,
        inputFrameOffset: Int,
        inputFrameCount: Int,
        outputStereo: FloatArray
    ): Int {
        check(!finished) { "resampler already finished" }
        require(inputFrameOffset >= 0 && inputFrameCount >= 0)
        require((inputFrameOffset.toLong() + inputFrameCount) * 2 <= inputStereo.size.toLong())
        require(outputStereo.size % 2 == 0)
        val start = totalInputFrames
        val end = start + inputFrameCount
        var written = 0
        val capacity = outputStereo.size / 2

        while (written < capacity && nextInputPosition + 1.0 < end.toDouble()) {
            val leftIndex = nextInputPosition.toLong()
            val fraction = nextInputPosition - leftIndex
            val leftA = sample(inputStereo, inputFrameOffset, start, leftIndex, true)
            val rightA = sample(inputStereo, inputFrameOffset, start, leftIndex, false)
            val leftB = sample(inputStereo, inputFrameOffset, start, leftIndex + 1L, true)
            val rightB = sample(inputStereo, inputFrameOffset, start, leftIndex + 1L, false)
            outputStereo[written * 2] = (leftA + (leftB - leftA) * fraction).toFloat()
            outputStereo[written * 2 + 1] = (rightA + (rightB - rightA) * fraction).toFloat()
            written++
            nextInputPosition += step
        }

        if (inputFrameCount > 0) {
            val last = (inputFrameOffset + inputFrameCount - 1) * 2
            previousLeft = inputStereo[last]
            previousRight = inputStereo[last + 1]
            hasPrevious = true
        }
        totalInputFrames = end
        return written
    }

    /** Flushes the final held sample at EOF. Call exactly once after the last input chunk. */
    fun finish(outputStereo: FloatArray): Int {
        check(!finished) { "resampler already finished" }
        finished = true
        if (!hasPrevious) return 0
        require(outputStereo.size % 2 == 0)
        var written = 0
        val capacity = outputStereo.size / 2
        while (written < capacity && nextInputPosition < totalInputFrames.toDouble() - 1.0e-7) {
            val lastIndex = totalInputFrames - 1L
            val leftIndex = nextInputPosition.toLong().coerceAtMost(lastIndex)
            val rightIndex = (leftIndex + 1L).coerceAtMost(lastIndex)
            val fraction = (nextInputPosition - leftIndex).coerceIn(0.0, 1.0)
            val leftA = lastSampleOrPrevious(leftIndex, true)
            val rightA = lastSampleOrPrevious(leftIndex, false)
            val leftB = lastSampleOrPrevious(rightIndex, true)
            val rightB = lastSampleOrPrevious(rightIndex, false)
            outputStereo[written * 2] = (leftA + (leftB - leftA) * fraction).toFloat()
            outputStereo[written * 2 + 1] = (rightA + (rightB - rightA) * fraction).toFloat()
            written++
            nextInputPosition += step
        }
        return written
    }

    private fun sample(
        input: FloatArray,
        offsetFrames: Int,
        chunkStart: Long,
        absoluteFrame: Long,
        left: Boolean
    ): Double {
        if (absoluteFrame == chunkStart - 1L) {
            check(hasPrevious)
            return if (left) previousLeft.toDouble() else previousRight.toDouble()
        }
        val local = (absoluteFrame - chunkStart).toInt()
        val index = (offsetFrames + local) * 2 + if (left) 0 else 1
        return input[index].toDouble()
    }

    private fun lastSampleOrPrevious(absoluteFrame: Long, left: Boolean): Double {
        // finish() is only called after the last process() chunk, so the only
        // retained source sample is the final frame. Earlier positions can only
        // occur if a very low output rate leaves a final fractional sample pending.
        check(absoluteFrame == totalInputFrames - 1L)
        return if (left) previousLeft.toDouble() else previousRight.toDouble()
    }
}
