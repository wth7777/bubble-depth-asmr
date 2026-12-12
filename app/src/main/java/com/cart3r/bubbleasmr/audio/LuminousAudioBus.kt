package com.cart3r.bubbleasmr.audio

import kotlin.math.max
import kotlin.math.pow

/** Source-independent features consumed by the existing Luminous Realms renderer. */
data class LuminousAudioFrame(
    val bass: Float = 0f,
    val mids: Float = 0f,
    val highs: Float = 0f,
    val beat: Float = 0f,
    val timestampNanos: Long = 0L
)

/**
 * The single hand-off point between the two PCM input adapters and the renderer.
 * Internal track frames are energy-aggregated; external capture is selected while
 * it is active, with internal audio remaining warm underneath it.
 */
class LuminousAudioBus {
    private data class TimedFrame(val frame: LuminousAudioFrame, val gain: Float)
    private val internal = LinkedHashMap<String, TimedFrame>()
    private var external = TimedFrame(LuminousAudioFrame(), 1f)
    private var externalActive = false
    private var lastSnapshotNanos = 0L
    private var lastSelectedExternal: Boolean? = null
    private var smoothed = LuminousAudioFrame()

    @Synchronized fun publishInternal(trackId: String, frame: LuminousAudioFrame, trackGain: Float = 1f) {
        internal[trackId] = TimedFrame(frame, trackGain.coerceIn(0f, 1f))
    }

    @Synchronized fun removeInternal(trackId: String) { internal.remove(trackId) }

    @Synchronized fun publishExternal(frame: LuminousAudioFrame) {
        external = TimedFrame(frame, 1f)
    }

    @Synchronized fun setExternalActive(active: Boolean) { externalActive = active }

    /** sensitivity is normalized 0..1; applied exactly once, after source selection. */
    @Synchronized fun snapshot(sensitivity: Float, nowNanos: Long = System.nanoTime()): LuminousAudioFrame {
        trimStale(nowNanos)
        val useExternal = externalActive && isFresh(external.frame, nowNanos)
        val selected = if (useExternal) external.frame else aggregateInternal(nowNanos)
        if (lastSelectedExternal != useExternal) {
            // Do not leak the previous source's spectral envelope into the new source.
            smoothed = LuminousAudioFrame(timestampNanos = nowNanos)
            lastSelectedExternal = useExternal
        }
        val dt = if (lastSnapshotNanos == 0L) 1f / 30f
                 else ((nowNanos - lastSnapshotNanos) / 1_000_000_000f).coerceIn(0f, 0.15f)
        lastSnapshotNanos = nowNanos
        val attack = 1f - kotlin.math.exp(-dt / 0.035f)
        val release = 1f - kotlin.math.exp(-dt / 0.22f)
        fun smooth(old: Float, target: Float): Float = old + (target - old) * if (target > old) attack else release
        smoothed = LuminousAudioFrame(
            smooth(smoothed.bass, selected.bass),
            smooth(smoothed.mids, selected.mids),
            smooth(smoothed.highs, selected.highs),
            smooth(smoothed.beat, selected.beat), nowNanos
        )
        val s = sensitivity.coerceIn(0f, 1f)
        // Non-zero floor keeps minimum subtly alive; maximum is intentionally assertive.
        val gain = 0.12f + 5.88f * s * s
        fun drive(v: Float, bandGain: Float = 1f) = (v.coerceIn(0f, 1f).pow(0.82f) * gain * bandGain).coerceIn(0f, 1f)
        return LuminousAudioFrame(
            bass = drive(smoothed.bass, 1.05f),
            mids = drive(smoothed.mids, 1.22f),
            highs = drive(smoothed.highs, 1.30f),
            beat = drive(smoothed.beat, 1.15f),
            timestampNanos = nowNanos
        )
    }

    private fun aggregateInternal(now: Long): LuminousAudioFrame {
        val fresh = internal.values.filter { isFresh(it.frame, now) && it.gain > 0.001f }
        if (fresh.isEmpty()) return LuminousAudioFrame(timestampNanos = now)
        // RMS aggregation avoids phase cancellation when multiple ambience tracks overlap.
        fun rms(pick: (LuminousAudioFrame) -> Float): Float {
            var sum = 0f; var weights = 0f
            fresh.forEach { val w = it.gain; val v = pick(it.frame); sum += v * v * w * w; weights += w * w }
            return if (weights <= 0f) 0f else kotlin.math.sqrt(sum / weights).coerceIn(0f, 1f)
        }
        return LuminousAudioFrame(rms { it.bass }, rms { it.mids }, rms { it.highs }, rms { it.beat }, now)
    }

    private fun isFresh(frame: LuminousAudioFrame, now: Long) = frame.timestampNanos > 0L && now - frame.timestampNanos in 0..350_000_000L
    private fun trimStale(now: Long) { internal.entries.removeAll { !isFresh(it.value.frame, now) } }
}
