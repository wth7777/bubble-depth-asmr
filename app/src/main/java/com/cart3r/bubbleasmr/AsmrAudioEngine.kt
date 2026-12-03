package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

enum class AmbientMode(val title: String, val subtitle: String) {
    // Keep the original three ordinals stable: existing saved preferences rely on them.
    DEEP_DRIFT("Deep Drift", "A slow, spacious string-and-air soundscape"),
    GOLDEN_CALM("Golden Calm", "Warm strings with a gently lowered tuning"),
    CRYSTAL_SERENITY("Crystal Serenity", "Airy wind chimes above a soft string bed"),
    QUIET_EARTH("Quiet Earth", "Grounded low tones with warm bowed strings"),
    GENTLE_TIDE("Gentle Tide", "Soft, rounded harmonies and a calm low glow")
}

/** Procedural, non-rhythmic ASMR audio. All tones are musical choices, not medical treatments. */
class AsmrAudioEngine {
    private val sampleRate = 44_100
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile private var holdProgress = 0f
    @Volatile var ambientVolume = 0.58f
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.62f
    @Volatile var ambientMode: AmbientMode = AmbientMode.DEEP_DRIFT
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var airLow = 0f
    private var airBand = 0f
    private var airBlend = 0f
    private val random = Random(0xC4A7)
    @Volatile private var popStartNs = Long.MIN_VALUE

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
        var clock = 0.0
        var currentMode = ambientMode
        var previousMode = currentMode
        var transitionStart = -10.0

        fun musicAt(t: Double, mode: AmbientMode): Double {
            // Slow chord changes and melodic phrases make the presets genuinely distinct.
            // Nothing is clocked to a beat: every envelope is a long swell or decay.
            val progressions = when (mode) {
                AmbientMode.DEEP_DRIFT -> intArrayOf(0, 3, 1, 4)
                AmbientMode.GOLDEN_CALM -> intArrayOf(0, 4, 5, 3)
                AmbientMode.CRYSTAL_SERENITY -> intArrayOf(0, 2, 4, 1)
                AmbientMode.QUIET_EARTH -> intArrayOf(0, 3, 5, 2)
                AmbientMode.GENTLE_TIDE -> intArrayOf(0, 5, 3, 4)
            }
            val chordSeconds = when (mode) {
                AmbientMode.CRYSTAL_SERENITY -> 24.0
                AmbientMode.QUIET_EARTH -> 29.0
                else -> 21.0
            }
            val chordPosition = t / chordSeconds
            val chordIndex = floor(chordPosition).toInt().let { ((it % progressions.size) + progressions.size) % progressions.size }
            val nextIndex = (chordIndex + 1) % progressions.size
            val chordBlend = ((chordPosition - floor(chordPosition) - 0.78) / 0.22).coerceIn(0.0, 1.0)
            val smoothBlend = chordBlend * chordBlend * (3.0 - 2.0 * chordBlend)
            val chordSemitones = doubleArrayOf(0.0, 2.0, 3.0, 5.0, 7.0, 9.0)
            val chordA = chordSemitones[progressions[chordIndex]]
            val chordB = chordSemitones[progressions[nextIndex]]
            val chordSemi = chordA * (1.0 - smoothBlend) + chordB * smoothBlend
            val chordRoot = 2.0.pow(chordSemi / 12.0)
            val base = when (mode) {
                AmbientMode.DEEP_DRIFT -> 55.0
                AmbientMode.GOLDEN_CALM -> 55.0 * (432.0 / 440.0)
                AmbientMode.CRYSTAL_SERENITY -> 65.41
                AmbientMode.QUIET_EARTH -> 43.65
                AmbientMode.GENTLE_TIDE -> 58.27
            }
            val root = base * chordRoot
            val breath = 0.76 + 0.24 * sin(2.0 * PI * 0.018 * t)
            val slowBow = 0.84 + 0.16 * sin(2.0 * PI * 0.027 * t + 0.7)
            val vibrato = 0.012 * sin(2.0 * PI * 0.11 * t)
            fun tone(hz: Double, gain: Double, phase: Double = 0.0): Double =
                sin(2.0 * PI * hz * t + vibrato + phase) * gain

            val sound = when (mode) {
                AmbientMode.DEEP_DRIFT -> {
                    // A recognizable, slow four-chord string progression.
                    val strings = tone(root * 2.0, 0.15) + tone(root * 3.0, 0.075, 0.3) +
                        tone(root * 4.0 * 1.002, 0.035, -0.2) + tone(root * 1.5, 0.055)
                    val cello = tone(root, 0.13) + tone(root * 0.5, 0.065)
                    (strings * slowBow + cello * breath) * 0.92
                }
                AmbientMode.GOLDEN_CALM -> {
                    // Warm sustained chord voicings with a slow, legato upper-note answer.
                    val triad = tone(root, 0.105) + tone(root * 1.25, 0.085, 0.2) +
                        tone(root * 1.5, 0.075, -0.15) + tone(root * 2.0, 0.045)
                    val phrase = doubleArrayOf(1.0, 1.25, 1.5, 1.25, 1.125, 1.5, 2.0, 1.5)
                    val noteDuration = 8.0
                    val noteIndex = floor(t / noteDuration).toInt() % phrase.size
                    val noteAge = t % noteDuration
                    val noteEnv = (1.0 - exp(-noteAge * 0.22)) * exp(-noteAge * 0.075)
                    val melody = tone(root * phrase[noteIndex] * 2.0, 0.065) * noteEnv
                    (triad * breath + melody) * 0.92
                }
                AmbientMode.CRYSTAL_SERENITY -> {
                    // Sparse, overlapping wind-chime notes: long soft attacks and long decays.
                    val interval = 17.0
                    val event = floor(t / interval)
                    val age = t - event * interval
                    val seed = event.toInt()
                    val scale = doubleArrayOf(1.0, 1.25, 1.5, 1.875, 2.0, 2.5)
                    val n1 = scale[(seed * 3 + 1).mod(scale.size)]
                    val n2 = scale[(seed * 5 + 3).mod(scale.size)]
                    val swell = (1.0 - exp(-age * 1.8)) * exp(-age * 0.19)
                    val chime = (tone(880.0 * n1, 0.065) + tone(880.0 * n2, 0.042, 0.6) +
                        tone(880.0 * n1 * 2.71, 0.012, 0.2)) * swell
                    val airyPad = tone(root, 0.09) + tone(root * 1.5, 0.065) + tone(root * 2.0, 0.035)
                    (airyPad * breath + chime) * 0.92
                }
                AmbientMode.QUIET_EARTH -> {
                    // Cello and viola-like layers with a slow descending/ascending phrase.
                    val phrase = doubleArrayOf(1.0, 1.125, 1.25, 1.5, 1.25, 1.125, 1.0, 0.875)
                    val phraseIndex = floor(t / 10.5).toInt() % phrase.size
                    val age = t % 10.5
                    val env = (1.0 - exp(-age * 0.11)) * (0.88 + 0.12 * sin(2.0 * PI * 0.025 * t))
                    val cello = tone(root * 0.5, 0.14) + tone(root, 0.11) + tone(root * 1.5, 0.07)
                    val viola = tone(root * phrase[phraseIndex] * 2.0, 0.08) * env
                    (cello * slowBow + viola) * 0.92 + tone(174.0, 0.0035)
                }
                AmbientMode.GENTLE_TIDE -> {
                    // Airy, angelic synth pad with a simple, slow upper melody.
                    val melodyNotes = doubleArrayOf(1.5, 1.25, 1.0, 1.125, 1.5, 2.0, 1.5, 1.125)
                    val noteIndex = floor(t / 12.0).toInt() % melodyNotes.size
                    val age = t % 12.0
                    val env = (1.0 - exp(-age * 0.14)) * exp(-age * 0.025)
                    val pad = tone(root, 0.11) + tone(root * 1.5, 0.095, 0.15) +
                        tone(root * 2.0, 0.075, -0.2) + tone(root * 3.0, 0.035)
                    val angel = tone(root * melodyNotes[noteIndex] * 3.0, 0.075) * env
                    (pad * breath + angel) * 0.94 + tone(285.0, 0.003)
                }
            }
            // A barely audible tonal reference is a timbral detail, not a health claim.
            val reference = when (mode) {
                AmbientMode.CRYSTAL_SERENITY -> tone(528.0, 0.0025)
                AmbientMode.GOLDEN_CALM -> 0.0
                else -> 0.0
            }
            return sound + reference
        }

        while (running) {
            for (i in 0 until frames) {
                val selectedMode = ambientMode
                if (selectedMode != currentMode) {
                    previousMode = currentMode
                    currentMode = selectedMode
                    transitionStart = clock
                }
                val transition = ((clock - transitionStart) / 3.0).coerceIn(0.0, 1.0)
                val oldMusic = musicAt(clock, previousMode)
                val newMusic = musicAt(clock, currentMode)
                val music = (oldMusic * (1.0 - transition) + newMusic * transition) * ambientVolume

                val target = if (holdCount > 0) 1f else 0f
                airBlend += (target - airBlend) * if (target > airBlend) 0.0038f else 0.0012f
                val white = random.nextFloat() * 2f - 1f
                airLow += 0.055f * (white - airLow)
                val highNoise = white - airLow
                airBand += 0.075f * (highNoise - airBand)
                val p = holdProgress
                val whistleHz = 470.0 - 125.0 * p
                val whistle = sin(2.0 * PI * whistleHz * clock + 0.10 * sin(2.0 * PI * 1.1 * clock))
                val air = (airBand * 0.19f + whistle.toFloat() * 0.040f) * airBlend * hissVolume

                // A soft soap-film release: gentle attack, low falling tone, and no click.
                val ageNs = System.nanoTime() - popStartNs
                val pop = if (ageNs in 0..190_000_000L) {
                    val age = ageNs / 1_000_000_000.0
                    val phase = 2.0 * PI * (310.0 * age - 390.0 * age * age)
                    val envelope = (1.0 - exp(-age * 105.0)) * exp(-age * 22.0)
                    val body = sin(phase) * envelope * 0.105
                    val airy = sin(2.0 * PI * 620.0 * age) * exp(-age * 48.0) * 0.006
                    ((body + airy) * popVolume).toFloat()
                } else 0f

                val center = (music + air + pop).toFloat()
                val width = (music * 0.035).toFloat()
                buffer[i * 2] = (center + width).coerceIn(-0.82f, 0.82f)
                buffer[i * 2 + 1] = (center - width).coerceIn(-0.82f, 0.82f)
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }

    fun close() {
        running = false
        thread?.join(350)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
