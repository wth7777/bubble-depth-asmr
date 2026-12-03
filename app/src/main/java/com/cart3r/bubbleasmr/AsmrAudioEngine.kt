package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/** Procedural sound playground. Each pad has an independent, smoothly gated loop. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile var holdProgress = 0f
    /** Master level for all ten sound-playground pads. */
    @Volatile var ambientVolume = 0.58f
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.72f
    /** Bit 0..9: four tonal beds, cowbell, chimes, machinery, bongos, hi-hat, binaural drift. */
    @Volatile var enabledSoundMask: Int = 0
    @Volatile private var sliderPreviewActive = false
    @Volatile private var sliderPreviewValue = 0f
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0.0
    private var airBand = 0.0
    private var airBlend = 0.0
    private var airNoiseState = 0x13579BDF
    private var machineLow = 0.0
    private var machineMid = 0.0
    private var percussionNoiseState = 0x2468ACE1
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

    private fun smooth01(x: Double): Double {
        val v = x.coerceIn(0.0, 1.0)
        return v * v * (3.0 - 2.0 * v)
    }

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        val frequencies = doubleArrayOf(174.0, 285.0, 432.0, 528.0)
        val padGain = doubleArrayOf(0.050, 0.036, 0.030, 0.022)
        val gates = DoubleArray(10)
        val phases = DoubleArray(10)
        val chimeTimes = doubleArrayOf(0.8, 3.6, 6.2, 10.7, 14.1)
        val chimeFreqs = doubleArrayOf(783.99, 987.77, 1174.66, 880.0, 1318.51)
        val bongoEvents = doubleArrayOf(0.0, 0.82, 1.62, 2.43)
        val bongoFrequencies = doubleArrayOf(158.0, 112.0, 146.0, 104.0)
        var machinePhase = 0.0
        var previewPhase = 0.0
        var previewBlend = 0.0
        var clock = 0.0
        var seenPop = Long.MIN_VALUE
        var popAt = -10.0
        var seenClick = Long.MIN_VALUE
        var clickAt = -10.0

        while (running) {
            for (i in 0 until frames) {
                val master = ambientVolume.coerceIn(0f, 1f).toDouble()
                val mask = enabledSoundMask
                var leftMix = 0.0
                var rightMix = 0.0

                // Four quiet frequency beds: soft harmonic pairs with slow, non-rhythmic drift.
                for (index in 0..3) {
                    val target = if ((mask and (1 shl index)) != 0) 1.0 else 0.0
                    gates[index] += (target - gates[index]) * if (target > gates[index]) 0.00016 else 0.000075
                    val f = frequencies[index]
                    val drift = 1.0 + 0.0022 * sin(2.0 * PI * (0.017 + index * 0.003) * clock)
                    val wobble = 0.72 + 0.28 * sin(2.0 * PI * (0.035 + index * 0.004) * clock + index)
                    phases[index] += 2.0 * PI * f * drift / sampleRate
                    val fundamental = sin(phases[index])
                    val overtone = sin(phases[index] * (if (index == 3) 2.003 else 1.5) + 0.35) * 0.20
                    val layer = (fundamental + overtone) * padGain[index] * wobble * gates[index] * master
                    leftMix += layer
                    rightMix += layer
                }

                // Distant cowbell: a quiet, repeating metallic pair with a long gap between strikes.
                val cowTarget = if ((mask and (1 shl 4)) != 0) 1.0 else 0.0
                gates[4] += (cowTarget - gates[4]) * if (cowTarget > gates[4]) 0.00016 else 0.000075
                val cowCycle = clock % 13.5
                val cowAge = minOf(cowCycle, kotlin.math.abs(cowCycle - 5.1), kotlin.math.abs(cowCycle - 9.4))
                val cowEnv = if (cowAge < 0.72) exp(-cowAge * 5.2) else 0.0
                val cow = (sin(2.0 * PI * 642.0 * clock) * 0.58 + sin(2.0 * PI * 913.0 * clock + 0.4) * 0.32 + sin(2.0 * PI * 1287.0 * clock) * 0.10)
                val cowLayer = cow * cowEnv * gates[4] * master * 0.022
                leftMix += cowLayer
                rightMix += cowLayer

                // Wind chimes: a slow five-note phrase with overlapping, soft decays.
                val chimeTarget = if ((mask and (1 shl 5)) != 0) 1.0 else 0.0
                gates[5] += (chimeTarget - gates[5]) * if (chimeTarget > gates[5]) 0.00016 else 0.000075
                val phrase = clock % 18.0
                var chime = 0.0
                for (n in chimeTimes.indices) {
                    val age = phrase - chimeTimes[n]
                    if (age >= 0.0 && age < 3.6) {
                        val env = (1.0 - exp(-age * 35.0)) * exp(-age * 1.25)
                        val f = chimeFreqs[n]
                        chime += (sin(2.0 * PI * f * age) + 0.32 * sin(2.0 * PI * f * 2.76 * age)) * env
                    }
                }
                val chimeLayer = chime * gates[5] * master * 0.010
                leftMix += chimeLayer
                rightMix += chimeLayer

                // Heavy machinery: distant low motor rumble, filtered texture and slow mechanical surges.
                val machineTarget = if ((mask and (1 shl 6)) != 0) 1.0 else 0.0
                gates[6] += (machineTarget - gates[6]) * if (machineTarget > gates[6]) 0.00011 else 0.000055
                machinePhase += 2.0 * PI * 0.19 / sampleRate
                percussionNoiseState = percussionNoiseState * 1664525 + 1013904223
                val machineNoise = (((percussionNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                machineLow += 0.0018 * (machineNoise - machineLow)
                machineMid += 0.035 * ((machineNoise - machineLow) - machineMid)
                val motor = sin(2.0 * PI * 43.0 * clock) * 0.48 + sin(2.0 * PI * 61.0 * clock + 0.7) * 0.22
                val machineSurge = 0.70 + 0.30 * sin(machinePhase)
                val machineLayer = (motor + machineMid * 0.32 + machineLow * 0.7) * machineSurge * gates[6] * master * 0.060
                leftMix += machineLayer
                rightMix += machineLayer

                // Soft hand-played bongos: slow two-bar pattern with rounded resonant drum envelopes.
                val bongoTarget = if ((mask and (1 shl 7)) != 0) 1.0 else 0.0
                gates[7] += (bongoTarget - gates[7]) * if (bongoTarget > gates[7]) 0.00014 else 0.000065
                val beat = clock % 3.24 // relaxed ~74 BPM, two-beat phrase with breathing room
                var bongo = 0.0
                for (n in bongoEvents.indices) {
                    val age = beat - bongoEvents[n]
                    if (age >= 0.0 && age < 0.34) {
                        val env = (1.0 - exp(-age * 95.0)) * exp(-age * 11.0)
                        val bend = bongoFrequencies[n] * (1.0 - 0.16 * age / 0.34)
                        bongo += sin(2.0 * PI * bend * age) * env
                    }
                }
                val bongoLayer = bongo * gates[7] * master * 0.105
                leftMix += bongoLayer
                rightMix += bongoLayer

                // Chill hi-hat: very quiet, softened noise ticks, never a sharp metallic transient.
                val hatTarget = if ((mask and (1 shl 8)) != 0) 1.0 else 0.0
                gates[8] += (hatTarget - gates[8]) * if (hatTarget > gates[8]) 0.00014 else 0.000065
                val hatCycle = clock % 0.81
                val hatAge = minOf(hatCycle, kotlin.math.abs(hatCycle - 0.405))
                val hatEnv = if (hatAge < 0.095) exp(-hatAge * 39.0) else 0.0
                percussionNoiseState = percussionNoiseState * 1664525 + 1013904223
                val hatNoise = (((percussionNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                val hatLayer = hatNoise * hatEnv * gates[8] * master * 0.010
                leftMix += hatLayer
                rightMix += hatLayer

                // Binaural drift: 180 Hz left / 186 Hz right (6 Hz theta-range difference).
                val binauralTarget = if ((mask and (1 shl 9)) != 0) 1.0 else 0.0
                gates[9] += (binauralTarget - gates[9]) * if (binauralTarget > gates[9]) 0.00012 else 0.00006
                phases[9] += 2.0 * PI * 180.0 / sampleRate
                val binauralLevel = gates[9] * master * 0.030
                leftMix += sin(phases[9]) * binauralLevel
                rightMix += sin(phases[9] * (186.0 / 180.0)) * binauralLevel

                // Independent air release, audible only while a finger is holding a bubble.
                val airTarget = if (holdCount > 0 && hissVolume > 0.0001f) 1.0 else 0.0
                airBlend += (airTarget - airBlend) * if (airTarget > airBlend) 0.00034 else 0.000075
                airNoiseState = airNoiseState * 1664525 + 1013904223
                val noise = (((airNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                airLow += 0.012 * (noise - airLow)
                val high = noise - airLow
                airBand += 0.22 * (high - airBand)
                val airLayer = airBand * 0.22 * airBlend * hissVolume.coerceIn(0f, 1f)
                leftMix += airLayer
                rightMix += airLayer

                // Event stamps retrigger the transient even if another pop occurs quickly.
                val popEvent = popStartNs
                if (popEvent != seenPop) { seenPop = popEvent; popAt = clock }
                val popAge = clock - popAt
                if (popAge in 0.0..0.22) {
                    val bodyEnv = (1.0 - exp(-popAge * 210.0)) * exp(-popAge * 25.0)
                    val bodyPhase = 2.0 * PI * (510.0 * popAge - 620.0 * popAge * popAge)
                    val snap = sin(bodyPhase) * bodyEnv * 0.19
                    val airyEnv = exp(-popAge * 38.0)
                    val airy = (sin(2.0 * PI * 1180.0 * popAge) * 0.018 + sin(2.0 * PI * 1760.0 * popAge) * 0.007) * airyEnv
                    val popLayer = (snap + airy) * popVolume.coerceIn(0f, 1f)
                    leftMix += popLayer
                    rightMix += popLayer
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
                    leftMix += clickNoise * clickEnv
                    rightMix += clickNoise * clickEnv
                }

                // A gentle low-to-brighter preview follows the slider only during an active drag.
                // It is deliberately separate from the selected mix and fades out on finger lift.
                val previewTarget = if (sliderPreviewActive) 1.0 else 0.0
                previewBlend += (previewTarget - previewBlend) * if (previewTarget > previewBlend) 0.0025 else 0.00045
                val previewValue = sliderPreviewValue.coerceIn(0f, 1f).toDouble()
                val previewFrequency = 92.0 + 170.0 * previewValue
                previewPhase += 2.0 * PI * previewFrequency / sampleRate
                val previewTone = (sin(previewPhase) + 0.22 * sin(previewPhase * 2.0)) * (0.012 + 0.050 * previewValue) * previewBlend
                leftMix += previewTone
                rightMix += previewTone

                buffer[i * 2] = tanh(leftMix).toFloat()
                buffer[i * 2 + 1] = tanh(rightMix).toFloat()
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }
    fun playUiClick() { uiClickStartNs = System.nanoTime() }
    fun startSliderPreview(value: Float) { sliderPreviewValue = value.coerceIn(0f, 1f); sliderPreviewActive = true }
    fun updateSliderPreview(value: Float) { sliderPreviewValue = value.coerceIn(0f, 1f) }
    fun stopSliderPreview() { sliderPreviewActive = false }

    fun close() {
        running = false
        thread?.join(500)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
