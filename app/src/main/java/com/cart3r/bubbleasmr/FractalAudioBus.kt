package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.audio.PcmBandAnalyzer
import com.cart3r.bubbleasmr.audio.LuminousAudioFrame
import com.cart3r.bubbleasmr.audio.LuminousSpectrumBus
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe audio bridge. MediaPlayer playback, Stillwater's generated AudioTrack PCM,
 * healing frequencies, and external playback capture have independent envelopes so a quiet
 * producer cannot overwrite or dilute another active source.
 */
object FractalAudioBus {
    @Volatile private var enabled = false
    // User opt-in gate for every other-app input path. Kept separate from the
    // renderer lifecycle so pausing the GL view does not change the user's choice.
    @Volatile private var externalInputEnabled = false
    @Volatile private var externalCaptureActive = false

    @Volatile private var internalBass = 0f
    @Volatile private var internalMids = 0f
    @Volatile private var internalHighs = 0f

    @Volatile private var mediaBass = 0f
    @Volatile private var mediaMids = 0f
    @Volatile private var mediaHighs = 0f

    @Volatile private var outputMixBass = 0f
    @Volatile private var outputMixMids = 0f
    @Volatile private var outputMixHighs = 0f

    @Volatile private var externalBass = 0f
    @Volatile private var externalMids = 0f
    @Volatile private var externalHighs = 0f
    @Volatile private var lastExternalDiagnosticNs = 0L
    @Volatile private var lastExternalSignalNs = 0L
    @Volatile private var lastExternalPcmAtNs = 0L
    @Volatile private var lastExternalPcmRms = 0f
    @Volatile private var lastOutputMixAtNs = 0L
    @Volatile private var lastOutputMixRms = 0f
    @Volatile private var lastInternalAudioAtNs = 0L
    @Volatile private var lastInternalAudioLevel = 0f

    data class DiagnosticSnapshot(
        val selectedSource: String,
        val externalPcmFresh: Boolean,
        val externalPcmRms: Float,
        val externalPcmAgeMs: Long?,
        val outputMixFresh: Boolean,
        val outputMixRms: Float,
        val outputMixAgeMs: Long?,
        val internalAudioFresh: Boolean,
        val internalAudioLevel: Float,
        val internalAudioAgeMs: Long?
    )

    // PCM analyzers for procedural and healing audio (per-stream)
    private val pcmAnalyzers = ConcurrentHashMap<String, PcmBandAnalyzer>()
    @Volatile private var externalSpectrumAnalyzer: PcmBandAnalyzer? = null
    @Volatile private var externalSpectrumSampleRate: Int = 0

    data class Snapshot(val bass: Float, val mids: Float, val highs: Float, val overall: Float)

    /**
     * External capture takes priority over the app output-mix analyzer,
     * but must never disable or clear the dedicated MediaPlayer analyzer.
     */
    fun setExternalCaptureActive(value: Boolean) {
        val active = value && externalInputEnabled
        externalCaptureActive = active
        LuminousSpectrumBus.setExternalActive(active)
        LuminousSpectrumBus.clearExternal()
        // A new AudioRecord session must establish its own fresh signal before it
        // suppresses the output-mix fallback. Never carry stale Bluetooth-route data.
        lastExternalSignalNs = 0L
        externalSpectrumAnalyzer = null
        externalSpectrumSampleRate = 0
        externalBass = 0f
        externalMids = 0f
        externalHighs = 0f
        if (active) {
            outputMixBass = 0f
            outputMixMids = 0f
            outputMixHighs = 0f
        }
    }

    /**
     * Explicit user opt-in for all other-app audio inputs. OFF blocks both
     * MediaProjection PCM and the legacy session-0 output-mix fallback.
     * Stillwater MediaPlayer analysis remains independent and is not cleared.
     */
    fun setExternalInputEnabled(value: Boolean) {
        externalInputEnabled = value
        if (!value) {
            setExternalCaptureActive(false)
            outputMixBass = 0f
            outputMixMids = 0f
            outputMixHighs = 0f
            lastOutputMixAtNs = 0L
            lastOutputMixRms = 0f
            FractalOutputMixAnalyzer.setEnabled(false)
            LuminousSpectrumBus.removeInternal("fractal:output_mix")
        } else if (enabled) {
            FractalOutputMixAnalyzer.setEnabled(true)
        }
    }

    fun isExternalInputEnabled(): Boolean = externalInputEnabled

    private fun hasFreshExternalSignal(nowNs: Long = System.nanoTime()): Boolean =
        externalCaptureActive && lastExternalSignalNs > 0L &&
            nowNs - lastExternalSignalNs in 0L..400_000_000L

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean) {
        // This is the shared renderer/legacy-output gate, not the MediaPlayer gate.
        // MediaPlayer Visualizers own their lifecycle and must survive External Audio OFF.
        enabled = value
        FractalOutputMixAnalyzer.setEnabled(value && externalInputEnabled)
        if (!value) {
            externalCaptureActive = false
            internalBass = 0f; internalMids = 0f; internalHighs = 0f
            outputMixBass = 0f; outputMixMids = 0f; outputMixHighs = 0f
            externalBass = 0f; externalMids = 0f; externalHighs = 0f
            lastExternalSignalNs = 0L
            lastInternalAudioAtNs = 0L
            lastInternalAudioLevel = 0f
            lastOutputMixAtNs = 0L
            lastOutputMixRms = 0f
            LuminousSpectrumBus.setExternalActive(false)
            LuminousSpectrumBus.clearExternal()
            pcmAnalyzers.keys.forEach { key -> LuminousSpectrumBus.removeInternal("fractal:$key") }
            externalSpectrumAnalyzer = null
            externalSpectrumSampleRate = 0
            // Intentionally preserve the independent MediaPlayer bands.
        }
    }

    /** Generated/procedural internal AudioTrack analysis. */
    fun publishInternal(bass: Float, mids: Float, highs: Float) {
        if (!enabled) return
        lastInternalAudioAtNs = System.nanoTime()
        lastInternalAudioLevel = max(bass.coerceIn(0f, 1f), max(mids.coerceIn(0f, 1f), highs.coerceIn(0f, 1f)))
        internalBass = smooth(internalBass, bass.coerceIn(0f, 1f), 0.22f)
        internalMids = smooth(internalMids, mids.coerceIn(0f, 1f), 0.18f)
        internalHighs = smooth(internalHighs, highs.coerceIn(0f, 1f), 0.24f)
    }

    /** Dedicated FFT channel for Stillwater's built-in MediaPlayer tracks. */
    fun publishMediaPlayer(bass: Float, mids: Float, highs: Float) {
        // Always accept internal MediaPlayer readings, including during external capture.
        lastInternalAudioAtNs = System.nanoTime()
        lastInternalAudioLevel = max(bass.coerceIn(0f, 1f), max(mids.coerceIn(0f, 1f), highs.coerceIn(0f, 1f)))
        mediaBass = smooth(mediaBass, bass.coerceIn(0f, 1f), 0.28f)
        mediaMids = smooth(mediaMids, mids.coerceIn(0f, 1f), 0.22f)
        mediaHighs = smooth(mediaHighs, highs.coerceIn(0f, 1f), 0.30f)
    }

    /** Feed PCM16 generated by healing-frequency sounds directly into the internal feature bus.
     * Call with the exact samples immediately before AudioTrack.write(); soundId must remain stable for that healing voice.
     * Multiple simultaneously playing healing voices use different IDs and are energy-aggregated without waveform cancellation.
     */
    fun publishHealingPcm16(soundId: String, pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (!enabled || pcm.isEmpty() || soundId.isBlank()) return
        val key = "healing:$soundId"
        val analyzer = pcmAnalyzers.getOrPut(key) {
            PcmBandAnalyzer(
                sampleRate, channels,
                onSpectrumFrame = { LuminousSpectrumBus.publishInternal("fractal:$key", it) }
            ) { frame -> publishInternalPcmFrame(frame) }
        }
        analyzer.acceptPcm16(pcm)
    }

    /** Removes a completed/stopped healing voice immediately from the internal mix. */
    fun stopHealingSound(soundId: String) {
        val key = "healing:$soundId"
        pcmAnalyzers.remove(key)
        LuminousSpectrumBus.removeInternal("fractal:$key")
        // The legacy three-band bus naturally decays its contribution via smoothing.
    }

    /** Call when the healing sound board is stopped or its owner is released. */
    fun stopAllHealingSounds() {
        val keys = pcmAnalyzers.keys.filter { it.startsWith("healing:") }
        keys.forEach { key ->
            pcmAnalyzers.remove(key)
            LuminousSpectrumBus.removeInternal("fractal:$key")
        }
    }

    /** Feed the exact PCM16 samples already written to the app's procedural AudioTrack. */
    fun publishProceduralPcm16(streamId: String, pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (!enabled || pcm.isEmpty()) return
        val key = "procedural:$streamId"
        val analyzer = pcmAnalyzers.getOrPut(key) {
            PcmBandAnalyzer(
                sampleRate, channels,
                onSpectrumFrame = { LuminousSpectrumBus.publishInternal("fractal:$key", it) }
            ) { frame -> publishInternalPcmFrame(frame) }
        }
        analyzer.acceptPcm16(pcm)
    }

    private fun publishInternalPcmFrame(frame: LuminousAudioFrame) {
        lastInternalAudioAtNs = System.nanoTime()
        // LuminousAudioFrame contains normalized bass/mids/highs features, not PCM RMS.
        // Use the strongest band as an activity-level proxy, matching the legacy
        // publishInternal()/publishMediaPlayer() paths; do not reference a nonexistent RMS property.
        lastInternalAudioLevel = max(
            frame.bass.coerceIn(0f, 1f),
            max(frame.mids.coerceIn(0f, 1f), frame.highs.coerceIn(0f, 1f))
        )
        internalBass = smooth(internalBass, frame.bass.coerceIn(0f, 1f), 0.22f)
        internalMids = smooth(internalMids, frame.mids.coerceIn(0f, 1f), 0.18f)
        internalHighs = smooth(internalHighs, frame.highs.coerceIn(0f, 1f), 0.24f)
    }

    /** Android output-mix FFT: built-in MediaPlayer tracks plus app AudioTrack output. */
    fun publishOutputMix(bass: Float, mids: Float, highs: Float) {
        // Keep the Android output-mix analyzer as a fallback while external capture
        // is active but delivering silence or has gone stale after a route change.
        if (!enabled || !externalInputEnabled || hasFreshExternalSignal()) return
        lastOutputMixAtNs = System.nanoTime()
        lastOutputMixRms = max(bass.coerceIn(0f, 1f), max(mids.coerceIn(0f, 1f), highs.coerceIn(0f, 1f)))
        outputMixBass = smooth(outputMixBass, bass.coerceIn(0f, 1f), if (bass > outputMixBass) 0.42f else 0.085f)
        outputMixMids = smooth(outputMixMids, mids.coerceIn(0f, 1f), if (mids > outputMixMids) 0.34f else 0.075f)
        outputMixHighs = smooth(outputMixHighs, highs.coerceIn(0f, 1f), if (highs > outputMixHighs) 0.46f else 0.10f)
    }

    fun clearOutputMix() {
        outputMixBass = 0f
        outputMixMids = 0f
        outputMixHighs = 0f
    }

    fun clearMediaPlayer() {
        mediaBass = 0f
        mediaMids = 0f
        mediaHighs = 0f
    }

    /** @deprecated Use publishProceduralPcm16 or publishHealingPcm16 for proper FFT analysis. */
    @Deprecated("Replaced by publishProceduralPcm16/publishHealingPcm16 with PcmBandAnalyzer")
    fun publishInternalPcm(interleavedStereo: FloatArray) {
        if (!enabled || interleavedStereo.size < 2) return
        var energy = 0.0
        var lowProxy = 0.0
        var highProxy = 0.0
        var previous = 0.0
        val frames = interleavedStereo.size / 2
        for (i in 0 until frames) {
            val x = (interleavedStereo[i * 2].toDouble() + interleavedStereo[i * 2 + 1]) * 0.5
            energy += x * x
            val delta = x - previous
            lowProxy += abs(x - delta * 0.35)
            highProxy += abs(delta)
            previous = x
        }
        if (frames == 0) return
        val rms = sqrt(energy / frames).toFloat()
        publishInternal(
            (lowProxy / frames * 2.8).toFloat(),
            rms * 4.0f,
            (highProxy / frames * 2.0).toFloat()
        )
    }

    /** Mono signed 16-bit PCM from Android playback capture of other apps. */
    fun publishPcm(samples: ShortArray, count: Int, sampleRate: Int) {
        if (!enabled || !externalInputEnabled || count <= 0 || sampleRate <= 0) return
        // Reassert selection after app lifecycle pauses/resumes while capture remains active.
        externalCaptureActive = true
        LuminousSpectrumBus.setExternalActive(true)
        var energy = 0.0
        for (i in 0 until min(count, samples.size)) {
            val sample = samples[i].toDouble() / 32768.0
            energy += sample * sample
        }
        val rms = sqrt(energy / min(count, samples.size).coerceAtLeast(1)).toFloat()
        lastExternalPcmAtNs = System.nanoTime()
        lastExternalPcmRms = rms
        if (rms >= EXTERNAL_SIGNAL_RMS) lastExternalSignalNs = lastExternalPcmAtNs
        var spectrumAnalyzer = externalSpectrumAnalyzer
        if (spectrumAnalyzer == null || externalSpectrumSampleRate != sampleRate) {
            synchronized(this) {
                spectrumAnalyzer = externalSpectrumAnalyzer
                if (spectrumAnalyzer == null || externalSpectrumSampleRate != sampleRate) {
                    spectrumAnalyzer = PcmBandAnalyzer(
                        sampleRate, 1,
                        onSpectrumFrame = LuminousSpectrumBus::publishExternal
                    ) { /* legacy three-band capture below remains authoritative */ }
                    externalSpectrumAnalyzer = spectrumAnalyzer
                    externalSpectrumSampleRate = sampleRate
                }
            }
        }
        spectrumAnalyzer?.acceptShorts(samples, count)
        val bands = FractalPcmAnalyzer.analyze(samples, count, sampleRate)
        externalBass = smooth(externalBass, bands.bass, 0.42f)
        externalMids = smooth(externalMids, bands.mids, 0.30f)
        externalHighs = smooth(externalHighs, bands.highs, 0.38f)

        val now = System.nanoTime()
        if (now - lastExternalDiagnosticNs >= 5_000_000_000L) {
            lastExternalDiagnosticNs = now
            Log.i(
                "FractalDrift",
                "EXTERNAL_AUDIO_PCM " +
                    "bass=${"%.3f".format(java.util.Locale.US, externalBass)} " +
                    "mids=${"%.3f".format(java.util.Locale.US, externalMids)} " +
                    "highs=${"%.3f".format(java.util.Locale.US, externalHighs)} " +
                    "rms=${"%.6f".format(java.util.Locale.US, rms)} " +
                    "signalFresh=${hasFreshExternalSignal(now)} samples=$count rate=$sampleRate"
            )
        }
    }

    fun diagnosticSnapshot(nowNs: Long = System.nanoTime()): DiagnosticSnapshot {
        val externalAge = if (lastExternalPcmAtNs == 0L) null else ((nowNs - lastExternalPcmAtNs).coerceAtLeast(0L) / 1_000_000L)
        val outputAge = if (lastOutputMixAtNs == 0L) null else ((nowNs - lastOutputMixAtNs).coerceAtLeast(0L) / 1_000_000L)
        val externalFresh = hasFreshExternalSignal(nowNs)
        val outputFresh = outputAge != null && outputAge <= 600L && lastOutputMixRms > 0.00001f
        val internalAge = if (lastInternalAudioAtNs == 0L) null else ((nowNs - lastInternalAudioAtNs).coerceAtLeast(0L) / 1_000_000L)
        val internalFresh = internalAge != null && internalAge <= 600L && lastInternalAudioLevel > 0.00001f
        val source = when {
            externalFresh -> "External PCM"
            outputFresh -> "Output-mix fallback"
            internalFresh -> "Stillwater internal audio"
            else -> "No fresh audio bus signal"
        }
        return DiagnosticSnapshot(source, externalFresh, lastExternalPcmRms, externalAge, outputFresh, lastOutputMixRms, outputAge, internalFresh, lastInternalAudioLevel, internalAge)
    }

    fun snapshot(): Snapshot {
        // Internal MediaPlayer audio remains active independently of the renderer gate.
        // External capture is combined with internal audio, not substituted for it.
        // The app output-mix analyzer is used only while external PCM is absent or
        // stale; once fresh external music arrives, it is suppressed to avoid
        // duplicating the app's own playback in the external-priority mode.
        val useInternal = enabled
        val useExternal = enabled && hasFreshExternalSignal()
        val useOutputMix = enabled && externalInputEnabled && !useExternal

        val bass = combine(
            combine(
                combine(if (useInternal) internalBass else 0f, mediaBass),
                if (useOutputMix) outputMixBass else 0f
            ),
            if (useExternal) externalBass else 0f
        )

        val mids = combine(
            combine(
                combine(if (useInternal) internalMids else 0f, mediaMids),
                if (useOutputMix) outputMixMids else 0f
            ),
            if (useExternal) externalMids else 0f
        )

        val highs = combine(
            combine(
                combine(if (useInternal) internalHighs else 0f, mediaHighs),
                if (useOutputMix) outputMixHighs else 0f
            ),
            if (useExternal) externalHighs else 0f
        )

        return Snapshot(bass, mids, highs, max(bass, max(mids, highs)))
    }

    private fun clear() {
        internalBass = 0f; internalMids = 0f; internalHighs = 0f
        mediaBass = 0f; mediaMids = 0f; mediaHighs = 0f
        outputMixBass = 0f; outputMixMids = 0f; outputMixHighs = 0f
        externalBass = 0f; externalMids = 0f; externalHighs = 0f
    }

    private const val EXTERNAL_SIGNAL_RMS = 0.000025f

    private fun smooth(current: Float, target: Float, amount: Float): Float =
        (current + (target.coerceIn(0f, 1f) - current) * amount).coerceIn(0f, 1f)

    private fun combine(a: Float, b: Float): Float =
        (1f - (1f - a) * (1f - b * 0.88f)).coerceIn(0f, 1f)
}
