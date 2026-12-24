package com.cart3r.bubbleasmr

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.os.Build
import android.os.Process
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.content.Context
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.pow
import kotlin.math.tanh
import com.cart3r.bubbleasmr.audio.SleepAudioParticipant
import com.cart3r.bubbleasmr.audio.BinauralBeatSynthesizer
import com.cart3r.bubbleasmr.audio.BinauralBeatPresets
import com.cart3r.bubbleasmr.audio.EightDExperienceDsp
import com.cart3r.bubbleasmr.audio.CustomSong8DSession
import com.cart3r.bubbleasmr.audio.MediaCodecStereoPcmDecoder
import com.cart3r.bubbleasmr.audio.MitKemarHrtfDataset
import com.cart3r.bubbleasmr.audio.StillwaterPlaybackService

/** Eighteen-layer procedural sound playground with an independent stereo binaural generator. */
class AsmrAudioEngine(context: Context) : SleepAudioParticipant {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    /** True unless the active route is a stereo headphone endpoint with mono-audio disabled. */
    @Volatile private var monoOutput = true
    @Volatile private var binauralRouteGain = 0.0f
    @Volatile private var lastBinauralRouteSignature = ""
    private val routingHandler = Handler(Looper.getMainLooper())
    private val routingListener = AudioRouting.OnRoutingChangedListener {
        detectMonoOutput()
    }
    // All internal OGG MediaPlayers share this private session.
    // One Visualizer can therefore analyze simultaneous ambience layers and
    // gapless standby-player handoffs without one effect per player.
    private val ambientAudioSessionId: Int = runCatching {
        (appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
    }.getOrDefault(0).also { id ->
        if (id <= 0) Log.w("StillwaterAudio", "Could not allocate shared internal audio session; using player sessions")
        else Log.i("StillwaterAudio", "SHARED_INTERNAL_AUDIO_SESSION id=$id")
    }
    // The remaining streamed atmosphere loops. Underwater is generated directly
    // in the existing stereo render loop and does not allocate another player.
    private val ambientResourceNames = arrayOf(
        "background_beat", "alien_engine_room", "industrial", "engine_room", "air_pass"
    )
    private data class AmbientLoop(
        var current: MediaPlayer? = null,
        var next: MediaPlayer? = null,
        var currentPrepared: Boolean = false,
        var nextPrepared: Boolean = false,
        var started: Boolean = false
    )
    private val ambientLoops = Array(5) { AmbientLoop() }
    private val ambientEnabled = BooleanArray(5)
    private val ambientVolumes = FloatArray(5) { 0.72f }
    /** Sleep Timer gain for Sound Settings OGG atmosphere only. */
    @Volatile private var ambientGroupGain = 1.0f
    /** Procedural underwater ambience shares the Sound Settings atmosphere timer envelope. */
    @Volatile private var underwaterEnabled = false
    @Volatile private var underwaterVolume = 0.72f
    private val ambientLock = Any()
    private val mediaAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    @Volatile private var healingVolumeLevels = FloatArray(14) { 0.72f }

    // Three continuously generated, independently gated colored-noise beds.
    // Index order is Brown, Pink, White; the renderer fades each bed in/out.
    @Volatile private var coloredNoiseEnabled = BooleanArray(3)
    @Volatile private var coloredNoiseVolumes = FloatArray(3) { 0.42f }
    @Volatile private var coloredNoiseGroupGain = 1.0f

    fun setColoredNoiseEnabled(index: Int, enabled: Boolean) {
        if (index !in 0..2) return
        val next = coloredNoiseEnabled.copyOf()
        next[index] = enabled
        coloredNoiseEnabled = next
    }

    fun setColoredNoiseVolume(index: Int, value: Float) {
        if (index !in 0..2) return
        val next = coloredNoiseVolumes.copyOf()
        next[index] = value.coerceIn(0f, 1f)
        coloredNoiseVolumes = next
    }

    @Volatile
    var healingEnabledMask: Int = 0
        set(value) {
            field = value and 0x3FFF
        }

    init {
        // Ambient tracks use MediaPlayer rather than SoundPool: long OGG loops are
        // streamed from resources and five tracks can remain active simultaneously.
    }

    fun setHealingVolume(index: Int, value: Float) {
        if (index !in 0..13) return

        val updated = healingVolumeLevels.copyOf()
        updated[index] = value.coerceIn(0f, 1f)
        healingVolumeLevels = updated
    }

    fun setHealingEnabled(index: Int, enabled: Boolean) {
        if (index !in 0..13) return

        val bit = 1 shl index

        healingEnabledMask = if (enabled) {
            healingEnabledMask or bit
        } else {
            healingEnabledMask and bit.inv()
        }
    }

    fun setOggVolume(index: Int, value: Float) {
        if (index !in ambientVolumes.indices) return
        synchronized(ambientLock) {
            ambientVolumes[index] = value.coerceIn(0f, 1f)
            applyAmbientVolumeLocked(index)
        }
    }

    fun setOggEnabled(index: Int, enabled: Boolean) {
        if (index !in ambientEnabled.indices) return
        synchronized(ambientLock) {
            if (ambientEnabled[index] == enabled) return
            ambientEnabled[index] = enabled
            if (enabled) startAmbientLocked(index) else releaseAmbientLocked(index)
        }
    }

    /** Toggle the procedural underwater sound without creating another audio track. */
    fun setUnderwaterEnabled(enabled: Boolean) {
        underwaterEnabled = enabled
    }

    /** Set the independent underwater level; the global Sound mix remains authoritative. */
    fun setUnderwaterVolume(value: Float) {
        underwaterVolume = value.coerceIn(0f, 1f)
    }

    private fun startAmbientLocked(index: Int) {
        if (!ambientEnabled[index]) return
        val loop = ambientLoops[index]
        if (loop.current != null || loop.next != null) return
        val resourceId = appContext.resources.getIdentifier(
            ambientResourceNames[index], "raw", appContext.packageName
        )
        if (resourceId == 0) {
            Log.w("StillwaterAudio", "Missing atmosphere resource: ${ambientResourceNames[index]}.ogg")
            return
        }
        createAmbientPlayerLocked(index, loop, resourceId, isNext = false)
        createAmbientPlayerLocked(index, loop, resourceId, isNext = true)
    }

    /**
     * Keep the following copy decoded and prepared while the current copy plays.
     * Android's native next-player handoff is designed to transition as seamlessly
     * as possible; unlike isLooping, it avoids tearing down and restarting one decoder
     * at the loop boundary. The just-finished player is then recycled as the next
     * standby while the newly promoted player continues playing.
     */
    private fun createAmbientPlayerLocked(
        index: Int,
        loop: AmbientLoop,
        resourceId: Int,
        isNext: Boolean
    ) {
        if (!ambientEnabled[index] || ambientLoops[index] !== loop) return
        val player = MediaPlayer()
        if (isNext) {
            loop.next = player
            loop.nextPrepared = false
        } else {
            loop.current = player
            loop.currentPrepared = false
        }
        try {
            player.setAudioAttributes(mediaAttributes)
            // Must be set before setDataSource/prepareAsync. Both current and
            // standby players, across all five OGG layers, join one session.
            if (ambientAudioSessionId > 0) {
                runCatching { player.setAudioSessionId(ambientAudioSessionId) }
                    .onFailure { Log.w("StillwaterAudio", "Shared MediaPlayer session rejected for ${ambientResourceNames[index]}", it) }
            }
            player.isLooping = false
            val gain = (ambientVolumes[index] * ambientVolume.coerceIn(0f, 1f) * ambientGroupGain * 0.80f).coerceIn(0f, 1f)
            player.setVolume(gain, gain)
            player.setOnPreparedListener { prepared ->
                synchronized(ambientLock) {
                    if (!ambientEnabled[index] || ambientLoops[index] !== loop ||
                        (loop.current !== prepared && loop.next !== prepared)) {
                        FractalMediaPlayerAnalyzer.detach(prepared)
                        runCatching { prepared.release() }
                        return@synchronized
                    }
                    val playerRole = if (loop.current === prepared) "current" else "next"
                    FractalMediaPlayerAnalyzer.attach(
                        appContext,
                        prepared,
                        "${ambientResourceNames[index]}:$playerRole"
                    )
                    if (loop.current === prepared) loop.currentPrepared = true
                    if (loop.next === prepared) loop.nextPrepared = true
                    // Attach to current AND standby successor while both sessions are valid.
                    // This avoids losing the visualizer when setNextMediaPlayer promotes next.
                    // Capture in analyzer for visualizer.
                    // Keep analyzer attached for the full lifecycle.
                    FractalMediaPlayerAnalyzer.attach(appContext, prepared)
                    val current = loop.current
                    val next = loop.next
                    if (current != null && next != null && loop.currentPrepared && loop.nextPrepared) {
                        val handoff = runCatching { current.setNextMediaPlayer(next) }
                        handoff.onFailure {
                            Log.w("StillwaterAudio", "Unable to arm gapless handoff for ${ambientResourceNames[index]}; using native looping fallback", it)
                            runCatching { current.isLooping = true }
                            val unusedNext = loop.next
                            loop.next = null
                            loop.nextPrepared = false
                            if (unusedNext != null && unusedNext !== current) {
                                FractalMediaPlayerAnalyzer.detach(unusedNext)
                                runCatching { unusedNext.setOnPreparedListener(null) }
                                runCatching { unusedNext.setOnCompletionListener(null) }
                                runCatching { unusedNext.setOnErrorListener(null) }
                                runCatching { unusedNext.release() }
                            }
                        }
                    }
                    if (!loop.started && current != null && loop.currentPrepared && loop.nextPrepared) {
                        try {
                            current.start()
                            FractalMediaPlayerAnalyzer.attach(appContext, current)
                            loop.started = true
                        } catch (error: IllegalStateException) {
                            Log.e("StillwaterAudio", "Unable to start ${ambientResourceNames[index]}", error)
                        }
                    }
                }
            }
            player.setOnCompletionListener { completed ->
                synchronized(ambientLock) {
                    if (!ambientEnabled[index] || ambientLoops[index] !== loop || loop.current !== completed) {
                        return@synchronized
                    }
                    val finished = loop.current
                    val promoted = loop.next
                    if (promoted == null || !loop.nextPrepared) {
                        Log.w("StillwaterAudio", "Prepared loop successor missing for ${ambientResourceNames[index]}")
                        loop.current = null
                        loop.currentPrepared = false
                        loop.started = false
                        if (finished != null) FractalMediaPlayerAnalyzer.detach(finished)
                        runCatching { finished?.release() }
                        startAmbientLocked(index)
                        return@synchronized
                    }
                    FractalMediaPlayerAnalyzer.detach(finished)
                    loop.current = promoted
                    loop.currentPrepared = true
                    FractalMediaPlayerAnalyzer.attach(appContext, promoted)
                    loop.next = null
                    loop.nextPrepared = false
                    loop.started = true
                    if (finished != null) {
                        FractalMediaPlayerAnalyzer.detach(finished)
                        runCatching { finished.setOnPreparedListener(null) }
                        runCatching { finished.setOnCompletionListener(null) }
                        runCatching { finished.setOnErrorListener(null) }
                        runCatching { finished.release() }
                    }
                    // Prepare the next copy immediately; the promoted player has the
                    // full duration of the ambience to become its successor.
                    createAmbientPlayerLocked(index, loop, resourceId, isNext = true)
                }
            }
            player.setOnErrorListener { failed, what, extra ->
                Log.e("StillwaterAudio", "Atmosphere playback error ${ambientResourceNames[index]}: $what/$extra")
                synchronized(ambientLock) {
                    if (ambientLoops[index] === loop) releaseAmbientLocked(index)
                }
                true
            }
            player.setDataSource(
                appContext,
                Uri.parse("android.resource://${appContext.packageName}/$resourceId")
            )
            player.prepareAsync()
        } catch (error: Exception) {
            Log.e("StillwaterAudio", "Unable to prepare ${ambientResourceNames[index]}", error)
            if (loop.current === player) { loop.current = null; loop.currentPrepared = false }
            if (loop.next === player) { loop.next = null; loop.nextPrepared = false }
            FractalMediaPlayerAnalyzer.detach(player)
            runCatching { player.reset() }
            runCatching { player.release() }
            if (isNext) {
                val current = loop.current
                if (current != null && loop.currentPrepared && !loop.started) {
                    runCatching {
                        current.isLooping = true
                        current.start()
                        FractalMediaPlayerAnalyzer.attach(appContext, current)
                        loop.started = true
                    }
                } else if (current != null && loop.started) {
                    runCatching { current.isLooping = true }
                }
            }
        }
    }

    private fun applyAmbientVolumeLocked(index: Int) {
        val loop = ambientLoops[index]
        val gain = (ambientVolumes[index] * ambientVolume.coerceIn(0f, 1f) * ambientGroupGain * 0.80f).coerceIn(0f, 1f)
        runCatching { loop.current?.setVolume(gain, gain) }
        runCatching { loop.next?.setVolume(gain, gain) }
    }

    private fun releaseAmbientLocked(index: Int) {
        val loop = ambientLoops[index]
        val current = loop.current
        val next = loop.next
        FractalMediaPlayerAnalyzer.detach(current)
        if (next !== current) FractalMediaPlayerAnalyzer.detach(next)
        // Clear references first so asynchronous prepared/completion callbacks become stale.
        loop.current = null
        loop.next = null
        loop.currentPrepared = false
        loop.nextPrepared = false
        loop.started = false
        if (current != null) {
            FractalMediaPlayerAnalyzer.detach(current)
            runCatching { current.setNextMediaPlayer(null) }
            runCatching { current.setOnPreparedListener(null) }
            runCatching { current.setOnCompletionListener(null) }
            runCatching { current.setOnErrorListener(null) }
            runCatching { if (current.isPlaying) current.stop() }
            runCatching { current.reset() }
            runCatching { current.release() }
        }
        if (next != null && next !== current) {
            FractalMediaPlayerAnalyzer.detach(next)
            runCatching { next.setOnPreparedListener(null) }
            runCatching { next.setOnCompletionListener(null) }
            runCatching { next.setOnErrorListener(null) }
            runCatching { if (next.isPlaying) next.stop() }
            runCatching { next.reset() }
            runCatching { next.release() }
        }
    }


    private val sampleRate = 44_100
    override val participantName: String = "AsmrAudioEngine"
    @Volatile private var masterGain = 1.0f
    /** Healing-frequency gain, controlled independently by the Sleep Timer audio group. */
    @Volatile private var healingGain = 1.0f
    /** Binaural Beats synthesizer — integrated into the ASMR render path. */
    private val binauralSynthesizer = BinauralBeatSynthesizer(sampleRate)
    /** Reusable zeroed buffer for binaural render output (no per-frame allocation). */
    private val binauralBuffer = FloatArray(512 * 2)
    /** Independent 8D shaker experience; shares this engine's stereo AudioTrack only. */
    // Load the immutable measured HRIR set once during engine construction; the
    // real-time audio thread only reads pre-parsed FloatArray coefficients.
    private val eightDHrtfDataset = MitKemarHrtfDataset.fromBytes(
        appContext.assets.open("mit-kemar-hrtf.bin").use { it.readBytes() }
    )
    private val eightDExperience = EightDExperienceDsp(sampleRate, eightDHrtfDataset, appContext)
    private val eightDBuffer = FloatArray(512 * 2)
    /** A selected custom-song session temporarily owns the 8D source slot; the built-in salsa clock is frozen, not reset. */
    @Volatile private var customSong8DSession: CustomSong8DSession? = null
    /** User-controlled binaural amplitude (0.0-0.15), independent of Sleep Timer group gain. */
    @Volatile private var binauralAmplitude = 0.06f
    /** Sleep Timer group envelope gain applied to binaural output. */
    @Volatile private var binauralGroupGain = 1.0f
    @Volatile private var running = false
    @Volatile private var holdCount = 0
    @Volatile var holdProgress = 0f
    /** Master level for the procedural sound-playground pads. */
    @Volatile var ambientVolume = 0.58f
        set(value) {
            field = value.coerceIn(0f, 1f)
            synchronized(ambientLock) {
                ambientLoops.indices.forEach { index -> applyAmbientVolumeLocked(index) }
            }
        }
    @Volatile var hissVolume = 0.20f
    @Volatile var popVolume = 0.72f
    /** Bits 0..17: original twelve pads plus Window Rain, Bamboo Breeze, Paper Drift, Velvet Keys, Sugar Crinkle, Velvet Whispers. */
    @Volatile var enabledSoundMask: Int = 0
        set(value) {
            field = value and 0x3FFF0
        }
    @Volatile private var soundLayerVolumes = FloatArray(18) { 1f }
    fun soundLayerVolume(index: Int): Float = soundLayerVolumes.getOrElse(index) { 1f }
    fun setSoundLayerVolume(index: Int, value: Float) {
        if (index in 0..17) {
            val updated = soundLayerVolumes.copyOf()
            updated[index] = value.coerceIn(0f, 1f)
            soundLayerVolumes = updated
        }
    }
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

    override fun start() {
        if (running) return
        detectMonoOutput()
        StillwaterPlaybackService.instance?.sleepTimerGroup?.register("healing-frequencies", this)
        StillwaterPlaybackService.instance?.sleepTimerGroup?.register("binaural-beats", this)
        StillwaterPlaybackService.instance?.sleepTimerGroup?.register("sound-settings-atmosphere:all", this)
        if (track != null) {
            // Resume existing track (pause recovery)
            running = true
            track?.play()
            detectMonoOutput()
            thread = Thread({ renderLoop() }, "Stillwater-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
            return
        }
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(minBytes * 4)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = audioTrack
        running = true
        audioTrack.play()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { audioTrack.addOnRoutingChangedListener(routingListener, routingHandler) }
        }
        detectMonoOutput()
        routingHandler.postDelayed({ detectMonoOutput() }, 500L)
        thread = Thread({ renderLoop() }, "Stillwater-ASMR-Audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun updateHolds(count: Int, deepestProgress: Float) {
        holdCount = count.coerceAtLeast(0)
        holdProgress = deepestProgress.coerceIn(0f, 1f)
    }

    private fun renderLoop() {
        // Java Thread.MAX_PRIORITY is not Android's real-time audio scheduling class.
        // Apply the platform audio priority from inside the actual render thread.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            .onFailure { Log.w("StillwaterAudioTiming", "Could not set audio thread priority", it) }
        Log.i("StillwaterAudioTiming", "Render thread started with Android audio priority")

        val frames = 512
        val buffer = FloatArray(frames * 2)
        val healingBuffer = FloatArray(frames * 2)
        val customSongBuffer = FloatArray(frames * 2)
        val healingFrequencies = doubleArrayOf(
            174.0, 285.0, 396.0, 417.0, 528.0,
            639.0, 741.0, 852.0, 963.0, 1074.0,
            1152.0, 1174.0, 2172.0, 432.0
        )
        val padGain = doubleArrayOf(
            0.050, 0.036, 0.030, 0.022, 0.018, 0.015,
            0.012, 0.010, 0.008, 0.007, 0.006, 0.005, 0.004,
            0.026
        )
        val chimeTimes = doubleArrayOf(0.8, 3.6, 6.2, 10.7, 14.1)
        val chimeFreqs = doubleArrayOf(783.99, 987.77, 1174.66, 880.0, 1318.51)
        val bongoHits = doubleArrayOf(0.18, 1.42, 2.78, 4.05)
        val steelTimes = doubleArrayOf(0.42, 1.92, 3.08, 4.62, 6.18, 7.72)
        val steelFreqs = doubleArrayOf(392.00, 493.88, 587.33, 523.25, 440.00, 392.00)
        val gates = DoubleArray(18)
        val phases = DoubleArray(18)
        val healingGates = DoubleArray(14)
        val healingPhases = DoubleArray(14)
        var clock = 0.0
        var seenPop = Long.MIN_VALUE
        var popAt = -10.0
        var seenClick = Long.MIN_VALUE
        var clickAt = -10.0
        var previewGate = 0.0
        var machineryLow = 0.0
        var machineryBand = 0.0
        var previewPhase = 0.0
        var rainNoiseState = 0x31415926
        var bambooNoiseState = 0x27182818
        var paperNoiseState = 0x5A5A1234
        var keyNoiseState = 0x6C8E9CF5
        var sugarNoiseState = 0x1234ABCD
        var whisperNoiseState = 0x0F1E2D3C
        var bambooLow = 0.0
        var paperLow = 0.0
        var sugarLow = 0.0
        var whisperLow = 0.0

        // Deep-ocean ambience v2: a continuous, bubble-free water-column noise field.
        // Independent stereo noise feeds are split into three broad, softly rounded
        // bands (deep body, mid-water body, and a very restrained upper hush). Slow
        // stochastic gain targets prevent a static noise-floor without a periodic LFO.
        // Every state value lives on the existing render thread; no sample-loop allocations.
        var underwaterNoiseStateL = 0x41C64E6D
        var underwaterNoiseStateR = 0x2A6D365B
        var underwaterModState = 0x5EED1234
        var underwaterLowL = 0.0
        var underwaterLowR = 0.0
        var underwaterBodyL = 0.0
        var underwaterBodyR = 0.0
        var underwaterMidL = 0.0
        var underwaterMidR = 0.0
        var underwaterHighL = 0.0
        var underwaterHighR = 0.0
        var underwaterGate = 0.0
        var underwaterModCounter = 0
        var underwaterNextModSample = (sampleRate * 2.7).toInt()
        var underwaterLowMotion = 1.0
        var underwaterBodyMotion = 1.0
        var underwaterHushMotion = 1.0
        var underwaterLowTarget = 1.0
        var underwaterBodyTarget = 1.0
        var underwaterHushTarget = 1.0

        val underwaterLowAlpha = (2.0 * PI * 32.0 / sampleRate).coerceIn(0.0001, 0.25)
        val underwaterBodyAlpha = (2.0 * PI * 125.0 / sampleRate).coerceIn(0.0001, 0.25)
        val underwaterMidAlpha = (2.0 * PI * 420.0 / sampleRate).coerceIn(0.0001, 0.25)
        val underwaterHighAlpha = (2.0 * PI * 1150.0 / sampleRate).coerceIn(0.0001, 0.25)

        fun nextUnderwaterRandom(): Double {
            underwaterModState = underwaterModState xor (underwaterModState shl 13)
            underwaterModState = underwaterModState xor (underwaterModState ushr 17)
            underwaterModState = underwaterModState xor (underwaterModState shl 5)
            return ((underwaterModState ushr 8) and 0x00FFFFFF).toDouble() / 16777215.0
        }
        val underwaterDsp = UnderwaterAtmosphereDsp(sampleRate)

        // Stable per-render-thread PRNG/filter state. Brown is integrated white noise
        // with a very slow leak to prevent DC drift; pink uses a 3-pole 1/f filter.
        var colorNoiseState = 0x6D2B79F5
        var brownAccumulator = 0.0
        var pinkB0 = 0.0
        var pinkB1 = 0.0
        var pinkB2 = 0.0
        val colorNoiseGates = DoubleArray(3)
        // Reuse PCM conversion buffers; FractalAudioBus consumes each block synchronously.
        val healingPcm = ByteArray(healingBuffer.size * 2)
        val proceduralPcm = ByteArray(buffer.size * 2)
        val blockBudgetNs = frames.toLong() * 1_000_000_000L / sampleRate
        var diagnosticsWindowStartNs = System.nanoTime()
        var maxRenderNs = 0L
        var renderOverBudgetBlocks = 0
        var previousUnderrunCount = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
        var shortWriteCount = 0

        while (running) {
            val blockStartNs = System.nanoTime()
            // Render the binaural block exactly once per audio block. The old placement
            // inside the sample loop rendered 512 complete blocks for every 512-frame
            // block and repeatedly summed all 512 samples into each output frame.
            for (j in binauralBuffer.indices) binauralBuffer[j] = 0f
            binauralSynthesizer.renderInto(binauralBuffer, frames)
            val selectedCustomSong = customSong8DSession
            if (selectedCustomSong == null) {
                for (j in customSongBuffer.indices) customSongBuffer[j] = 0f
                for (j in eightDBuffer.indices) eightDBuffer[j] = 0f
                eightDExperience.renderInto(eightDBuffer, frames)
            } else {
                // Do not advance the built-in 33-second salsa DSP while the custom
                // song owns the 8D slot. It resumes at the exact frozen sample on Stop.
                for (j in eightDBuffer.indices) eightDBuffer[j] = 0f
                selectedCustomSong.renderInto(customSongBuffer, frames)
            }

            for (i in 0 until frames) {
                val master = ambientVolume.coerceIn(0f, 1f).toDouble()
                val mask = enabledSoundMask
                var left = 0.0
                var right = 0.0
                var healingLeft = 0.0
                var healingRight = 0.0

                // Procedural colored noise: Brown (1/f²), Pink (1/f), White (flat).
                // Low-level, mono-centered beds provide steady sound masking without
                // harsh transients; independent gates make every pad fade smoothly.
                val noiseEnabled = coloredNoiseEnabled
                val noiseVolumes = coloredNoiseVolumes
                colorNoiseState = colorNoiseState * 1664525 + 1013904223
                val whiteNoise = (((colorNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                brownAccumulator = (brownAccumulator + whiteNoise * 0.018) * 0.99975
                val brown = (brownAccumulator * 0.54).coerceIn(-1.0, 1.0)
                pinkB0 = 0.99765 * pinkB0 + whiteNoise * 0.0990460
                pinkB1 = 0.96300 * pinkB1 + whiteNoise * 0.2965164
                pinkB2 = 0.57000 * pinkB2 + whiteNoise * 1.0526913
                val pink = ((pinkB0 + pinkB1 + pinkB2 + whiteNoise * 0.1848) * 0.18).coerceIn(-1.0, 1.0)
                val white = whiteNoise * 0.30
                for (noiseIndex in 0..2) {
                    val noiseSample = when (noiseIndex) {
                        0 -> brown
                        1 -> pink
                        else -> white
                    }
                    val target = if (noiseEnabled[noiseIndex]) 1.0 else 0.0
                    colorNoiseGates[noiseIndex] += (target - colorNoiseGates[noiseIndex]) *
                        if (target > colorNoiseGates[noiseIndex]) 0.00018 else 0.000075
                    val noiseMixerGain = if (noiseIndex == 0) 0.10 else 0.085
                    val sample = noiseSample * noiseMixerGain * colorNoiseGates[noiseIndex] *
                        master * noiseVolumes[noiseIndex].coerceIn(0f, 1f) * coloredNoiseGroupGain
                    left += sample
                    right += sample
                }

                // Deep-ocean ambience v3. The water source is processed independently
                // through a moving 24 dB/octave submerged filter, restrained pressure
                // resonance, dark damped reflections, and a narrowed stereo field.
                // Never process the shared mixer: other Stillwater sounds stay untouched.
                val underwaterTarget = if (underwaterEnabled) 1.0 else 0.0
                underwaterGate += (underwaterTarget - underwaterGate) *
                    if (underwaterTarget > underwaterGate) 0.00013 else 0.000065
                var waterFieldL = 0.0
                var waterFieldR = 0.0
                if (underwaterGate > 0.00002) {
                    underwaterNoiseStateL = underwaterNoiseStateL * 1664525 + 1013904223
                    underwaterNoiseStateR = underwaterNoiseStateR * 1664525 + 1013904223
                    val waterNoiseL = (((underwaterNoiseStateL ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                    val waterNoiseR = (((underwaterNoiseStateR ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0

                    underwaterLowL += underwaterLowAlpha * (waterNoiseL - underwaterLowL)
                    underwaterLowR += underwaterLowAlpha * (waterNoiseR - underwaterLowR)
                    underwaterBodyL += underwaterBodyAlpha * (waterNoiseL - underwaterBodyL)
                    underwaterBodyR += underwaterBodyAlpha * (waterNoiseR - underwaterBodyR)
                    underwaterMidL += underwaterMidAlpha * (waterNoiseL - underwaterMidL)
                    underwaterMidR += underwaterMidAlpha * (waterNoiseR - underwaterMidR)
                    underwaterHighL += underwaterHighAlpha * (waterNoiseL - underwaterHighL)
                    underwaterHighR += underwaterHighAlpha * (waterNoiseR - underwaterHighR)

                    underwaterModCounter++
                    if (underwaterModCounter >= underwaterNextModSample) {
                        underwaterModCounter = 0
                        underwaterNextModSample = (sampleRate * (2.5 + nextUnderwaterRandom() * 5.0)).toInt()
                        underwaterLowTarget = 0.92 + nextUnderwaterRandom() * 0.16
                        underwaterBodyTarget = 0.90 + nextUnderwaterRandom() * 0.20
                        underwaterHushTarget = 0.86 + nextUnderwaterRandom() * 0.20
                    }
                    underwaterLowMotion += 0.0000045 * (underwaterLowTarget - underwaterLowMotion)
                    underwaterBodyMotion += 0.0000040 * (underwaterBodyTarget - underwaterBodyMotion)
                    underwaterHushMotion += 0.0000035 * (underwaterHushTarget - underwaterHushMotion)

                    // Keep the original quiet water-column source, then give it the
                    // acoustic cues that v2 lacked: depth filtering, resonance and space.
                    val deepBandL = underwaterBodyL - underwaterLowL
                    val deepBandR = underwaterBodyR - underwaterLowR
                    val bodyBandL = underwaterMidL - underwaterBodyL
                    val bodyBandR = underwaterMidR - underwaterBodyR
                    val hushBandL = underwaterHighL - underwaterMidL
                    val hushBandR = underwaterHighR - underwaterMidR
                    waterFieldL = deepBandL * 0.36 * underwaterLowMotion +
                        bodyBandL * 0.25 * underwaterBodyMotion + hushBandL * 0.075 * underwaterHushMotion
                    waterFieldR = deepBandR * 0.36 * underwaterLowMotion +
                        bodyBandR * 0.25 * underwaterBodyMotion + hushBandR * 0.075 * underwaterHushMotion
                }
                // Continue feeding zero while disabled so the dark reflection tails decay.
                underwaterDsp.process(waterFieldL * underwaterGate, waterFieldR * underwaterGate, underwaterGate.toDouble())
                val underwaterLevel = underwaterVolume.coerceIn(0f, 1f) * master *
                    ambientGroupGain * 1.85
                left += underwaterDsp.outputLeft * underwaterLevel
                right += underwaterDsp.outputRight * underwaterLevel

                // 14 independent healing frequency channels with independent gates, phases and volumes.
                val activeHealingMask = healingEnabledMask
                val currentHealingVolumes = healingVolumeLevels
                for (index in healingFrequencies.indices) {
                    val target = if ((activeHealingMask and (1 shl index)) != 0) 1.0 else 0.0

                    healingGates[index] +=
                        (target - healingGates[index]) *
                        if (target > healingGates[index]) 0.00016 else 0.000075

                    val frequency = healingFrequencies[index]

                    healingPhases[index] +=
                        2.0 * PI * frequency / sampleRate

                    val breath = 0.94 + 0.06 * sin(
                        2.0 * PI * (0.017 + index * 0.003) * clock
                    )

                    val drift = 1.0 + 0.0022 * sin(
                        2.0 * PI * (0.017 + index * 0.003) * clock
                    )

                    val wobble = 0.72 + 0.28 * sin(
                        2.0 * PI * (0.035 + index * 0.004) * clock + index
                    )

                    val fundamental = sin(healingPhases[index])
                    val overtone = sin(healingPhases[index] * (if (index == 12) 2.003 else 1.5) + 0.35) * 0.20

                    val sample = (fundamental + overtone) * padGain[index] * wobble * breath *
                        healingGates[index] * master * currentHealingVolumes[index]
                    // Healing frequencies go to the separate healing submix only.
                    // They are mixed with independent healingGain at the output boundary.
                    healingLeft += sample; healingRight += sample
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

                // Legacy fixed 180/186 Hz binaural pad intentionally removed.
                // The only binaural source is the separately controlled, route-gated
                // BinauralBeatSynthesizer rendered once per block below.
                gates[9] += (0.0 - gates[9]) * 0.000075

                // Steelpan voice: localized note modes, near-harmonic partials and a soft rubber-mallet strike.
                // A steelpan note is not a generic chime: its shaped note area rings in several tuned modes.
                val steelTarget = if ((mask and (1 shl 10)) != 0) 1.0 else 0.0
                gates[10] += (steelTarget - gates[10]) * if (steelTarget > gates[10]) 0.00016 else 0.000075
                val steelPhrase = clock % 9.6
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

                // Window Rain: tiny, irregular glass droplets with soft high, rounded resonances.
                val rainTarget = if ((mask and (1 shl 12)) != 0) 1.0 else 0.0
                gates[12] += (rainTarget - gates[12]) * if (rainTarget > gates[12]) 0.00016 else 0.000075
                rainNoiseState = rainNoiseState * 1664525 + 1013904223
                val rainJitter = ((rainNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 16777215.0
                val rainCycle = (clock + rainJitter * 0.31) % (0.31 + rainJitter * 0.39)
                val rainAge = rainCycle
                val rainTone = (sin(2.0 * PI * (1760.0 + rainJitter * 1080.0) * rainAge) * 0.62 +
                    sin(2.0 * PI * (2840.0 + rainJitter * 760.0) * rainAge) * 0.20) * exp(-rainAge * 24.0)
                val rainSample = rainTone * gates[12] * master * 0.010
                left += rainSample * soundLayerVolumes[12]; right += rainSample * soundLayerVolumes[12]

                // Bamboo Breeze: softly filtered leaf-noise with occasional hollow bamboo ticks.
                val bambooTarget = if ((mask and (1 shl 13)) != 0) 1.0 else 0.0
                gates[13] += (bambooTarget - gates[13]) * if (bambooTarget > gates[13]) 0.00012 else 0.00006
                bambooNoiseState = bambooNoiseState * 1664525 + 1013904223
                val bambooNoise = (((bambooNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                bambooLow += 0.006 * (bambooNoise - bambooLow)
                val bambooBreath = 0.55 + 0.45 * sin(2.0 * PI * 0.075 * clock + 0.8)
                val bambooTickAge = (clock + 0.7) % 3.7
                val bambooTick = if (bambooTickAge < 0.16) sin(2.0 * PI * 390.0 * bambooTickAge) * exp(-bambooTickAge * 25.0) else 0.0
                val bambooSample = ((bambooNoise - bambooLow) * 0.035 * bambooBreath + bambooTick * 0.018) * gates[13] * master
                left += bambooSample * 0.96; right += bambooSample

                // Paper Drift: slow, brushed page movement; a broad airy swell rather than a sharp rustle.
                val paperTarget = if ((mask and (1 shl 14)) != 0) 1.0 else 0.0
                gates[14] += (paperTarget - gates[14]) * if (paperTarget > gates[14]) 0.00010 else 0.000055
                paperNoiseState = paperNoiseState * 1664525 + 1013904223
                val paperNoise = (((paperNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                paperLow += 0.022 * (paperNoise - paperLow)
                val paperCycle = clock % 6.4
                val paperEnv = if (paperCycle < 2.5) sin(PI * paperCycle / 2.5).coerceAtLeast(0.0).pow(1.4) else 0.0
                val paperSample = (paperNoise - paperLow) * paperEnv * gates[14] * master * 0.020
                left += paperSample * soundLayerVolumes[14]; right += paperSample * soundLayerVolumes[14]

                // Velvet Keys: sparse, felt-muted key taps with no bright mechanical clack.
                val keysTarget = if ((mask and (1 shl 15)) != 0) 1.0 else 0.0
                gates[15] += (keysTarget - gates[15]) * if (keysTarget > gates[15]) 0.00016 else 0.000075
                keyNoiseState = keyNoiseState * 1664525 + 1013904223
                val keyJitter = ((keyNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 16777215.0
                val keyCycle = (clock + keyJitter * 0.22) % 1.83
                val keyAge = keyCycle
                val keyTone = (sin(2.0 * PI * (520.0 + keyJitter * 210.0) * keyAge) * 0.65 +
                    sin(2.0 * PI * (880.0 + keyJitter * 180.0) * keyAge) * 0.18) * exp(-keyAge * 31.0)
                val keySample = keyTone * gates[15] * master * 0.008
                left += keySample * soundLayerVolumes[15]; right += keySample * soundLayerVolumes[15]

                // Sugar Crinkle: fine, controlled wrapper crackle in short, separated clusters.
                val sugarTarget = if ((mask and (1 shl 16)) != 0) 1.0 else 0.0
                gates[16] += (sugarTarget - gates[16]) * if (sugarTarget > gates[16]) 0.00013 else 0.000065
                sugarNoiseState = sugarNoiseState * 1664525 + 1013904223
                val sugarNoise = (((sugarNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                sugarLow += 0.12 * (sugarNoise - sugarLow)
                val sugarCycle = clock % 4.9
                val sugarBurst = if (sugarCycle < 1.25) (0.5 + 0.5 * sin(2.0 * PI * 3.1 * sugarCycle)).coerceAtLeast(0.0) else 0.0
                val sugarSample = (sugarNoise - sugarLow) * sugarBurst * gates[16] * master * 0.010
                left += sugarSample * soundLayerVolumes[16]; right += sugarSample * soundLayerVolumes[16]

                // Velvet Whispers: wordless breath-like air, filtered low and drifting gently across stereo.
                val whisperTarget = if ((mask and (1 shl 17)) != 0) 1.0 else 0.0
                gates[17] += (whisperTarget - gates[17]) * if (whisperTarget > gates[17]) 0.000075 else 0.00004
                whisperNoiseState = whisperNoiseState * 1664525 + 1013904223
                val whisperNoise = (((whisperNoiseState ushr 8) and 0x00FFFFFF).toDouble() / 8388607.5) - 1.0
                whisperLow += 0.018 * (whisperNoise - whisperLow)
                val whisperBreath = (0.55 + 0.45 * sin(2.0 * PI * 0.11 * clock)).coerceAtLeast(0.0)
                val whisperSample = (whisperNoise - whisperLow) * whisperBreath * gates[17] * master * 0.016
                val whisperPan = 0.5 + 0.34 * sin(2.0 * PI * 0.035 * clock)
                left += whisperSample * (1.0 - whisperPan) * soundLayerVolumes[17]; right += whisperSample * whisperPan * soundLayerVolumes[17]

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

                // Add this frame's independently generated left/right binaural samples.
                left += binauralBuffer[i * 2].toDouble() * binauralGroupGain * binauralRouteGain
                right += binauralBuffer[i * 2 + 1].toDouble() * binauralGroupGain * binauralRouteGain
                // Keep 8D on its own gain path: the Sound Settings timer and stereo
                // headphone route apply, but the unrelated sound-playground master
                // slider and binaural preset state do not.
                val eightDLeft = kotlin.math.tanh(eightDBuffer[i * 2].toDouble() * 1.5) * binauralGroupGain * binauralRouteGain
                val eightDRight = kotlin.math.tanh(eightDBuffer[i * 2 + 1].toDouble() * 1.5) * binauralGroupGain * binauralRouteGain
                val customSongLeft = kotlin.math.tanh(customSongBuffer[i * 2].toDouble() * 1.5) * binauralGroupGain * binauralRouteGain
                val customSongRight = kotlin.math.tanh(customSongBuffer[i * 2 + 1].toDouble() * 1.5) * binauralGroupGain * binauralRouteGain
                buffer[i * 2] = (tanh(left) * masterGain + eightDLeft + customSongLeft + tanh(healingLeft) * healingGain).toFloat()
                buffer[i * 2 + 1] = (tanh(right) * masterGain + eightDRight + customSongRight + tanh(healingRight) * healingGain).toFloat()
                healingBuffer[i * 2] = tanh(healingLeft).toFloat()
                healingBuffer[i * 2 + 1] = tanh(healingRight).toFloat()
                clock += 1.0 / sampleRate
            }
            if (FractalAudioBus.isEnabled()) {
                // Publish PCM16 only while Luminous analysis is actually enabled.
                for (i in healingBuffer.indices) {
                    val sample = (healingBuffer[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                    healingPcm[i * 2] = (sample.toInt() and 0xFF).toByte()
                    healingPcm[i * 2 + 1] = (sample.toInt() ushr 8).toByte()
                }
                FractalAudioBus.publishHealingPcm16("healing_mix", healingPcm, sampleRate, 2)

                for (i in buffer.indices) {
                    val sample = (buffer[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                    proceduralPcm[i * 2] = (sample.toInt() and 0xFF).toByte()
                    proceduralPcm[i * 2 + 1] = (sample.toInt() ushr 8).toByte()
                }
                FractalAudioBus.publishProceduralPcm16("main", proceduralPcm, sampleRate, 2)
            }

            val renderFinishedNs = System.nanoTime()
            val renderDurationNs = renderFinishedNs - blockStartNs
            if (renderDurationNs > maxRenderNs) maxRenderNs = renderDurationNs
            if (renderDurationNs > blockBudgetNs) renderOverBudgetBlocks++

            val activeTrack = track ?: break
            var writeOffset = 0
            while (running && writeOffset < buffer.size) {
                val written = activeTrack.write(
                    buffer, writeOffset, buffer.size - writeOffset, AudioTrack.WRITE_BLOCKING
                )
                if (written < 0) {
                    Log.e("StillwaterAudioTiming", "AudioTrack write failed: $written")
                    running = false
                    break
                }
                if (written == 0) {
                    shortWriteCount++
                    Thread.yield()
                } else {
                    if (written < buffer.size - writeOffset) shortWriteCount++
                    writeOffset += written
                }
            }

            val nowNs = System.nanoTime()
            if (nowNs - diagnosticsWindowStartNs >= 5_000_000_000L) {
                val underruns = runCatching { activeTrack.underrunCount }.getOrDefault(previousUnderrunCount)
                val underrunDelta = (underruns - previousUnderrunCount).coerceAtLeast(0)
                val route = runCatching {
                    activeTrack.routedDevice?.let { "${it.type}:${it.productName}" } ?: "unknown"
                }.getOrDefault("unavailable")
                Log.i(
                    "StillwaterAudioTiming",
                    "5s audio window: route=$route, underruns=$underrunDelta, " +
                        "maxRenderMs=${maxRenderNs / 1_000_000.0}, " +
                        "renderOverBudget=$renderOverBudgetBlocks, shortWrites=$shortWriteCount, " +
                        "bufferFrames=${activeTrack.bufferSizeInFrames}/${activeTrack.bufferCapacityInFrames}, " +
                        "blockBudgetMs=${blockBudgetNs / 1_000_000.0}"
                )
                previousUnderrunCount = underruns
                diagnosticsWindowStartNs = nowNs
                maxRenderNs = 0L
                renderOverBudgetBlocks = 0
                shortWriteCount = 0
            }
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
        release()
    }

    /** SleepAudioParticipant: release all resources. */
    override fun release() {
        stopCustomSong8D()
        running = false
        sliderPreviewActive = false
        thread?.join(500)
        thread = null
        track?.runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) removeOnRoutingChangedListener(routingListener)
            pause()
            flush()
            release()
        }
        track = null
        monoOutput = true
        binauralRouteGain = 0f
        FractalAudioBus.stopAllHealingSounds()
        synchronized(ambientLock) {
            ambientEnabled.indices.forEach { index ->
                ambientEnabled[index] = false
                releaseAmbientLocked(index)
            }
        }
    }

    /** SleepAudioParticipant: pause playback but retain track for resume. */
    override fun pause() {
        running = false
        track?.runCatching { pause() }
        thread?.join(500)
        thread = null
    }

    /** SleepAudioParticipant: set master gain (0.0-1.0).
     *
     * Called by SleepTimerAudioGroup to apply the Sleep Timer envelope.
     * Scales both the healing-frequency submix and the binaural-beat output
     * so both fade/stop together with the timer.
     */
    override fun setMasterGain(gain: Float) {
        val g = gain.coerceIn(0f, 1f)
        healingGain = g
        binauralGroupGain = g
        ambientGroupGain = g
        coloredNoiseGroupGain = g
        synchronized(ambientLock) {
            ambientLoops.indices.forEach { index -> applyAmbientVolumeLocked(index) }
        }
    }

    /** Enable or disable binaural beats. Safe to call from UI thread. */
    fun setBinauralEnabled(enabled: Boolean) {
        val current = binauralSynthesizerCommandSnapshot()
        binauralSynthesizer.setSettings(
            current.copy(enabled = enabled, amplitude = binauralAmplitude.coerceIn(0.0f, 0.15f))
        )
    }

    /** Create a private streaming session using the same measured KEMAR data and shared AudioTrack. */
    fun createCustomSong8DSession(uri: Uri, listener: MediaCodecStereoPcmDecoder.Listener): CustomSong8DSession {
        stopCustomSong8D()
        return CustomSong8DSession(appContext, uri, eightDHrtfDataset, listener).also {
            it.setVolume(eightDVolume)
            customSong8DSession = it
        }
    }

    fun currentCustomSong8DSession(): CustomSong8DSession? = customSong8DSession

    fun playCustomSong8D(): Boolean {
        val session = customSong8DSession ?: return false
        val accepted = if (session.isComplete) {
            session.replayFromStart()
            true
        } else session.play()
        if (accepted && !running) start()
        return accepted
    }

    fun pauseCustomSong8D() { customSong8DSession?.pause() }

    fun seekCustomSong8D(positionMs: Long): Long {
        val session = customSong8DSession ?: return -1L
        if (!running) start()
        return session.seekTo(positionMs)
    }

    fun stopCustomSong8D() {
        val previous = customSong8DSession
        customSong8DSession = null
        previous?.close()
    }

    /** Enable the built-in 8D salsa experience without changing binaural presets. */
    fun setEightDEnabled(enabled: Boolean) {
        eightDEnabled = enabled
        eightDExperience.setEnabled(enabled, eightDVolume)
    }

    /** Independent 8D output level; does not change the binaural-beat volume. */
    @Volatile private var eightDVolume = EightDExperienceDsp.DEFAULT_VOLUME.toFloat()
    fun setEightDVolume(volume: Float) {
        eightDVolume = volume.coerceIn(0f, EightDExperienceDsp.MAX_VOLUME.toFloat())
        eightDExperience.setEnabled(eightDEnabled, eightDVolume)
        customSong8DSession?.setVolume(eightDVolume)
    }
    @Volatile private var eightDEnabled = false

    /** Set binaural beat to a preset. Safe to call from UI thread. */
    fun setBinauralPreset(preset: BinauralBeatPresets.Preset) {
        val current = binauralSynthesizerCommandSnapshot()
        binauralSynthesizer.setSettings(
            BinauralBeatSynthesizer.Settings(
                enabled = current.enabled,
                carrierHz = preset.carrierHz,
                beatHz = preset.beatHz,
                amplitude = binauralAmplitude.coerceIn(0.0f, 0.15f),
                fadeSeconds = current.fadeSeconds,
                transitionSeconds = current.transitionSeconds
            )
        )
    }

    /** Set binaural volume (amplitude). Safe to call from UI thread. */
    fun setBinauralVolume(volume: Float) {
        binauralAmplitude = volume.coerceIn(0.0f, 0.15f)
        val current = binauralSynthesizerCommandSnapshot()
        binauralSynthesizer.setSettings(
            current.copy(amplitude = binauralAmplitude)
        )
    }

    /** Set custom binaural frequencies. Safe to call from UI thread. */
    fun setBinauralCustom(carrierHz: Double, beatHz: Double) {
        val current = binauralSynthesizerCommandSnapshot()
        binauralSynthesizer.setSettings(
            BinauralBeatSynthesizer.Settings(
                enabled = current.enabled,
                carrierHz = carrierHz.coerceIn(0.001, Double.MAX_VALUE),
                beatHz = beatHz.coerceIn(0.1, 30.0),
                amplitude = binauralAmplitude.coerceIn(0.0f, 0.15f),
                fadeSeconds = current.fadeSeconds,
                transitionSeconds = current.transitionSeconds
            )
        )
    }

    /** Returns the latest binaural settings from the synthesizer. Accurate across service lifecycle changes. */
    fun getBinauralSettings(): BinauralBeatSynthesizer.Settings = binauralSynthesizer.currentSettings()

    /** Diagnostic left-only/right-only 440 Hz channel test. 0 disables the test. */
    fun setBinauralChannelTest(channel: Int) {
        binauralSynthesizer.setChannelTest(channel)
    }

    private fun binauralSynthesizerCommandSnapshot(): BinauralBeatSynthesizer.Settings = binauralSynthesizer.currentSettings()

    /** SleepAudioParticipant: true if engine is currently producing sound. */
    override fun isActive(): Boolean = running && track != null

    /**
     * Binaural output is enabled only on a routed stereo headphone endpoint.
     * AudioTrack's routedDevice is queried while the track is playing; the route
     * callback re-evaluates this whenever Android changes the output device.
     */
    private fun detectMonoOutput() {
        val monoSetting = runCatching {
            Settings.System.getInt(appContext.contentResolver, "master_mono", 0) == 1
        }.getOrDefault(false)

        val routed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { track?.routedDevice }.getOrNull()
        } else null

        val routedType = routed?.type ?: -1
        val headphoneType = routedType in setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_BLE_HEADSET
        )
        val channelCounts = routed?.channelCounts
        val supportsStereo = channelCounts != null &&
            (channelCounts.isEmpty() || channelCounts.any { it >= 2 })

        monoOutput = monoSetting || !headphoneType || !supportsStereo
        binauralRouteGain = if (monoOutput) 0f else 1f
        if (monoOutput) customSong8DSession?.takeIf { it.isPlaying }?.pause()
        val routeSignature = "${!monoOutput}:${routed?.type}:${channelCounts?.contentToString()}:$monoSetting"
        if (routeSignature != lastBinauralRouteSignature) {
            lastBinauralRouteSignature = routeSignature
            Log.i("StillwaterAudio", "BINAURAL_ROUTE available=${!monoOutput} type=${routed?.type} channels=${channelCounts?.contentToString()} masterMono=$monoSetting")
        }
    }

    /** True when binaural beats can preserve left/right separation on the current output route. */
    fun isBinauralAvailable(): Boolean = !monoOutput

    /** Refresh the current headphone/stereo route policy. Call from the UI thread. */
    fun refreshMonoOutput() {
        detectMonoOutput()
    }
}
