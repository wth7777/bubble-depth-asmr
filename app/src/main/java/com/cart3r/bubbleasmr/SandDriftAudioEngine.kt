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

/** Soft, airy sand-sifting sound. Independent of Bubble Drift's audio pipeline. */
internal class SandDriftAudioEngine {
    private val sampleRate = 24000
    private val sampleCount = sampleRate * 4
    private var track: AudioTrack? = null
    private var animator: ValueAnimator? = null
    private var volume = .88f
    private var target = 0f
    private var released = false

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
            low += (white - low) * .006
            mid += (white - mid) * .055
            high += (white - high) * .34
            // Airy broadband bed with soft granular swishes, not sharp crackle.
            // A broad, soft high-frequency hiss with a little lower-body sand movement.
            // Avoid sparse crackles: the sound should read as continuous sifting.
            val airy = (high - mid) * .92 + (mid - low) * .20 + low * .08
            val slowSwish = (0.78 + 0.22 * sin(2.0 * PI * i / sampleRate * .16))
            val grain = if (random.nextFloat() > .9990f) random.nextFloat() * .035 - .0175 else 0.0
            val value = (airy * .48 + grain) * slowSwish
            samples[i] = (value.coerceIn(-.8, .8) * Short.MAX_VALUE).toInt().toShort()
        }
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleCount * 2)
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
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
            .setBufferSizeInBytes(minBytes)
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
        val loopResult = created.setLoopPoints(0, samples.size, -1)
        if (loopResult != AudioTrack.SUCCESS) {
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
        target = intensity.coerceIn(.42f, 1f)
        if (player.playState != AudioTrack.PLAYSTATE_PLAYING) {
            player.playbackHeadPosition = 0
            player.play()
        }
        applyVolume(target)
    }

    @Synchronized
    private fun applyVolume(intensity: Float) {
        // The view's volume is already multiplied by the app's master Sound Mix.
        val gain = (volume * intensity * .94f).coerceIn(0f, .82f)
        track?.setVolume(gain)
    }

    @Synchronized
    fun fadeOut() {
        val player = track ?: return
        animator?.cancel()
        val start = (volume * target * .94f).coerceIn(0f, .82f)
        target = 0f
        animator = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener { value ->
                synchronized(this@SandDriftAudioEngine) {
                    track?.setVolume((value.animatedValue as Float).coerceIn(0f, .82f))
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
        try { track?.setVolume(0f); track?.pause(); track?.flush() } catch (_: IllegalStateException) { }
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
