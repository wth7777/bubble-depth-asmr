package com.cart3r.bubbleasmr.audio

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * One independently controlled internal OGG track. Each instance owns its processor
 * and player; Media3 repeat-one replaces the old current/standby MediaPlayer loop.
 */
@OptIn(UnstableApi::class)
class LuminousMedia3TrackPlayer(
    private val context: Context,
    private val trackId: String,
    rawResourceId: Int,
    private val bus: LuminousAudioBus,
    spectrumBus: LuminousSpectrumBus = LuminousSpectrumBus
) {
    private var trackGain = 1f
    private val processor = LuminousPcmAudioProcessor(trackId, bus, spectrumBus) { trackGain }
    private val renderersFactory = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink = DefaultAudioSink.Builder(context)
            // Keep the sink on PCM16 because the analyzer consumes PCM16. The sink
            // converts decoder float/high-resolution PCM before invoking our processor.
            .setEnableFloatOutput(false)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .setAudioProcessors(arrayOf<AudioProcessor>(processor))
            .build()
    }
    val player: ExoPlayer = ExoPlayer.Builder(context, renderersFactory).build().apply {
        setMediaItem(MediaItem.fromUri(rawResourceUri(rawResourceId)))
        repeatMode = Player.REPEAT_MODE_ONE
        prepare()
    }

    fun play() { player.playWhenReady = true }
    fun pause() { player.playWhenReady = false }
    fun setVolume(volume: Float) {
        trackGain = volume.coerceIn(0f, 1f)
        player.volume = trackGain
    }
    fun release() {
        player.release()
        bus.removeInternal(trackId)
        spectrumBus.removeInternal(trackId)
    }

    private fun rawResourceUri(resourceId: Int): Uri =
        Uri.parse("android.resource://${context.packageName}/$resourceId")
}
