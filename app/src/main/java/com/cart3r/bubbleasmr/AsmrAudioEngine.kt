package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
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
        val chordRatios = doubleArrayOf(1.0, 1.1892, 1.3348, 1.4983)
        var currentMode = ambientMode
        var previousMode = currentMode
        var transitionStart = -10.0

        fun musicAt(t: Double, mode: AmbientMode): Double {
            val chord = ((t / 31.0).toInt() % 4 + 4) % 4
            val chordRoot = chordRatios[chord]
            val root = when (mode) {
                AmbientMode.DEEP_DRIFT -> 49.0
                AmbientMode.QUIET_EARTH -> 43.65
                AmbientMode.GENTLE_TIDE -> 58.27
                AmbientMode.GOLDEN_CALM -> 55.0 * (432.0 / 440.0)
                AmbientMode.CRYSTAL_SERENITY -> 65.41
            }
            val breath = 0.76 + 0.24 * sin(2.0 * PI * 0.018 * t)
            val slowBow = 0.86 + 0.14 * sin(2.0 * PI * 0.031 * t + 0.7)
            val vibrato = 0.018 * sin(2.0 * PI * 0.13 * t)

            // Long, overlapping bowed-string tones. No drum transients or beat grid.
            val f1 = root * 2.0 * chordRoot
            val f2 = root * 3.0 * chordRatios[(chord + 2) % 4]
            val strings = (
                sin(2.0 * PI * f1 * t + vibrato) * 0.105 +
                sin(2.0 * PI * (f1 * 1.003) * t - vibrato * 0.7) * 0.034 +
                sin(2.0 * PI * f2 * t + 0.4) * 0.052 +
                sin(2.0 * PI * (f2 * 0.997) * t) * 0.018
            ) * slowBow

            // Low, rounded bed underneath the strings.
            val low = (
                sin(2.0 * PI * root * t) * 0.105 +
                sin(2.0 * PI * root * 1.5 * t + 0.3) * 0.052 +
                sin(2.0 * PI * root * 0.5 * t + 0.1) * 0.045
            ) * breath

            // A very occasional, softly swelling wind-chime cluster; long decay, no sharp hit.
            val chimePeriod = when (mode) {
                AmbientMode.CRYSTAL_SERENITY -> 13.5
                AmbientMode.GENTLE_TIDE -> 19.0
                else -> 22.0
            }
            val chimeCycle = floor(t / chimePeriod)
            val chimeAge = t - chimeCycle * chimePeriod
            val chimeHz = when (mode) {
                AmbientMode.QUIET_EARTH -> 620.0
                AmbientMode.GENTLE_TIDE -> 690.0
                AmbientMode.GOLDEN_CALM -> 740.0
                AmbientMode.CRYSTAL_SERENITY -> 880.0
                AmbientMode.DEEP_DRIFT -> 660.0
            } + (chimeCycle.toInt() % 3) * 46.0
            val chimeEnvelope = if (chimeAge < 0.35) 0.0 else
                (1.0 - exp(-(chimeAge - 0.35) * 3.0)) * exp(-(chimeAge - 0.35) * 0.58)
            val chimes = (
                sin(2.0 * PI * chimeHz * chimeAge) * 0.027 +
                sin(2.0 * PI * chimeHz * 2.71 * chimeAge) * 0.008
            ) * chimeEnvelope

            // The requested reference tones are used only as quiet musical color.
            // 174/285/528 are not presented as healing frequencies; 432 is an alternate tuning.
            val referenceTone = when (mode) {
                AmbientMode.QUIET_EARTH -> sin(2.0 * PI * 174.0 * t) * 0.006
                AmbientMode.GENTLE_TIDE -> sin(2.0 * PI * 285.0 * t) * 0.005
                AmbientMode.GOLDEN_CALM -> 0.0
                AmbientMode.CRYSTAL_SERENITY -> sin(2.0 * PI * 528.0 * t) * 0.004
                AmbientMode.DEEP_DRIFT -> 0.0
            }
            return low + strings + chimes + referenceTone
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
