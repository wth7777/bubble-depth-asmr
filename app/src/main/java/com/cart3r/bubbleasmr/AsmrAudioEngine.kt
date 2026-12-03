package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** Stable ordinals preserve saved selections from earlier Stillwater releases. */
enum class AmbientMode(val title: String, val subtitle: String) {
    DEEP_DRIFT("Deep Drift", "Low cello warmth and slow suspended strings"),
    GOLDEN_CALM("Golden Calm", "Sunlit piano-like tones and warm open chords"),
    CRYSTAL_SERENITY("Crystal Serenity", "Soft glass harmonics and spacious pentatonic notes"),
    QUIET_EARTH("Quiet Earth", "Grounded organ tones and mellow bowed layers"),
    GENTLE_TIDE("Gentle Tide", "Airy strings and gently unfolding harmonies")
}

/**
 * Fully procedural ambient music engine. No bundled recordings, sample playback,
 * random note triggers, or unannounced tonal events. All music is deterministic.
 */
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
    private var airLow = 0.0
    private var airBand = 0.0
    private var airBlend = 0.0
    private var noiseState = 0x13579BDF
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
        thread = Thread({ renderLoop() }, "Stillwater-Procedural-Music").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun midi(midi: Double, tuning: Double): Double = tuning * 2.0.pow((midi - 69.0) / 12.0)

    private fun renderLoop() {
        val frames = 512
        val buffer = FloatArray(frames * 2)
        var clock = 0.0
        var currentMode = ambientMode
        var previousMode = currentMode
        var transitionStart = -8.0

        fun voice(hz: Double, t: Double, phaseOffset: Double = 0.0): Double = sin(2.0 * PI * hz * t + phaseOffset)
        // Immutable phrase tables are allocated once, never inside the real-time sample loop.
        val deepRoots = intArrayOf(45, 48, 43, 50)
        val goldenRoots = intArrayOf(57, 64, 62, 55)
        val crystalRoots = intArrayOf(60, 67, 62, 69)
        val earthRoots = intArrayOf(40, 43, 38, 45)
        val tideRoots = intArrayOf(53, 60, 55, 58)
        val goldenPhrase = intArrayOf(76, 79, 81, 79, 76, 74, 79, 81)
        val crystalPhrase = intArrayOf(72, 74, 79, 81, 84, 81, 79, 74)
        val earthPhrase = intArrayOf(62, 65, 67, 69, 67, 65, 62, 60)
        val tidePhrase = intArrayOf(72, 76, 79, 76, 74, 77, 81, 77)

        fun musicAt(t: Double, mode: AmbientMode): Double {
            // Every arrangement uses its own chord grammar, register and phrase length.
            val roots: IntArray
            val chordSeconds: Double
            val tuning: Double
            when (mode) {
                AmbientMode.DEEP_DRIFT -> { roots = deepRoots; chordSeconds = 28.0; tuning = 440.0 }
                AmbientMode.GOLDEN_CALM -> { roots = goldenRoots; chordSeconds = 23.0; tuning = 432.0 }
                AmbientMode.CRYSTAL_SERENITY -> { roots = crystalRoots; chordSeconds = 31.0; tuning = 440.0 }
                AmbientMode.QUIET_EARTH -> { roots = earthRoots; chordSeconds = 34.0; tuning = 440.0 }
                AmbientMode.GENTLE_TIDE -> { roots = tideRoots; chordSeconds = 26.0; tuning = 440.0 }
            }
            val position = t / chordSeconds
            val step = floor(position).toInt()
            val idx = ((step % roots.size) + roots.size) % roots.size
            val next = (idx + 1) % roots.size
            val local = position - floor(position)
            val blend = ((local - 0.72) / 0.28).coerceIn(0.0, 1.0)
            val xfade = blend * blend * (3.0 - 2.0 * blend)
            val rootMidi = roots[idx] * (1.0 - xfade) + roots[next] * xfade
            val root = midi(rootMidi, tuning)
            val slowBreath = 0.88 + 0.12 * sin(2.0 * PI * t / 19.0)
            val slowBow = 0.91 + 0.09 * sin(2.0 * PI * t / 27.0 + 0.8)

            val result = when (mode) {
                AmbientMode.DEEP_DRIFT -> {
                    // Bowed cello/viola: fifths and minor thirds, rich but deliberately dark.
                    val fifth = root * 1.4983
                    val minor = root * 1.1892
                    val cello = voice(root * 0.5, t) * 0.105 + voice(root, t, 0.16) * 0.075
                    val viola = voice(root * 2.0, t, 0.3) * 0.060 + voice(fifth, t, -0.2) * 0.045 + voice(minor, t, 0.1) * 0.026
                    val bowHarmonics = voice(root * 3.0, t, 0.5) * 0.018 + voice(root * 4.0, t, -0.3) * 0.009
                    (cello * slowBreath + (viola + bowHarmonics) * slowBow) * 0.86
                }
                AmbientMode.GOLDEN_CALM -> {
                    // Warm major-sixth/add-nine voicings and a slow, rounded piano-like answer.
                    val third = root * 1.2599
                    val fifth = root * 1.4983
                    val sixth = root * 1.7818
                    val ninth = root * 2.2449
                    val pad = voice(root, t) * 0.055 + voice(third, t, 0.2) * 0.045 + voice(fifth, t, -0.15) * 0.042 + voice(sixth, t, 0.4) * 0.025
                    val phraseStep = floor(t / 7.5).toInt()
                    val noteAge = t - phraseStep * 7.5
                    val note = midi(goldenPhrase[((phraseStep % goldenPhrase.size) + goldenPhrase.size) % goldenPhrase.size].toDouble(), tuning)
                    val noteEnv = (1.0 - exp(-noteAge / 1.25)) * exp(-noteAge / 5.8)
                    val bellSoft = voice(note, t) * 0.050 * noteEnv
                    val ninthGlow = voice(ninth, t, 0.4) * 0.014
                    (pad * slowBreath + bellSoft + ninthGlow) * 0.92
                }
                AmbientMode.CRYSTAL_SERENITY -> {
                    // No random chime events: a slow, repeating pentatonic phrase with sine-rich glass tones.
                    val phraseStep = floor(t / 11.0).toInt()
                    val age = t - phraseStep * 11.0
                    val note = midi(crystalPhrase[((phraseStep % crystalPhrase.size) + crystalPhrase.size) % crystalPhrase.size].toDouble(), tuning)
                    val env = (1.0 - exp(-age / 2.4)) * exp(-age / 10.0)
                    val glass = voice(note, t) * 0.040 + voice(note * 2.756, t, 0.2) * 0.008 + voice(note * 4.02, t, -0.1) * 0.003
                    val bed = voice(root, t) * 0.040 + voice(root * 1.5, t, 0.2) * 0.026 + voice(root * 2.0, t, -0.15) * 0.018
                    (bed * slowBreath + glass * env) * 0.90
                }
                AmbientMode.QUIET_EARTH -> {
                    // Low organ-like fundamentals, warm fifths, and a measured Dorian descent/return.
                    val fifth = root * 1.4983
                    val octave = root * 2.0
                    val low = voice(root * 0.5, t) * 0.115 + voice(root, t, 0.1) * 0.080
                    val organ = voice(root, t, 0.4) * 0.050 + voice(fifth, t, -0.2) * 0.038 + voice(octave, t, 0.3) * 0.018
                    val phraseStep = floor(t / 13.0).toInt()
                    val age = t - phraseStep * 13.0
                    val note = midi(earthPhrase[((phraseStep % earthPhrase.size) + earthPhrase.size) % earthPhrase.size].toDouble(), tuning)
                    val line = voice(note, t) * 0.025 * (1.0 - exp(-age / 3.0))
                    (low * slowBow + organ * slowBreath + line) * 0.88
                }
                AmbientMode.GENTLE_TIDE -> {
                    // Suspended/add-nine string cloud, with a very slow counterline.
                    val sus = root * 1.3348
                    val fifth = root * 1.4983
                    val ninth = root * 2.2449
                    val strings = voice(root, t) * 0.052 + voice(sus, t, 0.25) * 0.045 + voice(fifth, t, -0.2) * 0.035 + voice(ninth, t, 0.4) * 0.014
                    val phraseStep = floor(t / 15.0).toInt()
                    val age = t - phraseStep * 15.0
                    val note = midi(tidePhrase[((phraseStep % tidePhrase.size) + tidePhrase.size) % tidePhrase.size].toDouble(), tuning)
                    val counterline = voice(note, t, 0.15) * 0.030 * (1.0 - exp(-age / 4.0))
                    (strings * slowBreath + counterline) * 0.91
                }
            }

            // Frequency palette: subtle, integrated color rather than loud isolated test tones.
            // 174 and 285 Hz sit low in the mix; 528 Hz is only a faint overtone tint.
            val palette = when (mode) {
                AmbientMode.DEEP_DRIFT -> voice(174.0, t) * 0.0028 + voice(285.0, t, 0.2) * 0.0012
                AmbientMode.GOLDEN_CALM -> voice(174.0, t) * 0.0018 + voice(432.0, t) * 0.0014
                AmbientMode.CRYSTAL_SERENITY -> voice(528.0, t) * 0.0020 + voice(285.0, t, 0.3) * 0.0010
                AmbientMode.QUIET_EARTH -> voice(174.0, t) * 0.0030 + voice(285.0, t, -0.2) * 0.0014
                AmbientMode.GENTLE_TIDE -> voice(285.0, t) * 0.0016 + voice(528.0, t) * 0.0014
            }
            return result + palette
        }

        while (running) {
            for (i in 0 until frames) {
                val selected = ambientMode
                if (selected != currentMode) {
                    previousMode = currentMode
                    currentMode = selected
                    transitionStart = clock
                }
                val fade = ((clock - transitionStart) / 6.0).coerceIn(0.0, 1.0)
                val crossfade = fade * fade * (3.0 - 2.0 * fade)
                val oldMusic = musicAt(clock, previousMode)
                val newMusic = musicAt(clock, currentMode)
                val startup = (clock / 3.5).coerceIn(0.0, 1.0)
                val startupEase = startup * startup * (3.0 - 2.0 * startup)
                val music = (oldMusic * (1.0 - crossfade) + newMusic * crossfade) * ambientVolume.coerceIn(0f, 1f) * startupEase

                // Air release is a deliberately separate effect, only while a bubble is held.
                // The former 470->345 Hz whistle is intentionally removed: it caused the
                // unexplained, intrusive tone reported by the listener.
                val target = if (holdCount > 0) 1.0 else 0.0
                airBlend += (target - airBlend) * if (target > airBlend) 0.0018 else 0.00065
                noiseState = noiseState * 1664525 + 1013904223
                val white = (((noiseState ushr 8) and 0x00FFFFFF) / 8_388_607.5 - 1.0)
                airLow += 0.035 * (white - airLow)
                val high = white - airLow
                airBand += 0.045 * (high - airBand)
                val air = airBand * 0.075 * airBlend * hissVolume.coerceIn(0f, 1f)

                val ageNs = System.nanoTime() - popStartNs
                val pop = if (ageNs in 0..210_000_000L) {
                    val age = ageNs / 1_000_000_000.0
                    val phase = 2.0 * PI * (245.0 * age - 260.0 * age * age)
                    val env = (1.0 - exp(-age * 70.0)) * exp(-age * 18.0)
                    sin(phase) * env * 0.085 * popVolume.coerceIn(0f, 1f)
                } else 0.0

                val mono = tanh(music + air + pop).toFloat()
                // Extremely narrow stereo spread; no chorus/LFO that can create unexpected whistles.
                val width = (music * 0.018).toFloat()
                buffer[i * 2] = (mono + width).coerceIn(-0.82f, 0.82f)
                buffer[i * 2 + 1] = (mono - width).coerceIn(-0.82f, 0.82f)
                clock += 1.0 / sampleRate
            }
            if ((track?.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING) ?: -1) < 0) break
        }
    }

    fun playPop() { popStartNs = System.nanoTime() }

    fun close() {
        running = false
        thread?.join(500)
        thread = null
        track?.runCatching { pause(); flush(); release() }
        track = null
    }
}
