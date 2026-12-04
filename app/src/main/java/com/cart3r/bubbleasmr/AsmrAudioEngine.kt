package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.pow
import kotlin.math.tanh

/** Twelve-layer procedural sound playground with independent gates and stereo binaural output. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile var holdProgress = 0f
    /** Master level for all twelve sound-playground pads. */
    @Volatile var ambientVolume = 0.58f
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.72f
    /** Bits 0..11: 174, 285, 432, 528, Gidget, chimes, machinery, bongos, hi-hat, binaural, steel drum, pad synth. */
    @Volatile var enabledSoundMask: Int = 0
    /** Set only while a volume slider is actively touched; zero immediately on release. */
    @Volatile var sliderPreviewVolume = 0f
    @Volatile var sliderPreviewActive = false

    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0.0
    private var airBand = 0.0
    private var airBlend = 0.0
    private var airNoiseState = 0x13579BDF
    private var machineryNoiseState = 0x2468ACE1
    private var hatNoiseState = 0x10293847
    private var gidgetNoiseState = 0x5A17C3D9
    private var gidgetLow = 0.0
    private var gidgetMid = 0.0
    private var popNoiseState = 0x4B1D2A39
    @Volatile private var popStartNs = Long.MIN_VALUE
    @Volatile private var uiClickStartNs = Long.MIN_VALUE

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(minBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = audioTrack
        running = true
        audioTrack.play()
        thread = Thread({ renderLoop() }, "Stillwater-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val frequencies = doubleArrayOf(174.0, 285.0, 432.0, 528.0)
        val padGain = doubleArrayOf(0.050, 0.036, 0.030, 0.022)
        val gates = DoubleArray(12)
        val phases = DoubleArray(12)
        var clock = 0.0
        var seenPop = Long.MIN_VALUE
        var popAt = -10.0
        var seenClick = Long.MIN_VALUE
        var clickAt = -10.0
        var previewGate = 0.0
        var machineryLow = 0.0
        var machineryBand = 0.0
        var previewPhase = 0.0

        while (running) {
            for (i in 0 until frames) {
                val master = ambientVolume.coerceIn(0f, 1f).toDouble()
                val mask = enabledSoundMask
                var left = 0.0
                var right = 0.0

                // Four very soft tonal beds with slow drift; original v1.10 sound character retained.
                for (index in 0..3) {
                    val target = if ((mask and (1 shl index)) != 0) 1.0 else 0.0
                    gates[index] += (target - gates[index]) * if (target > gates[index]) 0.00016 else 0.000075
                    val f = frequencies[index]
                    val drift = 1.0 + 0.0022 * sin(2.0 * PI * (0.017 + index * 0.003) * clock)
                    val wobble = 0.72 + 0.28 * sin(2.0 * PI * (0.035 + index * 0.004) * clock + index)
                    phases[index] += 2.0 * PI * f * drift / sampleRate
                    val fundamental = sin(phases[index])
                    val overtone = sin(phases[index] * (if (index == 3) 2.003 else 1.5) + 0.35) * 0.20
                    val sample = (fundamental + overtone) * padGain[index] * wobble * gates[index] * master
                    left += sample; right += sample
                }

                // Gidget: two slow zipper-like textured scrapes, up then down.
                // Filtered noise and a moving resonant band create a continuous rasp, not bell taps.
                val gidgetTarget = if ((mask and (1 shl 4)) != 0) 1.0 else 0.0
                gates[4] += (gidgetTarget - gates[4]) * if (gidgetTarget > gates[4]) 0.00016 else 0.000075
                gidgetNoiseState = gidgetNoiseState * 1664525 + 1013904223
                val gidgetNoise = (((gidgetNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                gidgetLow += 0.018 * (gidgetNoise - gidgetLow)
                gidgetMid += 0.115 * ((gidgetNoise - gidgetLow) - gidgetMid)
                val scrapeCycle = clock % 4.8
                val scrapeAge = when {
                    scrapeCycle < 1.45 -> scrapeCycle
                    scrapeCycle in 2.05..3.50 -> scrapeCycle - 2.05
                    else -> -1.0
                }
                var gidget = 0.0
                if (scrapeAge >= 0.0) {
                    val travel = (scrapeAge / 1.45).coerceIn(0.0, 1.0)
                    val sweep = if (scrapeCycle < 1.45) travel else 1.0 - travel
                    val raspEnvelope = sin(PI * travel).coerceAtLeast(0.0).pow(0.62) *
                        (0.72 + 0.28 * sin(2.0 * PI * (5.2 + 1.8 * travel) * scrapeAge))
                    val resonant = sin(2.0 * PI * (760.0 + 920.0 * sweep) * scrapeAge) * 0.12 +
                        sin(2.0 * PI * (1510.0 + 610.0 * sweep) * scrapeAge) * 0.055
                    gidget = (gidgetMid * 0.72 + resonant) * raspEnvelope * gates[4] * master * 0.105
                }
                left += gidget; right += gidget

                // Slow wind chimes: five-note phrase with soft overlapping decays.
                val chimeTarget = if ((mask and (1 shl 5)) != 0) 1.0 else 0.0
                gates[5] += (chimeTarget - gates[5]) * if (chimeTarget > gates[5]) 0.00016 else 0.000075
                val phrase = clock % 18.0
                val chimeTimes = doubleArrayOf(0.8, 3.6, 6.2, 10.7, 14.1)
                val chimeFreqs = doubleArrayOf(783.99, 987.77, 1174.66, 880.0, 1318.51)
                var chime = 0.0
                for (n in chimeTimes.indices) {
                    val age = phrase - chimeTimes[n]
                    if (age >= 0.0 && age < 3.6) {
                        val env = (1.0 - exp(-age * 35.0)) * exp(-age * 1.25)
                        val f = chimeFreqs[n]
                        chime += (sin(2.0 * PI * f * age) + 0.32 * sin(2.0 * PI * f * 2.76 * age)) * env
                    }
                }
                val chimeSample = chime * gates[5] * master * 0.010
                left += chimeSample; right += chimeSample

                // Heavy machinery: distant low engine rumble, slowly cycling mechanical load and muted clunks.
                val machineryTarget = if ((mask and (1 shl 6)) != 0) 1.0 else 0.0
                gates[6] += (machineryTarget - gates[6]) * if (machineryTarget > gates[6]) 0.00012 else 0.000055
                machineryNoiseState = machineryNoiseState * 1664525 + 1013904223
                val machineryNoise = (((machineryNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                machineryLow += 0.0025 * (machineryNoise - machineryLow)
                machineryBand += 0.035 * ((machineryNoise - machineryLow) - machineryBand)
                val enginePulse = 0.72 + 0.28 * sin(2.0 * PI * 0.19 * clock)
                phases[6] += 2.0 * PI * 58.0 / sampleRate
                val engineTone = sin(phases[6]) * 0.040 + sin(phases[6] * 2.07 + 0.2) * 0.018
                val machineryClunkPhase = clock % 4.8
                val clunkAge = minOf(machineryClunkPhase, abs(machineryClunkPhase - 2.4))
                val clunkEnv = if (clunkAge < 0.20) exp(-clunkAge * 17.0) else 0.0
                val clunk = sin(2.0 * PI * (72.0 - 18.0 * clunkAge) * clunkAge) * clunkEnv * 0.018
                val machinery = ((machineryLow * 0.17 + machineryBand * 0.055) + engineTone) * enginePulse + clunk
                val machinerySample = machinery * gates[6] * master * 0.72
                left += machinerySample; right += machinerySample

                // Slow chill bongos: spacious hand-played phrase, with room for each skin tone to breathe.
                val bongoTarget = if ((mask and (1 shl 7)) != 0) 1.0 else 0.0
                gates[7] += (bongoTarget - gates[7]) * if (bongoTarget > gates[7]) 0.00016 else 0.000075
                val bongoPhase = clock % 5.2
                val bongoHits = doubleArrayOf(0.18, 1.42, 2.78, 4.05)
                var bongo = 0.0
                for (h in bongoHits.indices) {
                    val age = bongoPhase - bongoHits[h]
                    if (age >= 0.0 && age < 0.72) {
                        val f = if (h == 1 || h == 3) 184.0 else 126.0
                        val body = sin(2.0 * PI * (f * age - 34.0 * age * age)) * exp(-age * 7.4)
                        val skin = sin(2.0 * PI * 475.0 * age) * exp(-age * 28.0) * 0.105
                        val accent = when (h) { 0 -> 0.92; 3 -> 1.08; else -> 0.82 }
                        bongo += (body * 0.72 + skin) * accent
                    }
                }
                val bongoSample = bongo * gates[7] * master * 0.112
                left += bongoSample; right += bongoSample

                // Chill hi-hat: very soft brushed-air ticks, with a long spacious offbeat.
                val hatTarget = if ((mask and (1 shl 8)) != 0) 1.0 else 0.0
                gates[8] += (hatTarget - gates[8]) * if (hatTarget > gates[8]) 0.00016 else 0.000075
                val hatPhase = clock % 1.12
                val hatAge = minOf(hatPhase, abs(hatPhase - 0.56))
                hatNoiseState = hatNoiseState * 1664525 + 1013904223
                val hatNoise = (((hatNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                val hatEnv = if (hatAge < 0.16) exp(-hatAge * 34.0) else 0.0
                val hatSample = hatNoise * hatEnv * gates[8] * master * 0.012
                left += hatSample; right += hatSample

                // True stereo binaural pair: 180 Hz left, 186 Hz right (6 Hz difference).
                val binauralTarget = if ((mask and (1 shl 9)) != 0) 1.0 else 0.0
                gates[9] += (binauralTarget - gates[9]) * if (binauralTarget > gates[9]) 0.00016 else 0.000075
                phases[9] += 2.0 * PI * 180.0 / sampleRate
                val binauralLeft = sin(phases[9]) * gates[9] * master * 0.022
                val binauralRight = sin(phases[9] * (186.0 / 180.0)) * gates[9] * master * 0.022
                left += binauralLeft; right += binauralRight

                // Steelpan voice: localized note modes, near-harmonic partials and a soft rubber-mallet strike.
                // A steelpan note is not a generic chime: its shaped note area rings in several tuned modes.
                val steelTarget = if ((mask and (1 shl 10)) != 0) 1.0 else 0.0
                gates[10] += (steelTarget - gates[10]) * if (steelTarget > gates[10]) 0.00016 else 0.000075
                val steelPhrase = clock % 9.6
                val steelTimes = doubleArrayOf(0.42, 1.92, 3.08, 4.62, 6.18, 7.72)
                val steelFreqs = doubleArrayOf(392.00, 493.88, 587.33, 523.25, 440.00, 392.00)
                var steel = 0.0
                for (n in steelTimes.indices) {
                    val age = steelPhrase - steelTimes[n]
                    if (age >= 0.0 && age < 2.15) {
                        val f = steelFreqs[n]
                        val malletAttack = 1.0 - exp(-age * 145.0)
                        val bodyDecay = exp(-age * 1.52)
                        val fundamental = sin(2.0 * PI * f * age)
                        val octaveMode = sin(2.0 * PI * f * 2.006 * age + 0.025)
                        val twelfthMode = sin(2.0 * PI * f * 3.012 * age + 0.08)
                        val upperMode = sin(2.0 * PI * f * 4.19 * age + 0.12)
                        val softStrike = sin(2.0 * PI * (f * 5.35) * age) * exp(-age * 38.0)
                        steel += (fundamental * 0.68 + octaveMode * 0.25 + twelfthMode * 0.105 +
                            upperMode * 0.035 + softStrike * 0.025) * malletAttack * bodyDecay
                    }
                }
                val steelSample = steel * gates[10] * master * 0.034
                left += steelSample; right += steelSample

                // Pad synthesizer: slow, warm three-note chord with gentle beating and no rhythmic transients.
                val padTarget = if ((mask and (1 shl 11)) != 0) 1.0 else 0.0
                gates[11] += (padTarget - gates[11]) * if (padTarget > gates[11]) 0.000055 else 0.000025
                phases[11] += 2.0 * PI * 110.0 / sampleRate
                val padA = sin(phases[11])
                val padB = sin(phases[11] * (164.81 / 110.0) + 0.16)
                val padC = sin(phases[11] * 2.0 + 0.31)
                val padMotion = 0.78 + 0.22 * sin(2.0 * PI * 0.035 * clock)
                val synthPad = (padA * 0.48 + padB * 0.34 + padC * 0.18) * padMotion * gates[11] * master * 0.026
                left += synthPad; right += synthPad

                // Independent air-release, audible only while a finger is holding a bubble.
                val airTarget = if (holdCount > 0 && hissVolume > 0.0001f) 1.0 else 0.0
                airBlend += (airTarget - airBlend) * if (airTarget > airBlend) 0.00034 else 0.000075
                airNoiseState = airNoiseState * 1664525 + 1013904223
                val noise = (((airNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                airLow += 0.012 * (noise - airLow)
                val high = noise - airLow
                airBand += 0.22 * (high - airBand)
                val airSample = airBand * 0.22 * airBlend * hissVolume.coerceIn(0f, 1f)
                left += airSample; right += airSample

                // Slider preview: a soft rounded tone that follows the touched slider level and fades on release.
                val previewTarget = if (sliderPreviewActive) 1.0 else 0.0
                previewGate += (previewTarget - previewGate) * if (previewTarget > previewGate) 0.0018 else 0.00016
                val previewLevel = sliderPreviewVolume.coerceIn(0f, 1f).toDouble()
                val previewFrequency = 96.0 + previewLevel * 560.0
                previewPhase += 2.0 * PI * previewFrequency / sampleRate
                val shapedLevel = 0.22 + 0.78 * previewLevel
                val previewTone = (sin(previewPhase) + 0.16 * sin(previewPhase * 2.0 + 0.3)) *
                    0.048 * shapedLevel * previewGate
                left += previewTone; right += previewTone

                // Event stamps retrigger the transient even if another pop occurs quickly.
                val popEvent = popStartNs
                if (popEvent != seenPop) { seenPop = popEvent; popAt = clock }
                val popAge = clock - popAt
                if (popAge in 0.0..0.115) {
                    // Short, dry bubble snap: a tiny broadband crack followed by a soft low body.
                    // Avoids the narrow, whistling high-frequency tail of the previous pop.
                    popNoiseState = popNoiseState xor (popNoiseState shl 13)
                    popNoiseState = popNoiseState xor (popNoiseState ushr 17)
                    popNoiseState = popNoiseState xor (popNoiseState shl 5)
                    val noise = ((popNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5 - 1.0
                    val crackEnvelope = exp(-popAge * 155.0)
                    val crack = noise * crackEnvelope * if (popAge < 0.028) 0.105 else 0.0
                    val bodyEnvelope = (1.0 - exp(-popAge * 420.0)) * exp(-popAge * 38.0)
                    val bodyPhase = 2.0 * PI * (285.0 * popAge - 250.0 * popAge * popAge)
                    val body = sin(bodyPhase) * bodyEnvelope * 0.17
                    val pop = (crack + body) * popVolume.coerceIn(0f, 1f)
                    left += pop; right += pop
                }

                val clickEvent = uiClickStartNs
                if (clickEvent != seenClick) { seenClick = clickEvent; clickAt = clock }
                val clickAge = clock - clickAt
                if (clickAge in 0.0..0.035) {
                    val clickEnv = exp(-clickAge * 180.0)
                    val clickNoise = sin(2.0 * PI * 940.0 * clickAge) * 0.040 +
                        sin(2.0 * PI * 2350.0 * clickAge) * 0.035 +
                        sin(2.0 * PI * 4100.0 * clickAge) * 0.016 +
                        sin(2.0 * PI * 6900.0 * clickAge) * 0.008
                    left += clickNoise * clickEnv; right += clickNoise * clickEnv
                }

                buffer[i * 2] = tanh(left).toFloat()
                buffer[i * 2 + 1] = tanh(right).toFloat()
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }
    fun playUiClick() { uiClickStartNs = System.nanoTime() }
    fun previewSlider(level: Float, touching: Boolean) {
        // Keep the last level on release so the render thread can fade it naturally.
        if (touching) sliderPreviewVolume = level.coerceIn(0f, 1f)
        sliderPreviewActive = touching
    }

    fun close() {
        running = false
        sliderPreviewActive = false
        thread?.join(500)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
