package com.cart3r.bubbleasmr.audio

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Source arbitration and render-rate smoothing for 24-band spectral features.
 * Internal tracks/healing voices are energy-combined; active external capture wins
 * without destroying the warm internal state, so internal audio resumes immediately.
 */
object LuminousSpectrumBus {
    private data class Entry(val frame: LuminousSpectrumFrame, val gain: Float)
    private val internal = LinkedHashMap<String, Entry>()
    private var external = Entry(LuminousSpectrumFrame(), 1f)
    private var externalActive = false
    private var lastExternal: Boolean? = null
    private var lastSnapshotNs = 0L
    private var smoothBands = FloatArray(LuminousSpectrumAnalyzer.BAND_COUNT)
    private var smoothBeat = 0f
    private var smoothFlux = 0f
    private var smoothCentroid = 0f
    private var rendererSnapshotCount = 0L
    private var lastRendererSnapshotNs = 0L
    private var lastRendererSelectedExternal = false

    data class DiagnosticSnapshot(
        val externalFrameFresh: Boolean,
        val externalRms: Float,
        val externalPeakBand: Float,
        val rendererSnapshotCount: Long,
        val rendererSnapshotAgeMs: Long?,
        val rendererSelectedExternal: Boolean
    )

    @Synchronized fun publishInternal(id: String, frame: LuminousSpectrumFrame, gain: Float = 1f) {
        internal[id] = Entry(frame, gain.coerceIn(0f, 1f))
    }

    @Synchronized fun removeInternal(id: String) { internal.remove(id) }
    @Synchronized fun clearInternal() { internal.clear() }

    @Synchronized fun publishExternal(frame: LuminousSpectrumFrame) {
        external = Entry(frame, 1f)
    }

    /** Clears stale frames when the external AudioRecord is rebuilt or stopped. */
    @Synchronized fun clearExternal() {
        external = Entry(LuminousSpectrumFrame(), 1f)
    }

    @Synchronized fun setExternalActive(active: Boolean) { externalActive = active }

    /** Sensitivity is applied once here, after source selection and temporal smoothing. */
    @Synchronized fun snapshot(sensitivity: Float, nowNanos: Long = System.nanoTime()): LuminousSpectrumFrame {
        internal.entries.removeAll { !fresh(it.value.frame, nowNanos) }
        // Do not let an active-but-silent external capture mask a healthy internal
        // source. This is important during Bluetooth route handoffs and when the
        // source app does not permit playback capture.
        val useExternal = externalActive &&
            fresh(external.frame, nowNanos) &&
            external.frame.rms >= EXTERNAL_SIGNAL_RMS
        rendererSnapshotCount++
        lastRendererSnapshotNs = nowNanos
        lastRendererSelectedExternal = useExternal
        val selected = if (useExternal) external.frame else aggregateInternal(nowNanos)
        if (lastExternal != useExternal) {
            smoothBands.fill(0f)
            smoothBeat = 0f
            smoothFlux = 0f
            smoothCentroid = 0f
            lastExternal = useExternal
        }
        val dt = if (lastSnapshotNs == 0L) 1f / 60f
                  else ((nowNanos - lastSnapshotNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastSnapshotNs = nowNanos
        val attack = 1f - exp(-dt / 0.028f)
        val release = 1f - exp(-dt / 0.20f)
        val bands = FloatArray(smoothBands.size)
        for (i in bands.indices) {
            val target = selected.bands.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val k = if (target > smoothBands[i]) attack else release
            smoothBands[i] += (target - smoothBands[i]) * k
            bands[i] = drive(smoothBands[i], sensitivity)
        }
        fun smooth(old: Float, target: Float, a: Float, r: Float): Float =
            old + (target - old) * if (target > old) a else r
        smoothBeat = smooth(smoothBeat, selected.beat, attack, release)
        smoothFlux = smooth(smoothFlux, selected.spectralFlux, attack, release)
        smoothCentroid = smooth(smoothCentroid, selected.centroid, attack, release)
        return LuminousSpectrumFrame(
            bands = bands,
            bass = average(bands, 0, 6),
            lowMids = average(bands, 6, 10),
            mids = average(bands, 10, 16),
            highMids = average(bands, 16, 20),
            highs = average(bands, 20, 24),
            beat = drive(smoothBeat, sensitivity),
            spectralFlux = drive(smoothFlux, sensitivity),
            centroid = smoothCentroid,
            rms = selected.rms,
            timestampNanos = nowNanos
        )
    }

    @Synchronized fun diagnosticSnapshot(nowNanos: Long = System.nanoTime()): DiagnosticSnapshot {
        val externalFresh = externalActive && fresh(external.frame, nowNanos) && external.frame.rms >= EXTERNAL_SIGNAL_RMS
        val peak = external.frame.bands.maxOrNull() ?: 0f
        val rendererAge = if (lastRendererSnapshotNs == 0L) null else ((nowNanos - lastRendererSnapshotNs).coerceAtLeast(0L) / 1_000_000L)
        return DiagnosticSnapshot(
            externalFrameFresh = externalFresh,
            externalRms = external.frame.rms,
            externalPeakBand = peak,
            rendererSnapshotCount = rendererSnapshotCount,
            rendererSnapshotAgeMs = rendererAge,
            rendererSelectedExternal = lastRendererSelectedExternal
        )
    }

    private fun aggregateInternal(now: Long): LuminousSpectrumFrame {
        val live = internal.values.filter { fresh(it.frame, now) && it.gain > 0.001f }
        if (live.isEmpty()) return LuminousSpectrumFrame(timestampNanos = now)
        val bands = FloatArray(LuminousSpectrumAnalyzer.BAND_COUNT)
        for (i in bands.indices) {
            var energy = 0f; var weight = 0f
            live.forEach { e ->
                val w = e.gain * e.gain
                val v = e.frame.bands.getOrElse(i) { 0f }
                energy += v * v * w
                weight += w
            }
            bands[i] = if (weight <= 0f) 0f else sqrt(energy / weight).coerceIn(0f, 1f)
        }
        fun rms(pick: (LuminousSpectrumFrame) -> Float): Float {
            var sum = 0f; var weight = 0f
            live.forEach { e -> val w = e.gain * e.gain; val v = pick(e.frame); sum += v * v * w; weight += w }
            return if (weight <= 0f) 0f else sqrt(sum / weight).coerceIn(0f, 1f)
        }
        return LuminousSpectrumFrame(
            bands = bands,
            beat = rms { it.beat },
            spectralFlux = rms { it.spectralFlux },
            centroid = rms { it.centroid },
            rms = rms { it.rms },
            timestampNanos = now
        )
    }

    private fun fresh(frame: LuminousSpectrumFrame, now: Long) =
        frame.timestampNanos > 0L && now - frame.timestampNanos in 0..350_000_000L

    private const val EXTERNAL_SIGNAL_RMS = 0.000025f

    private fun drive(value: Float, sensitivity: Float): Float {
        val s = sensitivity.coerceIn(0f, 1f)
        // Preserve band-to-band contrast instead of clipping every active band at max.
        // The low endpoint remains intentionally restrained even for a strong source.
        val gain = 0.08f + 2.92f * s * s
        return (value.coerceIn(0f, 1f).pow(1.15f) * gain).coerceIn(0f, 1f)
    }

    private fun average(values: FloatArray, from: Int, until: Int): Float {
        var sum = 0f
        for (i in from until until) sum += values[i]
        return sum / (until - from)
    }
}
