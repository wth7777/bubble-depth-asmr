package com.cart3r.bubbleasmr

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Reliable, audible continuous sand-sifting loop with a smooth release envelope. */
internal class SandDriftAudioEngine {
    private val sampleRate = 24000
    private val sampleCount = sampleRate * 4
    private var track: AudioTrack? = null
    private var animator: ValueAnimator? = null
    @Volatile private var volume = 0.82f
    @Volatile private var target = 0f
    @Volatile private var released = false

    @Synchronized
    private fun ensureTrack() {
        if (track != null || released) return
        val samples = ShortArray(sampleCount)
        val random = Random(0x51F71)
        var low = 0.0
        var mid = 0.0
        var high = 0.0
        for (i in samples.indices) {
            val white = random.nextDouble(-1.0, 1.0)
            low += (white - low) * .0045
            mid += (white - mid) * .045
            high += (white - high) * .30
            val filtered = (high - mid) * .78 + (mid - low) * .25 + low * .11
            val slowSwish = .82 + .18 * sin(2.0 * PI * i / sampleRate * .13)
            val softGrain = if (random.nextFloat() > .9985f) random.nextDouble(-.08, .08) else 0.0
            // More usable signal energy than the previous very quiet filtered-noise bed.
            val sample = ((filtered * .78 + softGrain) * slowSwish).coerceIn(-.88, .88)
            samples[i] = (sample * Short.MAX_VALUE).toInt().toShort()
        }

        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBytes, sampleCount * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            return
        }
        val written = created.write(samples, 0, samples.size)
        if (written != samples.size) {
            created.release()
            return
        }
        if (created.setLoopPoints(0, samples.size, -1) != AudioTrack.SUCCESS) {
            created.release()
            return
        }
        created.setVolume(0f)
        track = created
    }

    @Synchronized
    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        if (target > 0f) applyVolume(target)
    }

    @Synchronized
    fun startOrUpdate(intensity: Float) {
        if (released) return
        ensureTrack()
        val player = track ?: return
        animator?.cancel()
        animator = null
        target = intensity.coerceIn(.58f, 1f)
        if (player.playState != AudioTrack.PLAYSTATE_PLAYING) {
            player.playbackHeadPosition = 0
            player.play()
        }
        applyVolume(target)
    }

    @Synchronized
    private fun applyVolume(intensity: Float) {
        // The View already multiplies the Sift level by the app's master Sound Mix.
        val gain = (volume * intensity * .98f).coerceIn(0f, .94f)
        try { track?.setVolume(gain) } catch (_: IllegalStateException) { }
    }

    @Synchronized
    fun fadeOut() {
        val player = track ?: return
        animator?.cancel()
        val start = (volume * target * .98f).coerceIn(0f, .94f)
        target = 0f
        animator = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener { value ->
                synchronized(this@SandDriftAudioEngine) {
                    try { track?.setVolume((value.animatedValue as Float).coerceIn(0f, .94f)) }
                    catch (_: IllegalStateException) { }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    synchronized(this@SandDriftAudioEngine) {
                        if (target == 0f) {
                            try { player.pause(); player.flush() } catch (_: IllegalStateException) { }
                        }
                        animator = null
                    }
                }
            })
            start()
        }
    }

    @Synchronized
    fun stopImmediately() {
        animator?.cancel()
        animator = null
        target = 0f
        try { track?.setVolume(0f); track?.pause(); track?.flush() }
        catch (_: IllegalStateException) { }
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        animator?.cancel()
        animator = null
        try { track?.pause(); track?.release() } catch (_: IllegalStateException) { }
        track = null
    }
}
