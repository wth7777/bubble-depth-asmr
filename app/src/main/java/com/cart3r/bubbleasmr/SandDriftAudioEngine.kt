package com.cart3r.bubbleasmr

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Procedural, touch-responsive soft damp-sand movement sound. No external asset required. */
internal class SandDriftAudioEngine {
    private val sampleRate = 22050
    private val sampleCount = sampleRate * 3
    private var track: AudioTrack? = null
    private var animator: ValueAnimator? = null
    private var volume = .32f
    private var target = 0f
    private var released = false

    @Synchronized
    private fun ensureTrack() {
        if (track != null || released) return
        val samples = ShortArray(sampleCount)
        val random = Random(0x5A4D)
        var low = 0.0
        var mid = 0.0
        for (i in samples.indices) {
            val white = random.nextDouble(-1.0, 1.0)
            low += (white - low) * .018
            mid += (white - mid) * .115
            val grains = if (random.nextFloat() > .9965f) random.nextFloat() * .42 - .21 else 0.0
            val slow = sin(2.0 * PI * i / sampleRate * .37) * .055
            var value = low * .72 + (mid - low) * .32 + grains + slow
            // Crossfade loop ends to avoid a click when the three-second texture repeats.
            val edge = minOf(i, samples.lastIndex - i)
            val fade = (edge / 700.0).coerceIn(0.0, 1.0)
            value *= fade
            samples[i] = (value.coerceIn(-.95, .95) * Short.MAX_VALUE).toInt().toShort()
        }
        val bytes = sampleCount * 2
        val created = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bytes,
            AudioTrack.MODE_STATIC
        )
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            return
        }
        val written = created.write(samples, 0, samples.size)
        if (written <= 0 || created.setLoopPoints(0, samples.size, -1) != AudioTrack.SUCCESS) {
            created.release()
            return
        }
        created.setStereoVolume(0f, 0f)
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
        animator?.cancel(); animator = null
        target = intensity.coerceIn(.08f, .85f)
        if (player.playState != AudioTrack.PLAYSTATE_PLAYING) {
            player.playbackHeadPosition = 0
            player.play()
        }
        applyVolume(target)
    }

    @Synchronized
    private fun applyVolume(intensity: Float) {
        val gain = (volume * intensity * .42f).coerceIn(0f, .34f)
        track?.setStereoVolume(gain, gain)
    }

    @Synchronized
    fun fadeOut() {
        val player = track ?: return
        animator?.cancel()
        val start = (volume * target * .42f).coerceIn(0f, .34f)
        target = 0f
        animator = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener { value ->
                synchronized(this@SandDriftAudioEngine) {
                    val gain = (value.animatedValue as Float).coerceIn(0f, .34f)
                    track?.setStereoVolume(gain, gain)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    synchronized(this@SandDriftAudioEngine) {
                        if (target == 0f) {
                            try { track?.pause(); track?.flush() } catch (_: IllegalStateException) { }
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
        animator?.cancel(); animator = null
        target = 0f
        try { track?.setStereoVolume(0f, 0f); track?.pause(); track?.flush() } catch (_: IllegalStateException) { }
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        animator?.cancel(); animator = null
        try { track?.pause(); track?.release() } catch (_: IllegalStateException) { }
        track = null
    }
}
