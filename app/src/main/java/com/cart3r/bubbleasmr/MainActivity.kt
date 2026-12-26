package com.cart3r.bubbleasmr

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import com.cart3r.bubbleasmr.LuminousRealmControlPanel
import com.cart3r.bubbleasmr.audio.SleepAudioParticipant
import com.cart3r.bubbleasmr.audio.SleepTimerController
import com.cart3r.bubbleasmr.audio.StillwaterAudioSession
import com.cart3r.bubbleasmr.audio.StillwaterPlaybackService
import com.cart3r.bubbleasmr.audio.BinauralBeatPresets
import com.cart3r.bubbleasmr.audio.CustomSong8DSession
import com.cart3r.bubbleasmr.audio.MediaCodecStereoPcmDecoder
import com.cart3r.bubbleasmr.ui.BinauralBeatPanel
import com.cart3r.bubbleasmr.ui.CustomSong8DPanel
import com.cart3r.bubbleasmr.ui.CustomSong8DPanelState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import kotlin.math.sin
import kotlinx.coroutines.delay

private tailrec fun android.content.Context.findMainActivity(): MainActivity? = when (this) {
    is MainActivity -> this
    is android.content.ContextWrapper -> baseContext.findMainActivity()
    else -> null
}

private val Night = Color(0xFF091522)
private val Deep = Color(0xFF102638)
private val Pearl = Color(0xFFF4E8D2)
private val Mist = Color(0xFFB9D0D4)
private val Gold = Color(0xFFD9BD83)
private val Teal = Color(0xFF78B9B7)
private val Lavender = Color(0xFFAAA4D2)

/** A restrained pool of light centered on the top edge, shared by every tappable control. */
private fun Modifier.topCenterIllumination(tint: Color, enabled: Boolean = true): Modifier =
    drawBehind {
        if (enabled) {
            val glowRadius = size.width * 0.34f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(tint.copy(alpha = 0.27f), tint.copy(alpha = 0.10f), Color.Transparent),
                    center = Offset(size.width * 0.5f, 0f),
                    radius = glowRadius
                ),
                radius = glowRadius,
                center = Offset(size.width * 0.5f, 0f)
            )
        }
    }

class MainActivity : ComponentActivity() {
    private lateinit var audio: AsmrAudioEngine
    private val prefs by lazy { getSharedPreferences("stillwater_preferences", MODE_PRIVATE) }
    private var activeFractalDriftView: FractalDriftView? = null
    private var sleepService: StillwaterPlaybackService? = null
    private var sleepServiceState by mutableStateOf<StillwaterPlaybackService?>(null)
    private var serviceBound = false
    private val serviceConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, binder: android.os.IBinder) {
            val serviceBinder = binder as StillwaterPlaybackService.LocalBinder
            val svc = serviceBinder.getService()
            sleepService = svc
            sleepServiceState = svc
            serviceBound = true
            // Register only Sound Settings audio submixes. The engine applies this
            // envelope to healing, binaural, and OGG atmosphere outputs, never drift audio.
            svc.sleepTimerGroup.register("healing-frequencies", audio)
            svc.sleepTimerGroup.register("binaural-beats", audio)
            svc.sleepTimerGroup.register("sound-settings-atmosphere:all", audio)
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
            // The playback service owns these registrations. Do not let a stale
            // Activity connection remove a participant now used by a newer Activity.
            sleepService = null
            sleepServiceState = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemUi()
        migrateLegacyAmbiencePreferences()
        migrateRetiredAtmospherePreferences()
        migrateLegacyHealingPreferences()
        migrateRestored432Preference()
        // Reuse the service-owned engine when the Activity is recreated during
        // active playback. This preserves the live AudioTrack/render thread instead
        // of creating a second engine and orphaning the first one.
        audio = (StillwaterPlaybackService.instance?.sleepTimerGroup
            ?.getParticipant("healing-frequencies") as? AsmrAudioEngine)
            ?: AsmrAudioEngine(this)
        // Bind to sleep service (ASMR engine self-registers via StillwaterPlaybackService.instance)
        bindService(
            Intent(this, StillwaterPlaybackService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
        audio.ambientVolume = prefs.getFloat("ambient", 0.58f)
        audio.hissVolume = prefs.getFloat("air", 0.20f)
        audio.popVolume = prefs.getFloat("pop", 0.62f)
        audio.enabledSoundMask = prefs.getInt("sound_mask", 0) and 0x3FFF0
        prefs.edit().putInt("sound_mask", audio.enabledSoundMask).apply()
        audio.start()
        setContent { StillwaterApp(audio, prefs, ::requestExternalMusicCapture, ::stopExternalMusicCapture, ::requestInternalAudioAnalysisPermission, sleepServiceState) }
    }

    /** Preserve legacy atmosphere preferences before the retired-pad cleanup. */
    private fun migrateLegacyAmbiencePreferences() {
        if (prefs.getBoolean("ambience_preferences_migrated_v1233", false)) return
        val edit = prefs.edit()
        if (!prefs.contains("atmosphere_enabled_5") && prefs.contains("ogg_enabled_1")) {
            edit.putBoolean("atmosphere_enabled_5", prefs.getBoolean("ogg_enabled_1", false))
        }
        if (!prefs.contains("atmosphere_enabled_6") && prefs.contains("ogg_enabled_3")) {
            edit.putBoolean("atmosphere_enabled_6", prefs.getBoolean("ogg_enabled_3", false))
        }
        if (!prefs.contains("atmosphere_volume_5") && prefs.contains("ogg_volume_1")) {
            edit.putFloat("atmosphere_volume_5", prefs.getFloat("ogg_volume_1", 0.72f))
        }
        if (!prefs.contains("atmosphere_volume_6") && prefs.contains("ogg_volume_3")) {
            edit.putFloat("atmosphere_volume_6", prefs.getFloat("ogg_volume_3", 0.72f))
        }
        edit.putBoolean("ambience_preferences_migrated_v1233", true).apply()
    }

    /** Move the retained Air Pass pad into the compact five-loop layout and retire old slots. */
    private fun migrateRetiredAtmospherePreferences() {
        if (prefs.getBoolean("atmosphere_slots_compacted_v12476", false)) return
        val edit = prefs.edit()
        // Slot 6 was Air Pass in the seven-pad layout; slots 4 and 5 were retired.
        edit.putBoolean("atmosphere_enabled_4", prefs.getBoolean("atmosphere_enabled_6", false))
        edit.putFloat("atmosphere_volume_4", prefs.getFloat("atmosphere_volume_6", 0.72f))
        edit.remove("atmosphere_enabled_5")
        edit.remove("atmosphere_volume_5")
        edit.remove("atmosphere_enabled_6")
        edit.remove("atmosphere_volume_6")
        edit.putBoolean("atmosphere_slots_compacted_v12476", true)
        edit.apply()
    }

    /** One-time migration of legacy healing-frequency settings (4-channel index model)
     *  to per-frequency preference keys. Old index 0 -> 174 Hz, index 1 -> 285 Hz,
     *  index 3 -> 528 Hz. Old index 2 (432 Hz) is NOT migrated. Existing new-style
     *  preferences are never overwritten. */
    private fun migrateLegacyHealingPreferences() {
        if (prefs.getBoolean("healing_frequencies_migrated_v12419", false)) return
        val soundMask = prefs.getInt("sound_mask", 0)
        val edit = prefs.edit()

        // Old index 0 -> 174 Hz
        if (!prefs.contains("healing_frequency_volume_174") && prefs.contains("healing_volume_0")) {
            edit.putFloat("healing_frequency_volume_174", prefs.getFloat("healing_volume_0", 0.72f))
        }
        if (!prefs.contains("healing_frequency_enabled_174")) {
            edit.putBoolean("healing_frequency_enabled_174", (soundMask and (1 shl 0)) != 0)
        }

        // Old index 1 -> 285 Hz
        if (!prefs.contains("healing_frequency_volume_285") && prefs.contains("healing_volume_1")) {
            edit.putFloat("healing_frequency_volume_285", prefs.getFloat("healing_volume_1", 0.72f))
        }
        if (!prefs.contains("healing_frequency_enabled_285")) {
            edit.putBoolean("healing_frequency_enabled_285", (soundMask and (1 shl 1)) != 0)
        }

        // Old index 2 -> 432 Hz: NOT migrated (removed from collection)

        // Old index 3 -> 528 Hz
        if (!prefs.contains("healing_frequency_volume_528") && prefs.contains("healing_volume_3")) {
            edit.putFloat("healing_frequency_volume_528", prefs.getFloat("healing_volume_3", 0.72f))
        }
        if (!prefs.contains("healing_frequency_enabled_528")) {
            edit.putBoolean("healing_frequency_enabled_528", (soundMask and (1 shl 3)) != 0)
        }

        edit.putBoolean("healing_frequencies_migrated_v12419", true).apply()
    }

    /** Restore the retired 432 Hz channel without disturbing any of the 13 current channels.
     *  It is appended as index 13 so existing saved index-to-frequency mappings remain stable. */
    private fun migrateRestored432Preference() {
        if (prefs.contains("healing_frequency_volume_432") || prefs.contains("healing_frequency_enabled_432")) return
        val edit = prefs.edit()
        if (prefs.contains("healing_volume_2")) {
            edit.putFloat("healing_frequency_volume_432", prefs.getFloat("healing_volume_2", 0.72f))
            edit.putBoolean("healing_frequency_enabled_432", (prefs.getInt("sound_mask", 0) and (1 shl 2)) != 0)
        } else {
            edit.putFloat("healing_frequency_volume_432", 0.72f)
            edit.putBoolean("healing_frequency_enabled_432", false)
        }
        edit.apply()
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchExternalPlaybackConsent()
        } else {
            FractalAudioBus.setExternalInputEnabled(false)
            Toast.makeText(this, "Allow audio permission to react to music from other apps.", Toast.LENGTH_LONG).show()
        }
    }
    // Internal MediaPlayer Visualizer also requires RECORD_AUDIO, but must not
    // launch the separate MediaProjection consent used only for other apps.
    private val internalAudioAnalysisPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Allow audio permission for Luminous Realms to react to Stillwater ambience.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val playbackCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val started = FractalExternalMusicCapture.start(this, result.resultCode, data)
            if (!started) {
                FractalAudioBus.setExternalInputEnabled(false)
                Toast.makeText(this, "External music capture could not start.", Toast.LENGTH_LONG).show()
            }
        } else {
            // Consent cancellation must not leave the output-mix fallback enabled.
            FractalAudioBus.setExternalInputEnabled(false)
        }
    }

    private fun requestExternalMusicCapture() {
        FractalAudioBus.setExternalInputEnabled(true)
        if (Build.VERSION.SDK_INT < 29) {
            FractalAudioBus.setExternalInputEnabled(false)
            Toast.makeText(this, "External app music capture requires Android 10 or newer.", Toast.LENGTH_LONG).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchExternalPlaybackConsent()
        }
    }

    private fun requestInternalAudioAnalysisPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            internalAudioAnalysisPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    private fun launchExternalPlaybackConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        playbackCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun stopExternalMusicCapture() {
        // External Audio OFF gates both playback-capture PCM and the legacy
        // output-mix fallback, without touching Stillwater's own MediaPlayer bus.
        FractalAudioBus.setExternalInputEnabled(false)
        FractalExternalMusicCapture.stop(this)
    }

    internal fun registerFractalDriftView(view: FractalDriftView) {
        activeFractalDriftView = view
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            view.onHostResume()
        } else {
            view.onHostPause()
        }
    }

    internal fun unregisterFractalDriftView(view: FractalDriftView) {
        if (activeFractalDriftView === view) activeFractalDriftView = null
    }

    override fun onResume() {
        super.onResume()
        activeFractalDriftView?.onHostResume()
    }

    override fun onPause() {
        activeFractalDriftView?.onHostPause()
        // Do NOT stop the external playback-capture foreground service here.
        // The user must be able to switch to Spotify/another player while capture continues.
        super.onPause()
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemUi() }
    override fun onDestroy() {
        stopExternalMusicCapture()
        // Keep the engine registered with the service while playback is active;
        // the next Activity instance will retrieve and reuse this same engine.
        // When playback is inactive, remove this exact participant from all IDs.
        val svc = sleepService ?: StillwaterPlaybackService.instance
        if (svc == null) {
            audio.close()
        } else if (!svc.isPlaying()) {
            // Remove all IDs atomically; if this engine was never registered,
            // Activity still owns it and must close it directly.
            if (!svc.sleepTimerGroup.unregisterParticipant(audio)) audio.close()
        }
        // Unbind from sleep service
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onDestroy()
    }
}

@Composable
private fun StillwaterApp(audio: AsmrAudioEngine, prefs: android.content.SharedPreferences, onRequestExternalMusic: () -> Unit, onStopExternalMusic: () -> Unit, onRequestInternalAudioAnalysisPermission: () -> Unit, sleepService: StillwaterPlaybackService?) {
    var playing by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var hapticTestStatus by remember { mutableStateOf("Run a motor test to separate real vibration from speaker bass.") }
    val context = LocalContext.current
    var enabledSoundMask by remember { mutableStateOf(audio.enabledSoundMask) }
    var ambientVolume by remember { mutableStateOf(audio.ambientVolume) }
    var airVolume by remember { mutableStateOf(audio.hissVolume) }
    var popVolume by remember { mutableStateOf(audio.popVolume) }
    var bubbleSize by remember {
        mutableStateOf(BubbleSize.values().getOrElse(prefs.getInt("bubble_size", 0)) { BubbleSize.PEARL })
    }
    var bubbleColorMode by remember {
        mutableStateOf(
            prefs.getInt("bubble_color_mode", -1).let { saved ->
                if (saved >= 0) BubbleColorMode.values().getOrElse(saved) { BubbleColorMode.OPAL }
                else if (prefs.getBoolean("rainbow_bubbles", false)) BubbleColorMode.RAINBOW_DRIFT else BubbleColorMode.OPAL
            }
        )
    }
    var waterUndercurrent by remember { mutableStateOf(prefs.getBoolean("water_undercurrent", false)) }
    var selectedDrift by remember {
        mutableStateOf((prefs.getString("selected_drift", "bubble") ?: "bubble").let { saved ->
            if (saved == "crystal") "metal" else saved
        })
    }
    // The selected mode remains the launch target; this nullable value controls
    // whether its settings accordion is currently expanded beneath the selectors.
    var expandedDrift by remember { mutableStateOf<String?>(null) }
    var expandedSoundSection by remember { mutableStateOf<String?>(null) }
    var sandView by remember { mutableStateOf<SandDriftView?>(null) }
    var fractalDriftView by remember { mutableStateOf<FractalDriftView?>(null) }
    var sandSiftVolume by remember { mutableStateOf(prefs.getFloat("sand_sift_volume", 0.72f)) }
    var shorelineEnabled by remember { mutableStateOf(prefs.getBoolean("sand_shoreline_enabled", false)) }
    // Bioluminescent Night is retired from the Sand Drift controls. Force the
    // persisted flag off so an older selection cannot silently reactivate it.
    var bioluminescentNightEnabled by remember { mutableStateOf(false) }
    var sandWaveVolume by remember {
        mutableStateOf(
            prefs.getFloat("sand_wave_volume", 0.36f)
        )
    }
    // Sensitivity and palette selections for Luminous Realms fractal drift.
    // Continuous gain: 0.12x..6.00x; 1.0f preserves the original response.
    var audioSensitivity by remember { mutableStateOf(prefs.getFloat("luminous_audio_sensitivity", 1.0f)) }
    var luminousDesignInterval by remember { mutableStateOf(prefs.getFloat("luminous_design_interval_seconds", 25f).coerceIn(8f, 30f)) }
    var mood by remember { mutableStateOf(prefs.getInt("luminous_mood", 0).coerceIn(0, 6)) }
    var neonDimensionsEnabled by remember { mutableStateOf(false) }
    var reactToOtherApps by remember { mutableStateOf(false) }

    // Keep the original 13 indices unchanged; restored 432 Hz is the independent 14th pad.
    val healingFreqs = listOf(174, 285, 396, 417, 528, 639, 741, 852, 963, 1074, 1152, 1174, 2172, 432)
    val healingVolumes = remember { mutableStateListOf(*(healingFreqs.indices.map { i -> prefs.getFloat("healing_frequency_volume_${healingFreqs[i]}", 0.72f) }.toTypedArray()) )}
    var healingEnabledMask by remember {
        var mask = 0
        for (i in healingFreqs.indices) {
            if (prefs.getBoolean("healing_frequency_enabled_${healingFreqs[i]}", false)) {
                mask = mask or (1 shl i)
            }
        }
        mutableStateOf(mask and 0x3FFF)
    }
    val oggVolumes = remember { mutableStateListOf(*(0..4).map { prefs.getFloat("atmosphere_volume_$it", 0.72f) }.toTypedArray()) }
    val oggEnabled = remember { mutableStateListOf(*(0..4).map { prefs.getBoolean("atmosphere_enabled_$it", false) }.toTypedArray()) }
    var underwaterEnabled by remember { mutableStateOf(prefs.getBoolean("underwater_enabled", false)) }
    var underwaterVolume by remember { mutableStateOf(prefs.getFloat("underwater_volume", 0.72f).coerceIn(0f, 1f)) }

    // Binaural Beats — Sound Settings only; persisted per handoff
    var binauralEnabled by remember { mutableStateOf(prefs.getBoolean("binaural_enabled", false)) }
    var binauralPresetId by remember { mutableStateOf(prefs.getString("binaural_preset_id", "theta_6") ?: "theta_6") }
    var binauralCustomMode by remember { mutableStateOf(prefs.getBoolean("binaural_custom_mode", false)) }
    var binauralCarrierHz by remember { mutableStateOf(prefs.getFloat("binaural_carrier_hz", 400f)) }
    var binauralBeatHz by remember { mutableStateOf(prefs.getFloat("binaural_beat_hz", 6f)) }
    var binauralVolume by remember { mutableStateOf(prefs.getFloat("binaural_volume", 0.06f)) }
    // 8D Experience is a separate Sound Settings source, independent of binaural presets.
    var eightDEnabled by remember { mutableStateOf(prefs.getBoolean("eight_d_enabled", false)) }
    var eightDVolume by remember { mutableStateOf(prefs.getFloat("eight_d_volume", 0.045f).coerceIn(0f, 0.10f)) }
    var stereoAvailable by remember { mutableStateOf(audio.isBinauralAvailable()) }
    var customSongSession by remember { mutableStateOf<CustomSong8DSession?>(null) }
    var customSongName by remember { mutableStateOf<String?>(null) }
    var customSongDurationMs by remember { mutableStateOf(0L) }
    var customSongPositionMs by remember { mutableStateOf(0L) }
    var customSongPreparing by remember { mutableStateOf(false) }
    var customSongPrepared by remember { mutableStateOf(false) }
    var customSongPlaying by remember { mutableStateOf(false) }
    var customSongComplete by remember { mutableStateOf(false) }
    var customSongError by remember { mutableStateOf<String?>(null) }
    val coloredNoiseNames = listOf("Brown Noise", "Pink Noise", "White Noise")
    val coloredNoiseSubtitles = listOf("Deep, exhaust-fan-like rumble", "Soft, balanced broadband wash", "Even, airy broadband hiss")
    val coloredNoiseVolumes = remember { mutableStateListOf(*(0..2).map { prefs.getFloat("luminous_noise_volume_$it", 0.42f) }.toTypedArray()) }
    val coloredNoiseEnabled = remember { mutableStateListOf(*(0..2).map { prefs.getBoolean("luminous_noise_enabled_$it", false) }.toTypedArray()) }
    // Sleep Timer state (published from the service)
    var sleepTimerRunning by remember { mutableStateOf(false) }
    var sleepTimerPaused by remember { mutableStateOf(false) }
    var sleepTimerFinished by remember { mutableStateOf(false) }
    var sleepTimerRemaining by remember { mutableStateOf<Long?>(null) }
    var sleepTimerDuration by remember { mutableStateOf(0) }
    var sleepTimerFade by remember { mutableStateOf(0) }
    // Keep the user's next timer choices when they collapse/reopen the section.
    var timerDuration by remember { mutableIntStateOf(prefs.getInt("sleep_timer_duration_choice", 60).coerceIn(15, 120)) }
    var timerFade by remember { mutableIntStateOf(prefs.getInt("sleep_timer_fade_choice", 60).let { if (it in listOf(30, 60, 300)) it else 60 }) }
    // Promote the audio owner to a media-playback foreground service while a drift
    // or any Sound Settings source is active, so screen-off playback is not throttled.
    LaunchedEffect(
        sleepService, playing, binauralEnabled, eightDEnabled, customSongPlaying, customSongPreparing, stereoAvailable, healingEnabledMask, sleepTimerFinished,
        oggEnabled.toList(), coloredNoiseEnabled.toList(), underwaterEnabled
    ) {
        sleepService?.setPlaybackActive(
            playing || (!sleepTimerFinished &&
                ((binauralEnabled && stereoAvailable) || (eightDEnabled && stereoAvailable) ||
                    ((customSongPlaying || customSongPreparing) && stereoAvailable) || healingEnabledMask != 0 ||
                    oggEnabled.any { it } || coloredNoiseEnabled.any { it } || underwaterEnabled))
        )
    }
    LaunchedEffect(Unit) {
        prefs.edit().putBoolean("sand_bioluminescent_night", false).apply()
        prefs.edit().putString("selected_drift", selectedDrift).apply()
        bioluminescentNightEnabled = false
        healingVolumes.forEachIndexed { index, level -> audio.setHealingVolume(index, level) }
        for (index in healingFreqs.indices) {
            val enabled = (healingEnabledMask and (1 shl index)) != 0
            audio.setHealingEnabled(index, enabled)
            prefs.edit().putBoolean("healing_frequency_enabled_${healingFreqs[index]}", enabled).apply()
        }
        healingVolumes.forEachIndexed { index, level ->
            prefs.edit().putFloat("healing_frequency_volume_${healingFreqs[index]}", level).apply()
        }
        oggVolumes.forEachIndexed { index, level -> audio.setOggVolume(index, level) }
        oggEnabled.forEachIndexed { index, enabled -> audio.setOggEnabled(index, enabled) }
        audio.setUnderwaterVolume(underwaterVolume)
        audio.setUnderwaterEnabled(underwaterEnabled)
        coloredNoiseVolumes.forEachIndexed { index, level -> audio.setColoredNoiseVolume(index, level) }
        coloredNoiseEnabled.forEachIndexed { index, enabled -> audio.setColoredNoiseEnabled(index, enabled) }
        // Restore the full binaural state into the DSP before any UI interaction.
        if (binauralCustomMode) {
            audio.setBinauralCustom(binauralCarrierHz.toDouble(), binauralBeatHz.toDouble())
        } else {
            val savedPreset = BinauralBeatPresets.all.firstOrNull { it.id == binauralPresetId }
                ?: BinauralBeatPresets.default
            audio.setBinauralPreset(savedPreset)
        }
        audio.setBinauralVolume(binauralVolume)
        audio.setBinauralEnabled(binauralEnabled)
        audio.setEightDVolume(eightDVolume)
        audio.setEightDEnabled(eightDEnabled && stereoAvailable)
        // Persist Luminous Realms sensitivity and palette.
        audioSensitivity = prefs.getFloat("luminous_audio_sensitivity", 1.0f)
        mood = prefs.getInt("luminous_mood", 0).coerceIn(0, 6)
    }
    LaunchedEffect(eightDEnabled, eightDVolume, stereoAvailable) {
        audio.setEightDVolume(eightDVolume)
        audio.setEightDEnabled(eightDEnabled && stereoAvailable)
    }
    LaunchedEffect(customSongSession) {
        while (customSongSession != null) {
            val session = customSongSession
            if (session != null) {
                customSongPositionMs = session.positionMs
                customSongPlaying = session.isPlaying
                customSongComplete = session.isComplete
                customSongPrepared = session.isPrepared
                if (session.isComplete && customSongDurationMs > 0L) {
                    customSongPositionMs = customSongDurationMs
                }
            }
            delay(100L)
        }
    }
    LaunchedEffect(expandedSoundSection) {
        if (expandedSoundSection != null) {
            audio.refreshMonoOutput()
            while (true) {
                audio.refreshMonoOutput()
                val available = audio.isBinauralAvailable()
                if (stereoAvailable != available) stereoAvailable = available
                delay(750L)
            }
        }
    }
    LaunchedEffect(sleepService) {
        val svc = sleepService
        if (svc == null) {
            sleepTimerRunning = false
            sleepTimerPaused = false
            sleepTimerFinished = false
            sleepTimerRemaining = null
            sleepTimerDuration = 0
            sleepTimerFade = 0
        } else {
            while (true) {
                sleepTimerRunning = svc.getTimerState() == SleepTimerController.State.RUNNING
                sleepTimerPaused = svc.isPaused()
                sleepTimerFinished = svc.getTimerState() == SleepTimerController.State.FINISHED
                sleepTimerRemaining = svc.remainingMillis()
                sleepTimerDuration = svc.selectedDurationMinutes()
                sleepTimerFade = svc.selectedFadeSeconds()
                delay(1000L)
            }
        }
    }
    BackHandler(enabled = playing || showSettings || expandedDrift != null || expandedSoundSection != null) {
        if (playing) playing = false
        else if (showSettings) showSettings = false
        else if (expandedDrift != null) expandedDrift = null
        else if (expandedSoundSection != null) expandedSoundSection = null
        else showSettings = false
    }
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Gold, secondary = Teal, background = Night, surface = Color(0xFF172B3B),
        onPrimary = Night, onBackground = Pearl, onSurface = Pearl
    )) {
        Box(Modifier.fillMaxSize().background(Night)) {
            if (playing && selectedDrift == "metal") {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context -> MetalSingingBowlView(context) }
                )
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.TopStart) {
                    GlassButton("‹  MENU") { audio.playUiClick(); playing = false }
                }
            } else if (playing && selectedDrift == "fractal") {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        val activity = context.findMainActivity()
                        FractalDriftView(context) { disposedView ->
                            activity?.unregisterFractalDriftView(disposedView)
                        }.also { view ->
                            activity?.registerFractalDriftView(view)
                            fractalDriftView = view
                        }
                    },
                    update = { view ->
                        view.setAudioReactive(true)
                        view.setAudioSensitivity(audioSensitivity)
                        view.setDesignIntervalSeconds(luminousDesignInterval)
                        // The view is created after the palette is selected on the menu.
                        // Always synchronize the current selection when AndroidView updates.
                        view.setMood(mood)
                        view.setNeonDimensionsEnabled(neonDimensionsEnabled)
                    },
                    onRelease = { view ->
                        view.dispose()
                        fractalDriftView = null
                    }
                )
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.TopStart) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlassButton("‹  MENU") {
                            audio.playUiClick()
                            playing = false
                        }
                    }
                }
            } else if (playing && selectedDrift == "sand") {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context -> SandDriftView(context).also { view ->
                        sandView = view
                        view.setSandSoundVolume(sandSiftVolume * ambientVolume.coerceIn(0f, 1f))
                        view.setShorelineEnabled(shorelineEnabled)
                        view.setBioluminescentNightEnabled(
                            bioluminescentNightEnabled
                        )
                        view.setWaveAmbienceVolume(
                            sandWaveVolume * ambientVolume.coerceIn(0f, 1f)
                        )
                    } },
                    update = { view ->
                        if (sandView !== view) sandView = view
                        view.setSandSoundVolume(sandSiftVolume * ambientVolume.coerceIn(0f, 1f))
                        view.setShorelineEnabled(shorelineEnabled)
                        view.setBioluminescentNightEnabled(
                            bioluminescentNightEnabled
                        )
                        view.setWaveAmbienceVolume(
                            sandWaveVolume * ambientVolume.coerceIn(0f, 1f)
                        )
                    }
                )
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.TopStart) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassButton("‹  MENU") { audio.playUiClick(); playing = false; sandView?.setSandSoundEnabled(false); sandView = null }
                            GlassButton("SMOOTH SAND") { audio.playUiClick(); sandView?.resetSurface() }

                        }
                    }
                }
            } else if (playing) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { BubbleFieldView(it, audio).apply {
                        setColorMode(bubbleColorMode); setBubbleSize(bubbleSize); setWaterUndercurrent(waterUndercurrent)
                    } },
                    update = { it.setAudioEngine(audio); it.setColorMode(bubbleColorMode); it.setBubbleSize(bubbleSize); it.setWaterUndercurrent(waterUndercurrent) }
                )
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.TopStart) {
                    GlassButton("‹  MENU") { audio.playUiClick(); playing = false }
                }
            } else {
                MenuBackdrop()
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Spacer(Modifier.height(12.dp))
                    Text("STILLWATER", color = Pearl, fontSize = 31.sp, fontWeight = FontWeight.Light, letterSpacing = 7.sp)
                    Text("S T I L L W A T E R   A S M R", color = Gold, fontSize = 12.sp, letterSpacing = 3.sp)
                    Text("A quieter place to drift away.", color = Mist, fontSize = 14.sp)
                    Spacer(Modifier.height(14.dp))
                    PlayOrb {
                        audio.playUiClick()
                        if (selectedDrift == "fractal" && (oggEnabled.any { it } || underwaterEnabled)) {
                            onRequestInternalAudioAnalysisPermission()
                        }
                        playing = true
                    }
                    Text("ENTER THE SELECTED DRIFT", color = Mist.copy(alpha = .78f), fontSize = 10.sp, letterSpacing = 2.sp)
                    Spacer(Modifier.height(6.dp))
                    GlassPanel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("DRIFT MODE", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text("SELECT AN EXPERIENCE", color = Teal, fontSize = 9.sp, letterSpacing = 1.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DriftModeChoice("BUBBLE DRIFT", expandedDrift == "bubble", Gold, Modifier.weight(1f)) {
                                audio.playUiClick()
                                selectedDrift = "bubble"
                                prefs.edit().putString("selected_drift", "bubble").apply()
                                expandedDrift = if (expandedDrift == "bubble") null else "bubble"
                            }
                            DriftModeChoice("SAND DRIFT", expandedDrift == "sand", Teal, Modifier.weight(1f)) {
                                audio.playUiClick()
                                selectedDrift = "sand"
                                prefs.edit().putString("selected_drift", "sand").apply()
                                expandedDrift = if (expandedDrift == "sand") null else "sand"
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DriftModeChoice("LUMINOUS REALMS", expandedDrift == "fractal", Lavender, Modifier.fillMaxWidth()) {
                                audio.playUiClick()
                                selectedDrift = "fractal"
                                prefs.edit().putString("selected_drift", "fractal").apply()
                                expandedDrift = if (expandedDrift == "fractal") null else "fractal"
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DriftModeChoice("METAL SINGING BOWLS", expandedDrift == "metal", Color(0xFFB7D9E3), Modifier.fillMaxWidth()) {
                                audio.playUiClick()
                                selectedDrift = "metal"
                                prefs.edit().putString("selected_drift", "metal").apply()
                                expandedDrift = if (expandedDrift == "metal") null else "metal"
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = true,
                        enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (expandedDrift == "bubble") {
                        val waterInteraction = remember { MutableInteractionSource() }
                        val waterPress = rememberPressFeedback(waterInteraction)
                        GlassPanel {
                            Text("BUBBLE SIZE", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Text("Choose the feel of your bubble garden", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                BubbleSizeChoice("Pearl", "Full, familiar bubbles", bubbleSize == BubbleSize.PEARL, false, Modifier.weight(1f)) {
                                    audio.playUiClick()
                                    bubbleSize = BubbleSize.PEARL
                                    prefs.edit().putInt("bubble_size", BubbleSize.PEARL.ordinal).apply()
                                }
                                BubbleSizeChoice("Petite", "Smaller, finer bubbles", bubbleSize == BubbleSize.PETITE, true, Modifier.weight(1f)) {
                                    audio.playUiClick()
                                    bubbleSize = BubbleSize.PETITE
                                    prefs.edit().putInt("bubble_size", BubbleSize.PETITE.ordinal).apply()
                                }
                                BubbleSizeChoice("Jumbo", "Large, spacious bubbles", bubbleSize == BubbleSize.BEACH_BALL, false, Modifier.weight(1f), jumbo = true) {
                                    audio.playUiClick()
                                    bubbleSize = BubbleSize.BEACH_BALL
                                    prefs.edit().putInt("bubble_size", BubbleSize.BEACH_BALL.ordinal).apply()
                                }
                            }
                        }
                        GlassPanel {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 42.dp)
                                    .graphicsLayer { scaleX = waterPress.scale; scaleY = waterPress.scale }
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(if (waterUndercurrent) Teal.copy(alpha = .13f) else Color(0x16000000))
                                    .border(1.dp, if (waterUndercurrent) Teal.copy(alpha = .62f) else Color(0x22FFFFFF), RoundedCornerShape(13.dp))
                                    .topCenterIllumination(Teal, enabled = waterUndercurrent || waterPress.pressed)
                                    .clickable(interactionSource = waterInteraction, indication = null) {
                                        audio.playUiClick()
                                        waterUndercurrent = !waterUndercurrent
                                        prefs.edit().putBoolean("water_undercurrent", waterUndercurrent).apply()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("WATER UNDERCURRENT", color = Pearl, fontSize = 11.sp, letterSpacing = 1.1.sp, fontWeight = FontWeight.SemiBold)
                                    Text(if (waterUndercurrent) "Broad, gentle movement is on" else "Still surface · tap to enable", color = Mist.copy(alpha = .76f), fontSize = 10.sp)
                                }
                                Box(Modifier.size(34.dp).clip(CircleShape)
                                    .background(if (waterUndercurrent) Teal.copy(alpha = .25f) else Color(0x22000000))
                                    .border(1.dp, if (waterUndercurrent) Teal else Mist.copy(alpha = .35f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(12.dp).clip(CircleShape)
                                        .background(if (waterUndercurrent) Teal else Mist.copy(alpha = .35f)))
                                }
                            }
                        }
                        GlassPanel {
                            Text("BUBBLE COLORS", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            ColorModeChoice("Opal Drift", "Soft champagne-to-plum glass layers", bubbleColorMode == BubbleColorMode.OPAL, Lavender) {
                                audio.playUiClick()
                                bubbleColorMode = BubbleColorMode.OPAL
                                prefs.edit().putInt("bubble_color_mode", BubbleColorMode.OPAL.ordinal).putBoolean("rainbow_bubbles", false).apply()
                            }
                            ColorModeChoice("Rainbow Drift", "A flowing spectrum that advances with every pop", bubbleColorMode == BubbleColorMode.RAINBOW_DRIFT, Teal) {
                                audio.playUiClick()
                                bubbleColorMode = BubbleColorMode.RAINBOW_DRIFT
                                prefs.edit().putInt("bubble_color_mode", BubbleColorMode.RAINBOW_DRIFT.ordinal).putBoolean("rainbow_bubbles", true).apply()
                            }
                            ColorModeChoice("Dark Touch Glow", "A near-black field; touched bubbles awaken in color", bubbleColorMode == BubbleColorMode.DARK_TOUCH_GLOW, Color(0xFF8F9DFF)) {
                                audio.playUiClick()
                                bubbleColorMode = BubbleColorMode.DARK_TOUCH_GLOW
                                prefs.edit().putInt("bubble_color_mode", BubbleColorMode.DARK_TOUCH_GLOW.ordinal).apply()
                            }
                            ColorModeChoice("Neon Drift", "Vivid luminous rainbow bubbles on midnight blue", bubbleColorMode == BubbleColorMode.NEON, Color(0xFFFF5FC8)) {
                                audio.playUiClick()
                                bubbleColorMode = BubbleColorMode.NEON
                                prefs.edit().putInt("bubble_color_mode", BubbleColorMode.NEON.ordinal).apply()
                            }
                        }
                        GlassPanel {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("BUBBLE SOUND CONTROLS", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.weight(1f))
                                Text("LIVE MIX", color = Teal, fontSize = 9.sp, letterSpacing = 1.sp)
                            }
                            VolumeControl("Sound mix", ambientVolume, onPreview = audio::previewSlider) {
                                ambientVolume = it; audio.ambientVolume = it
                                sandView?.setSandSoundVolume(sandSiftVolume * it.coerceIn(0f, 1f))
                                prefs.edit().putFloat("ambient", it).apply()
                            }
                            VolumeControl("Gentle air release", airVolume, onPreview = audio::previewSlider) {
                                airVolume = it; audio.hissVolume = it; prefs.edit().putFloat("air", it).apply()
                            }
                            VolumeControl("Bubble pop", popVolume, onPreview = audio::previewSlider) {
                                popVolume = it; audio.popVolume = it; prefs.edit().putFloat("pop", it).apply()
                            }
                        }
                    } else if (expandedDrift == "sand") {
                        GlassPanel {
                            GlassPanel {
                                Text(
                                    "SAND EXPERIENCE",
                                    color = Gold,
                                    fontSize = 11.sp,
                                    letterSpacing = 2.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "Keep the original dry beach, or bring in a gentle shoreline",
                                    color = Mist.copy(alpha = .82f),
                                    fontSize = 11.sp
                                )
                                PolishedSelectionRow(
                                    title = "Dry Sand",
                                    subtitle = "The original untouched beach experience",
                                    selected = !shorelineEnabled,
                                    tint = Teal
                                ) {
                                    audio.playUiClick()
                                    shorelineEnabled = false
                                    bioluminescentNightEnabled = false
                                    prefs.edit()
                                        .putBoolean("sand_shoreline_enabled", false)
                                        .putBoolean("sand_bioluminescent_night", false)
                                        .apply()
                                    sandView?.setShorelineEnabled(false)
                                    sandView?.setBioluminescentNightEnabled(false)
                                }
                                PolishedSelectionRow(
                                    title = "Gentle Shoreline",
                                    subtitle = "Irregular waves, wet sand and soft foam",
                                    selected = shorelineEnabled,
                                    tint = Teal
                                ) {
                                    audio.playUiClick()
                                    shorelineEnabled = true
                                    bioluminescentNightEnabled = false
                                    prefs.edit()
                                        .putBoolean("sand_shoreline_enabled", true)
                                        .putBoolean("sand_bioluminescent_night", false)
                                        .apply()
                                    sandView?.setShorelineEnabled(true)
                                    sandView?.setBioluminescentNightEnabled(false)
                                }

                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("SAND SOUND CONTROLS", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.weight(1f))
                                Text("LIVE MIX", color = Teal, fontSize = 9.sp, letterSpacing = 1.sp)
                            }
                            VolumeControl("Sound mix", ambientVolume, onPreview = audio::previewSlider) {
                                ambientVolume = it; audio.ambientVolume = it
                                sandView?.setSandSoundVolume(sandSiftVolume * it.coerceIn(0f, 1f))
                                sandView?.setWaveAmbienceVolume(
                                    sandWaveVolume * it.coerceIn(0f, 1f)
                                )
                                prefs.edit().putFloat("ambient", it).apply()
                            }
                            VolumeControl("Sand sift sound", sandSiftVolume, onPreview = audio::previewSlider) {
                                sandSiftVolume = it
                                sandView?.setSandSoundVolume(sandSiftVolume * ambientVolume.coerceIn(0f, 1f))
                                prefs.edit().putFloat("sand_sift_volume", it).apply()
                            }
                            VolumeControl(
                                "Ocean waves sound",
                                sandWaveVolume,
                                onPreview = audio::previewSlider
                            ) {
                                sandWaveVolume = it

                                sandView?.setWaveAmbienceVolume(
                                    it * ambientVolume.coerceIn(0f, 1f)
                                )

                                prefs.edit()
                                    .putFloat("sand_wave_volume", it)
                                    .apply()
                            }
                        }
                    }
                    if (expandedDrift == "fractal") {
                        GlassPanel {
                            Text("LUMINOUS REALMS", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Text("A living mathematical dreamscape shaped by touch and sound.", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                            LuminousRealmControlPanel(
                                audioSensitivity = audioSensitivity,
                                onAudioSensitivityChange = { audioSensitivity = it; fractalDriftView?.setAudioSensitivity(it) },
                                designIntervalSeconds = luminousDesignInterval,
                                onDesignIntervalChange = { value ->
                                    luminousDesignInterval = value.coerceIn(8f, 30f)
                                    prefs.edit().putFloat("luminous_design_interval_seconds", luminousDesignInterval).apply()
                                    fractalDriftView?.setDesignIntervalSeconds(luminousDesignInterval)
                                },
                                colorScheme = mood,
                                onColorSchemeChange = {
                                    mood = it.coerceIn(0, 6)
                                    prefs.edit().putInt("luminous_mood", mood).apply()
                                    fractalDriftView?.setMood(mood)
                                },
                                reactToOtherApps = reactToOtherApps,
                                onReactToOtherAppsChange = { newValue ->
                                    reactToOtherApps = newValue
                                    if (newValue) onRequestExternalMusic() else onStopExternalMusic()
                                },
                                onStopExternalMusic = { onStopExternalMusic() },
                                neonDimensionsEnabled = neonDimensionsEnabled,
                                onNeonDimensionsChange = { enabled ->
                                    neonDimensionsEnabled = enabled
                                    fractalDriftView?.setNeonDimensionsEnabled(enabled)
                                },
                                onUiClick = { audio.playUiClick() },
                                onSensitivityPreview = { level, touching -> audio.previewSlider(level, touching) },
                                onIntervalPreview = { level, touching -> audio.previewSlider(level, touching) },
                            )
                        }
                    }
                    GlassPanel {
                        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Text("SOUND & SLEEP", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Text("Choose a sound category to reveal its controls.", color = Mist.copy(alpha = .78f), fontSize = 10.sp)
                            val soundSections = listOf(
                                Triple("HEALING SOUNDS", "14 individual frequency controls", "healing"),
                                Triple("ATMOSPHERIC SOUNDS", "Ambience layers and colored noise", "atmosphere"),
                                Triple("SLEEP TIMER", "Fade eligible Sound & Sleep audio", "timer"),
                                Triple("BINAURAL BEATS", "Stereo presets and custom tones", "binaural")
                            )
                            soundSections.chunked(2).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { item ->
                                        SoundCategoryButton(
                                            title = item.first,
                                            subtitle = item.second,
                                            selected = expandedSoundSection == item.third,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            audio.playUiClick()
                                            expandedSoundSection = if (expandedSoundSection == item.third) null else item.third
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (expandedSoundSection == "healing") {
                    GlassPanel {
                        Text("HEALING FREQUENCIES", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                        Text("Soft tonal layers to shape your listening mood", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                        val healingPads = listOf(
                            Triple("174 Hz", "Foundation Frequency • Grounding", 0),
                            Triple("285 Hz", "Healing Frequency • Restoration", 1),
                            Triple("396 Hz", "Liberating Frequency • Root Chakra", 2),
                            Triple("417 Hz", "Resonating Frequency • Sacral Chakra", 3),
                            Triple("432 Hz", "Alternative Tuning Reference • Calm Tone", 13),
                            Triple("528 Hz", "Love Frequency • Solar Plexus Chakra", 4),
                            Triple("639 Hz", "Connecting Frequency • Heart Chakra", 5),
                            Triple("741 Hz", "Awakening Frequency • Throat Chakra", 6),
                            Triple("852 Hz", "Intuition Frequency • Third Eye Chakra", 7),
                            Triple("963 Hz", "Frequency of the Universe • Crown Chakra", 8),
                            Triple("1074 Hz", "Spiritual Frequency • Awareness", 9),
                            Triple("1152 Hz", "Spiritual Purification • Clarity", 10),
                            Triple("1174 Hz", "Balance Frequency • Equilibrium", 11),
                            Triple("2172 Hz", "Spiritual Enlightenment • Connection", 12)
                        )
                        val healingTints = listOf(
                            Gold, Teal, Lavender, Color(0xFF9BC7D8),
                            Color(0xFFD4A373), Color(0xFF96CEB4), Color(0xFFEE6C4D),
                            Color(0xFFC39BD3), Color(0xFF76C7C0), Color(0xFFDDA0DD),
                            Color(0xFF98D8C8), Color(0xFFF7DC6F), Color(0xFFBB8FCE),
                            Color(0xFF9EC7E8)
                        )
                        for (rowStart in healingPads.indices step 2) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                                for (index in rowStart until minOf(rowStart + 2, healingPads.size)) {
                                    val pad = healingPads[index]
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        SoundPad(pad.first, pad.second,
                                            (healingEnabledMask and (1 shl pad.third)) != 0,
                                            healingTints[pad.third], Modifier.fillMaxWidth().height(76.dp)) {
                                            audio.playUiClick()
                                            audio.setHealingEnabled(pad.third, !((healingEnabledMask and (1 shl pad.third)) != 0))
                                            healingEnabledMask = if ((healingEnabledMask and (1 shl pad.third)) != 0) {
                                                healingEnabledMask and (1 shl pad.third).inv()
                                            } else {
                                                healingEnabledMask or (1 shl pad.third)
                                            }
                                            audio.healingEnabledMask = healingEnabledMask
                                            val freq = healingFreqs[pad.third]
                                            prefs.edit()
                                                .putBoolean("healing_frequency_enabled_$freq", (healingEnabledMask and (1 shl pad.third)) != 0)
                                                .apply()
                                        }
                                        VolumeControl("${pad.first} volume", healingVolumes[pad.third], onPreview = audio::previewSlider) { level ->
                                            healingVolumes[pad.third] = level
                                            audio.setHealingVolume(pad.third, level)
                                            val freq = healingFreqs[pad.third]
                                            prefs.edit().putFloat("healing_frequency_volume_$freq", level).apply()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                    if (expandedSoundSection == "atmosphere") {
                    GlassPanel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("COLORED NOISE", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text("PROCEDURAL", color = Teal, fontSize = 9.sp, letterSpacing = 1.sp)
                        }
                        Text("Steady sound textures for optional masking and relaxation. Choose the tone you personally find comfortable.", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                        val noiseTints = listOf(Color(0xFFB58A68), Color(0xFFD2A6B8), Color(0xFF9BC7D8))
                        for (index in coloredNoiseNames.indices) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                SoundPad(coloredNoiseNames[index].uppercase(), coloredNoiseSubtitles[index], coloredNoiseEnabled[index],
                                    noiseTints[index], Modifier.fillMaxWidth().height(70.dp)) {
                                    audio.playUiClick()
                                    val next = !coloredNoiseEnabled[index]
                                    coloredNoiseEnabled[index] = next
                                    audio.setColoredNoiseEnabled(index, next)
                                    prefs.edit().putBoolean("luminous_noise_enabled_$index", next).apply()
                                }
                                VolumeControl("${coloredNoiseNames[index]} volume", coloredNoiseVolumes[index], onPreview = audio::previewSlider) { level ->
                                    coloredNoiseVolumes[index] = level
                                    audio.setColoredNoiseVolume(index, level)
                                    prefs.edit().putFloat("luminous_noise_volume_$index", level).apply()
                                }
                            }
                        }
                        Text("Noise colors are sound spectra, not healing frequencies or medical treatments. Keep playback comfortably quiet.", color = Mist.copy(alpha = .68f), fontSize = 10.sp)
                    }
                    GlassPanel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("ATMOSPHERE SOUNDS", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text("SIX AMBIENCES", color = Teal, fontSize = 9.sp, letterSpacing = 1.sp)
                        }
                        Text("Layer the spaces together. Each ambience has its own level.", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                        val oggNames = listOf("Background Beat", "Alien Engine Room", "Industrial", "Engine Room", "Air Pass")
                        val oggSubtitles = listOf("Soft rhythmic atmosphere", "A distant living machine", "Low industrial texture", "Deep mechanical ambience", "Soft flowing air")
                        val oggTints = listOf(Color(0xFF8FB9D2), Teal, Color(0xFFD6B99A), Lavender, Color(0xFF9BC7D8))
                        for (rowStart in 0 until 6 step 3) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                                for (index in rowStart until minOf(rowStart + 3, 6)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        if (index < oggNames.size) {
                                            SoundPad(oggNames[index].uppercase(), oggSubtitles[index], oggEnabled[index],
                                                oggTints[index], Modifier.fillMaxWidth().height(76.dp)) {
                                                audio.playUiClick()
                                                val next = !oggEnabled[index]
                                                oggEnabled[index] = next
                                                audio.setOggEnabled(index, next)
                                                if (next) onRequestInternalAudioAnalysisPermission()
                                                prefs.edit().putBoolean("atmosphere_enabled_$index", next).apply()
                                            }
                                            VolumeControl("${oggNames[index]} volume", oggVolumes[index], onPreview = audio::previewSlider) { level ->
                                                oggVolumes[index] = level
                                                audio.setOggVolume(index, level)
                                                prefs.edit().putFloat("atmosphere_volume_$index", level).apply()
                                            }
                                        } else {
                                            SoundPad("UNDERWATER", "Dark water, soft pressure and rising bubbles", underwaterEnabled,
                                                Color(0xFF70B8C5), Modifier.fillMaxWidth().height(76.dp)) {
                                                audio.playUiClick()
                                                underwaterEnabled = !underwaterEnabled
                                                audio.setUnderwaterEnabled(underwaterEnabled)
                                                prefs.edit().putBoolean("underwater_enabled", underwaterEnabled).apply()
                                                if (underwaterEnabled) onRequestInternalAudioAnalysisPermission()
                                            }
                                            VolumeControl("Underwater volume", underwaterVolume, onPreview = audio::previewSlider) { level ->
                                                underwaterVolume = level
                                                audio.setUnderwaterVolume(level)
                                                prefs.edit().putFloat("underwater_volume", level).apply()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                    if (expandedSoundSection == "timer") {
                    GlassPanel {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val sleepGold = Color(0xFFD9BD83)
                            val sleepMist = Color(0xFFB9D0D4)
                            Text("SLEEP TIMER", color = sleepGold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            Text("Fades Healing Sounds, Atmospheric Sounds, and Binaural Beats only. Drift and singing-bowl audio are unaffected.", color = sleepMist.copy(alpha = .78f), fontSize = 10.sp)

                            if (sleepTimerRunning || sleepTimerPaused || sleepTimerFinished) {
                                Text("TIMER STATUS", color = sleepGold, style = MaterialTheme.typography.labelMedium)
                                Text(
                                    when {
                                        sleepTimerFinished -> "Finished — eligible Sound Settings audio faded to silence"
                                        sleepTimerPaused -> "Paused"
                                        else -> "Running"
                                    },
                                    color = sleepMist,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                if (sleepTimerRemaining != null) {
                                    Text(formatSleepRemaining(sleepTimerRemaining!!), color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Light)
                                }
                                if (sleepTimerFinished) {
                                    PolishedActionButton(
                                        label = "Restore Sound Settings Audio",
                                        modifier = Modifier.fillMaxWidth(),
                                        tint = sleepGold
                                    ) {
                                        audio.playUiClick()
                                        sleepService?.stopTimer()
                                    }
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (sleepTimerPaused) {
                                            PolishedActionButton("Resume", Modifier.weight(1f), sleepGold) {
                                                audio.playUiClick(); sleepService?.resumeTimer()
                                            }
                                        } else {
                                            PolishedActionButton("Pause", Modifier.weight(1f), sleepGold) {
                                                audio.playUiClick(); sleepService?.pauseTimer()
                                            }
                                        }
                                        PolishedActionButton("+15 min", Modifier.weight(1f), sleepGold) {
                                            audio.playUiClick(); sleepService?.addFifteenMinutes()
                                        }
                                        PolishedActionButton(
                                            label = "Stop",
                                            modifier = Modifier.weight(1f),
                                            tint = sleepGold,
                                            containerColor = Color(0xFF593D43),
                                            contentColor = Color.White
                                        ) {
                                            audio.playUiClick(); sleepService?.stopTimer()
                                        }
                                    }
                                }
                            } else {
                                Text("DURATION", color = sleepGold, style = MaterialTheme.typography.labelMedium)
                                val presets = listOf(15, 30, 45, 60, 90, 120)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    presets.chunked(3).forEach { line ->
                                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                                            line.forEach { minutes ->
                                                PolishedFilterChip(
                                                    label = "$minutes min",
                                                    selected = timerDuration == minutes,
                                                    tint = sleepGold
                                                ) {
                                                    audio.playUiClick()
                                                    timerDuration = minutes
                                                    prefs.edit().putInt("sleep_timer_duration_choice", minutes).apply()
                                                }
                                            }
                                        }
                                    }
                                }
                                Text("FADE", color = sleepGold, style = MaterialTheme.typography.labelMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(30, 60, 300).forEach { seconds ->
                                        PolishedFilterChip(
                                            label = when (seconds) { 30 -> "30 sec"; 60 -> "1 min"; else -> "5 min" },
                                            selected = timerFade == seconds,
                                            tint = sleepGold
                                        ) {
                                            audio.playUiClick()
                                            timerFade = seconds
                                            prefs.edit().putInt("sleep_timer_fade_choice", seconds).apply()
                                        }
                                    }
                                }
                                PolishedActionButton(
                                    label = "Start Sleep Timer",
                                    modifier = Modifier.fillMaxWidth(),
                                    tint = sleepGold,
                                    enabled = sleepService != null,
                                    containerColor = sleepGold,
                                    contentColor = Color(0xFF091522)
                                ) {
                                    audio.playUiClick()
                                    sleepService?.startTimer(timerDuration.toLong(), timerFade.toLong())
                                }
                            }
                        }
                    }
                    }
                    if (expandedSoundSection == "binaural") {
                    GlassPanel {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val binauralGold = Color(0xFFD9BD83)
                            val binauralMist = Color(0xFFB9D0D4)
                            Text("BINAURAL BEATS", color = binauralGold, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold)
                            BinauralBeatPanel(
                                enabled = binauralEnabled,
                                selectedPresetId = binauralPresetId,
                                customMode = binauralCustomMode,
                                carrierHz = binauralCarrierHz,
                                beatHz = binauralBeatHz,
                                volume = binauralVolume,
                                stereoAvailable = stereoAvailable,
                                onEnabledChange = { enabled ->
                                    audio.playUiClick()
                                    binauralEnabled = enabled
                                    prefs.edit().putBoolean("binaural_enabled", enabled).apply()
                                    audio.setBinauralEnabled(enabled)
                                },
                                onPresetSelected = { preset ->
                                    audio.playUiClick()
                                    binauralPresetId = preset.id
                                    binauralCustomMode = false
                                    prefs.edit().putString("binaural_preset_id", preset.id).putBoolean("binaural_custom_mode", false).apply()
                                    audio.setBinauralPreset(preset)
                                },
                                onCustomModeChange = { custom ->
                                    audio.playUiClick()
                                    binauralCustomMode = custom
                                    prefs.edit().putBoolean("binaural_custom_mode", custom).apply()
                                    if (!custom) {
                                        val preset = BinauralBeatPresets.all.firstOrNull { it.id == binauralPresetId }
                                            ?: BinauralBeatPresets.default
                                        audio.setBinauralPreset(preset)
                                    }
                                },
                                onCarrierChange = { carrier ->
                                    binauralCarrierHz = carrier
                                    prefs.edit().putFloat("binaural_carrier_hz", carrier).apply()
                                    audio.setBinauralCustom(carrier.toDouble(), binauralBeatHz.toDouble())
                                },
                                onBeatChange = { beat ->
                                    binauralBeatHz = beat
                                    prefs.edit().putFloat("binaural_beat_hz", beat).apply()
                                    audio.setBinauralCustom(binauralCarrierHz.toDouble(), beat.toDouble())
                                },
                                onVolumeChange = { vol ->
                                    binauralVolume = vol
                                    prefs.edit().putFloat("binaural_volume", vol).apply()
                                    audio.setBinauralVolume(vol)
                                },
                                onChannelTest = { channel -> audio.setBinauralChannelTest(channel) },
                                onTestClick = { audio.playUiClick() },
                                onSliderPreview = { level, touching -> audio.previewSlider(level, touching) }
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("8D SALSA EXPERIENCE", color = binauralGold, fontSize = 11.sp, letterSpacing = 1.8.sp, fontWeight = FontWeight.SemiBold)
                                    Text("Warm, rhythmic salsa percussion · immersive 360° spatial journey", color = binauralMist, fontSize = 11.sp)
                                }
                                Switch(
                                    checked = eightDEnabled,
                                    enabled = stereoAvailable,
                                    onCheckedChange = { enabled ->
                                        audio.playUiClick()
                                        eightDEnabled = enabled
                                        prefs.edit().putBoolean("eight_d_enabled", enabled).apply()
                                        audio.setEightDEnabled(enabled)
                                    }
                                )
                            }
                            Text(
                                "8D VOLUME · ${(eightDVolume / 0.10f * 100f).toInt()}%",
                                color = binauralGold,
                                fontSize = 10.sp,
                                letterSpacing = 1.2.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Slider(
                                value = eightDVolume,
                                onValueChange = { value ->
                                    eightDVolume = value
                                    prefs.edit().putFloat("eight_d_volume", value).apply()
                                    audio.setEightDVolume(value)
                                },
                                valueRange = 0f..0.10f,
                                enabled = stereoAvailable
                            )
                            Text(
                                if (stereoAvailable) "Use stereo headphones for the salsa's smooth 360° journey. This experience is independent of all binaural presets." else "Connect stereo headphones to use the 8D Salsa Experience.",
                                color = binauralMist.copy(alpha = 0.78f),
                                fontSize = 10.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            CustomSong8DPanel(
                                state = CustomSong8DPanelState(
                                    trackName = customSongName,
                                    durationMs = customSongDurationMs,
                                    positionMs = customSongPositionMs,
                                    isPreparing = customSongPreparing,
                                    isPrepared = customSongPrepared,
                                    isPlaying = customSongPlaying,
                                    isComplete = customSongComplete,
                                    stereoAvailable = stereoAvailable,
                                    errorMessage = customSongError
                                ),
                                onSongSelected = { uri, name ->
                                    audio.stopCustomSong8D()
                                    customSongName = name
                                    customSongDurationMs = 0L
                                    customSongPositionMs = 0L
                                    customSongPreparing = true
                                    customSongPrepared = false
                                    customSongPlaying = false
                                    customSongComplete = false
                                    customSongError = null
                                    customSongSession = audio.createCustomSong8DSession(
                                        uri,
                                        object : MediaCodecStereoPcmDecoder.Listener {
                                            override fun onPreparing() {
                                                customSongPreparing = true
                                                customSongPrepared = false
                                            }
                                            override fun onPrepared(durationMs: Long, seekPositionMs: Long) {
                                                customSongDurationMs = durationMs
                                                customSongPositionMs = seekPositionMs
                                                customSongPreparing = false
                                                customSongPrepared = true
                                                customSongPlaying = customSongSession?.isPlaying == true
                                            }
                                            override fun onProgress(decodedPositionMs: Long) = Unit
                                            override fun onCompleted() {
                                                customSongPlaying = false
                                                customSongComplete = true
                                                customSongPositionMs = customSongDurationMs
                                            }
                                            override fun onError(message: String, cause: Throwable?) {
                                                audio.stopCustomSong8D()
                                                customSongSession = null
                                                customSongPreparing = false
                                                customSongPrepared = false
                                                customSongPlaying = false
                                                customSongError = message
                                            }
                                        }
                                    )
                                },
                                onPlay = {
                                    if (audio.playCustomSong8D()) {
                                        customSongPlaying = true
                                        customSongComplete = false
                                    }
                                },
                                onPause = {
                                    audio.pauseCustomSong8D()
                                    customSongPlaying = false
                                },
                                onStop = {
                                    audio.stopCustomSong8D()
                                    customSongSession = null
                                    customSongName = null
                                    customSongDurationMs = 0L
                                    customSongPositionMs = 0L
                                    customSongPreparing = false
                                    customSongPrepared = false
                                    customSongPlaying = false
                                    customSongComplete = false
                                    customSongError = null
                                },
                                onSeek = { positionMs ->
                                    customSongPreparing = true
                                    customSongPrepared = false
                                    customSongError = null
                                    audio.seekCustomSong8D(positionMs)
                                }
                            )
                        }
                    }
                    }
                    if (expandedDrift != null) {
                    GlassPanel {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("YOUR SPACE", color = Gold, fontSize = 11.sp, letterSpacing = 2.sp)
                                Text("More ways to unwind will arrive here.", color = Mist, fontSize = 12.sp)
                            }
                            SettingsToggleButton(selected = showSettings) {
                                audio.playUiClick()
                                showSettings = !showSettings
                            }
                        }
                        AnimatedVisibility(showSettings, enter = fadeIn(), exit = fadeOut()) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Stillwater remembers your sound selection and volume levels on this device.", color = Mist, fontSize = 12.sp)
                                Text("Binaural Drift is a stereo headphone effect; use headphones to hear the left/right difference.", color = Mist.copy(alpha = .78f), fontSize = 11.sp)
                                GlassButton("TEST VIBRATION MOTOR") { audio.playUiClick(); hapticTestStatus = StillwaterHapticTest.run(context) }
                                Text(hapticTestStatus, color = Mist, fontSize = 11.sp)
                                Text("If the test is silent: Android Settings → Sound & vibration → Vibration & haptics. Check touch feedback and vibration intensity.", color = Mist.copy(alpha = .82f), fontSize = 11.sp)
                            }
                        }
                    }
                    }
                    Text("STILLWATER  •  BREATHE  •  DRIFT", color = Mist.copy(alpha = .48f), fontSize = 9.sp, letterSpacing = 2.sp)
                    Text("HAPTICS TIP  •  Enable Android vibration & touch feedback to feel each pop.",
                        color = Mist.copy(alpha = .58f), fontSize = 9.sp, textAlign = TextAlign.Center, letterSpacing = .35.sp)
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
    }
}
}
}

@Composable
private fun MenuBackdrop() {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(brush = Brush.verticalGradient(listOf(Color(0xFF07121F), Color(0xFF102638), Color(0xFF0A1827))))
        val bubbles = listOf(
            Triple(.12f,.16f,.055f), Triple(.82f,.13f,.035f), Triple(.9f,.42f,.07f),
            Triple(.18f,.64f,.09f), Triple(.72f,.78f,.045f), Triple(.42f,.38f,.025f),
            Triple(.52f,.9f,.07f), Triple(.04f,.88f,.035f)
        )
        bubbles.forEachIndexed { i, b ->
            val x = size.width*b.first + sin(i.toDouble()+1.0).toFloat()*8f
            val y = size.height*b.second
            val r = size.minDimension*b.third
            drawCircle(Color(0x267AC4C5), r, Offset(x,y), style=Stroke(1.4f))
            drawCircle(Color(0x1CFFFFFF), r*.72f, Offset(x-r*.16f,y-r*.2f), style=Stroke(1f))
            drawCircle(Color(0x55FFFFFF), r*.09f, Offset(x-r*.28f,y-r*.34f))
        }
    }
}

@Composable
private fun PlayOrb(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.975f)
    Box(Modifier.size(142.dp).graphicsLayer { scaleX = press.scale; scaleY = press.scale }
        .topCenterIllumination(Teal).clip(CircleShape).background(
        Brush.radialGradient(listOf(Color(0x667FC9C5), Color(0x337A9BB7), Color(0x147C7CB5), Color.Transparent))
    ).border(1.dp, Color(0x667DD0CC), CircleShape)
        .clickable(interactionSource = interaction, indication = null, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(104.dp).clip(CircleShape).background(Brush.radialGradient(listOf(Color(0x55FFFFFF), Color(0x2287BFC0), Color(0x117C8FAE)))).border(1.dp, Color(0x66FFFFFF), CircleShape), contentAlignment = Alignment.Center) {
            Text("DRIFT", color = Pearl, fontSize = 14.sp, letterSpacing = 3.sp, fontWeight = FontWeight.Light)
        }
    }
}

private data class PressFeedback(val pressed: Boolean, val scale: Float)

@Composable
private fun rememberPressFeedback(
    interaction: MutableInteractionSource,
    pressedScale: Float = 0.97f
): PressFeedback {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        label = "stillwaterControlPress"
    )
    return PressFeedback(pressed, scale)
}

@Composable
private fun PolishedFilterChip(
    label: String,
    selected: Boolean,
    tint: Color,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.965f)
    FilterChip(
        selected = selected,
        onClick = onClick,
        interactionSource = interaction,
        modifier = Modifier.graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .topCenterIllumination(tint, enabled = selected || press.pressed),
        label = { Text(label) }
    )
}

@Composable
private fun PolishedActionButton(
    label: String,
    modifier: Modifier = Modifier,
    tint: Color,
    enabled: Boolean = true,
    containerColor: Color = tint,
    contentColor: Color = Night,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.97f)
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        modifier = modifier.graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .topCenterIllumination(tint, enabled = enabled || press.pressed),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    ) { Text(label) }
}

@Composable
private fun PolishedSelectionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    tint: Color,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.985f)
    Row(
        Modifier.fillMaxWidth()
            .graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) tint.copy(alpha = 0.15f) else Color(0x16000000))
            .border(1.dp, if (selected) tint.copy(alpha = 0.68f) else Color(0x22FFFFFF), RoundedCornerShape(14.dp))
            .topCenterIllumination(tint, enabled = selected || press.pressed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Pearl, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Mist.copy(alpha = 0.78f), fontSize = 11.sp)
        }
        if (selected) Text("SELECTED", color = tint, fontSize = 9.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun SettingsToggleButton(selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.965f)
    Text(
        "SETTINGS",
        color = if (selected) Teal else Pearl,
        fontSize = 11.sp,
        modifier = Modifier.graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) Teal.copy(alpha = 0.14f) else Color(0x22102638))
            .border(1.dp, if (selected) Teal.copy(alpha = 0.65f) else Color(0x337FC4C2), RoundedCornerShape(18.dp))
            .topCenterIllumination(Teal, enabled = selected || press.pressed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    )
}

@Composable
private fun GlassPanel(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
        .background(Brush.linearGradient(listOf(Color(0x553A6273), Color(0x33283F56), Color(0x222D405B))))
        .border(1.dp, Color(0x447FC4C2), RoundedCornerShape(24.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
private fun SoundCategoryButton(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val accent = if (selected) Gold else Teal
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.975f)
    Column(
        modifier = modifier
            .graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Color(0x332C5260) else Color(0x22172B3B))
            .border(1.dp, accent.copy(alpha = if (selected) .82f else .42f), RoundedCornerShape(14.dp))
            .topCenterIllumination(accent, enabled = selected || press.pressed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, color = accent, fontSize = 10.sp, letterSpacing = 1.1.sp, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = Mist.copy(alpha = .78f), fontSize = 9.sp, lineHeight = 12.sp)
        Text(if (selected) "OPEN" else "TAP TO OPEN", color = accent.copy(alpha = .86f), fontSize = 8.sp, letterSpacing = .8.sp)
    }
}

@Composable
private fun GlassButton(label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.965f)
    Text(label, color = Pearl, fontSize = 12.sp, letterSpacing = 1.sp,
        modifier = Modifier.graphicsLayer { scaleX = press.scale; scaleY = press.scale }
            .clip(RoundedCornerShape(20.dp)).background(Color(0xAA102638))
            .border(1.dp, Color(0x667FC4C2), RoundedCornerShape(20.dp))
            .topCenterIllumination(Teal, enabled = true)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal=16.dp, vertical=11.dp))
}

@Composable
private fun DriftModeChoice(label: String, selected: Boolean, tint: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .97f else 1f, label = "driftModePress")
    Column(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) tint.copy(alpha = .22f) else Color(0xAA102638))
            .border(1.5.dp, if (selected) tint.copy(alpha = .95f) else Color(0x557FC4C2), RoundedCornerShape(18.dp))
            .topCenterIllumination(tint, enabled = selected || pressed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .height(58.dp).padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(label, color = if (selected) Pearl else Mist, fontSize = 10.sp, letterSpacing = .5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(if (selected) "● OPEN" else "TAP TO OPEN", color = if (selected) tint else Mist.copy(alpha = .55f), fontSize = 8.sp, letterSpacing = .7.sp, maxLines = 1)
        Box(Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(3.dp))
            .background(if (selected) tint.copy(alpha = .08f) else Color.Transparent))
    }
}

@Composable
private fun SoundPad(title: String, subtitle: String, selected: Boolean, tint: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .965f else 1f, label = "soundPadPress")
    val surface = if (selected) Brush.radialGradient(
        colors = listOf(tint.copy(alpha = .42f), tint.copy(alpha = .18f), Color(0x1B02070D)),
        center = Offset(0f, 0f), radius = 260f
    ) else Brush.radialGradient(listOf(Color(0x220E1B28), Color(0x1B02070D)))
    Column(modifier.graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(RoundedCornerShape(14.dp)).background(surface)
        .border(1.dp, if (selected) tint.copy(alpha = .72f) else Color(0x2AFFFFFF), RoundedCornerShape(14.dp))
        .topCenterIllumination(tint, enabled = selected || pressed)
        .clickable(interactionSource = interaction, indication = null, onClick = onClick)
        .padding(horizontal = 5.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(title, color = if (selected) Pearl else Mist, fontSize = 9.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = .2.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(subtitle, color = Mist.copy(alpha = .72f), fontSize = 7.sp, textAlign = TextAlign.Center,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(if (selected) "ON" else "OFF", color = if (selected) tint else Mist.copy(alpha = .48f),
            fontSize = 7.sp, letterSpacing = .8.sp)
    }
}

@Composable
private fun BubbleSizeChoice(title: String, subtitle: String, selected: Boolean, petite: Boolean, modifier: Modifier = Modifier, jumbo: Boolean = false, onClick: () -> Unit) {
    val tint = when { petite -> Teal; jumbo -> Lavender; else -> Gold }
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.97f)
    Column(modifier.graphicsLayer { scaleX = press.scale; scaleY = press.scale }.clip(RoundedCornerShape(18.dp))
        .background(if (selected) tint.copy(alpha = .16f) else Color(0x18000000))
        .border(1.dp, if (selected) tint.copy(alpha = .72f) else Color(0x22FFFFFF), RoundedCornerShape(18.dp))
        .topCenterIllumination(tint, enabled = selected || press.pressed)
        .clickable(interactionSource = interaction, indication = null, onClick = onClick).padding(vertical = 13.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.height(38.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                repeat(3) {
                    val diameter = when { petite -> 10.dp; jumbo -> 20.dp; else -> 15.dp }
                    Box(Modifier.size(diameter).clip(CircleShape)
                        .background(Brush.radialGradient(listOf(Color(0x66FFFFFF), tint.copy(alpha = .34f), tint.copy(alpha = .12f))))
                        .border(1.dp, tint.copy(alpha = .72f), CircleShape))
                }
            }
        }
        Text(title, color = Pearl, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Text(subtitle, color = Mist.copy(alpha = .8f), fontSize = 10.sp, textAlign = TextAlign.Center)
        Text(if (selected) "SELECTED" else "CHOOSE", color = tint, fontSize = 9.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun ColorModeChoice(title: String, subtitle: String, selected: Boolean, tint: Color, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressFeedback(interaction, 0.985f)
    Row(Modifier.fillMaxWidth().graphicsLayer { scaleX = press.scale; scaleY = press.scale }.clip(RoundedCornerShape(16.dp))
        .background(if (selected) tint.copy(alpha = .15f) else Color(0x18000000))
        .border(1.dp, if (selected) tint.copy(alpha = .65f) else Color(0x22FFFFFF), RoundedCornerShape(16.dp))
        .topCenterIllumination(tint, enabled = selected || press.pressed)
        .clickable(interactionSource = interaction, indication = null) { onClick() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(tint))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Pearl, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Mist.copy(alpha = .78f), fontSize = 11.sp)
        }
        if (selected) Text("SELECTED", color = tint, fontSize = 9.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun VolumeControl(
    label: String,
    value: Float,
    onPreview: (Float, Boolean) -> Unit,
    onChange: (Float) -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val dragging by interaction.collectIsDraggedAsState()
    LaunchedEffect(dragging, value) {
        onPreview(if (dragging) value else 0f, dragging)
    }
    DisposableEffect(Unit) { onDispose { onPreview(0f, false) } }
    Column(verticalArrangement=Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth().height(20.dp), verticalAlignment=Alignment.CenterVertically) {
            Text(label, color=Pearl, fontSize=12.sp, maxLines=1)
            Spacer(Modifier.weight(1f))
            Text("${(value*100).toInt()}%", color=Mist, fontSize=11.sp, maxLines=1)
        }
        Slider(
            value = value.coerceIn(0f, 1f),
            onValueChange = onChange,
            interactionSource = interaction,
            modifier = Modifier.topCenterIllumination(Teal, enabled = dragging),
            colors = SliderDefaults.colors(
                thumbColor = if (dragging) Gold else Pearl,
                activeTrackColor = if (dragging) Gold else Teal,
                inactiveTrackColor = Color(0x447C9BA7)
            )
        )
    }
}

private fun formatSleepRemaining(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L) + 999L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%02d:%02d".format(minutes, seconds)
}
