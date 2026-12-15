package com.cart3r.bubbleasmr.audio

import android.content.Context

/** Owns the independently enabled Stillwater OGG ambience players. */
class LuminousInternalAudioPlayers(
    context: Context,
    bus: LuminousAudioBus,
    rawTracks: Map<String, Int>,
    spectrumBus: LuminousSpectrumBus = LuminousSpectrumBus
) {
    private val tracks = rawTracks.mapValues { (id, resourceId) ->
        LuminousMedia3TrackPlayer(context.applicationContext, id, resourceId, bus, spectrumBus)
    }

    fun setEnabled(trackId: String, enabled: Boolean) {
        val track = requireNotNull(tracks[trackId]) { "Unknown ambience track: $trackId" }
        if (enabled) track.play() else track.pause()
    }

    fun setVolume(trackId: String, volume: Float) {
        requireNotNull(tracks[trackId]) { "Unknown ambience track: $trackId" }.setVolume(volume)
    }

    fun release() { tracks.values.forEach { it.release() } }

    fun setAllVolume(gain: Float) {
        tracks.values.forEach { it.player.volume = gain }
    }

    fun isAnyPlaying(): Boolean = tracks.values.any { it.player.playWhenReady }
}
