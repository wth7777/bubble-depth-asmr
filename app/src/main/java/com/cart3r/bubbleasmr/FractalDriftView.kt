package com.cart3r.bubbleasmr

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.opengl.GLES30
import android.opengl.EGL14
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.ViewGroup
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import android.Manifest
import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.opengles.GL10
import kotlin.random.Random
import com.cart3r.bubbleasmr.audio.LuminousSpectrumBus

private data class LuminousSessionSeed(
    val seed: Float,
    val openingSpecies: Int,
    val initialMood: Int
)

private fun nextLuminousSessionSeed(context: Context): LuminousSessionSeed {
    val prefs = context.getSharedPreferences("luminous_realms_session", Context.MODE_PRIVATE)
    val previousSpecies = prefs.getInt("last_opening_species", -1)
    val settings = context.getSharedPreferences("stillwater_preferences", Context.MODE_PRIVATE)
    val mood = settings.getInt("luminous_mood", 0).coerceIn(0, 6)
    val seed = Random.nextFloat()
    var species = Random.nextInt(0, 4)
    if (species == previousSpecies) species = (species + Random.nextInt(1, 4)) % 4
    val saved = prefs.edit().putInt("last_opening_species", species).commit()
    if (!saved) Log.w("FractalDrift", "Could not persist the previous opening palette species")
    return LuminousSessionSeed(seed, species, mood)
}

/**
 * Seven balanced visual families. The five renderer types are implementation
 * backends, not probability buckets. Every family gets one place in each
 * shuffled six-entry family deck; each design gets one ticket in its own
 * family's shuffled design bag.
 */
private data class LuminousSceneFrame(
    val cycle: Int,
    val phase: Float,
    val sceneType: Int,
    val familyId: Int,
    val visualFamilyId: Int,
    val visibility: Float,
    val structuralVariant: Float,
    val designSeed: Float
)

private data class LuminousDesignRef(val type: Int, val id: Int)

private class LuminousSceneDirector(seed: Float) {
    private var lastSampleTime = 0f
    private var intervalAnchorTime = 0f
    @Volatile var intervalSeconds: Float = 25f
        set(value) {
            val bounded = value.coerceIn(8f, 30f)
            if (field != bounded) {
                field = bounded
                intervalAnchorTime = lastSampleTime
                cycle = -1
            }
        }

    private val random = Random((seed * 2_147_483_647f).toInt() xor 0x6D31A27)
    private val familyDeck = mutableListOf<Int>()
    private val designBags = Array(7) { mutableListOf<LuminousDesignRef>() }
    private val previousDesignByFamily = arrayOfNulls<LuminousDesignRef>(7)
    private val previousSeedByDesign = mutableMapOf<LuminousDesignRef, Int>()
    private var previousFamily = -1
    private var cycle = -1
    private var currentType = 0
    private var currentFamily = 0
    private var currentVisualFamily = 0
    private var currentVariant = 0f
    private var currentDesignSeed = 0.5f

    // Each (type,id) is assigned exactly once. Seven visual families are
    // intentionally distinct from the five renderer backends. Journey and
    // optical-illusion content is excluded from the active catalog.
    private val visualFamilies: List<List<LuminousDesignRef>> = listOf(
        // Mathematical & fractal forms
        buildList {
            addAll((0 until 75).map { LuminousDesignRef(0, it) })
            addAll(listOf(75, 76, 77, 78, 79, 80, 81, 82, 83, 84, 85, 86)
                .map { LuminousDesignRef(3, it) })
        },
        // Symmetry, geometry & topology
        buildList {
            addAll((0 until 16).map { LuminousDesignRef(1, it) })
            addAll(listOf(0, 1, 2, 4, 7, 8, 19, 32, 39, 40, 54, 57, 58,
                62, 63, 64, 65).map { LuminousDesignRef(3, it) })
        },
        // Organic, cellular & biological worlds
        buildList {
            addAll((0 until 16).map { LuminousDesignRef(2, it) })
            addAll(listOf(5, 6, 9, 13, 14, 15, 20, 21, 24, 27, 51, 55, 56, 60, 61)
                .map { LuminousDesignRef(3, it) })
        },
        // Fluid, atmospheric & motion fields
        listOf(11, 16, 17, 18, 22, 23, 30, 31, 34, 46, 48, 49, 52,
            69, 70, 71, 72, 73, 74).map { LuminousDesignRef(3, it) },
        // Crystal, optical & luminous material studies
        listOf(3, 10, 12, 25, 26, 28, 29, 33, 35, 36, 45, 47, 50, 53,
            66, 67, 68).map { LuminousDesignRef(3, it) },
        // Neon Dimensions remains a distinct, user-selectable experience
        (0 until 4).map { LuminousDesignRef(4, it) },
        // Spectrum Worlds: eighteen distinct music-driven interpretations of the 24-band feed.
        (98..115).map { LuminousDesignRef(3, it) }
    )

    init {
        val all = visualFamilies.flatten()
        require(all.size == 209) { "Curated catalog must contain 209 designs; found ${all.size}" }
        require(all.toSet().size == all.size) { "A Luminous design was assigned to more than one visual family" }
        require((0..4).all { type -> all.count { it.type == type } == when (type) {
            0 -> 75; 1, 2 -> 16; 3 -> 98; else -> 4
        } }) { "Curated catalog is missing an existing renderer design" }
    }

    private fun refillFamilyDeck() {
        val next = (0 until visualFamilies.size)
            .shuffled(random)
            .toMutableList()
        if (next.firstOrNull() == previousFamily && next.size > 1) {
            val swap = next.indexOfFirst { it != previousFamily }
            if (swap > 0) { val first = next[0]; next[0] = next[swap]; next[swap] = first }
        }
        familyDeck.addAll(next)
    }

    private fun chooseBalancedDesign(): LuminousDesignRef {
        if (familyDeck.isEmpty()) refillFamilyDeck()
        val family = familyDeck.removeAt(0)
        val bag = designBags[family]
        if (bag.isEmpty()) {
            val next = visualFamilies[family].shuffled(random).toMutableList()
            val previous = previousDesignByFamily[family]
            if (previous != null && next.firstOrNull() == previous && next.size > 1) {
                val swap = next.indexOfFirst { it != previous }
                if (swap > 0) { val first = next[0]; next[0] = next[swap]; next[swap] = first }
            }
            bag.addAll(next)
        }
        previousFamily = family
        currentVisualFamily = family
        return bag.removeAt(0).also { previousDesignByFamily[family] = it }
    }


    private fun advance() {
        val selected = chooseBalancedDesign()
        currentType = selected.type
        currentFamily = selected.id
        // Each design has twelve structural seed profiles. Avoid repeating the
        // same profile when that design returns later in the session.
        val previousSeed = previousSeedByDesign[selected]
        var seedSlot = random.nextInt(12)
        if (seedSlot == previousSeed) seedSlot = (seedSlot + random.nextInt(1, 12)) % 12
        previousSeedByDesign[selected] = seedSlot
        currentVariant = (seedSlot.toFloat() + 0.5f) / 12f
        currentDesignSeed = random.nextFloat()
        cycle++
    }

    private fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        val x = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    fun sample(timeSeconds: Float): LuminousSceneFrame {
        val safeTime = timeSeconds.coerceAtLeast(0f)
        lastSampleTime = safeTime
        val interval = intervalSeconds.coerceIn(8f, 30f)
        val elapsedInSchedule = (safeTime - intervalAnchorTime).coerceAtLeast(0f)
        val targetCycle = (elapsedInSchedule / interval).toInt()

        while (cycle < targetCycle) advance()
        val phase = (elapsedInSchedule / interval) - targetCycle
        val fadeOut = smoothstep(0.94f, 1.0f, phase)
        val fadeIn = smoothstep(0.0f, 0.06f, phase)
        // Keep the composition present during scene changes. The old 0..1 fade
        // exposed only the palette-tinted sky for up to three seconds per cycle.
        // A restrained 12% dip preserves continuity without a blank/color-only frame.
        val rawVisibility = if (phase < 0.06f) fadeIn else 1f - fadeOut
        val visibility = (0.88f + rawVisibility * 0.12f).coerceIn(0.88f, 1f)
        return LuminousSceneFrame(
            cycle, phase.coerceIn(0f, 1f), currentType, currentFamily, currentVisualFamily,
            visibility.coerceIn(0f, 1f), currentVariant, currentDesignSeed
        )
    }
}

/**
 * Safe host for the GLES3 scene. It probes ES3 before starting GLSurfaceView's GL thread,
 * catches renderer/shader failures, and exposes explicit host lifecycle methods for Compose.
 */
class FractalDriftView(
    context: Context,
    private val onDisposed: ((FractalDriftView) -> Unit)? = null
) : FrameLayout(context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fallback = TextView(context).apply {
        text = "LUMINOUS REALMS\n\nThis device could not start the 2D Luminous Realms renderer.\nYour other Drift modes are unaffected."
        setTextColor(Color.rgb(218, 224, 245))
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(36, 36, 36, 36)
        setBackgroundColor(Color.rgb(7, 13, 31))
    }
    private var glView: GLSurfaceView? = null
    private var renderer: FractalRenderer? = null
    private var disposed = false
    private var hostResumed = false
    private var audioPermissionRequested = false
    private val thermalPowerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val thermalExecutor = java.util.concurrent.Executor { command -> mainHandler.post(command) }
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        // Thermal adaptation is performed inside the renderer through uThermalLevel.
        // Secondary detail and neural connection budgets are reduced without relying
        // on unsupported GLSurfaceView display-cadence APIs.
        renderer?.thermalStatus = status
        Log.i("FractalDrift", "THERMAL_STATUS status=$status")
    }

    init {
        setBackgroundColor(Color.rgb(7, 13, 31))
        addView(fallback, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fallback.visibility = GONE
        if (!supportsGles3(context)) {
            showFallback("This device does not report OpenGL ES 3.0 support.")
        } else {
            try {
                val scene = FractalRenderer(nextLuminousSessionSeed(context)) { message, error ->
                    mainHandler.post { showFallback(message, error) }
                }
                val gl = TouchGLSurfaceView(context) { x, y, dx, dy, phase -> scene.onGesture(x, y, dx, dy, phase) }
                gl.setEGLContextClientVersion(3)
                gl.setEGLConfigChooser(Es3ConfigChooser())
                gl.preserveEGLContextOnPause = false
                gl.setRenderer(scene)
                gl.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                renderer = scene
                glView = gl
                addView(gl, 0, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } catch (t: Throwable) {
                Log.e("FractalDrift", "Unable to create GLES3 view", t)
                showFallback("The 2D graphics surface could not be created.", t)
            }
        }
    }

    fun setAudioReactive(value: Boolean) { renderer?.audioReactive = value }
    /** Design dwell time, independent of the existing fade window. */
    fun setDesignIntervalSeconds(value: Float) { renderer?.sceneIntervalSeconds = value.coerceIn(8f, 30f) }
    /** Continuous response gain: 0.12x..6.00x; 1.00x preserves the original response. */
    fun setAudioSensitivity(value: Float) {
        renderer?.audioSensitivity = value.coerceIn(0.12f, 6.00f)
    }
    /** Seven persistent palette identities, including the high-saturation Tropical Flava palette. */
    fun setColorScheme(value: Int) { renderer?.colorScheme = value.coerceIn(0, 6) }
    /** Host palette callback. Keep both legacy palette uniforms in sync. */
    fun setMood(value: Int) {
        val palette = value.coerceIn(0, 6)
        renderer?.let {
            it.colorScheme = palette
            it.mood = palette
        }
    }
    /** Select the Neon Dimensions palette mode; false restores the selected standard palette. */
    fun setNeonDimensionsEnabled(enabled: Boolean) {
        renderer?.neonDimensionsEnabled = enabled
    }

    /** Call from the host Activity/Compose lifecycle when the lrScreenUv becomes visible. */
    fun onHostResume() {
        if (disposed || hostResumed) return
        hostResumed = true
        requestPlaybackAnalysisPermission()
        FractalOutputMixAnalyzer.configure(context)
        FractalAudioBus.setEnabled(glView != null)
        if (Build.VERSION.SDK_INT >= 29) {
            thermalPowerManager?.let { power ->
                renderer?.thermalStatus = power.currentThermalStatus
                runCatching { power.addThermalStatusListener(thermalExecutor, thermalListener) }
                    .onFailure { Log.w("FractalDrift", "Thermal listener registration failed", it) }
            }
        }
        runCatching { glView?.onResume() }.onFailure { Log.w("FractalDrift", "GL resume failed", it) }
    }

    /** RECORD_AUDIO is required by Android's Visualizer API for output-mix FFT.
     * This is playback visualization only; it never records microphone input.
     */
    private fun requestPlaybackAnalysisPermission() {
        if (Build.VERSION.SDK_INT < 23) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        if (audioPermissionRequested) return
        val activity = findHostActivity(context) ?: return
        audioPermissionRequested = true
        activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 4318)
    }

    private fun findHostActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findHostActivity(context.baseContext)
        else -> null
    }

    /** Call from the host Activity/Compose lifecycle when the lrScreenUv is no longer visible. */
    fun onHostPause() {
        if (!hostResumed) return
        hostResumed = false
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { thermalPowerManager?.removeThermalStatusListener(thermalListener) }
                .onFailure { Log.w("FractalDrift", "Thermal listener removal failed", it) }
        }
        FractalAudioBus.setEnabled(false)
        runCatching { glView?.onPause() }.onFailure { Log.w("FractalDrift", "GL pause failed", it) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (windowVisibility == VISIBLE) onHostResume()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) onHostResume() else onHostPause()
    }

    override fun onDetachedFromWindow() {
        // Detachment can be temporary (window visibility/configuration changes).
        // Pause here; AndroidView.onRelease calls dispose() when Compose discards this view.
        onHostPause()
        super.onDetachedFromWindow()
    }

    /** Call when the AndroidView leaves composition permanently. */
    fun dispose() {
        if (disposed) return
        disposed = true
        FractalAudioBus.setEnabled(false)
        val gl = glView
        val scene = renderer
        if (gl != null && scene != null) {
            runCatching { gl.queueEvent { scene.release() } }
            runCatching { gl.onPause() }
        }
        glView = null
        renderer = null
        removeAllViews()
        onDisposed?.invoke(this)
    }

    private fun showFallback(message: String, error: Throwable? = null) {
        Log.e("FractalDrift", message, error)
        glView?.let { gl ->
            runCatching { gl.onPause() }
            removeView(gl)
        }
        glView = null
        renderer = null
        FractalAudioBus.setEnabled(false)
        val detail = error?.let { "\n\nDiagnostic: ${it.javaClass.simpleName}: ${it.message ?: "no exception message"}" }.orEmpty()
        fallback.text = "LUMINOUS REALMS\n\n$message$detail\n\nBubble Drift and Sand Drift remain available."
        fallback.visibility = VISIBLE
    }

    private class Es3ConfigChooser : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: javax.microedition.khronos.egl.EGLDisplay): javax.microedition.khronos.egl.EGLConfig {
            val attrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 0,
                EGL10.EGL_STENCIL_SIZE, 0,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
                EGL10.EGL_NONE
            )
            val count = IntArray(1)
            check(egl.eglChooseConfig(display, attrs, null, 0, count) && count[0] > 0) {
                "No EGL config supports OpenGL ES 3.0 window surfaces"
            }
            val configs = arrayOfNulls<javax.microedition.khronos.egl.EGLConfig>(count[0])
            check(egl.eglChooseConfig(display, attrs, configs, configs.size, count) && count[0] > 0) {
                "Unable to choose an OpenGL ES 3.0 EGL config"
            }
            return requireNotNull(configs[0])
        }
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        private fun supportsGles3(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val reported = manager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
            if (reported < 0x00030000) return false
            // Probe a real ES3 context before GLSurfaceView creates its worker thread.
            var display: android.opengl.EGLDisplay = EGL14.EGL_NO_DISPLAY
            var eglContext: android.opengl.EGLContext = EGL14.EGL_NO_CONTEXT
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (display == EGL14.EGL_NO_DISPLAY) return false
                val versions = IntArray(2)
                if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) return false
                val configAttrs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
                val count = IntArray(1)
                if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return false
                val contextAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
                eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttrs, 0)
                return eglContext != EGL14.EGL_NO_CONTEXT && eglContext != null
            } catch (t: Throwable) {
                Log.w("FractalDrift", "OpenGL ES 3.0 probe failed", t)
                return false
            } finally {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    if (eglContext != EGL14.EGL_NO_CONTEXT && eglContext != null) EGL14.eglDestroyContext(display, eglContext)
                    EGL14.eglTerminate(display)
                }
            }
        }
    }
}

private class TouchGLSurfaceView(
    context: Context,
    private val onGesture: (Float, Float, Float, Float, Int) -> Unit
) : GLSurfaceView(context) {

    private var lastX = 0f
    private var lastY = 0f
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun startTouchHaptic() {
        val deviceVibrator = vibrator ?: return
        if (!deviceVibrator.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= 26) {
            // Low-amplitude sustained feedback while the finger remains down.
            // ACTION_UP / ACTION_CANCEL cancels this repeating waveform immediately.
            deviceVibrator.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0L, 1000L),
                    intArrayOf(24, 24),
                    0
                )
            )
        } else {
            @Suppress("DEPRECATION")
            deviceVibrator.vibrate(1000L)
        }
    }

    private fun stopTouchHaptic() {
        runCatching { vibrator?.cancel() }
    }

    override fun onDetachedFromWindow() {
        stopTouchHaptic()
        super.onDetachedFromWindow()
    }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)

        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                // Sustain a gentle haptic only while the finger is physically down.
                startTouchHaptic()

                onGesture(
                    (event.x / w).coerceIn(0f, 1f),
                    (event.y / h).coerceIn(0f, 1f),
                    0f,
                    0f,
                    0
                )
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val x = event.x
                val y = event.y

                val dx = (x - lastX) / w
                val dy = (y - lastY) / h

                lastX = x
                lastY = y

                onGesture(
                    (x / w).coerceIn(0f, 1f),
                    (y / h).coerceIn(0f, 1f),
                    dx.coerceIn(-0.25f, 0.25f),
                    dy.coerceIn(-0.25f, 0.25f),
                    1
                )
                return true
            }

            MotionEvent.ACTION_UP -> {
                onGesture(
                    (event.x / w).coerceIn(0f, 1f),
                    (event.y / h).coerceIn(0f, 1f),
                    0f,
                    0f,
                    2
                )
                stopTouchHaptic()
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                onGesture(
                    (event.x / w).coerceIn(0f, 1f),
                    (event.y / h).coerceIn(0f, 1f),
                    0f,
                    0f,
                    3
                )
                stopTouchHaptic()
                return true
            }
        }

        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

private class FractalRenderer(
    private val sessionSeed: LuminousSessionSeed,
    private val onFailure: (String, Throwable?) -> Unit
) : GLSurfaceView.Renderer {
    @Volatile var audioReactive = true
    @Volatile var audioSensitivity = 1.0f // 1.00x preserves the original response
    @Volatile var colorScheme = 0
    @Volatile var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    @Volatile var mood = sessionSeed.initialMood
    @Volatile var neonDimensionsEnabled = false
    private var lastSceneDirectorCycle = -1
    private var program = 0
    private var startNs = 0L
    private var width = 1
    private var height = 1
    private val seeds = ArrayList<Seed>(1)
    private val pendingSeeds = ConcurrentLinkedQueue<SeedRequest>()
    private val pendingSeedCount = AtomicInteger(0)
    @Volatile private var targetYaw = 0f
    @Volatile private var targetPitch = 0f

    // Live sculpting state is written by the UI thread and sampled by the GL thread.
    @Volatile private var sculptX = 0.5f
    @Volatile private var sculptY = 0.5f
    @Volatile private var sculptDragX = 0f
    @Volatile private var sculptDragY = 0f
    @Volatile private var sculptHeld = false
    @Volatile private var sculptReleaseNs = 0L
    // Chosen at finger-down, but deliberately not enqueued until finger-up.
    @Volatile private var pendingTouchKind = 2.002f
    private val touchOutcomeBag = mutableListOf<Int>()
    private var previousTouchOutcome = -1
    private var smoothSculptStrength = 0f

    // Every touch cycle contains all 36 outcomes exactly once. Shuffling keeps
    // all established and new touch designs equally likely without immediate repeats.
    private fun nextTouchOutcome(): Int = synchronized(touchOutcomeBag) {
        if (touchOutcomeBag.isEmpty()) {
            val next = (0..35).shuffled().toMutableList()
            if (next.firstOrNull() == previousTouchOutcome) {
                val swapIndex = next.indexOfFirst { it != previousTouchOutcome }
                if (swapIndex > 0) {
                    val first = next[0]
                    next[0] = next[swapIndex]
                    next[swapIndex] = first
                }
            }
            touchOutcomeBag.addAll(next)
        }
        touchOutcomeBag.removeAt(0).also { previousTouchOutcome = it }
    }

    private var cameraYaw = 0f
    private var cameraPitch = 0f
    // A new seed is generated for each renderer/session so the opening 2D fractal
    // family, destination sequence, parameters and palette vary between launches.
    private val worldSeed = sessionSeed.seed
    private val sceneDirector = LuminousSceneDirector(worldSeed)
    @Volatile var sceneIntervalSeconds = 25f
        set(value) { field = value.coerceIn(8f, 30f); sceneDirector.intervalSeconds = field }
    private var lastAudioSampleNs = 0L
    private var smoothBass = 0f
    private var smoothMids = 0f
    private var smoothHighs = 0f
    private var previousRawBass = 0f
    private var beatEnvelope = 0f
    private var lastAudioLogNs = 0L
    // LUMINOUS_SPECTRUM_TOUCH_UPGRADE_V1
    private val spectrumPacked = FloatArray(24)
    // A second, deliberately slower render-stage envelope protects the fine bands
    // from transient FFT fluctuations. The source bus remains unchanged.
    private val smoothSpectrumBands = FloatArray(24)
    private var previousSparkEnergy = 0f
    private var sparkTarget = 0f
    private var sparkEnvelope = 0f
    private var nextSparkAllowedNs = 0L
        private val previousTransientEnergy = FloatArray(4)
        private val transientEnvelope = FloatArray(4)
        private data class SeedRequest(
        val x: Float,
        val y: Float,
        val kind: Float
    )
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)); position(0)
    }
    private data class Seed(val x: Float, val y: Float, val born: Float, val kind: Float)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        var stage = "querying OpenGL device information"
        try {
            val vendor = GLES30.glGetString(GLES30.GL_VENDOR) ?: "unknown"
            val rendererName = GLES30.glGetString(GLES30.GL_RENDERER) ?: "unknown"
            val version = GLES30.glGetString(GLES30.GL_VERSION) ?: "unknown"
            val shadingVersion = GLES30.glGetString(GLES30.GL_SHADING_LANGUAGE_VERSION) ?: "unknown"
            Log.i("FractalDrift", "GL_DEVICE vendor=$vendor renderer=$rendererName version=$version shading=$shadingVersion")
            stage = "setting initial GL state"
            GLES30.glClearColor(0.015f, 0.025f, 0.055f, 1f)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            stage = "compiling vertex and fragment shaders and linking program"
            program = linkProgram(VERTEX, FRAGMENT)
            stage = "checking linked fractal program"
            check(program != 0) { "Shader linker returned program 0" }
            val glError = GLES30.glGetError()
            check(glError == GLES30.GL_NO_ERROR) { "OpenGL error after shader setup: 0x${glError.toString(16)}" }
            // Preserve the monotonic scene clock when Android recreates the EGL context.
            // The SceneDirector survives this callback; resetting only startNs would rewind
            // shader time while leaving its cycle/deck at the old position, stalling rotation.
            if (startNs == 0L) {
                startNs = System.nanoTime()
                Log.i("FractalDrift", "SCENE_CLOCK initialized=1")
            } else {
                Log.i("FractalDrift", "GL_CONTEXT_RECREATED scene_clock_preserved=1")
            }
            Log.i("FractalDrift", "REALM_SESSION seed=${sessionSeed.seed} openingSpecies=${sessionSeed.openingSpecies}")
        } catch (t: Throwable) {
            program = 0
            val detail = "Fractal initialization failed during $stage: ${t.javaClass.simpleName}: ${t.message ?: "no exception message"}"
            Log.e("FractalDrift", detail + "\n" + Log.getStackTraceString(t), t)
            onFailure(detail, t)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(1, w)
        height = max(1, h)
        try {
            GLES30.glViewport(0, 0, width, height)
        } catch (t: Throwable) {
            if (!drawFailureReported) {
                drawFailureReported = true
                Log.e("FractalDrift", "Fractal surface setup failed", t)
                onFailure("The fractal surface could not be configured.", t)
            }
        }
    }
    private var drawFailureReported = false

    override fun onDrawFrame(gl: GL10?) {
        try {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (program == 0) return
        val nowNs = System.nanoTime()
        val t = (nowNs - startNs) / 1_000_000_000f
        val sceneFrame = sceneDirector.sample(t)
        if (sceneFrame.cycle != lastSceneDirectorCycle) {
            val sceneName = when (sceneFrame.sceneType) {
                0 -> "FRACTAL"
                1 -> "KALEIDOSCOPE"
                2 -> "NEURAL"
                3 -> "MATHEMATICAL_ATLAS"
                else -> "NEON_DIMENSIONS"
            }
            val familyName = if (sceneFrame.sceneType == 4) when (sceneFrame.familyId) {
                0 -> "NEON_CRYSTAL_CATHEDRAL"
                1 -> "PLASMA_SILK"
                2 -> "HYPERBOLIC_NEON"
                else -> "LIVING_NEON_LATTICE"
            } else if (sceneFrame.sceneType == 3) when (sceneFrame.familyId) {
                25 -> "CLIFFORD_ATTRACTOR"
                26 -> "SAMILA_TRANSFORMS"
                27 -> "TESLA_ELECTRIC_GARDEN"
                28 -> "CRYSTAL_BLOOM"
                29 -> "HARMONIC_SCULPTURE"
                30 -> "PRISMATIC_FLOW_RIBBONS"
                31 -> "LIQUID_TOPOGRAPHY"
                32 -> "MAURER_ROSE_GARDEN"
                33 -> "GLASS_BEAD_CONSTELLATIONS"
                34 -> "LIQUID_LINE_SCULPTURES"
                35 -> "PRISMATIC_WAVE_GARDENS"
                36 -> "ORBITAL_BEAD_MANDALAS"
                37 -> "NEURAL_LIGHT_WEBS"
                38 -> "LUMINOUS_FILAMENT_TRAILS"
                39 -> "CHLADNI_CYMATIC_PLATES"
                40 -> "FOURIER_EPICYCLE_LOOM"
                41 -> "TRUCHET_LABYRINTH_WEAVE"
                42 -> "KOLAM_LOOP_GARDENS"
                43 -> "CELTIC_LIGHT_KNOTWORK"
                44 -> "KOCH_SNOWLACE"
                45 -> "CLIFFORD_CONSTELLATIONS"
                46 -> "AURORA_TIDES"
                47 -> "VORONOI_NEBULA"
                48 -> "DE_JONG_SILK"
                49 -> "AIZAWA_NEBULA"
                50 -> "CRYSTAL_COLONIES"
                51 -> "ORGANIC_MORPHOGENESIS"
                52 -> "LIVING_CHEMISTRY"
                53 -> "NEWTONS_DREAM"
                54 -> "QUASICRYSTAL_GARDENS"
                55 -> "PHYSARUM_NETWORKS"
                56 -> "BELOUSOV_ZHABOTINSKY_WAVES"
                57 -> "HYPERBOLIC_REALMS"
                58 -> "MOIRE_OCEANS"
                59 -> "STARSHIP_PASSAGE"
                60 -> "AMOEBA_BLOOM"
                61 -> "LIQUID_MEMBRANES"
                62 -> "GIELIS_GARDENS"
                63 -> "SUPERELLIPSE_SCULPTURES"
                64 -> "LEMNISCATE_WORLDS"
                65 -> "PARAMETRIC_PETALS"
                66 -> "MINERAL_GENESIS"
                67 -> "OPAL_ARCHITECTURE"
                68 -> "DENDRITIC_MINERALS"
                69 -> "CHROMATIC_FLUIDITY"
                70 -> "NEBULA_SMOKE"
                71 -> "LIVING_SWARMS"
                72 -> "MAGNETIC_BLOOM"
                73 -> "GRAVITY_WELLS"
                74 -> "LIQUID_MARBLE"
                75 -> "JULIA_BLOOM"
                76 -> "QUATERNION_DREAMS"
                77 -> "RECURSIVE_GARDENS"
                78 -> "HYPERBOLIC_BLOOM"
                79 -> "TOPOLOGICAL_SILK"
                80 -> "STRANGE_ATTRACTOR_GARDENS"
                81 -> "PI_CONSTELLATIONS"
                82 -> "FIBONACCI_BLOOMFIELDS"
                83 -> "INTERFERENCE_DREAMS"
                84 -> "CHROMATIC_POINTILLISM"
                85 -> "MATHEMATICAL_PIGMENTS"
                86 -> "CHAOTIC_ORBITS"
                87 -> "WORMHOLE_CROSSING"
                88 -> "AURORA_GATEWAY"
                89 -> "NEBULA_CANYON_FLIGHT"
                90 -> "RINGWORLD_APPROACH"
                91 -> "CRYSTAL_PORTAL_DRIFT"
                92 -> "CELESTIAL_ARCHIPELAGO"
                93 -> "QUANTUM_HORIZON"
                94 -> "ENDLESS_STAIRWAY"
                95 -> "OUCHI_DEPTH_MIRAGE"
                96 -> "PERIPHERAL_DRIFT_HALO"
                97 -> "IMPOSSIBLE_ARCHWAY"
                0 -> "HYPERBOLIC_TESSELLATION"
                1 -> "APERIODIC_TILING"
                2 -> "MODULO_GARDEN"
                3 -> "ATTRACTOR_FIELD"
                4 -> "APOLLONIAN_GASKET"
                5 -> "MATHEMATICAL_GROWTH"
                6 -> "PHYLLOTAXIS"
                7 -> "GUILLOCHE"
                8 -> "MOBIUS_FORMS"
                9 -> "CELLULAR_FORMS"
                10 -> "INTERFERENCE"
                11 -> "FLOWING_FBM"
                12 -> "VORONOI_CRYSTAL"
                13 -> "REACTION_DIFFUSION"
                14 -> "CELLULAR_AUTOMATA"
                15 -> "STOCHASTIC_LSYSTEM"
                16 -> "DOMAIN_WARP"
                17 -> "HYBRID_PROCEDURAL"
                18 -> "PERLIN_RIBBONS"
                19 -> "DELAUNAY"
                20 -> "BOID_SWARM"
                21 -> "LIVING_CORAL"
                22 -> "COSMIC_CURRENTS"
                23 -> "CHAOTIC_SILK"
                24 -> "NEURAL_GARDEN"
                98 -> "SPECTRUM_PRISM"
                99 -> "HARMONIC_BLOOM"
                100 -> "LIVING_SPECTROGRAM"
                101 -> "FREQUENCY_MOUNTAINS"
                102 -> "RESONANCE_RINGS"
                103 -> "HARMONIC_CRYSTALS"
                104 -> "LIQUID_FREQUENCIES"
                105 -> "SPECTRUM_MANDALA"
                106 -> "TRIAD_BLOOM"
                107 -> "SPECTRAL_TOPOGRAPHY"
                108 -> "RESONANCE_CELLS"
                else -> "ATLAS_${sceneFrame.familyId}"
            } else "${sceneName}_${sceneFrame.familyId}"
            val cameraProfile = when {
                sceneFrame.sceneType == 3 -> "ATLAS_WIDE"
                sceneFrame.sceneType == 4 -> "NEON"
                else -> "EXPLORATORY"
            }
            Log.i("FractalDrift", "SCENE_DIRECTOR cycle=${sceneFrame.cycle} type=$sceneName family=$familyName id=${sceneFrame.familyId} profile=$cameraProfile variant=${sceneFrame.structuralVariant} selection=EQUAL_SEVEN_FAMILY_DECK")
            lastSceneDirectorCycle = sceneFrame.cycle
        }
        val audio = if (audioReactive) FractalAudioBus.snapshot()
            else FractalAudioBus.Snapshot(0f, 0f, 0f, 0f)
        val audioDt = if (lastAudioSampleNs == 0L) 0.016f
            else ((nowNs - lastAudioSampleNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastAudioSampleNs = nowNs
        // One global sensitivity control scales every band. Low is deliberately
        // restrained so music colors and gently shapes the world without bouncing it.
        val sensitivity = audioSensitivity.coerceIn(0.12f, 6.00f)
        val sensitivityRatio = (sensitivity - 0.12f) / 5.88f
        val spectrumSensitivity = kotlin.math.sqrt(((sensitivity - 0.08f) / 2.92f).coerceIn(0f, 1f))
        val touchSensitivity = 0.70f + ((sensitivity - 0.12f) / 5.88f).coerceIn(0f, 1f) * 1.05f
        val spectrumFrame = LuminousSpectrumBus.snapshot(spectrumSensitivity)
        val spectrumLive = audioReactive && spectrumFrame.rms > 0.000025f
        // Smooth every one of the 24 logarithmic bands before it reaches the shader.
        // Faster bass attack preserves musical impact; progressively softer high-band
        // attack and 350–590 ms release keep lines and fine detail from chattering.
        for (i in 0 until 24) {
            val target = if (spectrumLive) spectrumFrame.bands.getOrElse(i) { 0f }.coerceIn(0f, 1f) else 0f
            val attackRate = when (i) {
                in 0..3 -> 12.0f
                in 4..7 -> 10.5f
                in 8..11 -> 9.0f
                in 12..15 -> 7.8f
                in 16..19 -> 6.8f
                else -> 5.8f
            }
            val releaseRate = when (i) {
                in 0..3 -> 5.0f
                in 4..7 -> 4.6f
                in 8..11 -> 4.2f
                in 12..15 -> 3.8f
                in 16..19 -> 3.4f
                else -> 3.0f
            }
            val rate = if (target > smoothSpectrumBands[i]) attackRate else releaseRate
            val blend = 1f - kotlin.math.exp(-rate * audioDt)
            smoothSpectrumBands[i] += (target - smoothSpectrumBands[i]) * blend
        }
        // Four independent transient envelopes from spectrum bins 0-23
        for (group in 0 until 4) {
            val first = group * 6
            var energy = 0f
            for (i in first until first + 6) {
                energy += spectrumFrame.bands.getOrElse(i) { 0f }
            }
            energy /= 6f
            val rise = (energy - previousTransientEnergy[group]).coerceAtLeast(0f)
            previousTransientEnergy[group] = energy
            val hit = ((rise - 0.008f) * 10f).coerceIn(0f, 1f)
            transientEnvelope[group] = maxOf(
                hit,
                transientEnvelope[group] * kotlin.math.exp(-audioDt * 5.0f)
            )
        }
        val sparkEnergy = maxOf(smoothSpectrumBands[20], smoothSpectrumBands[21], smoothSpectrumBands[22], smoothSpectrumBands[23])
        if (spectrumLive && sparkEnergy > 0.065f && previousSparkEnergy < 0.045f && nowNs >= nextSparkAllowedNs) {
            sparkTarget = 1f
            nextSparkAllowedNs = nowNs + 950_000_000L
        }
        previousSparkEnergy = sparkEnergy
        sparkTarget *= kotlin.math.exp(-audioDt * 3.0f)
        sparkEnvelope += (sparkTarget - sparkEnvelope) *
            (1f - kotlin.math.exp(-audioDt * 9.0f))
        smoothBass = smoothAudioBand(smoothBass, audio.bass * sensitivity, audioDt)
        smoothMids = smoothAudioBand(smoothMids, audio.mids * sensitivity, audioDt)
        smoothHighs = smoothAudioBand(smoothHighs, audio.highs * sensitivity, audioDt)
        // Beat transients are heavily damped at every setting; they should never
        // cause a visible jump or pulse that overwhelms the fractal.
        val rawBass = (audio.bass * sensitivity).coerceIn(0f, 1f)
        val bassRise = (rawBass - previousRawBass).coerceAtLeast(0f)
        previousRawBass = rawBass
        val beatAttack = (bassRise * 2.15f).coerceIn(0f, 0.42f)
        beatEnvelope = maxOf(beatAttack, beatEnvelope * kotlin.math.exp(-audioDt * 2.8f))
        if (nowNs - lastAudioLogNs >= 5_000_000_000L) {
            lastAudioLogNs = nowNs
            Log.i(
                "FractalDrift",
                "AUDIO_BANDS enabled=$audioReactive raw=${audio.bass},${audio.mids},${audio.highs} " +
                    "smoothed=$smoothBass,$smoothMids,$smoothHighs sensitivity=$sensitivity beat=$beatEnvelope"
            )
        }

        cameraYaw += (targetYaw - cameraYaw) * 0.035f
        cameraPitch += (targetPitch - cameraPitch) * 0.035f
        // Process a bounded number of touch requests per frame.
        // This prevents a burst of movement events from monopolizing
        // the GL thread and creating sudden rendering stalls.
        var drainedThisFrame = 0

        while (drainedThisFrame < 1) {
            val request = synchronized(pendingSeeds) {
                val next = pendingSeeds.poll()
                if (next != null) {
                    pendingSeedCount.decrementAndGet()
                    synchronized(seeds) {
                        // Exactly one touch-created object may exist at a time.
                        seeds.clear()
                        seeds.add(Seed(next.x, next.y, t, next.kind))
                    }
                }
                next
            } ?: break
            drainedThisFrame++
        }
        synchronized(seeds) { seeds.removeAll { t - it.born > 6.2f } }
        GLES30.glUseProgram(program)
        quad.position(0)
        val pos=GLES30.glGetAttribLocation(program,"aPosition")
        check(pos >= 0) { "Required fractal vertex attribute aPosition is missing" }
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos,2,GLES30.GL_FLOAT,false,0,quad)
        uniform1f("uTime",t); uniform2f("uResolution",width.toFloat(),height.toFloat())
        uniform3f("uAudio", smoothBass, smoothMids, smoothHighs)
        for (i in 0 until 24) spectrumPacked[i] = smoothSpectrumBands[i]
        uniform1f("uSparkPulse", sparkEnvelope.coerceIn(0f, 1f))
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(program, "uSpectrum[0]"), 6, spectrumPacked, 0)
        uniform4f("uSpectrumMotion", if (spectrumLive) spectrumFrame.beat else 0f,
            if (spectrumLive) spectrumFrame.spectralFlux else 0f,
            if (spectrumLive) spectrumFrame.centroid else 0f,
            if (spectrumLive) spectrumFrame.rms else 0f)
        uniform1f("uBeat", beatEnvelope)
        // Explicitly share the user's global audio-sensitivity setting with touch effects.
        uniform1f("uTouchSensitivity", touchSensitivity)
        uniform1f("uPalette", if (neonDimensionsEnabled) 7f else colorScheme.toFloat())
        uniform1f("uWorldSeed", worldSeed)
        uniform4f(
            "uAtlasScene",
            sceneFrame.sceneType.toFloat(),
            sceneFrame.familyId.toFloat(),
            sceneFrame.visibility,
            sceneFrame.structuralVariant
        )
        uniform1f("uSceneInterval", sceneIntervalSeconds.coerceIn(8f, 30f))
        uniform1f("uScenePhase", sceneFrame.phase)
        uniform1f("uSceneCycle", sceneFrame.cycle.toFloat())
        uniform1f("uOpeningSpecies", sessionSeed.openingSpecies.toFloat())
        uniform1f("uDesignSeed", sceneFrame.designSeed)
        uniform1f("uThermalLevel", thermalStatus.toFloat())
        uniform1f("uMood",mood.toFloat())
        uniform4f("uBandTransient", transientEnvelope[0], transientEnvelope[1], transientEnvelope[2], transientEnvelope[3])
        uniform4f(
            "uCamera",
            cameraYaw,
            cameraPitch,
            0.22f * kotlin.math.sin(t * 0.105f + worldSeed * 5.7f),
            0.24f * kotlin.math.cos(t * 0.087f + worldSeed * 3.9f)
        )
        val releaseAge = if (sculptHeld || sculptReleaseNs == 0L) 0f
            else ((nowNs - sculptReleaseNs) / 1_000_000_000f).coerceAtLeast(0f)
        val sculptTarget = if (sculptHeld) 1f else (1f - releaseAge / 1.65f).coerceIn(0f, 1f)
        smoothSculptStrength += (sculptTarget - smoothSculptStrength) *
            (1f - kotlin.math.exp(-audioDt * if (sculptTarget > smoothSculptStrength) 15f else 3.2f))
        uniform4f("uTouch", sculptX, sculptY, sculptDragX, sculptDragY)
        uniform1f("uTouchStrength", smoothSculptStrength)
        val packed=FloatArray(40)
        for (i in 0 until 10) packed[i*4+2] = -1f
        synchronized(seeds) {
            seeds.asReversed().take(1).forEachIndexed { i,s -> packed[i*4]=s.x; packed[i*4+1]=s.y; packed[i*4+2]=t-s.born; packed[i*4+3]=s.kind }
        }
        val creation = synchronized(seeds) {
            seeds.lastOrNull {
                it.kind.toInt() == 2 &&
                    ((kotlin.math.floor(it.kind * 1000f + 0.5f).toInt() - 2002) % 36) == 0
            }
        }

        if (creation != null && t - creation.born < 30f) {
            uniform4f(
                "uCreation",
                creation.x,
                creation.y,
                t - creation.born,
                1f
            )
        } else {
            uniform4f(
                "uCreation",
                0.5f,
                0.5f,
                -1f,
                0f
            )
        }

        GLES30.glUniform4fv(GLES30.glGetUniformLocation(program,"uSeeds[0]"),10,packed,0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP,0,4)
            GLES30.glDisableVertexAttribArray(pos)
        } catch (t: Throwable) {
            if (!drawFailureReported) {
                drawFailureReported = true
                Log.e("FractalDrift", "Fractal frame rendering failed", t)
                onFailure("The fractal renderer encountered a graphics error.", t)
            }
        }
    }
    private fun smoothAudioBand(current: Float, raw: Float, dt: Float): Float {
        val target = raw.coerceIn(0f, 1f)
        val rate = if (target > current) 2.6f else 0.72f
        val blend = 1f - kotlin.math.exp(-rate * dt)
        return (current + (target - current) * blend).coerceIn(0f, 1f)
    }

    fun release() {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
    }
    fun enqueueSeed(x: Float, y: Float, kind: Float) {
        // The touch contract is one pending spawn and one live object, never a burst.
        synchronized(pendingSeeds) {
            if (pendingSeedCount.get() >= 1) return
            pendingSeedCount.incrementAndGet()
            pendingSeeds.offer(
                SeedRequest(
                    x.coerceIn(0f, 1f),
                    y.coerceIn(0f, 1f),
                    kind
                )
            )
        }
    }

    fun onGesture(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        phase: Int
    ) {
        when (phase) {
            0 -> {
                sculptX = x
                sculptY = y
                sculptDragX = 0f
                sculptDragY = 0f
                sculptHeld = true
                sculptReleaseNs = 0L
                // Replace any prior touch object immediately. Clear both the GL-thread
                // seed and queued requests so rapid taps can never accumulate a cluster.
                synchronized(pendingSeeds) {
                    pendingSeeds.clear()
                    pendingSeedCount.set(0)
                }
                synchronized(seeds) { seeds.clear() }
                // Finger-down remains exclusively a live warp gesture. Choose one
                // bounded touch outcome now; the one object is created only on ACTION_UP.
                // Thirty-six equally likely outcomes are dealt from a shuffled no-repeat bag:
                // Tesla, ten established effects, ten compact scene-aware designs, and fifteen new mathematical-art events.
                // The packed seed stores style*36 + outcome in its fractional digits.
                val touchRealm = nextTouchOutcome()
                val touchStyle = Random.nextInt(0, 10)
                pendingTouchKind = 2.002f + touchStyle * 0.036f + touchRealm * 0.001f

                // Directional surprises remain, but happen less often
                // and use smaller, gentler camera adjustments.
                val steeringChoice = Random.nextFloat()

                if (steeringChoice < 0.16f) {
                    targetYaw = (
                        targetYaw +
                        if (Random.nextBoolean()) 0.24f else -0.24f
                    ).coerceIn(-0.85f, 0.85f)
                } else if (steeringChoice < 0.30f) {
                    targetPitch = (
                        targetPitch +
                        if (Random.nextBoolean()) 0.24f else -0.24f
                    ).coerceIn(-0.70f, 0.70f)
                }
            }

            1 -> {
                // Dragging now sculpts the actual fractal coordinates as well as
                // retaining the existing gentle camera steering behavior.
                sculptX = x
                sculptY = y
                sculptDragX = (sculptDragX + dx * 2.8f).coerceIn(-0.9f, 0.9f)
                sculptDragY = (sculptDragY - dy * 2.8f).coerceIn(-0.9f, 0.9f)
                sculptHeld = true
                // Smooth accumulated directional steering.
                targetYaw = (targetYaw + dx * 1.45f)
                    .coerceIn(-0.85f, 0.85f)

                targetPitch = (targetPitch - dy * 1.65f)
                    .coerceIn(-0.70f, 0.70f)
            }

            2 -> {
                // ACTION_UP: finish the warp, then create exactly one fractal at
                // the release point. No seed exists during the held/dragging phase.
                sculptX = x
                sculptY = y
                sculptHeld = false
                sculptReleaseNs = System.nanoTime()
                enqueueSeed(x, y, pendingTouchKind)
                // Preserve the current heading after release.
            }

            3 -> {
                // ACTION_CANCEL: end the live warp without creating a fractal.
                sculptX = x
                sculptY = y
                sculptHeld = false
                sculptReleaseNs = System.nanoTime()
            }
        }
    }

    private fun uniform1f(n:String,v:Float)=GLES30.glUniform1f(GLES30.glGetUniformLocation(program,n),v)
    private fun uniform2f(n:String,a:Float,b:Float)=GLES30.glUniform2f(GLES30.glGetUniformLocation(program,n),a,b)
    private fun uniform3f(n:String,a:Float,b:Float,c:Float)=GLES30.glUniform3f(GLES30.glGetUniformLocation(program,n),a,b,c)

    private fun uniform4f(
        n: String,
        a: Float,
        b: Float,
        c: Float,
        d: Float
    ) = GLES30.glUniform4f(
        GLES30.glGetUniformLocation(program, n),
        a, b, c, d
    )

    private fun compile(type: Int, src: String, label: String): Int {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "$label shader: glCreateShader returned 0 (GL error 0x${GLES30.glGetError().toString(16)})" }
        // Android GPU drivers require #version to be the first physical line.
        // Kotlin raw strings/indentation can leave a leading newline, whitespace,
        // or BOM; comments before #version are also not accepted by some drivers.
        val cleanSource = src.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val sourceLines = cleanSource.lines()
        val versionIndex = sourceLines.indexOfFirst { it.trimStart().startsWith("#version") }
        check(versionIndex >= 0) { "$label shader source is missing its #version directive" }
        val versionDirective = sourceLines[versionIndex].trimStart()
        val normalizedSource = (listOf(versionDirective) +
            sourceLines.filterIndexed { index, _ -> index != versionIndex }
        ).joinToString("\n")
        check(normalizedSource.startsWith("#version")) {
            "$label shader #version directive was not normalized to the first line"
        }
        GLES30.glShaderSource(shader, normalizedSource)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            val log = "$label shader compilation failed. GL error=0x${GLES30.glGetError().toString(16)}. Compiler log: $info"
            GLES30.glDeleteShader(shader)
            throw IllegalStateException(log)
        }
        Log.i("FractalDrift", "$label shader compiled successfully")
        return shader
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        var vertexShader = 0
        var fragmentShader = 0
        var linkedProgram = 0
        try {
            vertexShader = compile(GLES30.GL_VERTEX_SHADER, vertexSource, "Vertex")
            fragmentShader = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource, "Fragment")
            linkedProgram = GLES30.glCreateProgram()
            check(linkedProgram != 0) { "glCreateProgram returned 0 (GL error 0x${GLES30.glGetError().toString(16)})" }
            GLES30.glAttachShader(linkedProgram, vertexShader)
            GLES30.glAttachShader(linkedProgram, fragmentShader)
            GLES30.glLinkProgram(linkedProgram)
            val status = IntArray(1)
            GLES30.glGetProgramiv(linkedProgram, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                throw IllegalStateException("Fractal program link failed. GL error=0x${GLES30.glGetError().toString(16)}. Linker log: ${GLES30.glGetProgramInfoLog(linkedProgram)}")
            }
            Log.i("FractalDrift", "Fractal shader program linked successfully (program=$linkedProgram)")
            return linkedProgram
        } catch (t: Throwable) {
            if (linkedProgram != 0) GLES30.glDeleteProgram(linkedProgram)
            throw t
        } finally {
            if (vertexShader != 0) GLES30.glDeleteShader(vertexShader)
            if (fragmentShader != 0) GLES30.glDeleteShader(fragmentShader)
        }
    }

    companion object {
        private const val VERTEX = """    #version 300 es
    in vec2 aPosition;
    out vec2 vUv;
    void main(){ vUv=aPosition*0.5+0.5; gl_Position=vec4(aPosition,0.0,1.0); }
"""
        private const val FRAGMENT_PART_A = """            #version 300 es
            precision highp float;
            precision highp int;
            in vec2 vUv; out vec4 fragColor;
            uniform float uTime;
            uniform vec2 uResolution;
            uniform vec3 uAudio;
            uniform vec4 uSpectrum[6]; // 24 logarithmic spectral bands
            uniform vec4 uSpectrumMotion; // beat, spectral flux, centroid, PCM RMS
            uniform float uBeat;
            uniform float uSparkPulse;
            uniform float uTouchSensitivity;
            uniform float uWorldSeed;
            uniform float uOpeningSpecies;
            uniform float uThermalLevel;
            uniform float uMood;
            uniform float uPalette;
            uniform vec4 uAtlasScene;  // scene type, family id, scene visibility, structural variant
            uniform float uSceneInterval;
            uniform float uScenePhase;
            uniform float uSceneCycle;
            uniform vec4 uSeeds[10];
            uniform vec4 uCamera;
            uniform vec4 uCreation;
            uniform float uDesignSeed;
            uniform vec4 uBandTransient;
            uniform vec4 uTouch; // normalized center + accumulated drag vector
            uniform float uTouchStrength;
            const float PI=3.14159265359;

            float hash21(vec2 p){
                p=fract(p*vec2(123.34,456.21)); p+=vec2(dot(p,p+vec2(45.32)));
                return fract(p.x*p.y);
            }
            float worldHash(float x){return fract(sin(x*127.1+uWorldSeed*311.7)*43758.5453);}
            vec2 cmul(vec2 a,vec2 b){return vec2(a.x*b.x-a.y*b.y,a.x*b.y+a.y*b.x);}
            vec2 cdiv(vec2 a,vec2 b){float d=max(dot(b,b),0.000025);return vec2(a.x*b.x+a.y*b.y,a.y*b.x-a.x*b.y)/d;}
            vec2 cpow3(vec2 z){return cmul(cmul(z,z),z);}
            vec2 cpow4(vec2 z){vec2 z2=cmul(z,z);return cmul(z2,z2);}
            vec2 cpow5(vec2 z){return cmul(cpow4(z),z);}
            vec2 cpow8(vec2 z){vec2 z4=cpow4(z);return cmul(z4,z4);}
            vec2 csin2(vec2 z){float y=clamp(z.y,-3.5,3.5);float e=exp(y);float invE=1.0/e;return vec2(sin(z.x)*(e+invE)*0.5,cos(z.x)*(e-invE)*0.5);}
            vec2 ccos2(vec2 z){float y=clamp(z.y,-3.5,3.5);float e=exp(y);float invE=1.0/e;return vec2(cos(z.x)*(e+invE)*0.5,-sin(z.x)*(e-invE)*0.5);}
            vec2 cexp2(vec2 z){float ex=exp(clamp(z.x,-3.0,3.0));return ex*vec2(cos(z.y),sin(z.y));}
            vec2 rot2(vec2 p,float a){float c=cos(a),s=sin(a);return mat2(c,-s,s,c)*p;}
            float segmentDistance(vec2 p,vec2 a,vec2 b){
                vec2 ab=b-a;
                float h=clamp(dot(p-a,ab)/max(dot(ab,ab),0.00001),0.0,1.0);
                return length(p-(a+ab*h));
            }
            float roundedBoxDistance(vec2 p,vec2 halfSize,float radius){
                vec2 q=abs(p)-halfSize+vec2(radius);
                return length(max(q,vec2(0.0)))+min(max(q.x,q.y),0.0)-radius;
            }
            // Historical Tesla touch geometry from Touch Music, Exit Animation &
            // Tesla Species v6 (1.24.41/code74), retained without the later three-bolt overlay.
            float originalTeslaRadialField(vec2 p,float phase){
                float radius=max(length(p),0.0001);
                float angle=atan(p.y,p.x);
                float sectors=9.0;
                float sectorAngle=6.2831853/sectors;
                float folded=abs(mod(angle+sectorAngle*0.5,sectorAngle)-sectorAngle*0.5);
                float radialPhase=log(radius+0.12)*5.4-phase*0.42;
                float trunk=abs(folded-(0.055+0.030*sin(radialPhase*1.55)));
                float branchWave=abs(sin(radialPhase*2.15+folded*sectors*2.65+
                    sin(radialPhase*3.1+phase)*0.48));
                float branch=abs(branchWave-0.22);
                float fork=abs(sin(radialPhase*1.35-folded*sectors*1.25+phase*0.35));
                float filament=min(trunk*1.55,branch*0.58+trunk*0.42);
                filament=min(filament,fork*0.32+trunk*0.48);
                return filament;
            }
            int engineForPreset(int preset){
                if(preset==0) return 5;
                if(preset==1) return 0;
                if(preset==2) return 1;
                if(preset==3) return 6;
                if(preset==4) return 3;
                if(preset==5) return 3;
                if(preset==6) return 0;
                if(preset==7) return 0;
                if(preset==8) return 0;
                if(preset==9) return 6;
                if(preset==10) return 6;
                if(preset==11) return 1;
                if(preset==12) return 11;
                if(preset==13) return 12;
                if(preset==14) return 20;
                if(preset==15) return 2;
                if(preset==16) return 7;
                if(preset==17) return 7;
                if(preset==18) return 7;
                if(preset==19) return 16;
                if(preset==20) return 21;
                if(preset==21) return 21;
                if(preset==22) return 10;
                if(preset==23) return 10;
                if(preset==24) return 1;
                if(preset==25) return 22;
                if(preset==26) return 15;
                if(preset==27) return 6;
                if(preset==28) return 6;
                if(preset==29) return 2;
                if(preset==30) return 7;
                if(preset==31) return 8;
                if(preset==32) return 9;
                if(preset==33) return 11;
                if(preset==34) return 12;
                if(preset==35) return 23;
                if(preset==36) return 24;
                if(preset==37) return 23;
                if(preset==38) return 25;
                if(preset==39) return 26;
                if(preset==40) return 20;
                if(preset==41) return 20;
                if(preset==42) return 20;
                if(preset==43) return 27;
                if(preset==44) return 28;
                if(preset==45) return 10;
                if(preset==46) return 17;
                if(preset==47) return 18;
                if(preset==48) return 29;
                if(preset==49) return 30;
                if(preset==50) return 13;
                if(preset==51) return 31;
                if(preset==52) return 32;
                if(preset==53) return 22;
                if(preset==54) return 4;
                if(preset==55) return 15;
                if(preset==56) return 14;
                if(preset==57) return 33;
                if(preset==58) return 33;
                if(preset==59) return 34;
                if(preset==60) return 35;
                if(preset==61) return 5;
                if(preset==62) return 36;
                if(preset==63) return 36;
                if(preset==64) return 36;
                if(preset==65) return 36;
                if(preset==66) return 36;
                if(preset==67) return 37; // Barnsley Fern IFS
                if(preset==68) return 38; // Heighway Dragon
                if(preset==69) return 39; // Koch Snowflake
                if(preset==70) return 40; // Sierpinski Triangle
                if(preset==71) return 41; // Lorenz Butterfly projection
                if(preset==72) return 42; // Fibonacci / Romanesco growth
                if(preset==73) return 43; // Organic Lightning / River Delta
                if(preset==74) return 44; // Julia Set variant
                return 5;
            }
            float variantForPreset(int preset){
                // Stable, preset-specific parameter variation; never changes per frame.
                return float(preset);
            }

            int speciesForCycle(int cycle){
                int opening=int(uOpeningSpecies+0.5);
                if(cycle==0)return opening;
                int step=worldHash(19.7)<0.5?1:3;
                return (opening+cycle*step)%4;
            }

            // Eight added, bounded 2D mathematical families. Each is an analytic or
            // fixed-iteration screen-plane field; none uses 3D geometry or raymarching.
            vec3 addedFractalField(vec2 p,int engine,float phase,float variant){
                float r=max(length(p),0.0001), a=atan(p.y,p.x), d=1.0, v=0.0;
                if(engine==37){ // Barnsley fern: inverse-IFS-inspired leaf/vein field
                    float leaf=abs(sin(a*5.0+log(r+0.12)*3.2+phase*0.018));
                    float stem=abs(p.x-0.13*sin(p.y*5.0+phase*0.012));
                    float branch=abs(sin(p.y*8.0+a*2.0+phase*0.01));
                    v=max(exp(-leaf*24.0)*exp(-stem*8.0),exp(-branch*22.0)*exp(-stem*5.0));
                }else if(engine==38){ // Heighway Dragon: seven deterministic complex folds
                    vec2 z=p*0.78;
                    for(int i=0;i<7;i++){ z=abs(z); z=vec2(z.x-z.y,z.x+z.y)*0.70710678; z+=vec2(0.035*sin(phase*0.01+float(i)),0.018); }
                    d=abs(z.x*z.y); v=exp(-d*(42.0+variant*8.0));
                }else if(engine==39){ // Koch snowflake: six bounded triangular edge folds
                    vec2 z=p*1.25;
                    for(int i=0;i<6;i++){ float sector=1.04719755; float aa=atan(z.y,z.x); aa=abs(mod(aa+sector*0.5,sector)-sector*0.5); z=length(z)*vec2(cos(aa),sin(aa)); z=rot2(z,0.11); z*=1.19; }
                    d=abs(z.y); v=exp(-d*48.0)*exp(-abs(length(p)-0.52)*2.2);
                }else if(engine==40){ // Sierpinski triangle: six recursive triangle folds
                    vec2 z=p*1.45+vec2(0.5,0.42);
                    for(int i=0;i<6;i++){ z=abs(z); if(z.x<z.y) z=z.yx; z=z*2.0-vec2(1.0,0.72); }
                    d=abs(z.x+z.y-0.18); v=exp(-d*34.0);
                }else if(engine==41){ // Lorenz butterfly: low-cost 2D projected lobe field
                    float wing=abs(sin(a*2.0+0.32*sin(r*5.0-phase*0.012)));
                    float lobe=abs(r-(0.34+0.18*wing+0.045*sin(a*6.0+phase*0.01)));
                    v=exp(-lobe*42.0)*(0.65+0.35*wing);
                }else if(engine==42){ // Fibonacci / Romanesco: phyllotactic recursive florets
                    float best=1.0;
                    for(int i=0;i<24;i++){ float fi=float(i); float aa=fi*2.3999632+phase*0.008; float rr=0.055*sqrt(fi); vec2 c=rr*vec2(cos(aa),sin(aa)); best=min(best,length(p-c)); }
                    v=exp(-best*(48.0+variant*12.0));
                }else if(engine==43){ // Organic lightning / river delta: bounded branching veins
                    float best=1.0;
                    for(int i=0;i<7;i++){ float fi=float(i); float y=-0.72+fi*0.21; vec2 a0=vec2(0.06*sin(phase*0.01+fi),y); vec2 b0=a0+vec2(0.17*sin(fi*1.7+phase*0.006),0.23); best=min(best,segmentDistance(p,a0,b0)); vec2 m=(a0+b0)*0.5; best=min(best,segmentDistance(p,m,m+vec2(-0.16,0.13))); best=min(best,segmentDistance(p,m,m+vec2(0.16,0.13))); }
                    v=exp(-best*58.0);
                }else{ // Julia Set: quadratic complex iteration with moving bounded constant
                    vec2 z=p*0.88, jc=vec2(-0.21+0.10*cos(phase*0.012),0.66+0.08*sin(phase*0.009)); float trap=1.0;
                    for(int i=0;i<20;i++){ z=cmul(z,z)+jc; trap=min(trap,abs(length(z)-0.72)); if(dot(z,z)>36.0) break; }
                    v=exp(-trap*30.0);
                }
                return vec3(1.0-clamp(v,0.0,1.0),d,0.0);
            }

            // 44 bounded 2D engine variants dispatched by the 75-preset catalog.
            // Every branch operates on complex coordinates in the plane; there is no
            // geometry, depth buffer, perspective projection or 3D raymarching.
            vec3 fractalField(vec2 c,int family,float phase){
                float seedCentered = uDesignSeed - 0.5;
                float seedAngle = seedCentered * 0.018;
                float seedScale = 1.0 + seedCentered * 0.012;

                float seedCos = cos(seedAngle);
                float seedSin = sin(seedAngle);

                mat2 seedRotation = mat2(
                    seedCos, -seedSin,
                    seedSin, seedCos
                );

                c = seedRotation * (c * seedScale);

                int engine=engineForPreset(family); float variant=variantForPreset(family);
                if(engine>=37 && engine<=44) return addedFractalField(c,engine,phase,variant);
                vec2 z=(engine==4||engine==6||engine==14||engine==15||engine==16||engine==20||engine==21||engine==22||engine==27||engine==28||engine==31||engine==32||engine==33||engine==34||engine==35||engine==36)?c:vec2(0.0);
                vec2 oldZ=vec2(0.0), olderZ=vec2(0.0);
                vec2 juliaC=vec2(-0.21+0.13*cos(phase*0.71+variant*1.731),0.67+0.12*sin(phase*0.53+variant*2.117));
                float trap=4.0, escaped=0.0, smoothIter=0.0;
                float presetAngle=mod(variant*2.3999632,6.2831853);
                float presetHash=worldHash(variant*5.173+13.9);
                c=rot2(c,presetAngle*0.24);
                c=c*(0.84+0.32*presetHash)+vec2(
                    (presetHash-0.5)*0.34,
                    (worldHash(variant*9.17+3.1)-0.5)*0.34
                );
                for(int i=0;i<72;i++){
                    vec2 prev=z;
                    if(engine==0){z=abs(z);z=cmul(z,z)+c;}                         // Burning Ship
                    else if(engine==1){z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y)+c;} // Tricorn / Mandelbar
                    else if(engine==2){z=cpow3(z)+c;}                             // Cubic Multibrot
                    else if(engine==3){z=cmul(z,z)+c+cmul(vec2(-0.19,0.08),olderZ);} // Phoenix
                    else if(engine==4){vec2 z2=cmul(z,z);z-=cdiv(cpow3(z)-vec2(1.0,0.0),3.0*z2)*0.26;z+=c*0.018;} // Newton cubic basin
                    else if(engine==5){z=cmul(z,z)+c;}                             // Mandelbrot
                    else if(engine==6){z=cmul(z,z)+juliaC;}                       // Quadratic Julia
                    else if(engine==7){z=cpow4(z)+c;}                             // Quartic Multibrot
                    else if(engine==8){z=cpow5(z)+c;}                             // Quintic Multibrot
                    else if(engine==9){z=cpow8(z)+c;}                             // Octic Multibrot
                    else if(engine==10){z=csin2(z)*0.72+c;}                       // Sine Julia family
                    else if(engine==11){z=vec2(abs(z.x),z.y);z=cmul(z,z)+c;}      // Celtic fold
                    else if(engine==12){z=abs(z);z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y)+c;} // Buffalo fold
                    else if(engine==13){vec2 quotient=cdiv(cmul(z,z)+c-vec2(1.0,0.0),2.0*z+c-vec2(2.0,0.0));z=cmul(quotient,quotient);} // Magnet Type I map
                    else if(engine==14){z-=cdiv(cpow4(z)-vec2(1.0,0.0),4.0*cpow3(z))*0.20;z+=c*0.012;} // Newton quartic
                    else if(engine==15){z-=cdiv(cpow3(z)-vec2(1.0,0.0),3.0*cmul(z,z))*0.22;z+=c*0.045;} // Nova basin
                    else if(engine==16){z=cmul(z,z)+vec2(-0.123,0.745);}       // Douady Rabbit Julia
                    else if(engine==17){z=ccos2(z)*0.70+c;}                    // Cosine transcendental map
                    else if(engine==18){z=cexp2(z)*0.35+c;}
                    else if(engine==20){z=vec2(z.x*z.x-z.y*z.y,2.0*abs(z.x*z.y))+c;} // Perpendicular quadratic
                    else if(engine==21){z=cpow3(z)+juliaC;} // Glynn-style cubic Julia
                    else if(engine==22){z=cdiv(cpow3(z)+c,cmul(z,z)+vec2(0.18,0.04));} // Rational Julia lace
                    else if(engine==23){z=vec2(abs(z.x),z.y);z=cpow3(z)+c;} // Cubic Celtic
                    else if(engine==24){z=abs(z);z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y);z=cpow3(z)+c;} // Cubic Buffalo
                    else if(engine==25){z=abs(z);z=cpow3(z)+c;} // Cubic Burning Ship
                    else if(engine==26){z=abs(z);z=cpow4(z)+c;} // Quartic Burning Ship
                    else if(engine==27){z=cmul(z,z)+c; c=cmul(c,z)+vec2(-0.12,0.02);} // Lambda map
                    else if(engine==28){z=cmul(z,z)+c; c=0.82*c+0.18*z;} // Spider map
                    else if(engine==29){z=2.0*clamp(z,-1.0,1.0)-z;z=cmul(z,z)+c;} // 2D box-fold adaptation
                    else if(engine==30){z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y);z=cpow3(z)+c;} // Cubic Mandelbar
                    else if(engine==31){vec2 q=cdiv(cmul(z,z)+c-vec2(1.0),2.0*z+c-vec2(2.0));z=cmul(q,q)+vec2(0.12,-0.08);} // Magnet II-style rational map
                    else if(engine==32){z=cdiv(cpow3(z)-vec2(1.0),cmul(z,z)+vec2(0.12,0.02))+c*0.12;} // Feather rational map
                    else if(engine==33){z-=cdiv(cpow3(z)-vec2(1.0),3.0*cmul(z,z))*0.12;z=rot2(z,0.035+variant*0.002)+c*0.025;} // Relaxed Newton
                    else if(engine==34){vec2 f=cpow3(z)-vec2(1.0);vec2 fp=3.0*cmul(z,z);vec2 fpp=6.0*z;z-=cdiv(2.0*cmul(f,fp),2.0*cmul(fp,fp)-cmul(f,fpp));z+=c*0.008;} // Halley cubic
                    else if(engine==35){z-=cdiv(cpow5(z)-vec2(1.0),5.0*cpow4(z))*0.18;z+=c*0.018;} // Newton quintic
                    else if(engine==36){z=cmul(z,z)+juliaC;float aa=atan(z.y,z.x);float rr=length(z);trap=min(trap,abs(rr-(0.42+0.12*cos(aa*6.0+variant))));} // Orbit-trap shapes
                    else {z=cmul(z,z)+c;}
                                  // Exponential Mandelbrot map
                    olderZ=oldZ;oldZ=prev;
                    float r=length(z);
                    trap=min(trap,min(abs(z.x),abs(z.y)));
                    trap=min(trap,abs(r-(0.62+0.08*sin(phase))));
if(r>18.0){escaped=1.0;smoothIter=float(i)+1.0-log2(max(log2(r),0.0001));break;}
                    smoothIter=float(i+1);
                }
                return vec3(smoothIter/72.0,trap,1.0-escaped);
            }

            // Touch blooms use a shorter fixed loop and the same catalog-dispatched 2D engines.
            // Their seed/phase is independent of the background cycle and camera.
            vec2 miniFractalField(vec2 c,int family,float phase){
                int engine=engineForPreset(family); float variant=variantForPreset(family);
                if(engine>=37 && engine<=44){ vec3 added=addedFractalField(c,engine,phase,variant); return added.xy; }
                vec2 z=(engine==4||engine==6||engine==14||engine==15||engine==16||engine==20||engine==21||engine==22||engine==27||engine==28||engine==31||engine==32||engine==33||engine==34||engine==35||engine==36)?c:vec2(0.0);
                vec2 oldZ=vec2(0.0),olderZ=vec2(0.0);
                float trap=4.0,iteration=0.0;
                float presetAngle=mod(variant*2.3999632,6.2831853);
                float presetHash=worldHash(variant*5.173+13.9);
                c=rot2(c,presetAngle*0.24);
                c=c*(0.84+0.32*presetHash)+vec2(
                    (presetHash-0.5)*0.34,
                    (worldHash(variant*9.17+3.1)-0.5)*0.34
                );
                vec2 jc=vec2(-0.21+0.13*cos(phase*0.71+variant*1.731),0.67+0.12*sin(phase*0.53+variant*2.117));
                for(int i=0;i<16;i++){
                    vec2 prev=z;
                    if(engine==0){z=abs(z);z=cmul(z,z)+c;}
                    else if(engine==1){z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y)+c;}
                    else if(engine==2){z=cpow3(z)+c;}
                    else if(engine==3){z=cmul(z,z)+c+cmul(vec2(-0.19,0.08),olderZ);}
                    else if(engine==4){z-=cdiv(cpow3(z)-vec2(1.0,0.0),3.0*cmul(z,z))*0.26;z+=c*0.018;}
                    else if(engine==5){z=cmul(z,z)+c;}
                    else if(engine==6){z=cmul(z,z)+jc;}
                    else if(engine==7){z=cpow4(z)+c;}
                    else if(engine==8){z=cpow5(z)+c;}
                    else if(engine==9){z=cpow8(z)+c;}
                    else if(engine==10){z=csin2(z)*0.72+c;}
                    else if(engine==11){z=vec2(abs(z.x),z.y);z=cmul(z,z)+c;}
                    else if(engine==12){z=abs(z);z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y)+c;}
                    else if(engine==13){vec2 quotient=cdiv(cmul(z,z)+c-vec2(1.0,0.0),2.0*z+c-vec2(2.0,0.0));z=cmul(quotient,quotient);}
                    else if(engine==14){z-=cdiv(cpow4(z)-vec2(1.0,0.0),4.0*cpow3(z))*0.20;z+=c*0.012;}
                    else if(engine==15){z-=cdiv(cpow3(z)-vec2(1.0,0.0),3.0*cmul(z,z))*0.22;z+=c*0.045;}
                    else if(engine==16){z=cmul(z,z)+vec2(-0.123,0.745);}
                    else if(engine==17){z=ccos2(z)*0.70+c;}
                    else if(engine==18){z=cexp2(z)*0.35+c;}
                    else if(engine==20){z=vec2(z.x*z.x-z.y*z.y,2.0*abs(z.x*z.y))+c;} // Perpendicular quadratic
                    else if(engine==21){z=cpow3(z)+jc;} // Glynn-style cubic Julia
                    else if(engine==22){z=cdiv(cpow3(z)+c,cmul(z,z)+vec2(0.18,0.04));} // Rational Julia lace
                    else if(engine==23){z=vec2(abs(z.x),z.y);z=cpow3(z)+c;} // Cubic Celtic
                    else if(engine==24){z=abs(z);z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y);z=cpow3(z)+c;} // Cubic Buffalo
                    else if(engine==25){z=abs(z);z=cpow3(z)+c;} // Cubic Burning Ship
                    else if(engine==26){z=abs(z);z=cpow4(z)+c;} // Quartic Burning Ship
                    else if(engine==27){z=cmul(z,z)+c; c=cmul(c,z)+vec2(-0.12,0.02);} // Lambda map
                    else if(engine==28){z=cmul(z,z)+c; c=0.82*c+0.18*z;} // Spider map
                    else if(engine==29){z=2.0*clamp(z,-1.0,1.0)-z;z=cmul(z,z)+c;} // 2D box-fold adaptation
                    else if(engine==30){z=vec2(z.x*z.x-z.y*z.y,-2.0*z.x*z.y);z=cpow3(z)+c;} // Cubic Mandelbar
                    else if(engine==31){vec2 q=cdiv(cmul(z,z)+c-vec2(1.0),2.0*z+c-vec2(2.0));z=cmul(q,q)+vec2(0.12,-0.08);} // Magnet II-style rational map
                    else if(engine==32){z=cdiv(cpow3(z)-vec2(1.0),cmul(z,z)+vec2(0.12,0.02))+c*0.12;} // Feather rational map
                    else if(engine==33){z-=cdiv(cpow3(z)-vec2(1.0),3.0*cmul(z,z))*0.12;z=rot2(z,0.035+variant*0.002)+c*0.025;} // Relaxed Newton
                    else if(engine==34){vec2 f=cpow3(z)-vec2(1.0);vec2 fp=3.0*cmul(z,z);vec2 fpp=6.0*z;z-=cdiv(2.0*cmul(f,fp),2.0*cmul(fp,fp)-cmul(f,fpp));z+=c*0.008;} // Halley cubic
                    else if(engine==35){z-=cdiv(cpow5(z)-vec2(1.0),5.0*cpow4(z))*0.18;z+=c*0.018;} // Newton quintic
                    else if(engine==36){z=cmul(z,z)+jc;float aa=atan(z.y,z.x);float rr=length(z);trap=min(trap,abs(rr-(0.42+0.12*cos(aa*6.0+variant))));} // Orbit-trap shapes
                    else {z=cmul(z,z)+c;}

                    olderZ=oldZ;oldZ=prev;
                    float r=length(z);trap=min(trap,min(min(abs(z.x),abs(z.y)),abs(r-0.62)));
if(r>12.0){iteration=float(i)+1.0-log2(max(log2(r),0.0001));break;}
                    iteration=float(i+1);
                }
                return vec2(iteration/16.0,trap);
            }

            vec3 hsv2rgb(vec3 c){
                vec3 p=abs(fract(c.xxx+vec3(0.0,0.6666667,0.3333333))*6.0-3.0);
                return c.z*mix(vec3(1.0),clamp(p-1.0,0.0,1.0),c.y);
            }

            // Cycles only through a curated tropical hue rail: coral, mango, lime,
            // turquoise, cyan, electric ocean blue and hot pink. It never sweeps
            // through the full HSV wheel, so purple/gray/earthy detours are avoided.
            float tropicalHue(float x){
                float p=fract(x)*7.0;
                float segment=floor(p),f=smoothstep(0.0,1.0,fract(p));
                float a=0.02,b=0.11;
                if(segment<1.0){a=0.02;b=0.11;}
                else if(segment<2.0){a=0.11;b=0.27;}
                else if(segment<3.0){a=0.27;b=0.47;}
                else if(segment<4.0){a=0.47;b=0.54;}
                else if(segment<5.0){a=0.54;b=0.61;}
                else if(segment<6.0){a=0.61;b=0.91;}
                else {a=0.91;b=1.02;}
                return fract(mix(a,b,f));
            }

            vec3 moodPrimary(float x){
                float v=0.50+0.34*(0.5+0.5*sin(x*6.28318));
                if(uPalette<0.5) return hsv2rgb(vec3(0.605+0.018*sin(x*4.0),0.88,v)); // Cosmic Blue
                if(uPalette<1.5) return hsv2rgb(vec3(0.485+0.018*sin(x*4.0),0.84,v)); // Aurora Teal
                if(uPalette<2.5) return hsv2rgb(vec3(0.085+0.018*sin(x*4.0),0.92,v)); // Solar Ember
                if(uPalette<3.5) return hsv2rgb(vec3(0.118+0.012*sin(x*3.0),0.82,v)); // Emerald Gold: gold is dominant
                if(uPalette<4.5) return hsv2rgb(vec3(0.775+0.025*sin(x*3.2),0.82,v)); // Violet Nebula
                if(uPalette<5.5) return hsv2rgb(vec3(fract(x*0.31+0.07),0.86,v));       // Prismatic Infinity
                if(uPalette>6.5)
                    return hsv2rgb(vec3(fract(x*0.31+0.07),0.99,1.0));
                // Tropical Flava is the final selectable palette; the red/green/yellow triad
                // is used only as an occasional artwork treatment in selected designs.
                return hsv2rgb(vec3(tropicalHue(x*0.37+0.13*sin(x*2.0)),0.99,1.0));
            }

            vec3 moodAccent(float x){
                if(uPalette<0.5) return hsv2rgb(vec3(0.515+0.025*sin(x*3.0),0.70,0.94));
                if(uPalette<1.5) return hsv2rgb(vec3(0.405+0.025*sin(x*3.0),0.58,0.94));
                if(uPalette<2.5) return hsv2rgb(vec3(0.125+0.025*sin(x*3.0),0.72,0.98));
                if(uPalette<3.5) return hsv2rgb(vec3(0.345+0.014*sin(x*3.0),0.76,0.92)); // emerald secondary to gold
                if(uPalette<4.5) return hsv2rgb(vec3(0.625+0.025*sin(x*3.0),0.72,0.98)); // electric blue/lavender
                if(uPalette<5.5) return hsv2rgb(vec3(fract(x*0.31+0.40),0.78,0.98));
                if(uPalette>6.5)
                    return hsv2rgb(vec3(fract(x*0.31+0.40),0.98,1.0));
                // Fixed tropical accent family: mango, hot pink, lime and lagoon blue.
                return hsv2rgb(vec3(tropicalHue(x*0.41+0.37),0.98,1.0));
            }

            vec3 palette(float x,float species,float family){
                // The selected mood is the visual identity, not a hue rotation.
                // Keep roughly four-fifths of the energy in its named color family;
                // complementary accents are reserved for occasional highlights.
                float detail=0.5+0.5*sin(x*6.28318+species*1.7+family*0.9+uMood*0.4);
                vec3 mainColor=moodPrimary(x+species*0.07+family*0.03);
                vec3 accentColor=moodAccent(x+family*0.11);
                float accentMask=smoothstep(0.82,0.985,detail)*(uPalette>4.5?0.42:0.22);
                // Each named palette retains its own identity; selected artwork can
                // introduce a restrained complementary triad independently of the UI palette.
                return mix(mainColor,accentColor,accentMask);
            }

            // Four stable 2D signature variations for each of the seven moods.
            // Variant changes only at a realm boundary, never randomly per frame.
            float moodPattern(vec2 p,float time,int mood,int variant){
                float r=max(length(p),0.0001),a=atan(p.y,p.x),q=0.0;
                if(mood==0){ // Cosmic Blue: starbursts, orbital lace, branching waves
                    if(variant==0) q=exp(-abs(sin(a*7.0+r*3.8-time*0.12))*22.0)*exp(-r*0.30);
                    else if(variant==1) q=exp(-abs(sin(a*11.0+sin(r*5.0-time*0.10)*1.8))*25.0)*exp(-r*0.22);
                    else if(variant==2) q=exp(-abs(sin(log(r+0.18)*8.0-a*2.0+time*0.08))*24.0)*exp(-r*0.18);
                    else q=exp(-abs(sin(p.x*5.5+sin(p.y*3.0+time*0.08))*sin(p.y*5.0-p.x*1.8))*30.0)*exp(-r*0.12);
                } else if(mood==1){ // Aurora Teal: tidal lace, mirrored coral, flowing ribbons
                    if(variant==0) q=exp(-abs(sin(r*8.0+sin(a*3.0+time*0.10)*0.9))*24.0)*exp(-r*0.12);
                    else if(variant==1) q=exp(-abs(sin(a*8.0+sin(a*4.0+time*0.08)*2.0+r*2.0))*24.0)*exp(-r*0.20);
                    else if(variant==2) q=exp(-abs(sin(p.x*4.0+sin(p.y*3.0+time*0.07))*18.0))*exp(-abs(sin(p.y*5.0+time*0.06))*8.0);
                    else q=exp(-abs(sin(a*5.0+sin(r*4.0-time*0.09)*3.0))*23.0)*exp(-r*0.16);
                } else if(mood==2){ // Solar Ember: flame curls, phoenix rays, molten rings
                    if(variant==0) q=exp(-abs(sin(a*4.0-r*4.2+sin(r*2.0-time*0.1)))*22.0)*exp(-r*0.18);
                    else if(variant==1) q=exp(-abs(sin(a*6.0+sin(a*3.0)*0.7+r*3.0))*25.0)*exp(-r*0.22);
                    else if(variant==2) q=exp(-abs(sin(r*10.0+sin(a*5.0)*0.6))*25.0)*exp(-r*0.14);
                    else q=exp(-abs(sin(a*3.0+log(r+0.2)*5.0-time*0.08))*24.0)*exp(-r*0.15);
                } else if(mood==3){ // Emerald Gold: golden fern veins, crystal lattices, webbing
                    if(variant==0) q=exp(-abs(sin(a*5.0+sin(a*2.0)*1.5+r*2.5))*24.0)*exp(-r*0.18);
                    else if(variant==1) q=exp(-abs(sin(p.x*4.5+sin(p.y*2.2+time*0.06))*20.0))*exp(-abs(sin(p.y*4.5)*14.0));
                    else if(variant==2) q=exp(-abs(sin(a*6.0+r*3.5))*25.0)*exp(-abs(sin(r*5.0))*0.15);
                    else q=exp(-abs(sin(a*9.0+sin(r*3.0)*2.0))*24.0)*exp(-r*0.20);
                } else if(mood==4){ // Violet Nebula: quartic petals, recursive nebula, fractal lace
                    if(variant==0) q=exp(-abs(sin(a*8.0+r*2.8+sin(a*4.0)*0.8-time*0.06))*25.0)*exp(-r*0.17);
                    else if(variant==1) q=exp(-abs(sin(a*4.0-r*5.0+sin(r*2.0+time*0.05)))*24.0)*exp(-r*0.14);
                    else if(variant==2) q=exp(-abs(sin(log(r+0.16)*9.0+a*3.0))*25.0)*exp(-r*0.18);
                    else q=exp(-abs(sin(p.x*5.0+sin(p.y*4.0+time*0.05))*sin(p.y*4.0-p.x*3.0))*28.0)*exp(-r*0.12);
                } else if(mood==5) { // Prismatic Infinity: spectrum rosettes, folded grids, kaleidoscopic waves
                    if(variant==0) q=exp(-abs(sin(a*12.0+sin(r*4.0-time*0.07)*2.0))*25.0)*exp(-r*0.16);
                    else if(variant==1) q=exp(-abs(sin(p.x*4.2+sin(p.y*3.1+time*0.06))*sin(p.y*4.7-p.x*2.2))*27.0)*exp(-r*0.10);
                    else if(variant==2) q=exp(-abs(sin(a*5.0+log(r+0.18)*7.0+time*0.05))*24.0)*exp(-r*0.16);
                    else q=exp(-abs(sin(r*9.0+sin(a*7.0+time*0.06)*1.3))*23.0)*exp(-r*0.15);
                } else if(mood==6) { // Tropical Flava: sunburst petals and hibiscus forms.
                    if(variant==0) q=exp(-abs(sin(a*7.0+sin(a*3.0+time*0.10)*1.4+r*2.2))*25.0)*exp(-r*0.14);
                    else if(variant==1) q=exp(-abs(sin(p.x*4.8+sin(p.y*2.6+time*0.09)*1.8)*sin(p.y*4.2-p.x*1.7))*28.0)*exp(-r*0.11);
                    else if(variant==2) q=exp(-abs(sin(a*10.0+sin(r*5.0-time*0.08)*1.2))*25.0)*exp(-abs(r-(0.18+0.07*sin(a*5.0)))*1.8);
                    else q=exp(-abs(sin(r*8.0+sin(a*6.0+time*0.09)*1.6+a*2.0))*24.0)*exp(-r*0.13);
                } else { q=0.0; }
                return clamp(q,0.0,1.0);
            }

            // Independent mood-specific touch blooms; each grows and fades without
            // modifying the background plane, realm seed or camera itinerary.
            float moodTouchPattern(vec2 delta,float age,int mood,float phase){
                float r=max(length(delta),0.0001),a=atan(delta.y,delta.x);
                float growth=smoothstep(0.02,0.22,age),fade=1.0-smoothstep(2.8,5.2,age),motif=0.0;
                if(mood==0){float spokes=abs(sin(a*9.0+phase+age*0.55));motif=exp(-abs(spokes-r*2.6)*15.0)*exp(-abs(r-(0.10+age*0.11))*5.0);}
                else if(mood==1){float petals=abs(sin(a*6.0+sin(r*7.0-age)*1.4+phase));motif=exp(-abs(petals-r*1.7)*17.0)*exp(-abs(r-(0.08+age*0.085))*4.0);}
                else if(mood==2){float curl=abs(sin(a*3.0-r*5.0+age*1.5+phase));motif=exp(-abs(curl-r*1.6)*17.0)*exp(-r*0.55);}
                else if(mood==3){float branch=abs(sin(a*5.0+sin(a*2.0)*1.2+phase));motif=exp(-abs(branch-r*2.1)*18.0)*exp(-abs(r-(0.09+age*0.075))*3.5);}
                else if(mood==4){float petals=abs(sin(a*8.0+sin(r*5.0+phase)*1.3+age*0.7));motif=exp(-abs(petals-r*2.3)*18.0)*exp(-abs(r-(0.08+age*0.09))*3.7);}
                else if(mood==5){float prism=abs(sin(a*11.0+sin(a*3.0+phase)*1.1+r*2.8-age*0.5));motif=exp(-abs(prism-r*2.0)*18.0)*exp(-abs(r-(0.10+age*0.08))*3.4);}
                else if(mood==6){float hibiscus=abs(sin(a*6.0+sin(a*2.0+phase)*1.5+age*0.8));motif=exp(-abs(hibiscus-r*2.15)*20.0)*exp(-abs(r-(0.09+age*0.09))*4.0);}
                return motif*growth*fade;
            }

            // Touch events intentionally contain no fractal renderer. Their nine
            // curated procedural-art outcomes are drawn in the one-seed compositor.

            // Sixteen distinct kaleidoscope families. Every family uses a different
            // geometric construction; the three deterministic visit variants alter
            // its proportions without changing the configurable realm cadence.
            vec3 kaleidoFamilyFields(vec2 p,int style,float t,float bass,float mid,float treble,float air,float variation){
                p=rot2(p,variation*0.42);
                p*=0.86+variation*0.28;
                float shapeWarp=(variation-0.5)*0.14;
                p+=vec2(sin(p.y*(2.0+variation*5.0)+t*0.04),
                        cos(p.x*(2.2+variation*4.0)-t*0.035))*shapeWarp;
                float r=max(length(p),0.0001);
                float a=atan(p.y,p.x);
                float line=0.0,facet=0.0,ring=0.0;
                float petal=abs(sin(a*(6.0+float(style%5)*2.0)+sin(r*3.0-t*0.10)*1.4));
                if(style==0){ // crystalline mandala
                    line=exp(-abs(sin(a*12.0+r*2.8+sin(a*6.0)*0.5))*24.0);
                    facet=exp(-abs(sin(a*24.0-r*5.0))*18.0);
                    ring=exp(-abs(sin(r*8.0+cos(a*6.0)-t*0.12))*17.0);
                }else if(style==1){ // recursive mirror lattice
                    line=exp(-abs(sin(p.x*5.0+sin(p.y*3.0+t*0.08))*sin(p.y*5.5-p.x*2.0))*25.0);
                    facet=exp(-abs(sin(abs(p.x)*8.0+abs(p.y)*7.0))*20.0);
                    ring=exp(-abs(sin((abs(p.x)+abs(p.y))*7.0-t*0.12))*18.0);
                }else if(style==2){ // floral radial symmetry
                    line=exp(-abs(petal-r*1.7)*19.0);
                    facet=exp(-abs(sin(a*18.0+sin(a*6.0)*2.0))*20.0);
                    ring=exp(-abs(r-(0.20+0.11*cos(a*8.0+t*0.08)))*22.0);
                }else if(style==3){ // deep geometric tunnel
                    float depth=fract(t*0.12+r*0.24+bass*0.04);
                    line=exp(-abs(sin(a*9.0+r*(18.0+mid*5.0)-t*0.34))*22.0);
                    facet=exp(-abs(sin(a*18.0+r*7.0))*18.0);
                    ring=exp(-abs(r-(0.16+depth*0.84))*28.0);
                }else if(style==4){ // liquid glass ribbons
                    line=exp(-abs(sin(p.x*4.0+sin(p.y*3.0+t*0.12)*2.0))*20.0);
                    facet=exp(-abs(sin(p.y*5.0+sin(p.x*2.5-t*0.09)*1.8))*17.0);
                    ring=exp(-abs(sin(r*7.0+sin(a*4.0+t*0.1)))*18.0);
                }else if(style==5){ // prismatic shard geometry
                    float tri=abs(mod(a*3.0+PI,2.0*PI/3.0)-PI/3.0);
                    line=exp(-abs(sin(tri*18.0+r*8.0-t*0.16))*23.0);
                    facet=exp(-abs(sin(a*6.0+r*11.0))*20.0);
                    ring=exp(-abs(r-(0.22+0.10*sin(a*6.0+t*0.08)))*24.0);
                }else if(style==6){ // logarithmic radial spiral
                    float spiral=a*7.0-log(r+0.12)*8.0+t*0.16;
                    line=exp(-abs(sin(spiral))*23.0);
                    facet=exp(-abs(sin(spiral*0.5+r*5.0))*17.0);
                    ring=exp(-abs(sin(log(r+0.14)*10.0+a*2.0))*19.0);
                }else if(style==7){ // infinity corridor / lemniscate
                    float lem=abs(p.x*p.x-p.y*p.y)-0.24;
                    line=exp(-abs(lem)*20.0);
                    facet=exp(-abs(sin((p.x+p.y)*8.0)*sin((p.x-p.y)*8.0))*22.0);
                    ring=exp(-abs(sin((p.x*p.x+p.y*p.y)*13.0-t*0.12))*18.0);
                }else if(style==8){ // hyperbolic Poincare disk: tiles compress toward the rim
                    float h=log(1.0+r*2.4+0.35*r*r);
                    float disk=1.0/(1.0+0.32*r*r);
                    line=exp(-abs(sin(a*9.0+h*7.0+variation*0.4))*25.0)*disk;
                    facet=exp(-abs(sin(a*18.0+h*3.5))*21.0)*disk;
                    ring=exp(-abs(sin(h*13.0-t*0.10))*19.0);
                }else if(style==9){ // Girih star architecture / interlocking polygons
                    float g1=sin(p.x*5.2+sin(p.y*3.0)*0.7);
                    float g2=sin(p.y*5.2+sin(p.x*3.0)*0.7);
                    float star=abs(g1*g2-sin((p.x+p.y)*3.7));
                    line=exp(-abs(star-0.06)*28.0);
                    facet=exp(-abs(sin((p.x+p.y)*4.0)*sin((p.x-p.y)*4.0))*24.0);
                    ring=exp(-abs(sin((abs(p.x)+abs(p.y))*5.0+t*0.06))*17.0);
                }else if(style==10){ // prismatic cellular glass / irregular polygon mosaic
                    float cx=abs(fract(p.x*3.2+0.5)-0.5);
                    float cy=abs(fract(p.y*3.2+0.5)-0.5);
                    float cell=abs(max(cx,cy*0.92)-0.22-0.035*sin((p.x+p.y)*5.0+t*0.08));
                    line=exp(-cell*34.0);
                    facet=exp(-abs(sin((p.x*3.2+p.y*3.2)*2.0))*18.0);
                    ring=exp(-abs(sin((cx+cy)*18.0-r*2.0))*18.0);
                }else if(style==11){ // Moire interference fields
                    float m1=sin(p.x*13.0+t*0.12)+sin(p.y*12.0-t*0.08);
                    float m2=sin((p.x+p.y)*10.5+1.1)+sin((p.x-p.y)*10.0-0.8);
                    line=exp(-abs(sin(m1*1.7+m2*0.8))*25.0);
                    facet=exp(-abs(sin(m1-m2+variation*0.4))*20.0);
                    ring=exp(-abs(sin((m1+m2)*0.65+r*3.0))*17.0);
                }else if(style==12){ // guilloche / interwoven Lissajous curves
                    float qx=sin(p.x*4.0+t*0.07+sin(p.y*2.0)*0.8);
                    float qy=sin(p.y*4.0-t*0.06+sin(p.x*2.0)*0.8);
                    line=exp(-abs(qx-qy)*25.0);
                    facet=exp(-abs(sin(a*5.0+qx*4.0+qy*3.0))*22.0);
                    ring=exp(-abs(sin(r*9.0+sin(a*3.0)*2.0+t*0.08))*18.0);
                }else if(style==13){ // impossible geometry / warped perspective grid
                    float wx=p.x+0.22*sin(p.y*3.0+t*0.06);
                    float wy=p.y+0.22*sin(p.x*3.0-t*0.05);
                    float gx=abs(fract(wx*3.0+0.5)-0.5);
                    float gy=abs(fract(wy*3.0+0.5)-0.5);
                    line=exp(-min(gx,gy)*38.0);
                    facet=exp(-abs(sin(wx*4.0)*sin(wy*4.0))*24.0);
                    ring=exp(-abs(sin((wx*wx-wy*wy)*9.0-t*0.08))*18.0);
                }else if(style==14){ // six and twelve-fold crystal bloom
                    float sector=abs(mod(a+PI/6.0,PI/3.0)-PI/6.0);
                    float branch=abs(sin(sector*18.0+r*7.0+sin(r*4.0)*1.4));
                    line=exp(-branch*25.0);
                    facet=exp(-abs(sin(sector*36.0-r*9.0))*22.0);
                    ring=exp(-abs(sin(r*10.0+cos(a*6.0)*1.8-t*0.09))*19.0);
                }else{ // infinite ribbon weave / over-under bands
                    float wa=sin(p.x*3.8+sin(p.y*2.4+t*0.07)*1.7);
                    float wb=sin(p.y*3.8+sin(p.x*2.4-t*0.06)*1.7);
                    line=exp(-abs(wa)*24.0);
                    facet=exp(-abs(wb)*22.0);
                    ring=exp(-abs(sin((wa+wb)*4.0+r*2.0))*18.0);
                }
                float detailScale=uThermalLevel>=3.0?0.72:(uThermalLevel>=2.0?0.88:1.0);
                return clamp(vec3(line,facet,ring)*vec3(1.0,detailScale,detailScale),0.0,1.5);
            }

            // Sixteen bounded neural topologies. Node placement AND edge routing
            // vary by family; the fixed eight-edge budget remains unchanged.
            int neuralEdgeTarget(int edge,int style){
                if(style==0) return (edge+1)%8;                 // perimeter ring
                if(style==1) return (edge+2)%8;                 // skip-one star
                if(style==2) return (edge+3)%8;                 // long chord weave
                if(style==3) return (edge+4)%8;                 // diametric bridges
                if(style==4) return (edge*3+1)%8;               // crossed permutation
                if(style==5) return (edge%2==0)?(edge+1)%8:(edge+3)%8; // paired clusters
                if(style==6) return (edge+5)%8;                 // reverse chord flow
                if(style==7) return (edge*5+1)%8;               // crystalline star graph
                if(style==8) return (edge<4)?0:4;               // mycelium hub branches
                if(style==9) return (edge%2==0)?(edge+1)%8:(edge+2)%8; // vascular ladder
                if(style==10) return (edge*5+3)%8;               // Physarum adaptive mesh
                if(style==11) return (edge<4)?(edge+1)%4:4+((edge-3)%4); // two swarm lanes
                if(style==12) return (edge+4)%8;                // cosmic chord diameters
                if(style==13) return (edge<4)?edge+4:(edge+1)%8; // cortex layer bridges
                if(style==14) return (edge<4)?3:7;               // dual dendritic root trees
                return (edge+6)%8;                               // reverse synaptic wavefront
            }

            vec2 neuralNode(int index,int style,float t,float bass,float variation){
                float i=float(index);
                float a=i*2.399963+t*0.028;
                float r=0.20+0.58*fract(i*0.137+t*(0.025+bass*0.008));
                vec2 p=vec2(cos(a),sin(a))*r;
                if(style==0){ // dendritic branching tree
                    float branch=floor(i*0.5);
                    a=branch*1.5707963+(mod(i,2.0)-0.5)*0.72+t*0.018;
                    p=vec2(cos(a),sin(a))*(0.18+0.19*floor(i*0.5));
                }else if(style==1){ // cellular hex web
                    float gx=mod(i,4.0)-1.5, gy=floor(i/4.0)-0.5;
                    p=vec2(gx*0.29+0.14*mod(floor(i),2.0),gy*0.48+0.06*sin(i+t*0.04));
                }else if(style==2){ // spiral ganglion
                    p=vec2(cos(a),sin(a))*(0.10+i*0.095);
                }else if(style==3){ // bilateral neural bridge
                    p=vec2((mod(i,2.0)*2.0-1.0)*(0.22+floor(i/2.0)*0.11),sin(i*1.7+t*0.03)*0.48);
                }else if(style==4){ // radial starburst
                    a=i*0.785398+t*0.02;
                    p=vec2(cos(a),sin(a))*(0.22+0.12*mod(i,3.0));
                }else if(style==5){ // clustered synapses
                    float cluster=floor(i/2.0);
                    a=cluster*2.094+t*0.025+mod(i,2.0)*PI;
                    p=vec2(cos(a),sin(a))*(0.28+0.08*mod(i,2.0))+vec2(sin(cluster*3.0),cos(cluster*2.0))*0.12;
                }else if(style==6){ // flowing neural river
                    p=vec2(-0.78+i*0.22,0.42*sin(i*0.95+t*0.08)+0.12*cos(i*2.1-t*0.05));
                }else if(style==7){ // crystalline lattice
                    p=vec2((mod(i,4.0)-1.5)*0.34,(floor(i/4.0)-0.5)*0.68);
                    p=rot2(p,0.18*sin(t*0.06+i*0.2));
                }else if(style==8){ // mycelium: uneven branching spokes
                    float arm=floor(i*0.5);
                    a=arm*1.5707963+(mod(i,2.0)-0.5)*0.92+0.16*sin(t*0.07+arm);
                    p=vec2(cos(a),sin(a))*(0.16+0.18*mod(i,2.0)+0.045*sin(t*0.09+i));
                }else if(style==9){ // vascular hierarchy: paired trunks and capillaries
                    float side=mod(i,2.0)*2.0-1.0;
                    float level=floor(i*0.5);
                    p=vec2(side*(0.16+level*0.17),-0.58+level*0.34);
                    p.x+=0.08*sin(t*0.05+level*1.7);
                }else if(style==10){ // Physarum: organic loop with changing tendrils
                    a=i*0.785398+t*0.035+0.22*sin(i*1.7+t*0.06);
                    r=0.43+0.16*sin(i*2.1+t*0.07)+0.06*bass;
                    p=vec2(cos(a),sin(a))*r;
                }else if(style==11){ // swarm stream: flowing paired lanes
                    float lane=mod(i,2.0)*2.0-1.0;
                    p=vec2(-0.78+floor(i*0.5)*0.42, lane*0.22+0.12*sin(i*1.3+t*0.12));
                    p=rot2(p,0.12*sin(t*0.08+floor(i*0.5)));
                }else if(style==12){ // cosmic chord web: circular nodes with varied radii
                    a=i*0.785398+t*0.018;
                    r=0.40+0.13*sin(i*2.0+t*0.04);
                    p=vec2(cos(a),sin(a))*r;
                }else if(style==13){ // layered neural cortex: alternating depth rings
                    a=i*0.785398+t*0.022;
                    r=0.25+0.29*mod(i,2.0)+0.035*sin(t*0.08+i);
                    p=vec2(cos(a),sin(a))*r;
                }else if(style==14){ // dendritic forest: multiple offset tree crowns
                    float crown=floor(i*0.25);
                    float twig=mod(i,4.0);
                    a=crown*1.5707963+(twig-1.5)*0.24+t*0.02;
                    p=vec2(cos(a),sin(a))*(0.24+0.12*twig)+vec2(cos(crown*1.5707963),sin(crown*1.5707963))*0.16;
                }else{ // synaptic wavefront: spiral activation front
                    a=i*2.399963+t*0.045;
                    r=0.16+i*0.075+0.07*sin(t*0.09+i*1.4);
                    p=vec2(cos(a),sin(a))*r;
                }
                p=rot2(p,variation*0.38);
                p*=0.87+variation*0.26;
                p+=vec2(sin(p.y*3.0+t*0.035+i*0.17),
                        cos(p.x*2.8-t*0.03+i*0.13))*((variation-0.5)*0.075);
                return p+vec2(0.035*sin(i*1.7+t*0.05),0.035*cos(i*1.3+t*0.045));
            }

            vec3 tropicalPrism(float x){
                float hue=fract(x*0.31+0.04);
                vec3 c=hsv2rgb(vec3(hue,0.96,0.98));
                return pow(max(c,vec3(0.0)),vec3(0.78))*1.18;
            }

            // Touch artwork inherits the active scene's visual identity. The seven
            // selected moods drive their established palette; Neon Dimensions has a
            // dedicated cyan / ultraviolet / magenta family independent of the mood.
            vec3 touchScenePrimary(float x,int sceneType){
                return moodPrimary(x);
            }
            vec3 touchSceneAccent(float x,int sceneType){
                return moodAccent(x);
            }

            // Touches are captured in normalized screen space. Apply the same
            // camera framing transform before comparing them with realm-space art.
            vec2 touchToRealmPlane(vec2 uv,float aspectX,float yaw,vec2 drift,vec2 pan,float zoom){
                vec2 q=vec2((uv.x-0.5)*aspectX,0.5-uv.y);
                q=rot2(q,yaw);
                q=(q+drift+pan)/max(zoom,0.0001);
                return q;
            }

"""
        private const val FRAGMENT_PART_B0 = """            // CURATED MATHEMATICAL ATLAS ADDITIONS — 14 distinct artworks.
            // All are bounded analytic 2D fields. Iteration counts are compile-time fixed.
            float expansionHash(vec2 p){
                return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453123);
            }
            // 45 — Clifford Constellations: orbit-trap map with a compact fixed recurrence.
            float cliffordConstellations(vec2 p,float phase,float variant){
                float a=-1.35+0.42*sin(variant*6.28318),b=1.62+0.31*cos(variant*5.1);
                float c=1.18+0.34*sin(variant*3.7+1.1),d=-1.71+0.28*cos(variant*4.3);
                vec2 z=p*0.92+vec2(0.11*sin(phase*0.035),0.09*cos(phase*0.029));
                float trap=2.0,orbit=0.0;
                for(int i=0;i<8;i++){
                    vec2 n=vec2(sin(a*z.y+phase*0.006)-cos(b*z.x),sin(c*z.x)-cos(d*z.y+phase*0.005));
                    z=clamp(n*0.78,vec2(-1.7),vec2(1.7));
                    float r=length(z-p*0.24);
                    trap=min(trap,r);
                    orbit+=exp(-abs(r-0.22)*32.0)*0.055;
                }
                float filaments=exp(-trap*(12.0+variant*3.0))*0.76;
                float constellationPetals=7.0+floor(variant*7.0);
                float constellation=exp(-abs(sin(atan(z.y,z.x)*constellationPetals+length(z)*(11.0+variant*5.0)+phase*0.025))*27.0)*0.24;
                return clamp(filaments+orbit+constellation,0.0,1.25);
            }
            // 46 — Aurora Tides: two-to-four broad curtains with nested luminous folds.
            float auroraTides(vec2 p,float phase,float variant){
                float field=0.0;
                float curtainCount=2.0+floor(variant*3.0);
                for(int i=0;i<4;i++){
                    float fi=float(i);
                    if(fi>=curtainCount) continue;
                    float centered=fi-(curtainCount-1.0)*0.5;
                    float x=p.x+(0.12+variant*0.10)*sin(p.y*(1.9+fi*0.31)+phase*(0.029+variant*0.012)+fi*1.8);
                    float crest=(0.22+variant*0.10)*sin(x*(1.8+fi*0.25)-phase*0.038+fi*1.3)
                        +(0.09+variant*0.06)*sin(x*(4.6+variant*1.2)+phase*0.021-fi*0.9);
                    float d=abs(p.y-centered*(0.25+variant*0.06)-crest);
                    float curtain=exp(-d*(11.0+fi*2.0));
                    float folds=0.5+0.5*cos(x*(7.0+variant*3.0)+sin(p.y*3.0+phase*0.03)*2.0);
                    field+=curtain*(0.52+0.48*folds);
                    field+=exp(-abs(d-0.035)*75.0)*0.16;
                }
                float horizon=exp(-abs(p.y+0.62-0.06*sin(p.x*2.0+phase*0.025))*18.0)*0.16;
                return clamp(field*0.62+horizon,0.0,1.25);
            }
            // 47 — Voronoi Nebula: layered cellular boundaries and soft inter-cell haze.
            float voronoiNebula(vec2 p,float phase,float variant){
                vec2 q=p*(4.2+variant*1.8);
                vec2 cell=floor(q),f=fract(q);
                float nearest=4.0,second=4.0,glow=0.0;
                for(int y=-1;y<=1;y++) for(int x=-1;x<=1;x++){
                    vec2 g=vec2(float(x),float(y));
                    vec2 id=cell+g;
                    vec2 jitter=vec2(expansionHash(id),expansionHash(id+vec2(19.1,7.7)))-0.5;
                    vec2 site=g+0.5+0.34*jitter+0.035*vec2(sin(phase*0.025+id.y),cos(phase*0.021+id.x));
                    float d=length(f-site);
                    if(d<nearest){second=nearest;nearest=d;} else if(d<second){second=d;}
                    glow+=exp(-d*d*18.0)*0.012;
                }
                float edge=exp(-abs(second-nearest)*34.0);
                float inner=exp(-nearest*nearest*10.0)*0.22;
                float haze=exp(-abs(sin(nearest*15.0+phase*0.018))*8.0)*0.12;
                return clamp(edge*0.82+inner+haze+glow,0.0,1.25);
            }
            // 48 — De Jong Silk: the classic four-parameter De Jong recurrence as orbit lace.
            float deJongSilk(vec2 p,float phase,float variant){
                float a=-2.0+0.65*sin(variant*6.28318),b=2.0+0.52*cos(variant*4.7);
                float c=-1.2+0.42*cos(variant*5.3),d=1.7+0.38*sin(variant*3.9);
                vec2 z=p*0.7+vec2(0.13*sin(phase*0.018),0.11*cos(phase*0.016));
                float field=0.0,trap=2.0;
                for(int i=0;i<9;i++){
                    vec2 n=vec2(sin(a*z.y)-cos(b*z.x),sin(c*z.x)-cos(d*z.y));
                    z=clamp(n*0.82,vec2(-1.5),vec2(1.5));
                    float r=length(z-p*0.18);
                    trap=min(trap,r);
                    field+=exp(-abs(r-0.31)*48.0)*0.075;
                }
                float silk=exp(-trap*17.0)*0.52;
                float weave=exp(-abs(sin(z.x*13.0+z.y*9.0+phase*0.02))*24.0)*0.22;
                return clamp(field+silk+weave,0.0,1.2);
            }
            // 49 — Aizawa Nebula: a 2D projected, Aizawa-inspired nonlinear orbit-trap field.
            // This is deliberately a planar projection, not a 3D attractor renderer.
            float aizawaNebula(vec2 p,float phase,float variant){
                vec2 z=p*0.62+vec2(0.08*sin(phase*0.02),0.07*cos(phase*0.017));
                float trap=2.0,lace=0.0;
                float alpha=0.88+0.12*variant,beta=0.72+0.18*cos(variant*6.28318);
                for(int i=0;i<8;i++){
                    float x=z.x,y=z.y;
                    vec2 n=vec2((x*x-y*y)*alpha-0.42*y+0.16*sin(phase*0.012),
                        0.72*x*y+beta*y-0.28*x+0.12*cos(phase*0.011));
                    z=clamp(n*0.88,vec2(-1.65),vec2(1.65));
                    float r=length(z-p*0.12);
                    trap=min(trap,r);
                    lace+=exp(-abs(r-0.24)*36.0)*0.06;
                }
                float halo=exp(-abs(length(z)-0.58)*18.0)*0.18;
                return clamp(exp(-trap*14.0)*0.66+lace+halo,0.0,1.2);
            }
            // 50 — Crystal Colonies: five-to-tenfold branching dendrites with faceted growth rings.
            float crystalColonies(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x),r=length(p);
                float symmetry=5.0+floor(variant*6.0);
                float sectorWidth=6.2831853/symmetry;
                float sector=abs(mod(a+sectorWidth*0.5,sectorWidth)-sectorWidth*0.5);
                float branchPhase=sector*(7.0+floor(variant*6.0))+r*(10.0+variant*4.0)
                    -(0.58+variant*0.42)*sin(r*(6.0+variant*2.0)-phase*0.018);
                float trunk=exp(-abs(sin(branchPhase))*31.0)*exp(-abs(r-0.48)*1.8);
                float side=exp(-abs(sin(branchPhase*0.52+sin(a*6.0)*1.7))*24.0)*0.38;
                float facets=exp(-abs(sin(r*24.0+sector*17.0+phase*0.016))*29.0)*0.17;
                float tips=exp(-abs(sector)*52.0)*exp(-abs(r-0.72)*13.0)*0.28;
                return clamp(trunk*0.58+side*0.34+facets+tips,0.0,1.25);
            }
            // 51 — Organic Morphogenesis: differential-growth-inspired folds and lobes.
            float organicMorphogenesis(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x),r=length(p);
                float lobes=5.0+floor(variant*5.0);
                float growth=0.49+0.12*sin(lobes*a+0.55*sin(a*3.0+phase*0.018))
                    +0.045*sin(a*(lobes*2.0+1.0)-phase*0.024);
                float membrane=exp(-abs(r-growth)*52.0);
                float fold=exp(-abs(sin(a*lobes*0.5+sin(r*9.0-phase*0.02)*1.2))*26.0)*0.31;
                float inner=exp(-abs(r-(growth-0.12))*36.0)*0.22;
                float cell=exp(-abs(sin(a*lobes+r*18.0+phase*0.014))*21.0)*exp(-abs(r-0.34)*3.0)*0.18;
                return clamp(membrane*0.78+fold+inner+cell,0.0,1.25);
            }
            // 52 — Living Chemistry: Gray–Scott-inspired spots, labyrinths and oscillatory fronts.
            // Analytic pattern synthesis avoids a costly persistent simulation buffer.
            float livingChemistry(vec2 p,float phase,float variant){
                float scale=4.0+variant*2.0;
                float u=sin(p.x*scale+sin(p.y*2.1+phase*0.02)*1.6);
                float v=cos(p.y*(scale*0.91)-sin(p.x*2.4-phase*0.017)*1.4);
                float reaction=u*u*v-v*v*v*0.32;
                float spots=exp(-abs(u*v+0.24*sin(phase*0.025))*13.0);
                float stripes=exp(-abs(sin((u+v+reaction*0.5)*5.0+phase*0.02))*23.0)*0.42;
                float membranes=exp(-abs(sin(u*7.0-v*6.0+phase*0.014))*30.0)*0.18;
                return clamp(spots*0.58+stripes+membranes,0.0,1.25);
            }
            // 53 — Newton's Dream: Newton iteration basins for z^3 - 1, fixed six steps.
            float newtonsDream(vec2 p,float phase,float variant){
                vec2 z=p*(1.28+variant*0.18)+vec2(0.025*sin(phase*0.02),0.025*cos(phase*0.018));
                float trap=2.0,rootHue=0.0;
                for(int i=0;i<6;i++){
                    float x=z.x,y=z.y;
                    float x2=x*x-y*y, y2=2.0*x*y;
                    float nx=x*x2-y*y2-1.0, ny=x*y2+y*x2;
                    float dx=3.0*x2,dy=3.0*y2;
                    float den=max(dx*dx+dy*dy,0.0008);
                    float qx=(nx*dx+ny*dy)/den;
                    float qy=(ny*dx-nx*dy)/den;
                    z=clamp(z-vec2(qx,qy),vec2(-2.0),vec2(2.0));
                    trap=min(trap,length(z));
                    rootHue+=atan(z.y,z.x)*0.035;
                }
                float basin=exp(-length(z)*8.0);
                float boundary=exp(-abs(sin(rootHue*18.0+atan(p.y,p.x)*3.0))*34.0);
                float detail=exp(-trap*2.8)*0.18;
                return clamp(basin*0.62+boundary*0.48+detail,0.0,1.25);
            }
            // 54 — Quasicrystal Gardens: eightfold cut-and-project-inspired quasiperiodic order.
            float quasicrystalGardens(vec2 p,float phase,float variant){
                float field=0.0,product=1.0;
                float rotation=phase*0.006+variant*0.11;
                for(int i=0;i<4;i++){
                    float a=rotation+float(i)*0.78539816;
                    vec2 n=vec2(cos(a),sin(a));
                    float wave=dot(p,n)*(5.2+variant*1.2)+0.19*sin(dot(p,vec2(-n.y,n.x))*2.3);
                    float stripe=cos(wave*1.41421356+phase*0.012);
                    field+=exp(-abs(stripe)*18.0)*0.25;
                    product*=0.82+0.18*stripe;
                }
                float vertices=exp(-abs(product)*16.0)*0.28;
                float fine=exp(-abs(sin((p.x+p.y)*19.0+(p.x-p.y)*13.0+phase*0.018))*28.0)*0.12;
                return clamp(field+vertices+fine,0.0,1.25);
            }
            // 55 — Physarum Networks: adaptive transport-like channels with flowing flux pulses.
            float physarumNetworks(vec2 p,float phase,float variant){
                float field=0.0,flux=0.0;
                for(int i=0;i<8;i++){
                    float a=float(i)*0.78539816+0.13*sin(phase*0.02+float(i));
                    vec2 dir=vec2(cos(a),sin(a));
                    vec2 side=vec2(-dir.y,dir.x);
                    float along=dot(p,dir),across=abs(dot(p,side));
                    float bend=0.11*sin(along*5.0+phase*0.025+float(i)*1.7);
                    float channel=exp(-abs(across-bend)*46.0)*smoothstep(-0.2,0.15,along)*(1.0-smoothstep(0.15,0.98,along));
                    float pulse=0.5+0.5*cos(along*17.0-phase*0.11+float(i)*2.0);
                    field+=channel*0.16;
                    flux+=channel*pulse*0.14;
                }
                float hub=exp(-length(p)*15.0)*0.55;
                float nodes=exp(-abs(length(p)-0.72)*22.0)*0.14;
                return clamp(field+flux+hub+nodes,0.0,1.25);
            }
            // 56 — Belousov–Zhabotinsky Waves: excitable-media target and spiral wavefronts.
            // Oregonator-inspired phase field, not a full chemical kinetics solver.
            float belousovZhabotinskyWaves(vec2 p,float phase,float variant){
                vec2 c1=vec2(-0.28+0.12*sin(phase*0.012),0.05*cos(phase*0.01));
                vec2 c2=vec2(0.31*cos(phase*0.009),0.24*sin(phase*0.011));
                vec2 d1=p-c1,d2=p-c2;
                float a1=atan(d1.y,d1.x),a2=atan(d2.y,d2.x);
                float r1=length(d1),r2=length(d2);
                float wave1=sin(r1*(17.0+variant*3.0)-a1*1.25-phase*0.16);
                float wave2=sin(r2*14.0+a2*1.05+phase*0.13);
                float spiral=exp(-abs(wave1)*18.0)*0.68;
                float target=exp(-abs(wave2)*22.0)*0.42;
                float collision=exp(-abs(wave1-wave2)*16.0)*0.16;
                return clamp(spiral+target+collision,0.0,1.25);
            }
            // 57 — Hyperbolic Realms: Poincaré-disk conformal compression with geodesic-like arcs.
            float hyperbolicRealms(vec2 p,float phase,float variant){
                float r=min(length(p),0.985),a=atan(p.y,p.x);
                float safe=clamp(min(r,0.985),0.0,0.985);
                float metric=log((1.0+safe)/max(1.0-safe,0.015));
                float sectors=7.0+floor(variant*5.0);
                float wedge=abs(mod(a+3.1415926/sectors,6.2831853/sectors)-3.1415926/sectors);
                float geodesic=abs(sin(wedge*sectors*1.5+metric*0.72+phase*0.018));
                float radial=abs(sin(metric*(2.4+variant*0.5)-wedge*2.0-phase*0.014));
                float disk=1.0-smoothstep(0.965,1.0,r);
                float arc=exp(-geodesic*34.0)*0.62;
                float tile=exp(-radial*25.0)*0.36;
                float rim=exp(-abs(r-0.94)*38.0)*0.18;
                return clamp((arc+tile+rim)*disk,0.0,1.25);
            }
            // 58 — Moiré Oceans: two near-frequency wave lattices create slow optical tides.
            float moireOceans(vec2 p,float phase,float variant){
                float angle=0.035*sin(phase*0.012)+0.11+variant*0.12;
                vec2 q=vec2(cos(angle)*p.x-sin(angle)*p.y,sin(angle)*p.x+cos(angle)*p.y);
                float f1=sin(p.x*19.0+sin(p.y*2.0+phase*0.018)*1.4);
                float f2=sin(q.x*19.7+q.y*1.1-phase*0.016+0.7);
                float beat=abs(f1-f2);
                float moire=exp(-beat*18.0);
                float tides=0.5+0.5*cos((f1+f2)*5.0+phase*0.022);
                float horizon=exp(-abs(sin(p.y*3.0+sin(p.x*2.0+phase*0.02)))*22.0)*0.16;
                return clamp(moire*(0.62+0.38*tides)+horizon,0.0,1.25);
            }

"""
        private const val FRAGMENT_PART_B1 = """            // LUMINOUS MATHEMATICAL ATLAS — 98 MODES
            // Fifty-nine bounded 2D mathematical-art generators. All loops have compile-time
            // bounds; no raymarching, dynamic allocation, texture feedback or extra pass.
            float mathLine(vec2 p, vec2 a, vec2 b, float width){
                vec2 ab=b-a; float h=clamp(dot(p-a,ab)/max(dot(ab,ab),0.00001),0.0,1.0);
                return exp(-length(p-(a+h*ab))/max(width,0.0001));
            }
            float mathHash(vec2 p){ return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453); }
            float hyperbolicAtlas(vec2 p,float phase,float variant){
                float r=length(p); float a=atan(p.y,p.x);
                float disk=1.0-smoothstep(0.94,1.02,r);
                float safeR=min(r,0.985);
                float xh=safeR*0.94; float mapped=log((1.0+xh)/max(1.0-xh,0.0001));
                float sides=5.0+floor(variant*5.0);
                float sector=6.2831853/sides;
                float folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                float radial=abs(fract(mapped*(1.15+variant*0.65)+folded*0.42+phase*0.025)-0.5);
                float angular=abs(sin(folded*(sides*1.5)+mapped*0.62));
                return (exp(-radial*48.0)*0.72+exp(-angular*34.0)*0.28)*disk;
            }
            float aperiodicAtlas(vec2 p,float phase,float variant){
                float field=0.0;
                for(int i=0;i<5;i++){
                    float a=phase*0.025+float(i)*1.2566371+variant*0.17;
                    vec2 n=vec2(cos(a),sin(a));
                    float f=dot(p,n)*(2.7+variant*1.2)+0.17*sin(dot(p,vec2(-n.y,n.x))*1.7);
                    field+=exp(-abs(sin(f*3.1415926))*25.0)*0.2;
                }
                return field;
            }
            float moduloAtlas(vec2 p,float phase,float variant){
                float result=0.0; float angle=atan(p.y,p.x); float radius=length(p);
                float multiplier=2.0+floor(variant*8.0);
                for(int i=0;i<24;i++){
                    float u=float(i)/24.0;
                    float v=fract(u*multiplier+0.013*sin(phase+u*6.28318));
                    vec2 a=vec2(cos(u*6.28318),sin(u*6.28318))*0.78;
                    vec2 b=vec2(cos(v*6.28318),sin(v*6.28318))*0.78;
                    result=max(result,mathLine(p,a,b,0.0045+variant*0.001));
                }
                float rim=exp(-abs(radius-0.79)*42.0);
                return max(result,rim*0.35)*(0.82+0.18*cos(angle*3.0+phase));
            }
            float attractorAtlas(vec2 p,float phase,float variant){
                vec2 z=p*0.72+vec2(0.13*sin(phase*0.07),0.11*cos(phase*0.05));
                float trap=1.0;
                for(int i=0;i<6;i++){
                    float fi=float(i);
                    z=vec2(sin((1.25+variant*0.42)*z.y+phase*0.012+fi*0.11),
                           sin((1.35+variant*0.37)*z.x-phase*0.010-fi*0.09));
                    trap=min(trap,abs(length(z)-0.46-0.12*sin(atan(z.y,z.x)*5.0+phase*0.02)));
                }
                return exp(-trap*(34.0+variant*9.0));
            }
            float apollonianAtlas(vec2 p,float phase,float variant){
                float d=1.0;
                vec2 z=p*(1.1+variant*0.24);
                for(int i=0;i<6;i++){
                    float fi=float(i);
                    float a=fi*2.3999632+phase*0.008;
                    vec2 c=0.46*vec2(cos(a),sin(a));
                    float rr=0.42/(1.0+fi*0.36);
                    float circle=abs(length(z-c)-rr);
                    d=min(d,circle);
                    z=abs(z)-vec2(0.31+0.025*mod(fi,3.0));
                    z=rot2(z,0.31+fi*0.07);
                }
                return exp(-d*92.0);
            }
            float growthAtlas(vec2 p,float phase,float variant){
                // Analytic reaction-diffusion/Turing-like labyrinth and branching growth.
                float r=length(p); float a=atan(p.y,p.x);
                float feed=sin(p.x*(5.0+variant*2.0)+sin(p.y*2.1+phase*0.025)*1.7);
                float react=cos(p.y*(5.4+variant*1.8)-sin(p.x*1.8-phase*0.021)*1.5);
                float maze=abs(feed*react);
                float spots=abs(sin((r*8.0+sin(a*5.0+phase*0.018)*1.7)*(1.0+variant*0.18)));
                float branch=abs(sin(a*(5.0+floor(variant*7.0))+log(r+0.12)*4.0+phase*0.018));
                return max(exp(-abs(maze-0.24)*19.0),max(exp(-abs(spots-0.38)*24.0),exp(-branch*24.0)*0.42));
            }
            float phyllotaxisAtlas(vec2 p,float phase,float variant){
                float best=0.0;
                for(int i=0;i<24;i++){
                    float fi=float(i);
                    float a=fi*2.3999632+phase*0.012;
                    float r=0.045*sqrt(fi)*(0.88+variant*0.18);
                    vec2 c=r*vec2(cos(a),sin(a));
                    float dotGlow=exp(-dot(p-c,p-c)*(650.0-fi*5.0));
                    best=max(best,dotGlow);
                }
                return best;
            }
            float guillocheAtlas(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x), r=length(p);
                float f=sin(a*(9.0+floor(variant*9.0))+sin(a*3.0+phase*0.02)*2.0);
                float g=sin(r*(19.0+variant*13.0)+cos(a*7.0-phase*0.018)*2.4);
                return max(exp(-abs(f)*19.0),exp(-abs(g)*24.0))*exp(-r*0.16);
            }
            float mobiusAtlas(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x); float r=length(p);
                float twist=a*0.5+phase*0.018;
                float ribbon=abs(sin((r-0.34*sin(twist*2.0+variant))*22.0+twist*4.0));
                float crossFold=abs(sin(a*6.0+twist+r*8.0));
                return max(exp(-ribbon*22.0),exp(-crossFold*25.0)*0.65);
            }
            float cellularAtlas(vec2 p,float phase,float variant){
                vec2 q=p*(5.0+variant*2.0); vec2 cell=floor(q); vec2 f=fract(q)-0.5;
                float nearest=2.0, second=2.0;
                for(int y=-1;y<=1;y++) for(int x=-1;x<=1;x++){
                    vec2 g=vec2(float(x),float(y)); vec2 id=cell+g;
                    vec2 jitter=vec2(mathHash(id+vec2(1.7,3.1)),mathHash(id+vec2(7.2,2.4)))-0.5;
                    vec2 d=g+jitter*0.72-f;
                    float v=length(d);
                    if(v<nearest){second=nearest;nearest=v;} else if(v<second){second=v;}
                }
                return exp(-abs(second-nearest-0.12)*34.0);
            }
            float interferenceAtlas(vec2 p,float phase,float variant){
                float a=sin(dot(p,vec2(8.0,5.1))+phase*0.018);
                float b=sin(dot(p,vec2(-3.7,9.4))+phase*0.015+variant);
                float c=sin(dot(p,vec2(7.1,-8.2))-phase*0.012);
                return max(exp(-abs(a-b)*23.0),exp(-abs(b-c)*26.0)*0.65);
            }
            float valueNoise2(vec2 p){
                vec2 i=floor(p), f=fract(p); f=f*f*(3.0-2.0*f);
                float a=mathHash(i), b=mathHash(i+vec2(1.0,0.0));
                float c=mathHash(i+vec2(0.0,1.0)), d=mathHash(i+vec2(1.0,1.0));
                return mix(mix(a,b,f.x),mix(c,d,f.x),f.y);
            }
            float flowingFbmAtlas(vec2 p,float phase,float variant){
                // Four fixed octaves, ridge folding and a second low-cost contour rail.
                vec2 drift=vec2(0.11*sin(phase*0.012),0.09*cos(phase*0.010));
                vec2 q=rot2(p+drift,0.16*sin(phase*0.008));
                float sum=0.0,amp=0.52;
                for(int i=0;i<4;i++){
                    float fi=float(i);
                    sum+=valueNoise2(q*(2.05+variant*0.55)+fi*3.17)*amp;
                    q=rot2(q*2.01,0.27+fi*0.035); amp*=0.48;
                }
                float ridge=1.0-abs(sum-0.48)*2.0;
                float contour=exp(-abs(fract(sum*5.2)-0.5)*23.0);
                float fine=valueNoise2(p*13.0+drift*2.0);
                return clamp(pow(max(ridge,0.0),1.35)*0.72+contour*0.22+fine*0.10,0.0,1.0);
            }
            float voronoiCrystalAtlas(vec2 p,float phase,float variant){
                vec2 q=rot2(p,0.08*sin(phase*0.012))*(5.0+variant*1.8);
                vec2 cell=floor(q), f=fract(q); float f1=2.0,f2=2.0; vec2 nearest=vec2(0.0);
                for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++){
                    vec2 id=cell+vec2(float(x),float(y));
                    vec2 off=vec2(mathHash(id+vec2(2.1,4.7)),mathHash(id+vec2(8.3,1.9)))-0.5;
                    vec2 d=vec2(float(x),float(y))+0.5+off*0.62-f; float n=length(d);
                    if(n<f1){f2=f1;f1=n;nearest=d;}else if(n<f2)f2=n;
                }
                float seam=exp(-abs(f2-f1-0.055)*54.0);
                float facet=exp(-abs(f1-0.34)*13.0)*0.42;
                float glint=exp(-dot(nearest,nearest)*34.0)*0.16;
                return clamp(seam*0.72+facet+glint,0.0,1.0);
            }
            float reactionDiffusionAtlas(vec2 p,float phase,float variant){
                // Analytic Gray-Scott/Turing-inspired field; no texture feedback or grid simulation.
                vec2 flow=vec2(0.08*sin(p.y*2.1+phase*0.012),0.07*cos(p.x*2.0-phase*0.011));
                vec2 q=p+flow;
                float a=sin(q.x*(5.0+variant)+sin(q.y*2.0+phase*0.018)*1.6);
                float b=cos(q.y*(5.6+variant)-sin(q.x*1.8-phase*0.015)*1.4);
                float c=sin((q.x+q.y)*3.2+sin(q.x*4.0-q.y*2.0)*0.8);
                float cells=sin(q.x*11.0+sin(q.y*7.0+phase*0.01))*sin(q.y*10.0);
                float islands=exp(-abs(a*b-0.22)*25.0);
                float labyrinth=exp(-abs(c-0.18)*22.0)*0.72;
                float micro=exp(-abs(cells-0.12)*18.0)*0.18;
                return clamp(max(islands,labyrinth)+micro,0.0,1.0);
            }
            float cellularAutomataAtlas(vec2 p,float phase,float variant){
                // Actual bounded Rule-90 evolution in a 32-cell row, 16 rows deep.
                float x=clamp(floor((p.x+1.0)*16.0),0.0,31.0);
                float row=clamp(floor((p.y+1.0)*8.0),0.0,15.0);
                uint seedColumn=uint(clamp(floor(variant*31.0),0.0,31.0));
                uint state=1u<<seedColumn;
                for(int i=0;i<15;i++){
                    if(float(i)<row) state=(state<<1u)^(state>>1u);
                }
                uint cellBit=(state>>uint(x))&1u;
                float alive=float(cellBit);
                float gridLine=exp(-abs(fract((p.x+1.0)*16.0)-0.5)*34.0);
                return max(alive,gridLine*alive*0.55);
            }
            float stochasticLSystemAtlas(vec2 p,float phase,float variant){
                float best=1.0;
                for(int i=0;i<7;i++){ float fi=float(i); float y=-0.72+fi*0.22; float sway=sin(phase*0.018+fi*1.13+variant*5.0)*0.10; vec2 a=vec2(sway,y); vec2 b=a+vec2((0.16+variant*0.08)*sin(fi*1.7+phase*0.004),0.23); best=min(best,segmentDistance(p,a,b)); vec2 m=(a+b)*0.5; best=min(best,segmentDistance(p,m,m+vec2(-0.13,0.14))); best=min(best,segmentDistance(p,m,m+vec2(0.13,0.14))); }
                return exp(-best*64.0);
            }
            float domainWarpAtlas(vec2 p,float phase,float variant){
                vec2 warp=vec2(valueNoise2(p*3.0+phase*0.003),valueNoise2(p*3.0+vec2(7.1,3.4)-phase*0.002))-0.5;
                vec2 q=p+warp*(0.20+variant*0.12); return flowingFbmAtlas(q*1.25,phase+13.0,variant);
            }
            float hybridProceduralAtlas(vec2 p,float phase,float variant){
                float fern=exp(-abs(sin(atan(p.y,p.x)*5.0+log(length(p)+0.14)*3.0))*23.0);
                float crystal=voronoiCrystalAtlas(p*0.72,phase,variant);
                float flow=flowingFbmAtlas(p*0.82,phase,variant);
                return clamp(fern*0.34+crystal*0.34+flow*0.42,0.0,1.0);
            }

            // Perlin-style gradient noise with four fixed octaves (Equation Atlas: Perlin/fBm).
            vec2 gradientNoiseDirection(vec2 cell){
                float a=mathHash(cell+vec2(17.1,31.7))*6.2831853;
                return vec2(cos(a),sin(a));
            }
            float gradientNoise2(vec2 p){
                vec2 i=floor(p),f=fract(p),u=f*f*(3.0-2.0*f);
                float n00=dot(gradientNoiseDirection(i),f);
                float n10=dot(gradientNoiseDirection(i+vec2(1.0,0.0)),f-vec2(1.0,0.0));
                float n01=dot(gradientNoiseDirection(i+vec2(0.0,1.0)),f-vec2(0.0,1.0));
                float n11=dot(gradientNoiseDirection(i+vec2(1.0,1.0)),f-vec2(1.0,1.0));
                return 0.5+0.5*mix(mix(n00,n10,u.x),mix(n01,n11,u.x),u.y);
            }
            float perlinRibbonAtlas(vec2 p,float phase,float variant){
                float sum=0.0,amp=0.5; vec2 q=p*1.8+vec2(phase*0.002,-phase*0.0015);
                for(int i=0;i<4;i++){
                    sum+=gradientNoise2(q)*amp;
                    q=rot2(q*2.03,0.37+variant*0.08); amp*=0.5;
                }
                float ridge=abs(sum-0.48);
                float contour=exp(-ridge*(22.0+variant*8.0));
                float flow=exp(-abs(gradientNoise2(p*2.1+phase*0.001)-0.5)*12.0);
                return clamp(contour*0.82+flow*0.18,0.0,1.0);
            }
            // Voronoi cell boundaries are the dual graph of a Delaunay triangulation.
            // This renders both the triangular edge web and its luminous seed vertices.
            float delaunayAtlas(vec2 p,float phase,float variant){
                vec2 q=p*(4.2+variant*1.8)+vec2(phase*0.001,-phase*0.0007);
                vec2 cell=floor(q),f=fract(q);
                float nearest=2.0,second=2.0; vec2 nearestSite=vec2(0.0);
                for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++){
                    vec2 g=vec2(float(x),float(y)),id=cell+g;
                    vec2 jitter=vec2(mathHash(id+vec2(3.7,8.1)),mathHash(id+vec2(9.2,2.6)))-0.5;
                    vec2 site=g+0.5+jitter*0.62;
                    float d=length(site-f);
                    if(d<nearest){second=nearest;nearest=d;nearestSite=site;}
                    else if(d<second){second=d;}
                }
                float edge=exp(-abs(second-nearest-0.055)*48.0);
                float vertex=exp(-nearest*nearest*115.0);
                float shimmer=0.82+0.18*sin(phase*0.045+nearestSite.x*7.0+nearestSite.y*5.0);
                return clamp(edge*0.78+vertex*0.62*shimmer,0.0,1.0);
            }
            // Boids-inspired flowing swarm: a fixed 12-orb analytic flock. The shared
            // heading and bounded phase offsets evoke alignment/cohesion without a
            // per-frame simulation or unbounded particle state.
            float boidSwarmAtlas(vec2 p,float phase,float variant){
                float field=0.0;
                vec2 flockCenter=0.16*vec2(sin(phase*0.012),cos(phase*0.009));
                for(int i=0;i<12;i++){
                    float fi=float(i);
                    float a=fi*2.3999632+phase*0.014;
                    float lane=0.20+0.035*sin(fi*1.7+phase*0.008);
                    vec2 radial=vec2(cos(a),sin(a));
                    vec2 pos=flockCenter+radial*lane+
                        vec2(sin(phase*0.018+fi*0.71),cos(phase*0.016-fi*0.63))*0.075;
                    vec2 heading=vec2(-radial.y,radial.x);
                    vec2 tail=pos-heading*(0.045+variant*0.018);
                    float orb=exp(-dot(p-pos,p-pos)*(520.0+variant*90.0));
                    float wake=exp(-segmentDistance(p,pos,tail)*(58.0+variant*12.0))*0.32;
                    field+=orb+wake;
                }
                return clamp(field*0.52,0.0,1.0);
            }
            // Living Coral: an analytic reaction-diffusion-inspired colony. The radial
            // growth ribs and nested cellular spots evoke coral polyps without a costly
            // full-resolution Gray-Scott simulation or feedback texture.
            float livingCoralAtlas(vec2 p,float phase,float variant){
                float r=max(length(p),0.0001),a=atan(p.y,p.x);
                float lobes=6.0+floor(variant*4.0);
                float radialGrowth=0.34+0.10*sin(a*lobes+phase*0.018)+0.035*sin(a*lobes*2.0-phase*0.013);
                float branchWave=abs(sin(a*lobes+sin(r*12.0-phase*0.02)*1.35));
                float ribs=exp(-abs(branchWave-r*1.55)*23.0);
                float growthEdge=exp(-abs(r-radialGrowth)*34.0);
                float polyps=exp(-abs(sin(r*31.0+sin(a*lobes)*2.0-phase*0.025))*19.0)*
                    exp(-abs(r-radialGrowth*0.72)*8.0);
                float innerCells=exp(-abs(sin(a*lobes*1.5+r*18.0+phase*0.02))*22.0)*exp(-r*1.8);
                return clamp(ribs*0.46+growthEdge*0.40+polyps*0.48+innerCells*0.16,0.0,1.0);
            }
            // Cosmic Currents: contours of an analytic stream function. Its rotated
            // gradient is divergence-free, creating coherent curl-flow channels with
            // three fixed harmonic scales and no iterative particle simulation.
            float cosmicCurrentsAtlas(vec2 p,float phase,float variant){
                vec2 q=rot2(p,0.12*sin(phase*0.012));
                float psi=sin(q.x*(2.2+variant*0.45)+phase*0.014)*sin(q.y*1.75-phase*0.011);
                psi+=0.34*sin(q.x*3.7-q.y*2.1+phase*0.008);
                psi+=0.13*cos(q.x*6.1+q.y*4.2-phase*0.006);
                float stream=exp(-abs(sin(psi*(8.0+variant*2.0)+phase*0.012))*24.0);
                float eddy=exp(-abs(length(q-0.28*vec2(sin(phase*0.009),cos(phase*0.008)))-
                    (0.16+0.035*sin(phase*0.018)))*32.0);
                return clamp(stream*0.78+eddy*0.22,0.0,1.0);
            }
            // Chaotic Silk: a bounded De-Jong/Clifford-style attractor map. Seven
            // iterations produce woven orbit-trap contours rather than a point cloud.
            float chaoticSilkAtlas(vec2 p,float phase,float variant){
                vec2 z=p*0.72+vec2(0.11*sin(phase*0.009),0.09*cos(phase*0.011));
                float trap=1.0;
                float aa=1.35+variant*0.34+0.12*sin(phase*0.006);
                float bb=1.62+variant*0.27+0.10*cos(phase*0.005);
                for(int i=0;i<7;i++){
                    float fi=float(i);
                    z=vec2(sin(aa*z.y+phase*0.004+fi*0.025)-cos(bb*z.x),
                           sin(bb*z.x-phase*0.003-fi*0.021)-cos(aa*z.y));
                    trap=min(trap,abs(z.x*0.72+z.y*0.48+0.16*sin(atan(z.y,z.x)*5.0+phase*0.01)));
                }
                float lace=exp(-trap*(38.0+variant*8.0));
                float orbit=exp(-abs(length(z)-0.72)*18.0);
                return clamp(lace*0.82+orbit*0.18,0.0,1.0);
            }
            // Neural Gardens: a fixed eight-stem Physarum/mycelium-inspired network.
            // Curved branches and return loops make a connected living garden while
            // keeping all geometry analytic and the work per pixel strictly bounded.
            float neuralGardenAtlas(vec2 p,float phase,float variant){
                float field=0.0;
                for(int i=0;i<8;i++){
                    float fi=float(i),a=fi*0.78539816+phase*0.006;
                    vec2 dir=vec2(cos(a),sin(a));
                    vec2 side=vec2(-dir.y,dir.x);
                    float reach=0.34+0.10*sin(phase*0.009+fi*0.83)+variant*0.05;
                    vec2 root=dir*0.055;
                    vec2 elbow=dir*(reach*0.56)+side*(0.075*sin(phase*0.012+fi));
                    vec2 tip=dir*reach+side*(0.12*sin(phase*0.010+fi*1.7));
                    field+=exp(-segmentDistance(p,root,elbow)*58.0);
                    field+=exp(-segmentDistance(p,elbow,tip)*66.0);
                    vec2 loopCenter=elbow+side*0.085;
                    float loopRadius=0.045+0.012*sin(phase*0.014+fi);
                    field+=exp(-abs(length(p-loopCenter)-loopRadius)*48.0)*0.62;
                    field+=exp(-dot(p-tip,p-tip)*420.0)*0.72;
                }
                float center=exp(-dot(p,p)*38.0);
                return clamp(field*0.30+center*0.38,0.0,1.0);
            }

            // Clifford-inspired attractor field. A fixed 12-step recurrence keeps
            // the structure deterministic and bounded on mobile fragment hardware.
            float cliffordAttractorAtlas(vec2 p,float phase,float variant){
                float a=1.35+0.42*sin(variant*6.28318),b=1.72+0.38*cos(variant*5.1);
                float c=0.62+0.24*cos(phase*0.17),d=0.58+0.25*sin(phase*0.13);
                vec2 z=p*0.34+vec2(0.13*sin(phase*0.21),0.11*cos(phase*0.17));
                float trap=4.0,energy=0.0;
                for(int i=0;i<12;i++){
                    vec2 next=vec2(sin(a*z.y)+c*cos(a*z.x),sin(b*z.x)-d*cos(b*z.y));
                    z=mix(z,next,0.78);
                    trap=min(trap,length(z-p*0.34));
                    energy+=exp(-dot(z,z)*1.8);
                }
                float fil=exp(-trap*(17.0+variant*7.0));
                float folds=0.5+0.5*cos((z.x-z.y)*8.0+phase*0.31);
                return clamp(fil*(0.55+folds*0.45)+energy*0.012,0.0,1.0);
            }
            // Samila-inspired parametric transforms: polar, nonlinear and
            // rotational mappings create distinct organic mathematical plates.
            float samilaTransformAtlas(vec2 p,float phase,float variant){
                float r=length(p),a=atan(p.y,p.x);
                float k1=3.0+floor(variant*5.0),k2=5.0+floor(fract(variant*7.31)*7.0);
                float radial= r + 0.105*sin(a*k1+phase*0.23)
                    +0.072*cos(a*k2-r*5.0-phase*0.19);
                float warped=a+0.34*sin(r*5.2-phase*0.16)+0.16*sin(a*3.0+phase*0.11);
                float petals=abs(sin(warped*k1+sin(warped*k2+phase*0.2)*0.62));
                float rings=abs(sin(radial*(17.0+variant*9.0)+phase*0.32));
                float lattice=abs(sin((p.x+0.23*sin(p.y*3.0+phase))*7.0)*
                    cos((p.y+0.19*cos(p.x*3.2-phase))*8.0));
                float structure=exp(-abs(petals-radial*1.55)*19.0);
                return clamp(structure*(0.54+0.46*exp(-rings*5.0))+
                    exp(-abs(lattice-0.28)*22.0)*0.22,0.0,1.0);
            }
            // Restored Tesla radial electrical garden as a background artwork,
            // independent of touch events and reliably selectable as Atlas #28.
            float teslaElectricGardenAtlas(vec2 p,float phase,float variant){
                float r=max(length(p),0.0001),a=atan(p.y,p.x);
                float sectors=9.0+floor(variant*3.0);
                float sector=6.2831853/sectors;
                float folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                float radial=log(r+0.14)*(5.1+variant*1.2)-phase*0.38;
                float trunk=abs(folded-(0.045+0.025*sin(radial*1.55)));
                float branches=abs(sin(radial*2.0+folded*sectors*2.4+
                    sin(radial*3.0+phase)*0.42));
                float forks=abs(sin(radial*1.28-folded*sectors*1.18+phase*0.31));
                float filament=min(trunk*1.45,abs(branches-0.22)*0.52+trunk*0.38);
                filament=min(filament,forks*0.29+trunk*0.43);
                float glow=exp(-filament*(42.0+variant*12.0));
                float corona=exp(-abs(r-(0.20+0.035*sin(phase*0.22)))*13.0)*0.18;
                return clamp(glow+corona,0.0,1.0);
            }

            // Crystal Bloom: layered radial petals with faceted crystalline seams.
            float crystalBloomAtlas(vec2 p,float phase,float variant){
                float r=max(length(p),0.0001),a=atan(p.y,p.x);
                float petals=abs(sin(a*(8.0+floor(variant*5.0))+0.34*sin(r*8.0-phase*0.2)));
                float petalEdge=exp(-abs(petals-r*(1.65+variant*0.48))*21.0);
                float facets=exp(-abs(sin(r*22.0-a*4.0+phase*0.22))*24.0);
                float core=exp(-r*r*17.0);
                return clamp(petalEdge*(0.58+0.42*facets)+core*0.42,0.0,1.0);
            }
            // Harmonic sculpture: interlaced Lissajous curves and overtone echoes.
            float harmonicSculptureAtlas(vec2 p,float phase,float variant){
                vec2 q=rot2(p,0.12*sin(phase*0.17));
                float fx=5.0+floor(variant*5.0),fy=4.0+floor(fract(variant*3.7)*6.0);
                float xCurve=sin(q.y*fx+phase*0.13),yCurve=sin(q.x*fy-phase*0.11);
                float weave=abs(xCurve-yCurve*0.82);
                float overtone=abs(sin(q.x*(fx+fy*0.5)+sin(q.y*3.0+phase)));
                return clamp(exp(-weave*24.0)*0.82+exp(-abs(overtone-0.32)*26.0)*0.34,0.0,1.0);
            }
            // Prismatic flow ribbons: several smooth, drifting parametric strands.
            float prismaticFlowAtlas(vec2 p,float phase,float variant){
                float flowA=abs(sin(p.y*(4.2+variant*2.0)+sin(p.x*3.0+phase*0.16)*1.1+phase*0.21)-p.x*1.8);
                float flowB=abs(sin(p.x*(3.5+variant*2.4)-cos(p.y*2.8-phase*0.13)*0.9+phase*0.17)-p.y*1.55);
                float flowC=abs(sin((p.x+p.y)*3.1+sin(p.x*4.0-phase*0.15))-0.18*cos(p.y*5.0));
                return clamp(exp(-flowA*18.0)*0.68+exp(-flowB*19.0)*0.62+
                    exp(-flowC*22.0)*0.28,0.0,1.0);
            }
            // Liquid topography: nested elevation contours with slow domain drift.
            float liquidTopographyAtlas(vec2 p,float phase,float variant){
                vec2 q=p+vec2(0.12*sin(p.y*2.6+phase*0.12),0.10*cos(p.x*2.2-phase*0.10));
                float terrain=length(q)*(18.0+variant*8.0)+
                    1.7*sin(q.x*3.2+phase*0.18)+1.4*cos(q.y*3.7-phase*0.16)+
                    0.7*sin((q.x+q.y)*5.0+phase*0.11);
                float contours=exp(-abs(sin(terrain))*25.0);
                float secondary=exp(-abs(sin(terrain*0.48+0.8))*31.0)*0.42;
                return clamp(contours+secondary,0.0,1.0);
            }
            // Maurer rose: a rose curve with angularly stepped connecting chords.
            float maurerRoseAtlas(vec2 p,float phase,float variant){
                float r=length(p),a=atan(p.y,p.x);
                float petals=5.0+2.0*floor(variant*4.0);
                float rose=abs(r-(0.48+0.25*cos(petals*a+phase*0.12)));
                float stepAngle=0.19+variant*0.13;
                float chord=abs(sin(a/stepAngle+phase*0.035));
                float web=exp(-abs(chord-r*1.45)*23.0);
                float ring=exp(-abs(r-0.48)*18.0);
                return clamp(exp(-rose*25.0)*0.78+web*0.34+ring*0.12,0.0,1.0);
            }

            float lineSegmentDistance(vec2 p,vec2 a,vec2 b){
                vec2 pa=p-a,ba=b-a;
                float h=clamp(dot(pa,ba)/max(dot(ba,ba),0.0001),0.0,1.0);
                return length(pa-ba*h);
            }

            // Glossy bead constellations: luminous glass-like spheres joined by
            // fine, gently moving filaments. Fixed eight-bead workload.
            float glassBeadConstellationAtlas(vec2 p,float phase,float variant){
                float field=0.0,threads=0.0;
                vec2 previous=vec2(0.0),first=vec2(0.0);
                for(int i=0;i<8;i++){
                    float fi=float(i);
                    float a=fi*0.785398+phase*0.075+variant*0.8;
                    float r=0.48+0.075*sin(phase*0.21+fi*1.7+variant*3.0);
                    vec2 c=vec2(cos(a),sin(a))*r;
                    if(i==0) first=c;
                    if(i>0){
                        threads+=exp(-lineSegmentDistance(p,previous,c)*92.0)*0.34;
                        vec2 crossLink=vec2(cos(a+0.785398),sin(a+0.785398))*(0.25+0.04*sin(phase*0.13+fi));
                        threads+=exp(-lineSegmentDistance(p,c,crossLink)*78.0)*0.13;
                    }
                    previous=c;
                    vec2 d=p-c;
                    float rr=length(d);
                    float body=(1.0-smoothstep(0.072,0.105,rr))*0.42;
                    float rim=exp(-abs(rr-0.078)*78.0)*0.55;
                    vec2 spec=d/0.083+vec2(0.32,0.36);
                    float highlight=exp(-dot(spec,spec)*18.0)*0.95;
                    float innerGlow=exp(-dot(d-vec2(-0.018,0.018),d-vec2(-0.018,0.018))*210.0)*0.32;
                    field+=body+rim+highlight+innerGlow;
                }
                threads+=exp(-lineSegmentDistance(p,previous,first)*92.0)*0.34;
                float halo=exp(-abs(length(p)-0.72)*28.0)*0.18;
                return clamp(field*0.72+threads+halo,0.0,1.35);
            }

            // Sculpted silk: multiple continuous curves fold around one another.
            float liquidLineSculptureAtlas(vec2 p,float phase,float variant){
                float lines=0.0;
                for(int i=0;i<7;i++){
                    float fi=float(i);
                    float x=p.x*(2.1+fi*0.17)+phase*0.12+fi*0.73;
                    float y=0.34*sin(x+phase*0.10)+0.16*sin(x*2.15-fi*0.41+variant*4.0);
                    float d=abs(p.y-y);
                    float width=0.010+0.003*sin(fi+variant*5.0);
                    lines+=exp(-d/max(width,0.006))*0.22;
                    float mirrored=abs(p.y+y*0.72+0.12*sin(p.x*2.0+fi));
                    lines+=exp(-mirrored*58.0)*0.12;
                }
                float contour=exp(-abs(sin(length(p)*17.0+atan(p.y,p.x)*2.0+phase*0.08))*22.0)*0.14;
                return clamp(lines+contour,0.0,1.25);
            }

            // Prismatic wave garden: five broad ribbons with fine parallel edges.
            float prismaticWaveGardenAtlas(vec2 p,float phase,float variant){
                float field=0.0;
                for(int i=0;i<5;i++){
                    float fi=float(i);
                    float y0=(fi-2.0)*0.19;
                    float wave=0.20*sin(p.x*(2.4+fi*0.21)+phase*0.10+fi*1.2)+
                        0.075*sin(p.x*4.1-phase*0.07+fi*0.8+variant*3.0);
                    float d=abs(p.y-y0-wave);
                    float ribbon=exp(-d*43.0);
                    float edge=exp(-abs(d-0.018)*88.0)*0.48;
                    float crest=0.5+0.5*cos(p.x*3.0+fi*1.7+phase*0.12);
                    field+=(ribbon*0.42+edge)* (0.58+0.42*crest);
                }
                return clamp(field,0.0,1.35);
            }

            // Orbiting glass beads on nested ellipses, linked by curved orbital lace.
            float orbitalBeadMandalaAtlas(vec2 p,float phase,float variant){
                float field=0.0,links=0.0;
                vec2 prev=vec2(0.0);
                for(int i=0;i<10;i++){
                    float fi=float(i);
                    float a=fi*0.628319+phase*0.055;
                    float r=0.39+0.12*sin(a*2.0+variant*5.0);
                    vec2 c=vec2(cos(a)*r,sin(a)*r*0.78);
                    if(i>0) links+=exp(-lineSegmentDistance(p,prev,c)*88.0)*0.27;
                    prev=c;
                    vec2 d=p-c;
                    float rr=length(d);
                    float sphere=(1.0-smoothstep(0.052,0.078,rr))*0.48;
                    float rim=exp(-abs(rr-0.055)*105.0)*0.52;
                    float shine=exp(-dot(d-vec2(-0.018,0.021),d-vec2(-0.018,0.021))*620.0)*0.85;
                    field+=sphere+rim+shine;
                }
                float ring=exp(-abs(length(p)-0.66)*34.0)*0.22;
                float inner=exp(-abs(length(p)-0.22)*42.0)*0.16;
                return clamp(field*0.74+links+ring+inner,0.0,1.35);
            }

            vec2 neuralWebNode(float index,float phase){
                float gx=mod(index,3.0)-1.0, gy=floor(index/3.0)-1.0;
                vec2 c=vec2(gx*0.43,gy*0.39);
                return c+vec2(sin(phase*0.10+index*1.7),cos(phase*0.085+index*1.3))*0.045;
            }

            // Neural light web: a compact 3x3 moving node lattice with delicate links.
            float neuralLightWebAtlas(vec2 p,float phase,float variant){
                float field=0.0,edges=0.0;
                for(int i=0;i<9;i++){
                    float fi=float(i),column=mod(fi,3.0);
                    vec2 c=neuralWebNode(fi,phase);
                    vec2 d=p-c;
                    float rr=length(d);
                    field+=exp(-rr*rr*1500.0)*0.78+exp(-abs(rr-0.025)*90.0)*0.20;
                    if(column<2.0) edges+=exp(-lineSegmentDistance(p,c,neuralWebNode(fi+1.0,phase))*72.0)*0.12;
                    if(i<6) edges+=exp(-lineSegmentDistance(p,c,neuralWebNode(fi+3.0,phase))*70.0)*0.17;
                    if(column<2.0&&i<6) edges+=exp(-lineSegmentDistance(p,c,neuralWebNode(fi+4.0,phase))*64.0)*0.10;
                    if(column>0.0&&i<6) edges+=exp(-lineSegmentDistance(p,c,neuralWebNode(fi+2.0,phase))*64.0)*0.08;
                }
                float outer=exp(-abs(length(p)-0.78)*28.0)*0.12;
                return clamp(field+edges+outer,0.0,1.35);
            }

            // Fine luminous filaments leave smooth, fading-looking trails around
            // a handful of glassy anchor points; all paths are analytic and bounded.
            float luminousFilamentTrailAtlas(vec2 p,float phase,float variant){
                float trails=0.0,beads=0.0;
                for(int i=0;i<6;i++){
                    float fi=float(i);
                    float x=p.x*(1.7+fi*0.11)+phase*0.075+fi*1.05;
                    float y=0.38*sin(x*0.82+fi*0.53)+0.17*cos(x*1.9-phase*0.06+variant*4.0);
                    float d=abs(p.y-y);
                    trails+=exp(-d*62.0)*(0.20+0.05*cos(x*2.0));
                    float beadX=sin(phase*0.09+fi*1.8)*0.55;
                    float beadY=0.38*sin(beadX*0.82+fi*0.53)+0.17*cos(beadX*1.9-phase*0.06+variant*4.0);
                    vec2 bd=p-vec2(beadX,beadY);
                    beads+=exp(-dot(bd,bd)*560.0)*0.72;
                }
                float echo=exp(-abs(p.y-0.24*sin(p.x*2.4+phase*0.08))*52.0)*0.16;
                return clamp(trails+beads+echo,0.0,1.35);
            }

            // Cymatic resonance plates: nodal curves from two coupled standing-wave modes.
            // The mode pair shifts slowly, while low bands gently deform the plate geometry.
            float chladniCymaticAtlas(vec2 p,float phase,float variant){
                float n=3.0+floor(variant*4.0);
                float m=5.0+floor(fract(variant*7.31)*5.0);
                float x=p.x*2.35+0.045*sin(phase*0.11+p.y*3.0);
                float y=p.y*2.35+0.045*cos(phase*0.095+p.x*2.7);
                float a=cos(3.1415926*n*x)*cos(3.1415926*m*y);
                float b=cos(3.1415926*m*x)*cos(3.1415926*n*y);
                float node=abs(a-b);
                float harmonic=abs(sin((a+b)*5.2+phase*0.035));
                float plate=exp(-abs(node)*27.0)*(0.78+0.22*harmonic);
                float rim=exp(-abs(length(p)-0.91)*34.0)*0.20;
                return clamp(plate+rim,0.0,1.2);
            }
            // Fourier epicycle loom: a compact harmonic sum produces a living family
            // of closed curves without a particle history or an iterative orbit buffer.
            float fourierEpicycleAtlas(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x),r=length(p);
                float f=0.0;
                f+=0.43*sin(3.0*a+phase*0.12+variant*6.28318);
                f+=0.27*sin(5.0*a-phase*0.085+1.4);
                f+=0.18*cos(8.0*a+phase*0.055+variant*3.1);
                f+=0.09*sin(13.0*a-phase*0.035);
                float target=0.47+0.19*f;
                float trace=exp(-abs(r-target)*72.0);
                float inner=exp(-abs(r-(0.20+0.055*sin(4.0*a+phase*0.07)))*52.0)*0.22;
                float satellites=exp(-abs(sin(a*6.0+phase*0.025+r*13.0))*38.0)*exp(-abs(r-0.73)*12.0)*0.12;
                return clamp(trace+inner+satellites,0.0,1.2);
            }
            // Truchet labyrinth: quarter-circle tile arcs with deterministic local
            // orientation. The tile field is animated by a slow phase drift.
            float truchetLabyrinthAtlas(vec2 p,float phase,float variant){
                vec2 grid=p*(5.0+floor(variant*2.0));
                vec2 tile=floor(grid);
                vec2 local=fract(grid)-0.5;
                float orient=mathHash(tile+vec2(floor(phase*0.018)));
                float d0=abs(length(local-vec2(-0.5,-0.5))-0.5);
                float d1=abs(length(local-vec2(0.5,0.5))-0.5);
                float d2=abs(length(local-vec2(-0.5,0.5))-0.5);
                float d3=abs(length(local-vec2(0.5,-0.5))-0.5);
                float da=orient<0.5?min(d0,d1):min(d2,d3);
                float line=exp(-da*82.0);
                float joints=exp(-dot(local,local)*42.0)*0.16;
                return clamp(line*0.82+joints,0.0,1.15);
            }
            // Kolam-inspired loop gardens: continuous-looking loops weave around
            // a dot lattice, with radial petals and small luminous seed points.
            float kolamLoopGardenAtlas(vec2 p,float phase,float variant){
                vec2 grid=p*(4.0+floor(variant*2.0));
                vec2 local=fract(grid)-0.5;
                float a=atan(local.y,local.x),r=length(local);
                float petals=4.0+2.0*floor(variant*3.0);
                float loopRadius=0.235+0.075*cos(petals*a+phase*0.045);
                float loop=exp(-abs(r-loopRadius)*88.0);
                float crossing=exp(-abs(sin(petals*a*0.5+phase*0.025))*34.0)*exp(-abs(r-0.34)*18.0)*0.20;
                float dotCore=exp(-dot(local,local)*230.0)*0.52;
                return clamp(loop*0.78+crossing+dotCore,0.0,1.25);
            }
            // Celtic light knotwork: two woven ribbon systems with alternating
            // over-under highlights at crossings, kept as analytic 2D curves.
            float celticLightKnotAtlas(vec2 p,float phase,float variant){
                float scale=3.1+variant*1.4;
                float x=p.x*scale,y=p.y*scale;
                float waveA=y-0.36*sin(x*1.18+phase*0.045);
                float waveB=x-0.36*sin(y*1.18-phase*0.04+1.2);
                float dA=abs(waveA),dB=abs(waveB);
                float strandA=exp(-dA*35.0)*(0.72+0.28*cos(x*2.0+phase*0.08));
"""

        private const val FRAGMENT_PART_B1A_1 = """                float strandB=exp(-dB*35.0)*(0.72+0.28*sin(y*2.0-phase*0.07));
                float crossing=exp(-dA*24.0-dB*24.0);
                float overUnder=0.5+0.5*cos((x+y)*3.1415926+phase*0.11);
                return clamp(strandA*(1.0-crossing*0.42*overUnder)+strandB*(1.0-crossing*0.42*(1.0-overUnder)),0.0,1.25);
            }
            // Koch snowlace: repeated triangular folding creates a crystalline
            // snowflake-like boundary without recursive calls or dynamic loops.
            float kochSnowlaceAtlas(vec2 p,float phase,float variant){
                float a=atan(p.y,p.x),r=length(p);
                float sides=6.0;
                float sector=6.2831853/sides;
                float folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                float tri=cos(folded)*r;
                float wave=sin(folded*18.0+phase*0.025+variant*2.0);
                float boundary=0.56+0.095*wave+0.035*cos(folded*54.0-phase*0.018);
                float edge=exp(-abs(tri-boundary)*64.0);
                float inner=exp(-abs(r-(0.25+0.045*cos(folded*12.0+phase*0.03)))*45.0)*0.24;
                float tips=exp(-abs(folded)*70.0)*exp(-abs(r-0.72)*20.0)*0.30;
                return clamp(edge+inner+tips,0.0,1.25);
            }


            // STARSHIP PASSAGE: lightweight perspective-projected 2D starfield.
            // A fixed pool of procedural points gives depth and outward travel without
            // particles, feedback buffers, raymarching or a second render pipeline.
            vec3 starshipPassage(vec2 p,float t,float seed,float bass,float mids,float highs){
                vec2 uv=p*0.72;
                float aspect=uResolution.x/max(uResolution.y,1.0);
                uv.x*=aspect;
                vec2 drift=vec2(0.035*sin(t*0.035+seed*8.0),0.025*cos(t*0.027+seed*5.0));
                uv-=drift;
                float radius=length(uv);
                float nebula=exp(-abs(uv.y+0.18*sin(uv.x*2.1+t*0.025))*2.2)*
                    exp(-abs(uv.x)*0.72);
                vec3 col=vec3(0.003,0.006,0.020);
                col+=vec3(0.018,0.025,0.085)*nebula*0.42;
                col+=vec3(0.020,0.010,0.060)*exp(-length(uv-vec2(-0.42,0.22))*2.4)*0.22;
                float travel=0.52+0.12*clamp(bass,0.0,1.0);
                float sparkle=0.0;
                vec3 starColor=vec3(0.0);
                for(int i=0;i<64;i++){
                    float fi=float(i);
                    float h1=fract(sin(fi*127.1+seed*91.7)*43758.5453);
                    float h2=fract(sin(fi*269.5+seed*17.3)*24634.6345);
                    float speed=0.12+h1*0.72;
                    float depth=fract(h2+ t*(travel*speed)*0.30);
                    float z=mix(0.10,1.0,depth);
                    vec2 origin=(vec2(h1*2.0-1.0,h2*2.0-1.0))*vec2(aspect,1.0);
                    vec2 pos=origin*z*1.65;
                    float d=length(uv-pos);
                    float size=mix(0.0012,0.0065,depth);
                    float core=exp(-d*d/(size*size));
                    vec2 radial=normalize(pos+vec2(0.0001));
                    float streakLength=depth*depth*(0.024+0.095*speed)*(1.0+highs*0.22);
                    float along=dot(uv-pos,radial);
                    float across=length((uv-pos)-radial*along);
                    float streak=exp(-across*across/(size*size*0.42))*
                        exp(-max(-along,0.0)/max(streakLength,0.001))*
                        step(0.0,along)*0.28*depth;
                    float intensity=(core+streak)*(0.35+depth*1.25);
                    vec3 tint=mix(vec3(0.52,0.72,1.0),vec3(0.72,0.88,1.0),h1);
                    tint=mix(tint,vec3(0.72,0.58,1.0),h2*0.42);
                    tint=mix(tint,vec3(1.0,0.84,0.68),step(0.91,h1)*0.45);
                    sparkle+=intensity;
                    starColor+=tint*intensity;
                }
                col+=starColor*(0.52+0.22*mids);
                col+=vec3(0.22,0.38,0.78)*smoothstep(0.015,0.16,sparkle)*0.10;
                float edgeFade=1.0-smoothstep(0.82,1.55,radius);
                col*=0.72+0.28*edgeFade;
                col+=vec3(0.018,0.026,0.060)*bass*0.16;
                col+=vec3(0.035,0.050,0.10)*highs*0.06;
                return max(col,vec3(0.0));
            }

            // 27 additional 2D/2.5D compositions. They use bounded analytic fields,
            // filled forms and soft material volumes rather than another collection
            // of thin strokes. All iteration counts are fixed for mobile GLES 3.0.
            vec3 expandedAtlas27(vec2 p,float t,float seed,float bass,float mids,float highs,int mode,float variant){
                float ph=t*0.19+seed*31.7+variant*5.1;
                vec2 q=p+vec2(0.035*sin(t*0.11+seed*9.0),0.03*cos(t*0.09+seed*7.0));
                float r=length(q)+0.0001;
                float a=atan(q.y,q.x);
                float f=0.0;
                float detail=0.0;
                if(mode==60){ // Amoeba Bloom — soft, breathing cellular mass
                    float edge=0.34+0.075*sin(a*3.0+ph)+0.045*cos(a*7.0-ph*0.7);
                    f=1.0-smoothstep(edge-0.055,edge+0.055,r);
                    detail=exp(-abs(r-edge*0.72)*13.0)*0.45;
                }else if(mode==61){ // Liquid Membranes — overlapping translucent sacs
                    float d1=length(q-vec2(0.19*sin(ph),0.12*cos(ph*0.8)));
                    float d2=length(q+vec2(0.18*cos(ph*0.7),0.13*sin(ph)));
                    f=max(1.0-smoothstep(0.19,0.27,d1),1.0-smoothstep(0.22,0.30,d2));
                    detail=exp(-abs(d1-d2)*18.0)*0.35;
                }else if(mode==62){ // Gielis Gardens — generalized natural superformula
                    float m=5.0+floor(variant*5.0); float n1=0.55+variant*1.2;
                    float sf=pow(pow(abs(cos(m*a*0.25)),2.0)+pow(abs(sin(m*a*0.25)),2.0),-1.0/n1);
                    float edge=0.31+0.12*sf;
                    f=1.0-smoothstep(edge-0.045,edge+0.045,r);
                    detail=exp(-abs(r-edge)*25.0)*0.35;
                }else if(mode==63){ // Superellipse Sculptures — rounded-square solid volume
                    float n=2.2+variant*5.0;
                    float d=pow(pow(abs(q.x),n)+pow(abs(q.y),n),1.0/n);
                    f=1.0-smoothstep(0.29,0.38,d);
                    detail=exp(-abs(d-0.29)*22.0)*0.28;
                }else if(mode==64){ // Lemniscate Worlds — twin-lobed continuous body
                    float z=q.x*q.x+q.y*q.y;
                    float implicit=abs(z*z-0.34*(q.x*q.x-q.y*q.y));
                    f=1.0-smoothstep(0.012,0.085,implicit);
                    detail=exp(-implicit*18.0)*0.22;
                }else if(mode==65){ // Parametric Petals — broad filled petals, not wire outlines
                    float petals=5.0+floor(variant*6.0);
                    float edge=0.16+0.19*pow(0.5+0.5*cos(petals*a+ph),1.2);
                    f=1.0-smoothstep(edge-0.045,edge+0.045,r);
                    detail=exp(-abs(r-edge*0.58)*15.0)*0.3;
                }else if(mode==66){ // Mineral Genesis — faceted crystal body
                    float sector=6.2831853/(5.0+floor(variant*4.0));
                    float folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                    float edge=0.35/(0.72+0.28*cos(folded*2.0));
                    f=1.0-smoothstep(edge-0.045,edge+0.045,r);
                    detail=(0.5+0.5*cos(folded*9.0+r*13.0))*f*0.22;
                }else if(mode==67){ // Opal Architecture — layered iridescent soft facets
                    float cell=abs(sin(q.x*7.0+sin(q.y*4.0+ph))*cos(q.y*6.0-ph*0.6));
                    f=1.0-smoothstep(0.52,0.82,cell+0.23*(1.0-r));
                    detail=pow(max(cell,0.0),5.0)*0.28;
                }else if(mode==68){ // Dendritic Minerals — broad branching growth lobes
                    float branch=abs(sin(a*6.0+4.0*r+sin(a*3.0-ph)));
                    float envelope=exp(-r*1.65);
                    f=clamp((0.82-branch)*envelope*1.55,0.0,1.0);
                    detail=exp(-branch*5.0)*envelope*0.24;
                }else if(mode==69){ // Chromatic Fluidity — slow folded liquid field
                    vec2 w=q+0.12*vec2(sin(q.y*4.0+ph),cos(q.x*3.5-ph));
                    f=0.5+0.5*sin(w.x*5.0+w.y*3.0+sin(w.y*5.0-ph));
                    detail=0.5+0.5*cos(w.x*3.0-w.y*4.0+ph);
                }else if(mode==70){ // Nebula Smoke — low-frequency cloud mass
                    vec2 w=q;
                    float cloud=0.0;
                    for(int i=0;i<4;i++){
                        cloud+=abs(sin(w.x*1.7+ph*0.31)*cos(w.y*1.9-ph*0.23))*0.25;
                        w=mat2(1.62,-0.48,0.48,1.62)*w+vec2(0.11,-0.07);
                    }
                    f=1.0-smoothstep(0.34,0.78,cloud);
                    detail=cloud*0.32;
                }else if(mode==71){ // Living Swarms — dense, soft particle colonies
                    float swarm=0.0;
                    for(int i=0;i<12;i++){
                        float fi=float(i);
                        vec2 c=0.34*vec2(cos(fi*2.399+ph*0.18),sin(fi*2.399+ph*0.18));
                        float d=length(q-c);
                        swarm+=exp(-d*d*(34.0+mod(fi,3.0)*8.0));
                    }
                    f=clamp(swarm*0.72,0.0,1.0);
                    detail=clamp(swarm*0.18,0.0,0.35);
                }else if(mode==72){ // Magnetic Bloom — dipole-shaped broad field
                    float dip=abs(cos(a))*0.75+0.25;
                    float shell=exp(-abs(r-(0.18+0.22*dip))*11.0);
                    f=clamp(shell*0.85+exp(-r*r*8.0)*0.35,0.0,1.0);
                    detail=pow(dip,3.0)*shell*0.3;
                }else if(mode==73){ // Gravity Wells — overlapping curved wells
                    float d1=length(q-vec2(-0.22,0.08));
                    float d2=length(q-vec2(0.2,-0.1));
                    f=clamp(exp(-d1*d1*13.0)*0.8+exp(-d2*d2*16.0)*0.75,0.0,1.0);
                    detail=exp(-abs(d1-d2)*9.0)*0.24;
                }else if(mode==74){ // Liquid Marble — swirling mineral pigment
                    float swirl=a+2.4*r+0.24*sin(a*3.0+ph);
                    f=0.5+0.5*cos(swirl*5.0+ph*0.4);
                    detail=0.5+0.5*sin(swirl*2.0-r*8.0);
                }else if(mode==75){ // Julia Bloom — bounded complex iteration
                    vec2 z=q*1.65; vec2 c=vec2(-0.18+0.08*sin(ph),0.68+0.05*cos(ph*0.7));
                    float orbit=0.0;
                    for(int i=0;i<8;i++){ z=vec2(z.x*z.x-z.y*z.y,2.0*z.x*z.y)+c; orbit+=exp(-abs(length(z)-1.0)*3.0)*0.09; }
                    f=1.0-smoothstep(0.65,1.8,length(z)); detail=clamp(orbit,0.0,0.6);
                }else if(mode==76){ // Quaternion Dreams — compact 2D quaternion-inspired fold
                    vec2 z=q*1.45; float orbit=0.0;
                    for(int i=0;i<7;i++){ z=vec2(z.x*z.x-z.y*z.y,2.0*z.x*z.y)+vec2(-0.22,0.31)+0.07*vec2(sin(ph),cos(ph)); orbit+=exp(-length(z)*2.0)*0.08; }
                    f=1.0-smoothstep(0.45,1.55,length(z)); detail=clamp(orbit,0.0,0.5);
                }else if(mode==77){ // Recursive Gardens — nested soft circular chambers
                    vec2 z=q; float nest=0.0;
                    for(int i=0;i<4;i++){ float d=length(z); nest+=exp(-abs(d-0.34)*18.0)*0.22; z=abs(z)*2.0-vec2(0.42,0.38); }
                    f=clamp(nest+exp(-dot(q,q)*5.0)*0.35,0.0,1.0); detail=nest*0.45;
                }else if(mode==78){ // Hyperbolic Bloom — Poincare-like disk petals
                    float disk=clamp(r,0.0,0.94); float hyper=(0.5*log((1.0+disk)/(1.0-disk)))*0.65;
                    float petals=0.5+0.5*cos(7.0*a+hyper*5.0+ph);
                    f=(1.0-smoothstep(0.76,0.96,r))*pow(petals,2.0);
                    detail=exp(-abs(petals-0.65)*12.0)*(1.0-r)*0.24;
                }else if(mode==79){ // Topological Silk — filled interlocking torus lobes
                    float torus=abs(sin(3.0*a+ph)*sin(2.0*a-ph*0.6));
                    float band=exp(-abs(r-(0.28+0.09*cos(5.0*a+ph)))*12.0);
                    f=clamp(band*(0.55+0.45*torus),0.0,1.0); detail=torus*band*0.25;
                }else if(mode==80){ // Strange Attractor Gardens — compact attractor density map
                    vec2 z=q*1.2; float density=0.0;
                    for(int i=0;i<7;i++){ z=vec2(sin(1.35*z.y+ph*0.03),sin(1.55*z.x-ph*0.02))-0.18*z; density+=exp(-dot(z,z)*3.5)*0.11; }
                    f=clamp(density*2.8,0.0,1.0); detail=density*0.7;
                }else if(mode==81){ // Pi Constellations — stable digit-like point clusters
                    vec2 cell=fract(q*vec2(8.0,6.0)+0.5)-0.5;
                    float h=fract(sin(floor(q.x*8.0)*127.1+floor(q.y*6.0)*311.7+seed*19.0)*43758.5453);
                    float dotField=exp(-dot(cell,cell)*(55.0+35.0*h));
                    f=dotField*(0.35+0.65*h); detail=dotField*0.25;
                }else if(mode==82){ // Fibonacci Bloomfields — phyllotactic seed heads
                    float petals=abs(sin(a*13.0-r*31.0+ph*0.1));
                    float seeds=exp(-abs(petals-0.18)*13.0)*exp(-r*0.75);
                    f=clamp(seeds*0.9+exp(-r*r*8.0)*0.22,0.0,1.0); detail=seeds*0.35;
                }else if(mode==83){ // Interference Dreams — crossing coherent wave fields
                    float w1=sin(q.x*8.0+q.y*3.0+ph);
                    float w2=sin(q.y*7.0-q.x*2.0-ph*0.8);
                    f=0.5+0.5*w1*w2; detail=0.5+0.5*cos(q.x*4.0-q.y*5.0+ph);
                }else if(mode==84){ // Chromatic Pointillism — dense, softly merged pigment dots
                    vec2 cell=fract(q*vec2(10.0,8.0)+0.5)-0.5;
                    float d=length(cell-0.12*vec2(sin(ph),cos(ph)));
                    f=1.0-smoothstep(0.12,0.28,d); detail=exp(-d*7.0)*0.35;
                }else if(mode==85){ // Mathematical Pigments — layered color-field pools
                    float field=sin(q.x*3.1+sin(q.y*2.7+ph))+cos(q.y*3.4-sin(q.x*2.2-ph));
                    f=0.5+0.5*sin(field*2.1+ph*0.3); detail=0.5+0.5*cos(field*1.3-ph);
                }else{ // Chaotic Orbits — four slow orbit-density lobes
                    float orbit=0.0;
                    for(int i=0;i<4;i++){ float fi=float(i); vec2 c=0.26*vec2(cos(ph*0.2+fi*1.5708),sin(ph*0.2+fi*1.5708)); orbit+=exp(-abs(length(q-c)-(0.12+0.035*sin(ph+fi)))*17.0)*0.25; }
                    f=clamp(orbit,0.0,1.0); detail=orbit*0.32;
                }
                float musicShape=1.0+bass*0.035+mids*0.055+highs*0.07;
                vec3 base=palette(float(mode)*0.071+f*2.7+ph*0.025,float(mode)+variant*2.0,variant*7.0);
                vec3 accent=moodAccent(f*3.1+detail*2.0+ph*0.04);
                float body=clamp(f*musicShape,0.0,1.2);
                return (base*(0.66+body*0.34)+accent*(detail*0.28+highs*0.035))*body;
            }

            // REALM JOURNEYS (modes 87-93): all use radial optic flow, layered
            // perspective and a stable vanishing point to imply continuous travel.
            // The math is analytic 2D/2.5D; there is no raymarch or feedback buffer.
            // STATIONARY-VIEWER JOURNEY ENGINE v1.
            // The viewing origin never translates or rotates. The environment supplies
            // forward travel through perspective expansion, depth-layer parallax, and
            // bounded structures that grow toward and pass the viewer. All geometry is
            // analytic 2D/2.5D with fixed loop bounds; no raymarch, feedback buffer,
            // depth texture, dynamic allocation, or camera animation is used.
            vec3 realmJourneyAtlas(vec2 p,float t,float seed,float bass,float mids,float highs,int mode,float variant){
                float aspect=uResolution.x/max(uResolution.y,1.0);
                vec2 uv=p; uv.x*=aspect;
                float travel=t*(0.34+clamp(bass,0.0,1.0)*0.035);
                float r=length(uv)+0.0001;
                float a=atan(uv.y,uv.x);
                float pulse=0.94+0.06*sin(t*0.47+seed*6.28318);
                vec3 col=vec3(0.0018,0.0035,0.014);
                float distantHaze=exp(-r*1.25)*(0.65+0.35*sin(a*3.0+travel*0.08));
                col+=vec3(0.018,0.030,0.090)*distantHaze*0.28;

                if(mode==87){ // Wormhole Crossing — nested luminous throat rings pass the viewer
                    float twist=a+0.24*sin(r*4.0-travel*0.42);
                    float ringPhase=r*3.8-travel*0.78+0.12*sin(a*5.0+travel*0.12);
                    float rings=exp(-abs(fract(ringPhase)-0.5)*30.0);
                    float innerRings=exp(-abs(fract(r*7.1-travel*1.05)-0.5)*38.0);
                    float spokes=pow(max(0.0,cos(twist*16.0+travel*0.52)),16.0)*exp(-r*0.20);
                    float throat=exp(-r*4.0);
                    vec3 ringTint=palette(r*1.7+travel*0.035,2.0,7.0);
                    col+=ringTint*(rings*0.30+innerRings*0.12+spokes*0.10);
                    col+=vec3(0.16,0.34,0.78)*throat*(0.18+0.10*sin(travel*0.7));
                    col+=moodAccent(a*0.25+travel*0.04)*exp(-abs(r-0.74)*7.0)*0.15;
                }else if(mode==88){ // Aurora Gateway — arch sections expand from distance and pass overhead
                    float arches=0.0; vec3 archColor=vec3(0.0);
                    for(int i=0;i<9;i++){
                        float fi=float(i);
                        float z=fract(fi/9.0+travel*(0.18+fi*0.004));
                        float scale=0.10+z*1.55;
                        vec2 q=uv/scale;
                        float archR=length(vec2(q.x,q.y+0.12));
                        float arch=exp(-abs(archR-0.78)*20.0)*step(-0.22,q.y);
                        float side=exp(-abs(abs(q.x)-0.72)*24.0)*step(-0.18,q.y)*step(q.y,0.55);
                        float crown=exp(-abs(q.y-0.58)*18.0)*exp(-abs(q.x)*1.5);
                        float glow=(arch+side*0.72+crown*0.18)*(0.18+z*0.82);
                        arches+=glow;
                        archColor+=palette(fi*0.21+travel*0.022,fi,8.0)*glow*0.15;
                    }
                    col+=archColor+vec3(0.12,0.30,0.62)*arches*0.13;
                    col+=vec3(0.05,0.14,0.38)*exp(-r*1.8)*0.14;
                }else if(mode==89){ // Nebula Canyon Flight — layered canyon walls stream past in depth
                    float canyon=0.0; vec3 canyonColor=vec3(0.0);
                    for(int i=0;i<8;i++){
                        float fi=float(i);
                        float z=fract(fi/8.0+travel*(0.13+fi*0.006));
                        float scale=0.13+z*1.48;
                        vec2 q=uv/scale;
                        float bend=0.10*sin(q.y*1.8+travel*0.10+seed*7.0)+0.045*sin(q.y*4.0-travel*0.07);
                        float wall=0.58+bend+0.07*sin(q.y*3.0+fi*1.7+seed*5.0);
                        float left=1.0-smoothstep(wall-0.10,wall+0.16,q.x+1.05);
                        float right=1.0-smoothstep(wall-0.10,wall+0.16,-q.x+1.05);
                        float strata=0.5+0.5*sin(q.y*8.0+travel*0.22+fi);
                        float sideMask=clamp(max(left,right),0.0,1.0);
                        float detail=exp(-abs(abs(q.x)-wall)*8.0);
                        float layer=sideMask*(0.12+0.22*strata)*(0.20+z*0.80);
                        canyon+=layer+detail*0.06;
                        canyonColor+=palette(strata*1.7+fi*0.12+travel*0.015,3.0,9.0)*(layer+detail*0.035);
                    }
                    col+=canyonColor*0.42+vec3(0.08,0.18,0.42)*canyon*0.12;
                    col+=vec3(0.025,0.055,0.14)*exp(-abs(uv.x)*3.0)*exp(-abs(uv.y+0.12)*1.5)*0.20;
                }else if(mode==90){ // Ringworld Approach — enormous orbital rings grow and sweep overhead
                    float horizon=-0.12+0.018*sin(travel*0.12);
                    float rings=0.0; vec3 ringColor=vec3(0.0);
                    for(int i=0;i<8;i++){
                        float fi=float(i);
                        float z=fract(fi/8.0+travel*(0.11+fi*0.003));
                        float scale=0.12+z*1.55;
                        vec2 q=vec2(uv.x/scale*0.72,(uv.y-horizon)/scale*1.25);
                        float ellipse=abs(length(q)-0.78);
                        float ring=exp(-ellipse*28.0)*(0.18+z*0.82);
                        float inner=exp(-abs(length(q)-0.70)*16.0)*0.22;
                        float shadow=exp(-abs(q.y+0.12)*5.0)*step(0.0,q.y)*0.16;
                        rings+=ring+inner;
                        ringColor+=palette(fi*0.14+travel*0.018+atan(q.y,q.x)*0.08,4.0,10.0)*(ring*0.24+inner*0.10-shadow*0.06);
                    }
                    float planet=1.0-smoothstep(0.36,0.43,length(vec2(uv.x*0.78,(uv.y-horizon-0.02)*1.1)));
                    float horizonGlow=exp(-abs(uv.y-horizon)*18.0)*exp(-abs(uv.x)*1.2);
                    col+=ringColor+palette(0.2+travel*0.01,4.0,10.0)*rings*0.08;
                    col+=vec3(0.012,0.020,0.060)*planet*0.52;
                    col+=moodAccent(uv.x*0.4+travel*0.02)*horizonGlow*0.24;
                }else if(mode==91){ // Crystal Portal Drift — faceted frames expand and pass around the viewer
                    float portal=0.0; vec3 portalColor=vec3(0.0);
                    for(int i=0;i<9;i++){
                        float fi=float(i);
                        float z=fract(fi/9.0+travel*(0.17+fi*0.003));
                        float scale=0.11+z*1.52;
                        vec2 q=uv/scale;
                        float aa=atan(q.y,q.x)+0.785398;
                        float sector=0.785398;
                        float folded=abs(mod(aa+sector*0.5,sector)-sector*0.5);
                        float boundary=length(q)*cos(folded);
                        float frame=exp(-abs(boundary-0.76)*23.0)*step(-0.10,q.y);
                        float bevel=exp(-abs(boundary-0.68)*13.0)*0.22;
                        float facet=0.5+0.5*cos(folded*8.0+fi*0.7+travel*0.10);
                        float light=(frame*(0.18+z*0.82)+bevel)*(0.72+0.28*facet);
                        portal+=light;
                        portalColor+=palette(fi*0.16+aa*0.06+travel*0.02,fi,11.0)*light*0.15;
                    }
                    col+=portalColor+vec3(0.12,0.26,0.58)*portal*0.10;
                    col+=vec3(0.05,0.12,0.32)*exp(-r*2.0)*0.16;
                }else if(mode==92){ // Celestial Archipelago — planets approach, enlarge and pass at staggered depths
                    for(int i=0;i<9;i++){
                        float fi=float(i);
                        float h1=fract(sin(fi*17.13+seed*71.0)*43758.54);
                        float h2=fract(sin(fi*41.77+seed*19.0)*24634.63);
                        float speed=0.105+h1*0.075;
                        float z=fract(h2+travel*speed);
                        float size=0.025+z*z*0.30;
                        float lateral=(h1-0.5)*(0.75+z*1.9);
                        vec2 center=vec2(lateral+0.07*sin(travel*0.18+fi),
                            0.18*sin(fi*2.1+seed*5.0)+0.10*cos(travel*0.13+fi*0.7));
                        center.x*=0.70+z*0.80;
                        float d=length(uv-center);
                        float body=1.0-smoothstep(size*0.70,size,d);
                        float rim=exp(-abs(d-size*0.84)*34.0);
                        float atmosphere=exp(-d*d/(size*size*2.8));
                        vec3 tint=palette(h1*2.3+fi*0.14,fi,12.0);
                        float depthLight=0.10+z*0.34;
                        col+=tint*(body*depthLight+rim*0.13+atmosphere*0.035);
                        // Near bodies acquire a short outward wake as they pass the viewer.
                        float wake=exp(-abs(uv.y-center.y)*max(5.0,18.0-z*8.0))*
                            exp(-abs(uv.x-center.x-size*0.65)*max(3.0,8.0-z*2.0));
                        col+=tint*wake*z*0.025;
                    }
                }else{ // Quantum Horizon — luminous strata stream toward a receding horizon
                    float horizon=-0.02+0.025*sin(travel*0.10);
                    float bands=0.0; vec3 bandColor=vec3(0.0);
                    for(int i=0;i<11;i++){
                        float fi=float(i);
                        float z=fract(fi/11.0+travel*(0.13+fi*0.002));
                        float scale=0.14+z*1.35;
                        float waveY=horizon-0.22/scale-0.035*sin(uv.x*(2.0+fi*0.18)+travel*0.14+fi*0.6);
                        float layer=exp(-abs(uv.y-waveY)*(12.0+z*12.0));
                        float glow=layer*(0.14+z*0.34);
                        bands+=glow;
                        bandColor+=palette(fi*0.12+uv.x*0.08+travel*0.014,fi,13.0)*glow*0.20;
                    }
                    float gate=exp(-abs(length(vec2(uv.x*0.9,(uv.y-horizon)*1.35))-0.30)*16.0);
                    col+=bandColor+vec3(0.10,0.25,0.54)*bands*0.10;
                    col+=moodAccent(a*0.2+travel*0.02)*gate*(0.16+0.08*sin(travel*0.45));
                    col+=vec3(0.04,0.08,0.20)*exp(-r*1.5)*0.15;
                }

                // Shared near-field depth cues: a small deterministic set of grains
                // grows as it approaches and leaves the frame after passing the viewer.
                float nearDust=0.0; vec3 dustColor=vec3(0.0);
                for(int i=0;i<18;i++){
                    float fi=float(i);
                    float h1=fract(sin(fi*91.7+seed*31.1)*43758.54);
                    float h2=fract(sin(fi*37.1+seed*73.9)*24634.63);
                    float z=fract(h2+travel*(0.15+h1*0.12));
                    vec2 origin=vec2((h1-0.5)*2.0,(h2-0.5)*1.7);
                    vec2 pos=origin*(0.08+z*1.65);
                    float size=0.0015+z*z*0.010;
                    vec2 delta=uv-pos;
                    float core=exp(-dot(delta,delta)/(size*size));
                    vec2 radial=normalize(pos+vec2(0.0001));
                    float along=dot(delta,radial);
                    float across=length(delta-radial*along);
                    float streak=exp(-across*across/(size*size*0.28))*
                        exp(-max(-along,0.0)/max(0.012,z*0.10))*step(0.0,along)*z*0.24;
                    float intensity=(core+streak)*(0.12+z*0.62);
                    vec3 tint=mix(vec3(0.36,0.56,0.96),moodAccent(h1*0.8+fi*0.03),0.35);
                    nearDust+=intensity;
                    dustColor+=tint*intensity;
                }
                col+=dustColor*(0.42+0.18*highs);
                col+=vec3(0.08,0.14,0.32)*smoothstep(0.02,0.22,nearDust)*0.07;
                col+=moodAccent(a*0.08+travel*0.012)*exp(-r*2.0)*mids*0.022;
                return max(col*pulse,vec3(0.0));
            }

            // OPTICAL ILLUSIONS (modes 94-97): perceptual depth conflicts and
            // apparent motion use gentle contrast geometry, never strobing flashes.
            vec3 opticalIllusionAtlas(vec2 p,float t,float seed,float bass,float mids,float highs,int mode,float variant){
                float aspect=uResolution.x/max(uResolution.y,1.0);
                vec2 uv=p; uv.x*=aspect;
                float r=length(uv)+0.0001;
                float a=atan(uv.y,uv.x);
                float slow=t*0.035;
                vec3 col=vec3(0.003,0.006,0.018);
                if(mode==94){ // Endless Stairway — each quadrant climbs, but the loop never gains height
                    vec2 q=rot2(uv,0.08*sin(slow+seed*6.0));
                    float angle=atan(q.y,q.x);
                    float sector=floor((angle+3.1415926)*0.6366197);
                    float local=fract((angle+3.1415926)*0.6366197);
                    float radial=length(q);
                    float tread=fract(radial*7.0+sector*0.25+0.5*sin(local*3.14159));
                    float riser=exp(-abs(tread-0.12)*48.0);
                    float top=exp(-abs(tread-0.20)*30.0);
                    float stairMask=smoothstep(0.12,0.30,radial)*(1.0-smoothstep(0.76,0.88,radial));
                    float contradictoryLight=0.5+0.5*cos(sector*1.5708+angle*2.0+slow*0.08);
                    vec3 stone=palette(sector*0.23+radial*0.4,sector,14.0);
                    col+=stone*stairMask*(0.10+0.20*top+0.18*riser*contradictoryLight);
                    col+=moodAccent(sector*0.21+radial*0.6)*riser*stairMask*0.18;
                    col+=vec3(0.08,0.16,0.34)*exp(-radial*radial*18.0)*0.22;
                }else if(mode==95){ // Ouchi Depth Mirage — offset stripe fields create competing depth planes
                    vec2 q=rot2(uv,0.035*sin(slow+seed*4.0));
                    float outer=sin(q.x*34.0+sin(q.y*2.0)*0.6);
                    float inner=sin(q.y*34.0+sin(q.x*2.0)*0.6+3.14159);
                    float disc=1.0-smoothstep(0.37,0.395,length(q));
                    float checker=sin(q.x*18.0+3.14159*0.5)*sin(q.y*18.0);
                    float field=mix(outer,inner,disc);
                    float edge=exp(-abs(length(q)-0.385)*55.0);
                    float relief=0.5+0.5*cos(field*1.4+checker*0.7);
                    vec3 ink=mix(vec3(0.018,0.026,0.060),palette(field*0.12+relief*0.3,2.0,15.0),0.58);
                    col+=ink*(0.12+0.25*relief);
                    col+=moodAccent(field*0.07+checker*0.05)*edge*0.24;
                    col+=vec3(0.06,0.12,0.24)*disc*0.08;
                }else if(mode==96){ // Peripheral Drift Halo — asymmetric four-step luminance rings
                    float rings=0.0; vec3 ringColor=vec3(0.0);
                    float segments=48.0;
                    float cell=floor((a+3.1415926)*segments/6.2831853);
                    float stepIndex=mod(cell,4.0);
                    float luminance=stepIndex<0.5?0.055:(stepIndex<1.5?0.22:(stepIndex<2.5?0.92:0.48));
                    for(int i=0;i<6;i++){
                        float fi=float(i);
                        float radius=0.18+fi*0.105;
                        float ring=exp(-abs(r-radius)*48.0);
                        float segmentMask=0.65+0.35*cos(cell*0.261799+fi*0.7);
"""
        private const val FRAGMENT_PART_B1A_2 = """                        float level=luminance*segmentMask;
                        rings+=ring*level;
                        ringColor+=palette(cell/segments+fi*0.13,fi,16.0)*ring*level*0.15;
                    }
                    col+=vec3(0.72,0.82,0.98)*rings*0.22+ringColor;
                    col+=moodAccent(a*0.05)*exp(-abs(r-0.82)*9.0)*0.08;
                }else{ // Impossible Archway — three plausible beams form a contradictory loop
                    vec2 q=rot2(uv,0.045*sin(slow+seed*5.0));
                    vec2 v0=vec2(0.0,0.58),v1=vec2(-0.52,-0.34),v2=vec2(0.52,-0.34);
                    float d0=length(q-(v0+(v1-v0)*clamp(dot(q-v0,v1-v0)/dot(v1-v0,v1-v0),0.0,1.0)));
                    float d1=length(q-(v1+(v2-v1)*clamp(dot(q-v1,v2-v1)/dot(v2-v1,v2-v1),0.0,1.0)));
                    float d2=length(q-(v2+(v0-v2)*clamp(dot(q-v2,v0-v2)/dot(v0-v2,v0-v2),0.0,1.0)));
                    float beam0=exp(-d0*42.0),beam1=exp(-d1*42.0),beam2=exp(-d2*42.0);
                    float depth0=0.55+0.45*(q.y+0.5),depth1=0.55+0.45*(-q.x),depth2=0.55+0.45*(q.x);
                    vec3 c0=palette(0.12,0.0,17.0),c1=palette(0.43,1.0,17.0),c2=palette(0.76,2.0,17.0);
                    col+=c0*beam0*depth0*0.34+c1*beam1*depth1*0.34+c2*beam2*depth2*0.34;
                    float joint0=exp(-dot(q-v0,q-v0)*420.0);
                    float joint1=exp(-dot(q-v1,q-v1)*420.0);
                    float joint2=exp(-dot(q-v2,q-v2)*420.0);
                    col+=moodAccent(0.2)*joint0*0.16+moodAccent(0.5)*joint1*0.16+moodAccent(0.8)*joint2*0.16;
                    col+=vec3(0.06,0.12,0.26)*exp(-r*2.0)*0.12;
                }
                return max(col,vec3(0.0));
            }

            float spectrumValue(int index){
                int safeIndex=clamp(index,0,23);
                vec4 packed=uSpectrum[safeIndex/4];
                int lane=safeIndex-(safeIndex/4)*4;
                if(lane==0)return packed.x;
                if(lane==1)return packed.y;
                if(lane==2)return packed.z;
                return packed.w;
            }
            float spectrumBar(int index,float x,float width){
                float center=(float(index)+0.5)/24.0;
                float d=abs(x-center);
                float v=pow(clamp(spectrumValue(index),0.0,1.0),0.72);
                return (1.0-smoothstep(width,width+0.012,d))*v;
            }
            // Circular angular fields must join band 23 back to band 0 smoothly.
            // This keeps both geometry and color continuous at -PI/+PI and between bands.
            float spectrumCircular(float position){
                float slot=fract(position)*24.0;
                int i0=int(floor(slot));
                int i1=(i0+1)%24;
                float blend=smoothstep(0.0,1.0,fract(slot));
                return mix(spectrumValue(i0),spectrumValue(i1),blend);
            }
            // Frequency colors stay inside the selected palette's recognizable hue family.
            // Each of the 24 bins owns a stable position in that family: bass -> treble.
            vec3 spectrumFrequencyColor(float position,float energy,int mode,float seed){
                float p=clamp(position,0.0,1.0);
                float hue;
                if(uPalette<0.5) hue=mix(0.565,0.685,p);             // Cosmic blue / cyan
                else if(uPalette<1.5) hue=mix(0.435,0.545,p);        // Aurora teal / sea-green
                else if(uPalette<2.5) hue=mix(0.005,0.125,p);        // Solar Ember / red to gold
                else if(uPalette<3.5) hue=mix(0.095,0.185,p);        // Emerald Gold / amber to leaf
                else if(uPalette<4.5) hue=mix(0.705,0.825,p);        // Violet Nebula / violet to blue
                else if(uPalette<5.5) hue=fract(p*0.88+0.02);        // Prismatic Infinity
                else if(uPalette>6.5) hue=mix(0.49,0.91,p);          // Neon cyan / blue / magenta
                else hue=tropicalHue(p*0.88);                        // Tropical Flava
                float saturation=uPalette<5.5?0.94:0.99;
                vec3 frequencyColor=hsv2rgb(vec3(fract(hue),saturation,0.68+0.32*clamp(energy,0.0,1.0)));
                vec3 identityColor=palette(p*0.78+float(mode)*0.013,float(mode)+1.0,seed*7.0+2.1);
                return mix(identityColor,frequencyColor,0.62);
            }
            vec3 triadArtworkColor(float x){
                // Deliberate green/red/yellow color blocking for a few Prismatic and
                // Neon compositions; never changes the user's selected palette.
                float band=fract(x*0.73+0.09*sin(x*2.3));
                if(band<0.52) return vec3(0.035,0.72,0.34);
                if(band<0.79) return vec3(0.88,0.055,0.13);
                return vec3(1.0,0.76,0.055);
            }

            vec3 spectrumWorld(vec2 p,float t,float seed,int mode,float variant){
                float bass=(spectrumValue(0)+spectrumValue(1)+spectrumValue(2)+spectrumValue(3))*0.25;
                float lowMid=(spectrumValue(4)+spectrumValue(5)+spectrumValue(6)+spectrumValue(7))*0.25;
                float mid=(spectrumValue(8)+spectrumValue(9)+spectrumValue(10)+spectrumValue(11))*0.25;
                float upper=(spectrumValue(12)+spectrumValue(13)+spectrumValue(14)+spectrumValue(15))*0.25;
                float treble=(spectrumValue(16)+spectrumValue(17)+spectrumValue(18)+spectrumValue(19))*0.25;
                float air=(spectrumValue(20)+spectrumValue(21)+spectrumValue(22)+spectrumValue(23))*0.25;
                float bassBands=bass;
                float midsBands=lowMid;
                float midBands=mid;
                float trebleBands=treble;
                float airBands=air;
                float highs=max(treble,air);
                float total=(bass+mid+upper+treble+air)*0.2;
                float phase=t*0.22+seed*31.0+variant*6.28318+lowMid*0.12+mid*0.06;
                float a=atan(p.y,p.x),r=length(p),field=0.0,detail=0.0;
                vec3 c1=palette(phase*0.035+float(mode)*0.17,float(mode)+1.0,seed*7.0);
                vec3 c2=moodAccent(phase*0.07+float(mode)*0.31);
                vec3 c3=palette(phase*0.025+0.61,float(mode)+3.0,seed*11.0+1.7);
                if(mode==98){ // Prism Spectrum: 24 vertical bars with smooth peak caps.
                    float x=clamp((p.x+1.0)*0.5,0.0,0.999), y=p.y+0.83;
                    for(int i=0;i<24;i++){
                        float v=pow(spectrumValue(i),0.72),bar=spectrumBar(i,x,0.0105+variant*0.002);
                        field+=bar*(1.0-smoothstep(v*1.00,v*1.00+0.025,y))*0.78;
                        detail+=bar*exp(-abs(y-v)*95.0)*0.38;
                    }
                }else if(mode==99){ // Harmonic Bloom: 24 radial petals grow with their own bins.
                    float v=pow(spectrumCircular((a+PI)/(2.0*PI)),0.72);
                    float petal=exp(-abs(r-(0.20+v*0.58+0.022*sin(a*24.0+phase)))*40.0);
                    float spoke=exp(-abs(mod(a+PI/24.0,PI/12.0)-PI/24.0)*105.0);
                    field=petal*(0.35+0.65*v)+spoke*v*0.20;
                    detail=exp(-r*8.0)*(0.10+bass*0.45);
                }else if(mode==100){ // Living Spectrogram: flowing frequency ribbons, not a static graph.
                    float x=clamp((p.x+1.0)*0.5,0.0,0.999);
                    for(int i=0;i<24;i++){
                        float v=spectrumValue(i);
                        float ridge=-0.72+v*1.20+0.035*sin(x*9.0+phase+float(i)*0.19)
                        +0.012*sin(x*5.0-t*0.42+phase)*lowMid;
                        float band=exp(-abs(p.y-ridge)*44.0);
                        field+=spectrumBar(i,x,0.018)*(band+exp(-abs(p.y-ridge+0.075)*25.0)*0.20);
                    }
                }else if(mode==101){ // Frequency Mountains: broad filled ridges rise with the spectrum.
                    float x=clamp((p.x+1.0)*0.5,0.0,0.999), f=x*23.0;
                    int i=int(floor(f)); float v=mix(spectrumValue(i),spectrumValue(min(i+1,23)),smoothstep(0.0,1.0,fract(f)));
                    float ridge=-0.68+pow(v,0.78)*1.05+0.035*sin(x*17.0+phase)
                        +0.010*sin(x*6.5-t*0.34+phase)*lowMid;
                    field=smoothstep(ridge-0.018,ridge+0.018,p.y)*0.90;
                    detail=exp(-abs(p.y-ridge)*48.0)*0.09;
                }else if(mode==102){ // Resonance Rings: six independent frequency-group rings.
                    for(int i=0;i<6;i++){
                        float v=(spectrumValue(i*4)+spectrumValue(i*4+1)+spectrumValue(i*4+2)+spectrumValue(i*4+3))*0.25;
                        float rr=0.16+float(i)*0.125+v*0.11
                            +0.012*lowMid*sin(a*(4.0+float(i)*2.0)-t*0.36);
                        field+=exp(-abs(r-rr)*56.0)*(0.35+0.65*v)*(0.68+0.32*cos(a*(4.0+float(i)*2.0)+phase));
                    }
                    detail=exp(-r*9.0)*(0.045+bass*0.22);
                }else if(mode==103){ // Harmonic Crystals: filled facets with audio-grown crystal petals.
                    float folded=abs(mod(a+PI/12.0,PI/6.0)-PI/12.0);
                    float v=pow(spectrumCircular((a+PI)/(2.0*PI)),0.78);
                    float outer=0.24+v*0.58;
                    field=(1.0-smoothstep(outer-0.025,outer+0.025,r))*0.30;
                    field+=exp(-folded*(18.0+v*35.0))*smoothstep(0.12,0.28,r)*(1.0-smoothstep(outer-0.02,outer+0.02,r))*0.55;
                    detail=exp(-abs(r-outer)*64.0)*0.27;
                }else if(mode==104){ // Liquid Frequencies: eight merging, smooth audio-driven cells.
                    for(int i=0;i<8;i++){
                        float fi=float(i),v=(spectrumValue(i*3)+spectrumValue(i*3+1)+spectrumValue(i*3+2))*0.3333;
                        float ang=fi*0.785398+phase*0.12;
                        vec2 center=vec2(cos(ang),sin(ang))*(0.27+v*0.18)+0.045*vec2(sin(phase+fi),cos(phase*0.83+fi*1.7));
                        float radius=0.12+v*0.12,d=length(p-center);
                        field=max(field,1.0-smoothstep(radius-0.022,radius+0.022,d));
                        detail+=exp(-abs(d-radius)*42.0)*v*0.12;
                    }
                    field=smoothstep(0.30,0.70,field);
                }else if(mode==105){ // Spectrum Mandala: 12-fold mirrored petals driven by all 24 bins.
                    float folded=abs(mod(a+PI/12.0,PI/6.0)-PI/12.0);
                    float v=spectrumCircular(folded/(PI/6.0));
                    float petalR=0.34+v*0.34+0.055*cos(folded*24.0+phase)
                        +0.010*lowMid*sin(folded*12.0-t*0.34);
                    field=exp(-abs(r-petalR)*50.0)*(0.32+0.68*v);
                    detail=exp(-abs(r-(0.17+mid*0.12))*68.0)*0.22+exp(-folded*90.0)*smoothstep(0.12,0.24,r)*0.16;
                }else if(mode==106){ // Triad Bloom: three broad filled petals, each grouped from eight bands.
                    float sector=6.2831853/3.0,folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                    int group=clamp(int(floor((a+PI)/sector)),0,2);
                    float v=(spectrumValue(group*8)+spectrumValue(group*8+1)+spectrumValue(group*8+2)+spectrumValue(group*8+3)+
                        spectrumValue(group*8+4)+spectrumValue(group*8+5)+spectrumValue(group*8+6)+spectrumValue(group*8+7))*0.125;
                    float petalRadius=0.24+pow(v,0.72)*0.55;
                    float petalWidth=0.18+v*0.10;
                    float petalShape=exp(-pow(folded/(petalWidth+0.0001),2.0)*2.0);
                    field=petalShape*(1.0-smoothstep(petalRadius-0.026,petalRadius+0.026,r))*smoothstep(0.06,0.20,r);
                    detail=exp(-abs(r-petalRadius)*34.0)*v*0.18+exp(-r*r*11.0)*(0.08+bass*0.14);
                }else if(mode==107){ // Spectral Topography: layered filled hills shaped by all 24 bins.
                    float x=clamp((p.x+1.0)*0.5,0.0,0.999),f=x*23.0;
                    int i=int(floor(f));float v=mix(spectrumValue(i),spectrumValue(min(i+1,23)),smoothstep(0.0,1.0,fract(f)));
                    float ridge=-0.72+pow(v,0.72)*1.10+0.045*sin(x*8.0+phase*0.32)
                        +0.010*lowMid*sin(x*5.0-t*0.38+phase);
                    float terrace=0.0;
                    for(int layer=0;layer<4;layer++){
                        float offset=float(layer)*0.19;
                        float level=ridge-offset;
                        terrace+=smoothstep(level-0.022,level+0.022,p.y)*(0.30-float(layer)*0.045);
                    }
                    field=clamp(terrace,0.0,0.92);
                    detail=exp(-abs(p.y-ridge)*36.0)*(0.10+upper*0.16);
                }else if(mode==108){ // Resonance Cells: twelve rounded, softly fused audio-responsive cells.
                    float cellField=0.0,cellEdge=0.0;
                    for(int i=0;i<12;i++){
                        float fi=float(i),v=(spectrumValue(i*2)+spectrumValue(i*2+1))*0.5;
                        float ang=fi*0.523599+phase*0.055;
                        vec2 center=vec2(cos(ang),sin(ang))*(0.22+v*0.24);
                        float radius=0.105+v*0.105;
                        float d=length(p-center);
                        cellField=max(cellField,1.0-smoothstep(radius*0.78,radius,d));
                        cellEdge+=exp(-abs(d-radius)*46.0)*v;
                    }
                    field=smoothstep(0.38,0.66,cellField);
                    detail=cellEdge*0.045+exp(-r*5.5)*(0.04+bass*0.10);
                } else if(mode==109){ // Butterfly Resonance: symmetrical filled wings.
                    float sym=cos(a*2.0);
                    float wingR=0.20+bassBands*0.32;
                    float wing=exp(-abs(r-wingR)*30.0)*(0.5+0.5*abs(sym));
                    float fold=exp(-abs(r-wingR*0.5-midsBands*0.12)*22.0);
                    float body=exp(-abs(r-0.06)*55.0);
                    field=clamp(wing+fold*0.5+body*0.4,0.0,1.0);
                    detail=exp(-abs(r-wingR)*12.0)*trebleBands*0.45+exp(-abs(sym)*6.0)*midsBands*0.3;
                } else if(mode==110){ // Lissajous Harmonic Loom: overlapping filled lobes.
                    float liss=sin(a*3.0+phase)*cos(a*2.0-t*0.5);
                    float lobeR=0.25+bassBands*0.25;
                    float lobe=exp(-abs(r-lobeR+liss*0.08)*28.0);
                    float overlap=exp(-abs(sin(a*5.0+t*0.8)*0.15)*30.0);
                    field=clamp(lobe+overlap*0.5,0.0,1.0);
                    detail=exp(-abs(r-lobeR)*10.0)*trebleBands*0.4+midBands*0.3*sin(a*4.0+phase);
                } else if(mode==111){ // Pendulum Symphony: harmonograph petals and sweeps.
                    float swing=sin(t*1.5+phase*0.5)*0.4;
                    float petalR=0.28+bassBands*0.20;
                    float petal=exp(-abs(r-petalR+swing)*32.0);
                    float ribbon=exp(-abs(sin(a*6.0-t*0.7+phase)*0.2)*25.0)*midsBands;
                    field=clamp(petal+ribbon*0.6,0.0,1.0);
                    detail=exp(-abs(r-petalR)*14.0)*trebleBands*0.5+highs*0.3*sin(a*8.0+t);
                } else if(mode==112){ // Fibonacci Pulsefield: spiral petals.
                    float spiral=atan(p.y,p.x)*0.16-r*3.0;
                    float petalR=0.24+bassBands*0.22;
                    float petal=exp(-abs(r-petalR+sin(spiral+t)*0.05)*26.0);
                    float centerPulse=exp(-r*45.0)*(0.5+bassBands*0.5);
                    field=clamp(petal+centerPulse*0.5,0.0,1.0);
                    detail=exp(-abs(r-petalR)*11.0)*trebleBands*0.4+exp(-r*20.0)*airBands*0.3;
                } else if(mode==113){ // Spirograph Orbit: interlocking rounded petals.
                    float orbit=cos(a*5.0+t*0.9+phase)*0.15;
                    float petalR=0.26+bassBands*0.24;
                    float petal=exp(-abs(r-petalR+orbit)*29.0);
                    float counter=exp(-abs(sin(a*3.0-t*0.6+phase)*0.12)*24.0)*midsBands;
                    field=clamp(petal+counter*0.5,0.0,1.0);
                    detail=exp(-abs(r-petalR)*13.0)*trebleBands*0.45+highs*0.35*cos(a*7.0+t);
                } else if(mode==114){ // Cardioid Tidal Bloom: nested heart-like lobes.
                    float cardioid=1.0-sin(a);
                    float bloomR=0.22+bassBands*0.26;
                    float bloom=exp(-abs(r-bloomR*cardioid*0.9)*27.0);
                    float layer=exp(-abs(r-bloomR*0.6-midsBands*0.1)*23.0);
                    field=clamp(bloom+layer*0.5,0.0,1.0);
                    detail=exp(-abs(r-bloomR)*12.0)*trebleBands*0.4+exp(-abs(cardioid-0.5)*8.0)*midsBands*0.3;
                } else if(mode==115){ // Rosewave Cathedral: layered radial petals.
                    float rose=cos(a*7.0+phase*0.3)*0.12;
                    float petalR=0.30+bassBands*0.20;
                    float petal=exp(-abs(r-petalR+rose)*25.0);
                    float inner=exp(-abs(r-petalR*0.55+sin(t*1.2+phase)*0.04)*21.0)*midsBands;
                    field=clamp(petal+inner*0.6,0.0,1.0);
                    detail=exp(-abs(r-petalR)*10.0)*trebleBands*0.5+exp(-r*15.0)*airBands*0.35;
                }
                float crispFill = smoothstep(0.025, 0.76, field);
                vec3 color=mix(c1,c2,clamp(0.25+0.55*crispFill+0.12*treble,0.0,1.0));
                color=mix(color,c3,clamp(0.16+0.28*air+0.10*sin(phase+field*6.0),0.0,0.48));
                float frequencyPosition=(mode==98||mode==100||mode==101||mode==107)
                    ? clamp((p.x+1.0)*0.5,0.0,0.999)
                    : fract((a+PI)/(2.0*PI));
                float frequencyEnergy=(mode==98||mode==100||mode==101||mode==107)
                    ? spectrumValue(clamp(int(floor(frequencyPosition*24.0)),0,23))
                    : spectrumCircular(frequencyPosition);
                vec3 frequencyTint=spectrumFrequencyColor(frequencyPosition,frequencyEnergy,mode,seed);
                if(!(mode==98||mode==100||mode==101||mode==107)){
                    // The low/high endpoint colors differ by design. Feather them
                    // together in a narrow angular seam so the two sides meet exactly.
                    float seamDistance=PI-abs(a);
                    float seamBlend=1.0-smoothstep(0.0,0.22,seamDistance);
                    float seamEnergy=0.5*(spectrumValue(0)+spectrumValue(23));
                    vec3 seamTint=0.5*(
                        spectrumFrequencyColor(0.0,spectrumValue(0),mode,seed)+
                        spectrumFrequencyColor(1.0,spectrumValue(23),mode,seed)
                    );
                    frequencyEnergy=mix(frequencyEnergy,seamEnergy,seamBlend);
                    frequencyTint=mix(frequencyTint,seamTint,seamBlend);
                }
                color=mix(color,frequencyTint,clamp(0.40+frequencyEnergy*0.26+upper*0.10,0.40,0.78));
                if(uPalette>4.5 && uPalette<5.5 && (mode==106 || mode==108)){
                    float triadMask=clamp(0.24+0.22*field+0.10*detail,0.0,0.48);
                    color=mix(color,triadArtworkColor(phase+float(mode)*0.13+sin(a)*0.11),triadMask);
                }
                float crispCoverage = smoothstep(
                    0.16,
                    0.58,
                    clamp(field, 0.0, 1.0)
                );
                float detailGate=smoothstep(0.015,0.095,field+detail*0.10);
                float boundedDetail=clamp(detail,0.0,0.32)*detailGate;
                float glow=clamp(crispCoverage*(0.68+0.22*total)
                    +boundedDetail*(0.15+0.10*upper)
                    +crispCoverage*(0.018*treble+0.028*air),0.0,1.35);
                return color*glow+vec3(0.003,0.005,0.016);
            }

            vec3 mathematicalAtlas(vec2 p,float t,float seed,float bass,float mids,float highs,int mode,float variant){
                // A 12-slot seed library gives every design a stable structural preset
                // for the whole visit. Session seed + design ID generate independent
                // scale, orientation, phase and parameter offsets without extra uniforms.
                float seedSlot=floor(variant*12.0);
                float seedA=fract(seed*13.37+float(mode)*0.137+seedSlot*0.071);
                float seedB=fract(seed*7.13+float(mode)*0.317+seedSlot*0.113);
                float seedC=fract(seed*19.70+float(mode)*0.217+seedSlot*0.173);
                float seededVariant=fract(seedA*0.47+seedB*0.32+seedC*0.21);
                float bassBands=0.25*(spectrumValue(0)+spectrumValue(1)+spectrumValue(2)+spectrumValue(3));
                float lowMidBands=0.25*(spectrumValue(4)+spectrumValue(5)+spectrumValue(6)+spectrumValue(7));
                float midBands=0.25*(spectrumValue(8)+spectrumValue(9)+spectrumValue(10)+spectrumValue(11));
                float upperBands=0.25*(spectrumValue(12)+spectrumValue(13)+spectrumValue(14)+spectrumValue(15));
                float trebleBands=0.25*(spectrumValue(16)+spectrumValue(17)+spectrumValue(18)+spectrumValue(19));
                float airBands=0.25*(spectrumValue(20)+spectrumValue(21)+spectrumValue(22)+spectrumValue(23));
                float beatDrive=clamp(uBeat,0.0,1.0);
                if(mode>=98 && mode<=115) return spectrumWorld(p,t+seedA*9.0,seed,mode,variant);
                float atlasBass=clamp(max(bass,bassBands)*1.22+beatDrive*0.08,0.0,1.0);
                float atlasMids=clamp(max(mids,midBands)*1.20+lowMidBands*0.06+upperBands*0.04,0.0,1.0);
                float atlasHighs=clamp(max(highs,trebleBands)*1.16+airBands*0.06,0.0,1.0);
                if(mode>=60 && mode<=86) return expandedAtlas27(p,t+seedA*23.0,seed,atlasBass,atlasMids,atlasHighs,mode,seededVariant);
                float phase=t+seed*97.0+seedA*31.0+seedB*17.0+seededVariant*13.7;
                // Bass now gives a clearly visible bounded breath; mids flex/fold the
                // existing structure; upper bands add fine ridges without replacing it.
                float macroDrive=clamp(max(bass,bassBands)*0.19+beatDrive*0.075,0.0,0.23);
                float foldDrive=clamp(max(mids,midBands)*0.12+lowMidBands*0.04+upperBands*0.04,0.0,0.17);
                float fineDrive=clamp(max(highs,trebleBands)*0.06+airBands*0.04,0.0,0.09);
                float beatBreath=1.0+bassBands*0.075+beatDrive*0.12;
                vec2 q=rot2(p,0.10*sin(t*0.035+seed*6.28)+(seedA-0.5)*0.62+atlasMids*0.075+macroDrive*0.22);
                q*= (0.90+0.20*seedB)*(1.0+0.035*sin(t*0.21+length(q)*2.0+seedC*6.28318)+macroDrive)*beatBreath;
                q+=vec2(sin(q.y*(2.4+seededVariant*3.0)+phase+seedB*6.28318),
                        cos(q.x*(2.1+seededVariant*2.7)-phase+seedC*6.28318))*foldDrive;
                q+=vec2(sin(q.y*31.0+phase+seedC*6.28318),cos(q.x*29.0-phase-seedA*6.28318))*fineDrive;
                q+=(vec2(seedB,seedC)-0.5)*0.075;
                float v=0.0;
                if(mode==0) v=hyperbolicAtlas(q,phase,seededVariant);
                else if(mode==1) v=aperiodicAtlas(q,phase,seededVariant);
                else if(mode==2) v=moduloAtlas(q,phase,seededVariant);
                else if(mode==3) v=attractorAtlas(q,phase,seededVariant);
                else if(mode==4) v=apollonianAtlas(q,phase,seededVariant);
                else if(mode==5) v=growthAtlas(q,phase,seededVariant);
                else if(mode==6) v=phyllotaxisAtlas(q,phase,seededVariant);
                else if(mode==7) v=guillocheAtlas(q,phase,seededVariant);
                else if(mode==8) v=mobiusAtlas(q,phase,seededVariant);
                else if(mode==9) v=cellularAtlas(q,phase,seededVariant);
                else if(mode==10) v=interferenceAtlas(q,phase,seededVariant);
                else if(mode==11) v=flowingFbmAtlas(q,phase,seededVariant);
                else if(mode==12) v=voronoiCrystalAtlas(q,phase,seededVariant);
                else if(mode==13) v=reactionDiffusionAtlas(q,phase,seededVariant);
                else if(mode==14) v=cellularAutomataAtlas(q,phase,seededVariant);
                else if(mode==15) v=stochasticLSystemAtlas(q,phase,seededVariant);
                else if(mode==16) v=domainWarpAtlas(q,phase,seededVariant);
                else if(mode==17) v=hybridProceduralAtlas(q,phase,seededVariant);
                else if(mode==18) v=perlinRibbonAtlas(q,phase,seededVariant);
                else if(mode==19) v=delaunayAtlas(q,phase,seededVariant);
                else if(mode==20) v=boidSwarmAtlas(q,phase,seededVariant);
                else if(mode==21) v=livingCoralAtlas(q,phase,seededVariant);
                else if(mode==22) v=cosmicCurrentsAtlas(q,phase,seededVariant);
                else if(mode==23) v=chaoticSilkAtlas(q,phase,seededVariant);
                else if(mode==24) v=neuralGardenAtlas(q,phase,seededVariant);
                else if(mode==25) v=cliffordAttractorAtlas(q,phase,seededVariant);
                else if(mode==26) v=samilaTransformAtlas(q,phase,seededVariant);
                else if(mode==27) v=teslaElectricGardenAtlas(q,phase,seededVariant);
                else if(mode==28) v=crystalBloomAtlas(q,phase,seededVariant);
                else if(mode==29) v=harmonicSculptureAtlas(q,phase,seededVariant);
                else if(mode==30) v=prismaticFlowAtlas(q,phase,seededVariant);
                else if(mode==31) v=liquidTopographyAtlas(q,phase,seededVariant);
                else if(mode==32) v=maurerRoseAtlas(q,phase,seededVariant);
                else if(mode==33) v=glassBeadConstellationAtlas(q,phase,seededVariant);
                else if(mode==34) v=liquidLineSculptureAtlas(q,phase,seededVariant);
                else if(mode==35) v=prismaticWaveGardenAtlas(q,phase,seededVariant);
                else if(mode==36) v=orbitalBeadMandalaAtlas(q,phase,seededVariant);
                else if(mode==39) v=chladniCymaticAtlas(q,phase,seededVariant);
                else if(mode==40) v=fourierEpicycleAtlas(q,phase,seededVariant);
                else if(mode==45) v=cliffordConstellations(q,phase,seededVariant);
                else if(mode==46) v=auroraTides(q,phase,seededVariant);
                else if(mode==47) v=voronoiNebula(q,phase,seededVariant);
                else if(mode==48) v=deJongSilk(q,phase,seededVariant);
                else if(mode==49) v=aizawaNebula(q,phase,seededVariant);
                else if(mode==50) v=crystalColonies(q,phase,seededVariant);
                else if(mode==51) v=organicMorphogenesis(q,phase,seededVariant);
                else if(mode==52) v=livingChemistry(q,phase,seededVariant);
                else if(mode==53) v=newtonsDream(q,phase,seededVariant);
                else if(mode==54) v=quasicrystalGardens(q,phase,seededVariant);
                else if(mode==55) v=physarumNetworks(q,phase,seededVariant);
                else if(mode==56) v=belousovZhabotinskyWaves(q,phase,seededVariant);
                else if(mode==57) v=hyperbolicRealms(q,phase,seededVariant);
                else v=moireOceans(q,phase,seededVariant);
                float shimmer=0.80+0.20*sin(t*0.7+phase*0.03+v*8.0)
                    +max(highs,trebleBands)*0.25+airBands*0.07;
                vec3 c1=palette(v*2.8+phase*0.018,float(mode)+1.0,seededVariant*7.0+seedA);
                vec3 c2=moodAccent(v*3.2+phase*0.027+seededVariant+seedB);
                return (c1*0.72+c2*0.28)*clamp(v*shimmer,0.0,1.25);
            }
            // NEON DIMENSIONS: four deliberately art-directed 2D procedural compositions.
            // Fixed iteration counts and analytic fields keep cost bounded on mobile GLES 3.0.
            float neonHash(vec2 p){
                p=fract(p*vec2(123.34,456.21)); p+=vec2(dot(p,p+vec2(45.32)));
                return fract(p.x*p.y);
            }
            float neonSegment(vec2 p,vec2 a,vec2 b){
                vec2 pa=p-a,ba=b-a;
                float h=clamp(dot(pa,ba)/max(dot(ba,ba),0.0001),0.0,1.0);
                return length(pa-ba*h);
            }
            vec3 neonDimensions(vec2 p,float t,float bass,float mids,float highs,float air,
                                float spark,int family,float variant){
                float r=max(length(p),0.0001),a=atan(p.y,p.x);
                vec2 q=p;
                float primary=0.0,secondary=0.0,facet=0.0,cellEdge=0.0,core=0.0;
                float flow=t*0.045+bass*0.025;
                if(family==0){ // Neon Crystal Cathedral: radial facets, cut planes, nested crystal seams.
                    float sectors=7.0+floor(variant*5.0);
                    float wedge=abs(mod(a+3.14159265/sectors,6.2831853/sectors)-3.14159265/sectors);
                    float radial=abs(sin(log(r+0.16)*(8.0+variant*2.0)-flow));
                    float facetPlane=abs(sin((q.x*0.74+q.y*0.42)*7.0+sin(q.y*3.0+flow)*0.6));
                    primary=exp(-wedge*(36.0+highs*5.0))*exp(-radial*18.0);
                    secondary=exp(-facetPlane*(23.0+mids*3.0))*exp(-r*0.10);
                    facet=exp(-abs(sin(a*sectors*0.5+log(r+0.22)*4.0+flow))*31.0);
                    core=exp(-r*r*1.8);
                }else if(family==1){ // Plasma Silk: nested advected ribbons and interference folds.
                    q.x+=sin(q.y*2.8+flow*2.0)*0.16+sin(q.y*7.1-flow)*0.035;
                    q.y+=cos(q.x*2.3-flow*1.4)*0.12+sin(q.x*6.2+flow)*0.03;
                    float silkA=sin(q.x*4.2+sin(q.y*2.1+flow)*1.7+flow);
                    float silkB=sin(q.y*5.0-sin(q.x*1.8-flow)*1.5-flow*0.7);
                    primary=exp(-abs(silkA)*25.0);
                    secondary=exp(-abs(silkB)*29.0);
                    facet=exp(-abs(sin((silkA+silkB)*3.4+q.x*1.4))*34.0);
                    core=exp(-abs(silkA-silkB)*4.0)*exp(-r*0.20);
                }else if(family==2){ // Hyperbolic Neon: Poincare-like compressed geodesic lace.
                    float disk=1.0-smoothstep(0.92,1.02,r*0.47);
                    float compressed=log(1.0+r*0.72);
                    float geodesic=sin(a*9.0+compressed*13.0+flow);
                    float crossArc=sin(a*5.0-compressed*17.0-flow*0.8);
                    primary=exp(-abs(geodesic)*30.0)*disk;
                    secondary=exp(-abs(crossArc)*34.0)*disk;
                    facet=exp(-abs(sin(compressed*25.0+sin(a*4.0)*1.2))*28.0)*disk;
                    core=exp(-abs(r-0.82)*13.0)*disk;
                }else{ // Living Neon Lattice: bounded 3x3 cellular field with filigree bridges.
                    vec2 cell=q*2.05+vec2(sin(flow+q.y)*0.12,cos(flow*0.8+q.x)*0.12);
                    vec2 ip=floor(cell),fp=fract(cell);
                    float d1=10.0,d2=10.0;
                    vec2 nearest=vec2(0.0);
                    for(int y=-1;y<=1;y++){
                        for(int x=-1;x<=1;x++){
                            vec2 g=vec2(float(x),float(y));
                            vec2 jitter=vec2(neonHash(ip+g),neonHash(ip+g+vec2(17.7)))*0.68+vec2(0.16);
                            vec2 delta=g+jitter-fp;
                            float d=dot(delta,delta);
                            if(d<d1){d2=d1;d1=d;nearest=delta;}else if(d<d2){d2=d;}
                        }
                    }
                    primary=exp(-sqrt(d1)*7.5);
                    cellEdge=exp(-abs(sqrt(d2)-sqrt(d1))*48.0);
                    secondary=exp(-abs(sqrt(d1)-0.34)*27.0);
                    facet=exp(-abs(sin(atan(nearest.y,nearest.x)*6.0+flow))*22.0)*primary;
                    core=exp(-d1*5.5);
                }
                float fine=exp(-abs(sin(p.x*23.0+sin(p.y*4.2+flow)*1.3)*
                    sin(p.y*21.0-p.x*1.6-flow*0.7))*25.0);
                float pulse=0.86+0.14*sin(t*0.31+variant*6.28318+r*1.4)+bass*0.10;
                float energy=clamp(primary*0.72+secondary*0.34+facet*0.22+cellEdge*0.52,0.0,1.7);
                float hueBase = fract(
                    0.03 + r * 0.12 + a * 0.045 + flow * 0.025 + variant * 0.31
                );

                vec3 neonPrimary = hsv2rgb(vec3(hueBase, 0.99, 1.0));
                vec3 neonSecondary = hsv2rgb(vec3(fract(hueBase + 0.22), 0.98, 1.0));
                vec3 neonFacet = hsv2rgb(vec3(fract(hueBase + 0.46), 0.96, 1.0));
                vec3 neonFine = hsv2rgb(vec3(fract(hueBase + 0.70), 0.96, 1.0));

                vec3 color = vec3(0.0015, 0.0025, 0.012);
                color += neonPrimary * (primary * (0.42 + highs * 0.22) + cellEdge * 0.30);
                color += neonSecondary * (secondary * (0.34 + mids * 0.16) + facet * 0.18);
                color += neonFacet * (facet * 0.22 + core * 0.16);
                color += neonFine * (fine * (0.035 + air * 0.08));
                color += mix(neonPrimary, neonSecondary, 0.5)
                    * (pow(clamp(energy, 0.0, 1.0), 2.0) * 0.20);

                if (family == 3) {
                    float spectrumCellMask = clamp(primary * 0.18 + cellEdge * 0.10, 0.0, 0.24);
                    vec3 spectrumCellColor = hsv2rgb(vec3(
                        fract(hueBase + 0.52 + a * 0.025),
                        0.99,
                        1.0
                    ));
                    color = mix(color, spectrumCellColor, spectrumCellMask);
                }

                color *= pulse;

                vec3 neonSparkColor = hsv2rgb(vec3(fract(hueBase + 0.88), 0.96, 1.0));
                color += neonSparkColor * spark * (0.025 + fine * 0.08);
                if(uPalette<6.5){
                    float tonalEnergy=clamp(
                        max(color.r,max(color.g,color.b))*1.75,
                        0.0,1.35
                    );
                    vec3 paletteColor=mix(
                        moodPrimary(hueBase*1.7+variant),
                        moodAccent(hueBase*2.1+variant+0.37),
                        clamp(secondary+facet*0.45,0.0,1.0)
                    );
                    color=paletteColor*tonalEnergy;
                }
                float vignette=1.0-smoothstep(0.78,1.62,r);
                return color*(0.72+0.28*vignette);
            }

            void main(){
                float t=uTime;
                // One director owns all visual families. Scene type selects exactly
                // one retained engine; there is never a blended multi-engine backdrop.
                int sceneType=int(uAtlasScene.x+0.5);
                int sceneFamily=int(uAtlasScene.y+0.5);
                float sceneVisibility=clamp(uAtlasScene.z,0.0,1.0);
                float fractalWeight=sceneType==0?1.0:0.0;
                float kaleidoWeight=sceneType==1?1.0:0.0;
                float neuralWeight=sceneType==2?1.0:0.0;
                // Use the director's anchored clock, not an independent t/interval
                // calculation. Slider changes reset the director's interval anchor.
                int cycle=int(uSceneCycle+0.5);
                float lrPhaseLeg=clamp(uScenePhase,0.0,1.0);
                int family=sceneFamily;
                int species=speciesForCycle(cycle);
                float realmSeed=worldHash(float(cycle)*7.13+3.7);
                float realmVariant=fract(worldHash(float(cycle)*19.73+realmSeed*41.17+2.9)*0.62+uAtlasScene.w*0.38);
                float phase=realmSeed*6.2831853+realmVariant*1.35+sin(t*0.021)*0.11;
                float lrBass=clamp(uAudio.x,0.0,1.0);
                float mids=clamp(uAudio.y,0.0,1.0);
                float highs=clamp(uAudio.z,0.0,1.0);
                float beat=clamp(uBeat,0.0,1.0);
                vec4 sp0=uSpectrum[0],sp1=uSpectrum[1],sp2=uSpectrum[2];
                vec4 sp3=uSpectrum[3],sp4=uSpectrum[4],sp5=uSpectrum[5];
                // Keep all 24 logarithmic bands distinct. Each four-band family has a
                // coherent role, while the individual values shape its timbre.
                float band01=sp0.x, band02=sp0.y, band03=sp0.z, band04=sp0.w;
                float band05=sp1.x, band06=sp1.y, band07=sp1.z, band08=sp1.w;
                float band09=sp2.x, band10=sp2.y, band11=sp2.z, band12=sp2.w;
                float band13=sp3.x, band14=sp3.y, band15=sp3.z, band16=sp3.w;
                float band17=sp4.x, band18=sp4.y, band19=sp4.z, band20=sp4.w;
                float band21=sp5.x, band22=sp5.y, band23=sp5.z, band24=sp5.w;
                float airDetail=band21*0.34+band22*0.29+band23*0.22+band24*0.15;
                float upperMidEnergy=(band13+band14+band15+band16)*0.25;
                float spectralBeat=clamp(uSpectrumMotion.x,0.0,1.0);
                float spectralFlux=clamp(uSpectrumMotion.y,0.0,1.0);
                float spectralCentroid=clamp(uSpectrumMotion.z,0.0,1.0);

                vec2 aspect=vec2(uResolution.x/uResolution.y,1.0);
                vec2 lrScreenUv=(vUv-0.5)*aspect;

                // One shared finger-sculpt field warps the active composition regardless
                // of whether the director selected fractals, kaleidoscope, neural, or Atlas.
                // Touch overlays keep using the unwarped screen coordinates so their
                // origin remains pinned to the actual point of contact.
                vec2 sculptCenter=vec2((uTouch.x-0.5)*aspect.x,0.5-uTouch.y);
"""
        private const val FRAGMENT_PART_B1A_3 = """                vec2 sculptDelta=lrScreenUv-sculptCenter;
                float sculptRadius=length(sculptDelta);
                float sculptFalloff=exp(-sculptRadius*sculptRadius*5.8);
                vec2 sculptTangent=vec2(-sculptDelta.y,sculptDelta.x);
                vec2 sculptRadial=normalize(sculptDelta+vec2(0.00001));
                float sculptWave=sin(sculptRadius*(22.0+highs*5.0)-uTime*(2.1+mids*0.7)+lrBass*1.2)*
                    exp(-sculptRadius*2.8);
                vec2 sculptOffset=uTouch.zw*0.34 + sculptTangent*(0.62+mids*0.10) +
                    sculptRadial*sculptWave*(0.055+lrBass*0.018);
                float globalSculptStrength=clamp(uTouchStrength,0.0,1.0);
                vec2 warpedScreenUv=lrScreenUv+sculptOffset*sculptFalloff*globalSculptStrength;

                                                // CAMERA DIRECTOR v4 — cinematic flying camera with calibrated starting distance.
                // Restores stronger flying movement: sweeping left/right, climbing/descending,
                // smooth rolling turns, curved exploratory paths, and occasional pull-back.
                bool atlasScene = sceneType == 3;
                bool atlasIllusion = atlasScene && sceneFamily >= 94 && sceneFamily <= 97;
                // A common wide opening is held long enough to establish the complete
                // composition before the camera begins its approach.
                float cameraBaseZoom = atlasScene ? 0.315 : 0.235;
                cameraBaseZoom *= mix(0.99, 1.01, worldHash(float(sceneType) * 31.7 + float(sceneFamily) * 7.91 + 4.3));

                float approach = smoothstep(0.10, 0.40, lrPhaseLeg);
                float turn = smoothstep(0.40, 0.70, lrPhaseLeg);
                float retreat = smoothstep(0.76, 0.96, lrPhaseLeg);
                float cameraMotion = smoothstep(0.10, 0.30, lrPhaseLeg)
                    * (1.0 - smoothstep(0.76, 0.96, lrPhaseLeg));

                float cameraRollDirection = worldHash(float(cycle) * 53.17 + realmSeed * 17.3) < 0.5 ? -1.0 : 1.0;
                float cameraFraming = worldHash(float(cycle) * 31.71 + 44.2);

                float routeCount = uSceneInterval < 14.0 ? 1.0 : (uSceneInterval < 22.0 ? 2.0 : 3.0);
                float routeProgress = clamp((lrPhaseLeg - 0.36) / 0.64, 0.0, 1.0);
                float routePosition = routeProgress * routeCount;
                float routeIndex = min(floor(routePosition), routeCount - 1.0);
                float routeLocal = fract(routePosition);
                float routeBlend = smoothstep(0.0, 1.0, routeLocal);

                float routeModeA = floor(worldHash(float(cycle) * 47.17 + routeIndex * 19.31 + realmSeed * 13.9) * 5.0);
                float routeModeB = floor(worldHash(float(cycle) * 47.17 + (routeIndex + 1.0) * 19.31 + realmSeed * 13.9) * 5.0);

                float routeYawA = routeModeA < 1.0 ? 0.28 : (routeModeA < 2.0 ? -0.28 : 0.0);
                float routeYawB = routeModeB < 1.0 ? 0.28 : (routeModeB < 2.0 ? -0.28 : 0.0);
                float routePanXA = routeModeA < 1.0 ? 0.040 : (routeModeA < 2.0 ? -0.040 : 0.0);
                float routePanXB = routeModeB < 1.0 ? 0.040 : (routeModeB < 2.0 ? -0.040 : 0.0);
                float routePanYA = routeModeA < 2.0 ? 0.0 : (routeModeA < 3.0 ? -0.040 : (routeModeA < 4.0 ? 0.040 : 0.0));
                float routePanYB = routeModeB < 2.0 ? 0.0 : (routeModeB < 3.0 ? -0.040 : (routeModeB < 4.0 ? 0.040 : 0.0));
                float routeZoomA = routeModeA >= 4.0 ? 0.92 : 1.10;
                float routeZoomB = routeModeB >= 4.0 ? 0.92 : 1.10;

                vec2 cameraDrift = vec2(
                    sin(lrPhaseLeg * 6.28318 + realmSeed * 6.0) * 0.105
                        + sin(lrPhaseLeg * 3.1 + cameraFraming * 6.0) * 0.035,
                    sin(lrPhaseLeg * 6.28318 *
                        (1.0 + worldHash(float(cycle) * 9.7))
                        + realmSeed * 4.0) * 0.15
                        + cos(lrPhaseLeg * 3.7 + realmVariant * 6.0) * 0.045
                );
                cameraDrift = (cameraDrift + vec2(uCamera.z, uCamera.w) * 0.055) * cameraMotion;

                float closeZoom = atlasScene ? mix(0.345, 0.375, cameraFraming) : mix(0.255, 0.270, cameraFraming);
                float zoom = mix(cameraBaseZoom, closeZoom, approach);
                zoom += (sin(t * 0.075 + realmSeed * 6.28318) * 0.008 + sin(t * 0.031 + cameraFraming * 6.28318) * 0.004) * approach;

                // The route modes were previously calculated but never applied.
                // Blend their yaw, lateral/vertical travel and gentle zoom into the
                // exploration leg, then return to the same wide baseline before handoff.
                float routeYaw = mix(routeYawA, routeYawB, routeBlend);
                vec2 routePan = mix(vec2(routePanXA, routePanYA), vec2(routePanXB, routePanYB), routeBlend);
                float routeZoom = mix(routeZoomA, routeZoomB, routeBlend);
                zoom = mix(zoom, zoom * routeZoom, turn);
                zoom = mix(zoom, cameraBaseZoom, retreat);
                zoom = clamp(zoom, cameraBaseZoom * 0.985, cameraBaseZoom * 1.20);

                float cameraYaw = (mix(0.0, cameraRollDirection * 0.38 + routeYaw * 0.35, turn)
                    + uCamera.x * 0.08) * cameraMotion;
                vec2 turnPan = routePan * turn * cameraMotion;

                vec2 plane=rot2(warpedScreenUv, cameraYaw);
                plane=(plane+cameraDrift+turnPan)/zoom;
                plane.y += uCamera.y * 0.27;
                // Atlas compositions already contain their own bounded audio response.
                // Applying the generic fractal coordinate warp here was a second camera-like
                // transform: it cropped wide works and destabilized optical illusions.
                if (!atlasScene) {
                    // Music animates the existing composition rather than scrambling its
                    // coordinate field: bass breathes, low mids sway, mids send a soft ripple,
                    // and upper mids add only a restrained rotational shimmer.
                    float spectralRadius=length(plane);
                    float bassBreath=band01*0.012+band02*0.009+band03*0.007+band04*0.005;
                    float bassPulse=0.82+0.18*sin(t*0.62+phase+spectralRadius*0.20);
                    plane*=1.0-clamp(bassBreath*bassPulse,0.0,0.028);
                    float lowMidEnergy=(band05+band06+band07+band08)*0.25;
                    float midEnergy=(band09+band10+band11+band12)*0.25;
                    float travelPhase=phase+t*0.34+spectralRadius*1.45;
                    plane.x+=sin(plane.y*1.8+travelPhase)*lowMidEnergy*0.0038;
                    plane.y+=cos(plane.x*1.7-travelPhase*0.82)*lowMidEnergy*0.0028;
                    float ripple=sin(spectralRadius*7.0-t*0.42+phase)*midEnergy*0.0032;
                    plane+=normalize(plane+vec2(0.0001))*ripple;
                    float upperPulse=upperMidEnergy*0.012*sin(phase+spectralRadius*1.4+t*0.12);
                    plane=rot2(plane,upperPulse);
                    // Bands 17–24 are deliberately reserved for reflected light and
                    // brief sparkle accents; they never perturb the composition geometry.

"""
        private const val FRAGMENT_PART_B1B = """                    // Realm-specific framing and organic camera drift; no unbounded zoom.
                    plane=rot2(plane,(realmVariant-0.5)*0.30);
                    plane += vec2((realmSeed-0.5)*0.21, (worldHash(float(cycle)+8.2)-0.5)*0.17);
                    // Stable seeded coordinate warp changes the actual iteration paths
                    // from realm to realm without adding random shimmer between frames.
                    plane += vec2(sin(plane.y*(2.1+realmVariant*1.7)+phase),
                                  cos(plane.x*(1.8+realmSeed*1.9)-phase))*((realmVariant-0.5)*0.055);
                    // Bass remains connected to the music, but its physical push is restrained.
                    // The calmer envelope avoids the pronounced kick-drum bumping sensation.
                    float broadBend=0.075+lrBass*0.15+beat*0.055;
                    float beatWave=sin(length(plane)*7.0-phase*1.4-uTime*2.2);
                    plane.x += sin(plane.y*2.2+phase)*broadBend*0.19;
                    plane.y += cos(plane.x*2.0-phase*0.8)*broadBend*0.16;
                    plane += normalize(plane+vec2(0.0001))*beat*beatWave*0.072;
                    // Mids reshape the existing fractal coordinate field; highs animate finer filaments.
                    float midFlow=mids*(0.50+0.10*sin(phase+length(plane)));
                    plane=rot2(plane,(midFlow*0.48+beat*0.045)*sin(phase+length(plane)*2.0));
                    plane += vec2(
                        sin(plane.y*8.0+phase+uTime*0.16),
                        cos(plane.x*7.5-phase-uTime*0.14)
                    )*midFlow*0.034;
                    plane += vec2(
                        sin(plane.y*22.0+phase+uTime*0.55),
                        cos(plane.x*21.0-phase-uTime*0.48)
                    )*highs*0.046;

                }

                // Pure 2D fractal sampling: one complex-plane iteration field per pixel.
                // No parallax copy, depth buffer, 3D normal, perspective or raymarch.
                // Every fourth realm becomes a true mirrored kaleidoscope. Folding the
                // same complex plane avoids a second fractal iteration pass on Pixel 8a.
                if (cycle % 4 == 2 || realmVariant > 0.88) {
                    float kaleidoSectors=6.0+floor(realmVariant*7.0);
                    float sectorAngle=6.2831853/kaleidoSectors;
                    float kaleidoAngle=atan(plane.y,plane.x);
                    float foldedAngle=abs(mod(kaleidoAngle+sectorAngle*0.5,sectorAngle)-sectorAngle*0.5);
                    vec2 kaleidoPlane=vec2(cos(foldedAngle),sin(foldedAngle))*length(plane);
                    plane=mix(plane,kaleidoPlane,0.94);
                }
    """
        private const val FRAGMENT_PART_B2_1 = """            vec3 fractalSample=vec3(0.5,0.0,0.0);
                if(fractalWeight>0.001){
                    fractalSample=fractalField(plane,family,phase+mids*0.16+highs*0.055);
                }
                float orbitRidge=fractalWeight>0.001 ? exp(-fractalSample.y*(8.0+highs*8.0)) : 0.0;
                float escapeEdge=fractalWeight>0.001 ? 1.0-smoothstep(0.04,0.19,fractalSample.x) : 0.0;
                float interior=fractalWeight>0.001 ? fractalSample.z : 0.0;
                float filamentSymmetry=mix(6.0,9.0,realmVariant);
                float filaments=fractalWeight>0.001 ? exp(-abs(sin(atan(plane.y,plane.x)*filamentSymmetry+fractalSample.x*44.0+phase))*18.0) : 0.0;
                float surfaceMask=max(interior*0.72,escapeEdge*0.88);
                float contourGradient=fractalWeight>0.001 ? clamp((abs(dFdx(orbitRidge))+abs(dFdy(orbitRidge)))*3.0,0.0,1.0) : 0.0;

                vec3 sky=vec3(0.003,0.006,0.018);
                vec2 nebulaPoint=lrScreenUv+vec2(0.13*sin(t*0.018),0.1*cos(t*0.014));
                float nebula=exp(-dot(nebulaPoint,nebulaPoint)*2.1);
                sky+=palette(phase*0.12,float(species),float(family))*nebula*0.10;
                // The only atmospheric grain is the stable mathematical field itself;
                // no noisy white star overlay competes with the touch-created blooms.

                vec3 baseColor=palette(fractalSample.x*3.2+fractalSample.y*0.34+phase*0.08,float(species),float(family));
                vec3 deepColor=palette(fractalSample.y*0.7+phase+0.3,float(species)+1.0,float(family)+1.0);
                vec3 lrEdgeColor=palette(fractalSample.x*5.0+fractalSample.y*0.8+phase*0.2,float(species)+2.0,float(family)+2.0);
                vec3 col=sky;
                col=mix(col,baseColor*(0.46+surfaceMask*0.34),surfaceMask);
                col+=deepColor*orbitRidge*(0.10+highs*0.13);
                col+=lrEdgeColor*contourGradient*(0.13+highs*0.15+mids*0.05);
                col+=lrEdgeColor*filaments*(0.035+highs*0.16);
                float midContour=smoothstep(0.18,0.68,contourGradient)*mids;
                float highRidge=smoothstep(0.42,0.88,orbitRidge)*highs;
                vec3 midTint=palette(fractalSample.x*2.4+phase*0.21+0.17,float(species)+0.7,float(family)+1.3);
                vec3 highTint=moodAccent(fractalSample.y*1.8+phase+0.23);
                col+=midTint*midContour*(0.14+upperMidEnergy*0.08);
                col+=highTint*highRidge*(0.22+((band17+band18+band19+band20)*0.25)*0.10);
                col+=moodAccent(phase+2.1)*airDetail*surfaceMask*0.055;
                float innerContour=exp(-abs(fractalSample.y-0.11)*22.0)*surfaceMask;
                col*=1.0-innerContour*0.12;

                // Distinct mood signature: four 2D pattern variations for each of seven palettes.
                // The variation advances with the realm cycle while the selected
                // mood's dominant color remains stable across all four variations.
                int moodId=int(clamp(floor(uPalette+0.5),0.0,6.0));
                int moodVariant=cycle%4;
                float signature=moodPattern(plane*0.72,t,moodId,moodVariant);
                vec3 signatureColor=mix(moodPrimary(phase),moodAccent(phase+1.7),0.16);
                col+=signatureColor*signature*(0.075+highs*0.10+mids*0.025);

                // Touch-fractal rendering is performed once after the active scene is selected.

                // LUMINOUS THREE-REALM JOURNEY V3 — 16 kaleidoscope families + 16 neural topologies.
                // Existing 24-band spectrum and single camera are retained. Thermal status
                // reduces frame cadence and neural edge count before reducing visual brightness.
                // Each scene is a bounded 2D procedural environment with camera-space depth cues;
                // no 3D raymarch, depth buffer, unbounded particle list, or second audio pipeline.
                // Realm weights were calculated before the fractal sampler so the
                // expensive original fractal field can be skipped in realms 2 and 3.
                // Realm 2: a camera-facing kaleidoscope corridor. The same camera plane,
                // yaw, pitch, and forward time flow are retained across the transition.
                float kBass=band01*0.28+band02*0.25+band03*0.25+band04*0.22;
                float kLowMid=band05*0.22+band06*0.27+band07*0.28+band08*0.23;
                float kMid=band09*0.25+band10*0.25+band11*0.25+band12*0.25;
                float kTreble=band17*0.25+band18*0.25+band19*0.25+band20*0.25;
                float kAir=airDetail;
                vec2 kaleidoCamera=rot2(plane,cameraYaw*0.22+uCamera.y*0.10);
                kaleidoCamera+=vec2(uCamera.x*0.10,uCamera.y*0.075);
                float kRadius=length(kaleidoCamera);
                float kAngle=atan(kaleidoCamera.y,kaleidoCamera.x);
                float kSectors=8.0+floor(clamp((band09+band10+band11+band12)*1.45,0.0,5.0));
                float kSector=6.2831853/kSectors;
                float kFold=abs(mod(kAngle+kSector*0.5,kSector)-kSector*0.5);
                float kDepth=fract(t*0.105+kRadius*0.19+kBass*0.045);
                float kTunnelRadius=0.18+0.82*kDepth;
                float kRadial=abs(kRadius-kTunnelRadius);
                // Hold the incoming family through the 21–25s camera fade. Switch family
                // and structural variant together only when the camera arrives at 25s.
                // The previous version began morphing to another family during the
                // outgoing fade, making a new design visible before the camera arrived.
                int kFamily=sceneFamily;
                float kVariation=uAtlasScene.w;
                vec3 kFields=vec3(0.0);
                if(kaleidoWeight>0.001){
                    kFields=kaleidoFamilyFields(kaleidoCamera,kFamily,t,kBass,kMid,kTreble,kAir,kVariation);
                }
                float kLines=kFields.x;
                float kEdges=kFields.y;
                float kRings=kFields.z;
                float kCenter=exp(-kRadius*(1.5+kBass*0.4));
                // Render touch ripples in screen space so their origin is exactly
                // the finger location, independent of camera zoom, rotation or warp.
                vec2 kTouchCenter=vec2((uTouch.x-0.5)*aspect.x,0.5-uTouch.y);
                vec2 kLiveTouchDelta=lrScreenUv-kTouchCenter;
                float kTouch=exp(-dot(kLiveTouchDelta,kLiveTouchDelta)*13.0)*
                    clamp(uTouchStrength,0.0,1.0);
                float kTouchRipple=exp(-abs(length(kLiveTouchDelta)-(0.035+fract(t*0.24)*0.55))*25.0)*kTouch;
                float kTouchFacets=exp(-abs(sin(atan(kLiveTouchDelta.y,kLiveTouchDelta.x)*kSectors*0.5+phase))*19.0)*kTouch;
                float tropicalMix=0.38+0.30*sin(t*0.025+phase+kVariation*6.28318)+kVariation*0.20;
                vec3 kColorA=mix(palette(kFold*1.8+kDepth*0.55+phase*0.07+kVariation*1.7,
                    float(species)+1.0+kVariation*2.0,float(family)+2.0+kVariation*7.0),
                    tropicalPrism(kFold*1.8+kDepth*0.55+phase*0.07+float(kFamily)*0.13+kVariation*2.9),tropicalMix);
                vec3 kColorB=mix(moodAccent(kRadius*1.3+phase+t*0.025),
                    tropicalPrism(kRadius*1.3+phase+t*0.025+float(kFamily)*0.19+0.31+kVariation*3.7),tropicalMix*0.82);
                vec3 kaleidoColor=vec3(0.002,0.004,0.014);
                kaleidoColor+=kColorA*(kLines*(0.25+kTreble*0.42)+kEdges*(0.11+kAir*0.18));
                kaleidoColor+=kColorB*(kRings*(0.16+kMid*0.22)+kTouchRipple*0.28+kTouchFacets*0.20);
                kaleidoColor+=kColorA*kCenter*(0.08+kBass*0.12);
                kaleidoColor*=1.0+kBass*0.07;

                // Kaleidoscope touches are expressed in the folded radial coordinate
                // system: expanding mirrored rings and facet spokes, not fractal blooms.
                vec3 kaleidoTouchColor=vec3(0.0);
                if(false && kaleidoWeight>0.001){
                    for(int ti=0;ti<2;ti++){
                        vec4 touchSeed=uSeeds[ti];
                        int touchRealm=int(mod(floor(touchSeed.w*1000.0+0.5),21.0));
                        if(touchRealm==1 && touchSeed.z>=0.0 && touchSeed.z<6.5){
                            vec2 touchCenter=vec2((touchSeed.x-0.5)*aspect.x,0.5-touchSeed.y);
                            vec2 touchDelta=lrScreenUv-touchCenter;
                            float touchAge=touchSeed.z;
                            float fade=1.0-smoothstep(4.7,6.5,touchAge);
                            float radius=length(touchDelta);
                            float angle=atan(touchDelta.y,touchDelta.x);
                            float expandingRadius=0.035+touchAge*0.19;
                            float ripple=exp(-abs(radius-expandingRadius)*38.0);
                            float innerRipple=exp(-abs(radius-(expandingRadius*0.58))*27.0);
                            float facets=exp(-abs(sin(angle*kSectors*0.5+phase*0.18+touchSeed.w*8.0))*20.0);
                            float local=exp(-dot(touchDelta,touchDelta)*5.5);
                            int touchMode=int(mod(floor(touchSeed.w*100.0+0.5),10.0))-1;
                            float effect=ripple*0.66+innerRipple*0.24+facets*local*0.30;
                            if(touchMode==1) effect=exp(-abs(sin(angle*6.0+radius*13.0-touchAge*1.7))*18.0)*exp(-radius*0.9);
                            else if(touchMode==2) effect=exp(-abs(sin(angle*9.0+log(radius+0.08)*7.0+touchAge))*19.0);
                            else if(touchMode==3) effect=exp(-abs(sin(radius*23.0+sin(angle*7.0)*2.0-touchAge*2.0))*22.0);
                            else if(touchMode==4) effect=exp(-abs(sin(angle*5.0-log(radius+0.1)*8.0+touchAge))*20.0);
                            else if(touchMode==5) effect=max(ripple,exp(-abs(sin(angle*12.0+radius*8.0))*24.0))*local;
                            else if(touchMode==6) effect=exp(-abs(sin(angle*kSectors*0.5+touchAge*0.8))*25.0)*exp(-abs(radius-expandingRadius*1.35)*8.0);
                            else if(touchMode==7) effect=(ripple+innerRipple)*0.5+exp(-abs(radius-(expandingRadius*1.7))*30.0)*0.5;
                            else if(touchMode==8) effect=exp(-abs(sin(angle*4.0+sin(radius*10.0-touchAge)*2.0))*20.0)*local;
                            else if(touchMode==9) effect=exp(-abs(sin(angle*12.0+phase))*22.0)*exp(-radius*1.4);
                            vec3 hue=tropicalPrism(angle*0.31+phase+touchAge*0.12+touchSeed.w*0.2+float(touchMode)*0.19);
                            kaleidoTouchColor+=hue*effect*fade;
                        }
                    }
                }
                kaleidoColor+=kaleidoTouchColor*(0.78+0.24*kLines+0.12*kEdges);

                // Realm 3: a small fixed network of projected nodes and filaments.
                // The eight-edge loop is deliberately bounded and reuses the live camera.
                float nBass=band01*0.30+band02*0.28+band03*0.24+band04*0.18;
                float nBranch=band05*0.24+band06*0.26+band07*0.27+band08*0.23;
                float nFlow=band09*0.22+band10*0.25+band11*0.27+band12*0.26;
                float nGlow=band13*0.22+band14*0.24+band15*0.26+band16*0.28;
                float nPulse=band17*0.22+band18*0.24+band19*0.26+band20*0.28;
                float nSpark=airDetail;
                // Hold the incoming topology through the 46–50s camera fade. Switch
                // family and structural variant together only when the camera arrives at 50s;
                // hold that selection for the full Neural Cosmos visit.
                int nFamily=sceneFamily;
                float nVariation=uAtlasScene.w;
                vec2 neuralUv=rot2(plane*0.72,cameraYaw*0.18);
                neuralUv+=vec2(uCamera.x*0.12,uCamera.y*0.08);
                neuralUv.x+=sin(t*0.12+neuralUv.y*1.7)*0.035;
                neuralUv.y+=cos(t*0.10+neuralUv.x*1.5)*0.025;
                float networkLines=0.0;
                float networkNodes=0.0;
                float networkEnergy=0.0;
                if(neuralWeight>0.001){
                for(int ni=0;ni<8;ni++){
                    if(float(ni)>=(uThermalLevel>=3.0?4.0:(uThermalLevel>=2.0?6.0:8.0))) break;
                    float fi=float(ni);
                    vec2 na=neuralNode(ni,nFamily,t,nBass,nVariation);
                    vec2 nb=neuralNode(neuralEdgeTarget(ni,nFamily),nFamily,t,nBass,nVariation);
                    na+=vec2(uCamera.x*0.07,uCamera.y*0.055);
                    nb+=vec2(uCamera.x*0.07,uCamera.y*0.055);
                    float d=segmentDistance(neuralUv,na,nb);
                    float line=exp(-d*(62.0+nGlow*24.0));
                    float along=clamp(dot(neuralUv-na,nb-na)/max(dot(nb-na,nb-na),0.0001),0.0,1.0);
                    float travelling=0.5+0.5*sin((along*2.0- t*(0.42+nFlow*0.18)+fi*0.31)*6.28318);
                    networkLines+=line*(0.12+nPulse*0.22+travelling*(0.18+nFlow*0.20));
                    float ga=exp(-dot(neuralUv-na,neuralUv-na)*(95.0+nBass*22.0));
                    float gb=exp(-dot(neuralUv-nb,neuralUv-nb)*(95.0+nBass*22.0));
                    networkNodes+=ga+gb;
                    networkEnergy+=line*travelling;
                }
                }
                // Neural touches select nearby nodes and energize their connecting
                // filaments. The fixed 2x8 loops are bounded and reuse the existing
                // topology; no particles, dynamic arrays, or fractal field are added.
                vec2 neuralTouchScreen=vec2((uTouch.x-0.5)*aspect.x,0.5-uTouch.y);
                vec2 neuralTouchPlane=touchToRealmPlane(uTouch.xy,aspect.x,cameraYaw,cameraDrift,turnPan,zoom);
                neuralTouchPlane.y+=uCamera.y*0.13;
                vec2 neuralTouch=rot2(neuralTouchPlane*0.72,cameraYaw*0.18)+
                    vec2(uCamera.x*0.12,uCamera.y*0.08);
                neuralTouch.x+=sin(t*0.12+neuralTouch.y*1.7)*0.035;
                neuralTouch.y+=cos(t*0.10+neuralTouch.x*1.5)*0.025;
                float neuralLiveStrength=clamp(uTouchStrength,0.0,1.0);
                float touchActivatedNodes=0.0;
                float touchActivatedBranches=0.0;
                float neuralTouchPulse=0.0;
                if(false && neuralWeight>0.001){
                    for(int ti=0;ti<2;ti++){
                        vec4 touchSeed=uSeeds[ti];
                        int touchRealm=int(mod(floor(touchSeed.w*1000.0+0.5),21.0));
                        if(touchRealm==2 && touchSeed.z>=0.0 && touchSeed.z<7.0){
                            vec2 seedPlane=touchToRealmPlane(touchSeed.xy,aspect.x,cameraYaw,cameraDrift,turnPan,zoom);
                            seedPlane.y+=uCamera.y*0.13;
                            vec2 touchCenter=rot2(seedPlane*0.72,cameraYaw*0.18)+
                                vec2(uCamera.x*0.12,uCamera.y*0.08);
                            touchCenter.x+=sin(t*0.12+touchCenter.y*1.7)*0.035;
                            touchCenter.y+=cos(t*0.10+touchCenter.x*1.5)*0.025;
                            vec2 touchCenterScreen=vec2((touchSeed.x-0.5)*aspect.x,0.5-touchSeed.y);
                            float age=touchSeed.z;
                            float fade=1.0-smoothstep(5.0,7.0,age);
                            float distanceFromTouch=length(lrScreenUv-touchCenterScreen);
                            float waveRadius=0.035+age*0.17;
                            int touchMode=int(mod(floor(touchSeed.w*100.0+0.5),10.0))-1;
                            float pulse=exp(-abs(distanceFromTouch-waveRadius)*34.0);
                            if(touchMode==1) pulse=exp(-abs(distanceFromTouch-(waveRadius*0.62))*30.0)+
                                exp(-abs(distanceFromTouch-(waveRadius*1.42))*30.0);
                            else if(touchMode==2) pulse=exp(-abs(sin(atan((neuralUv-touchCenter).y,(neuralUv-touchCenter).x)*5.0+distanceFromTouch*8.0-age))*18.0);
                            else if(touchMode==3) pulse=exp(-distanceFromTouch*distanceFromTouch*16.0)*
                                (0.55+0.45*sin(age*4.0+distanceFromTouch*18.0));
                            else if(touchMode==4) pulse=exp(-abs(sin(atan((neuralUv-touchCenter).y,(neuralUv-touchCenter).x)*8.0))*22.0)*
                                exp(-abs(distanceFromTouch-waveRadius*1.2)*8.0);
                            else if(touchMode==5) pulse=exp(-abs(distanceFromTouch-(waveRadius+0.10*sin(age*2.0)))*26.0);
                            else if(touchMode==6) pulse=exp(-abs(sin(distanceFromTouch*22.0-age*2.0))*20.0)*exp(-distanceFromTouch*0.7);
                            else if(touchMode==7) pulse=exp(-abs(distanceFromTouch-waveRadius*1.7)*24.0)*
                                (0.5+0.5*cos(atan((neuralUv-touchCenter).y,(neuralUv-touchCenter).x)*4.0));
                            else if(touchMode==8) pulse=exp(-abs(sin(distanceFromTouch*15.0+sin(atan((neuralUv-touchCenter).y,(neuralUv-touchCenter).x)*3.0)*2.0))*18.0);
                            else if(touchMode==9) pulse=exp(-abs(sin(atan((neuralUv-touchCenter).y,(neuralUv-touchCenter).x)*8.0+age))*20.0)*exp(-distanceFromTouch*1.1);
                            neuralTouchPulse+=pulse*fade;
                            for(int ni=0;ni<8;ni++){
                                if(float(ni)>=(uThermalLevel>=3.0?4.0:(uThermalLevel>=2.0?6.0:8.0))) break;
                                vec2 na=neuralNode(ni,nFamily,t,nBass,nVariation)+vec2(uCamera.x*0.07,uCamera.y*0.055);
                                vec2 nb=neuralNode(neuralEdgeTarget(ni,nFamily),nFamily,t,nBass,nVariation)+vec2(uCamera.x*0.07,uCamera.y*0.055);
                                float nearA=exp(-length(na-touchCenter)*8.5)*fade;
                                float nearB=exp(-length(nb-touchCenter)*8.5)*fade;
                                float activation=max(nearA,nearB);
                                float modeGain=(touchMode==3 || touchMode==6)?1.45:
                                    ((touchMode==1 || touchMode==7)?0.78:1.0);
                                float nodeA=exp(-dot(neuralUv-na,neuralUv-na)*(105.0+nBass*24.0));
                                float nodeB=exp(-dot(neuralUv-nb,neuralUv-nb)*(105.0+nBass*24.0));
                                float branchDistance=segmentDistance(neuralUv,na,nb);
                                float branch=exp(-branchDistance*(92.0+nGlow*18.0));
                                float liveA=exp(-length(na-neuralTouch)*8.5)*neuralLiveStrength;
                                float liveB=exp(-length(nb-neuralTouch)*8.5)*neuralLiveStrength;
                                touchActivatedNodes+=(nodeA*nearA+nodeB*nearB)*1.35*modeGain+
                                    (nodeA*liveA+nodeB*liveB)*1.10*modeGain;
                                touchActivatedBranches+=branch*(activation*0.95+max(liveA,liveB)*0.78)*modeGain;
                            }
                        }
                    }
                }
                networkNodes+=touchActivatedNodes;
                networkLines+=touchActivatedBranches;
                vec2 neuralLiveDelta=lrScreenUv-neuralTouchScreen;
                float neuralTouchGlow=exp(-dot(neuralLiveDelta,neuralLiveDelta)*18.0)*neuralLiveStrength;
                float neuralTouchWave=exp(-abs(length(neuralLiveDelta)-fract(t*0.28)*0.65)*24.0)*neuralTouchGlow;
                float neuralTropical=0.30+0.26*sin(t*0.021+phase+float(nFamily)+nVariation*6.28318)+nVariation*0.22;
                vec3 neuralA=mix(palette(phase*0.13+networkEnergy*0.18+nVariation*1.9,
                    float(species)+2.0+nVariation*2.0,float(family)+3.0+nVariation*7.0),
                    tropicalPrism(phase*0.13+networkEnergy*0.18+float(nFamily)*0.17+nVariation*3.1),neuralTropical);
                vec3 neuralB=mix(moodAccent(phase+t*0.035+nSpark*0.25),
                    tropicalPrism(phase+t*0.035+nSpark*0.25+0.37+nVariation*4.1),neuralTropical*0.75);
                vec3 neuralColor=vec3(0.002,0.005,0.018);
                neuralColor+=neuralA*(networkLines*(0.36+nBranch*0.34)+networkNodes*(0.10+nBass*0.12));
                neuralColor+=neuralB*(networkEnergy*(0.10+nFlow*0.20)+networkNodes*(0.08+nSpark*0.20));
                neuralColor+=vec3(0.42,0.76,1.0)*(neuralTouchGlow*0.16+neuralTouchWave*0.20);
                neuralColor+=neuralB*(neuralTouchPulse*0.34+touchActivatedNodes*0.16);
                neuralColor+=neuralA*touchActivatedBranches*0.22;
                neuralColor*=1.0+nBass*0.06;

                // Legacy fractal/kaleidoscope/neural colors are intentionally not
                // composited. The single Atlas composition is assigned below.

                // Smooth musical structure response: lrBass bends broad forms, mids twist,
                // highs illuminate fine orbit filaments. No strobing or beat bounce.
                col*=1.0+lrBass*0.055+beat*0.020;
                col+=palette(phase+fractalSample.y,float(species)+1.0,float(family))*mids*0.17;
                col+=lrEdgeColor*highs*(0.055+filaments*0.13);
                col+=lrEdgeColor*beat*(0.012+orbitRidge*0.026);

                float ridgeFrequency=9.0+band13*0.8+band14*1.1+band15*1.4+band16*1.7;
                float ridgeSharpness=14.0+band17*1.0+band18*1.5+band19*2.0+band20*2.5;
                float spectralRidge=exp(-abs(sin(atan(plane.y,plane.x)*ridgeFrequency+
                    fractalSample.y*37.0+phase+t*0.20))*(ridgeSharpness+airDetail*3.0));
                float transientHalo=exp(-abs(length(plane)-(0.22+fract(t*0.16)*0.36))*18.0)*spectralFlux;
                float trebleGlow=band17*0.010+band18*0.013+band19*0.016+band20*0.019;
                float fineSpark=band21*0.004+band22*0.006+band23*0.008+band24*0.010;
                col+=lrEdgeColor*spectralRidge*(trebleGlow+fineSpark*0.18);
                col+=palette(phase+spectralCentroid,float(species)+3.0,float(family)+2.0)*
                    (transientHalo*0.12+spectralBeat*orbitRidge*0.055+fineSpark*orbitRidge*0.012);
                // Distance/turn atmosphere: soften the realm during departure, then
                // let the next randomized realm reveal at a comfortable wide scale.
                // SceneDirector owns the coordinated fade; keep this layer for
                // subtle edge framing only, avoiding a second, offset fade curve.
                float lrVignette=1.0-smoothstep(0.52,1.28,length(lrScreenUv));
                col*=0.76+0.24*lrVignette;

                // Local white-orb correction: compress neutral highlight excess while
                // retaining chromatic detail and the underlying scene composition.
                vec2 cornerOrbDelta=(vUv-vec2(0.305,0.912))*vec2(uResolution.x/uResolution.y,1.0);
                float cornerOrbMask=1.0-smoothstep(0.012,0.030,length(cornerOrbDelta));
                float cornerMin=min(col.r,min(col.g,col.b));
                float cornerMax=max(col.r,max(col.g,col.b));
                float cornerChroma=cornerMax-cornerMin;
                float cornerWhiteGate=smoothstep(0.20,0.58,cornerMin)*
                    (1.0-smoothstep(0.035,0.18,cornerChroma));
                float cornerWhiteExcess=max(cornerMin-0.10,0.0);
                float cornerNeutralCut=cornerOrbMask*cornerWhiteGate*0.52;
                col=max(col-vec3(cornerWhiteExcess*cornerNeutralCut),vec3(0.0));

                // SINGLE ACTIVE ENGINE: the director selects exactly one of the
                // original fractal, kaleidoscope, neural, or expanded mathematical Atlas
                // compositions. The other three are not blended underneath it.
                vec3 selectedSceneColor=col;
                if(sceneType==1){
                    selectedSceneColor=kaleidoColor;
                }else if(sceneType==2){
                    selectedSceneColor=neuralColor;
                }else if(sceneType==3){
                    selectedSceneColor=mathematicalAtlas(
                        plane*0.62,t,uWorldSeed,lrBass,mids,highs,sceneFamily,uAtlasScene.w
                    );
                }else if(sceneType==4){
                    selectedSceneColor=neonDimensions(
                        plane*0.72,t,lrBass,mids,highs,airDetail,uSparkPulse,sceneFamily,uAtlasScene.w
                    );
                }
                // MUSICAL ILLUMINATION v1: let the existing artwork catch the music.
                // Derivatives trace actual luminance boundaries in the selected scene;
                // this is a restrained post-process, not a new geometry or line renderer.
                float contourLuma=dot(selectedSceneColor,vec3(0.2126,0.7152,0.0722));
                vec2 musicalContourGradient=vec2(dFdx(contourLuma),dFdy(contourLuma));
                float contourEnergy=length(musicalContourGradient);
                float contourCore=smoothstep(0.014,0.082,contourEnergy);
                float contourSoft=smoothstep(0.004,0.040,contourEnergy);
                float contourHalo=max(contourSoft-contourCore*0.68,0.0);
                float bassContour=clamp((band01+band02+band03+band04)*0.25,0.0,1.0);
                float lowMidFlow=clamp((band05+band06+band07+band08)*0.25,0.0,1.0);
                float midBreath=clamp((band09+band10+band11+band12)*0.25,0.0,1.0);
                float upperShine=clamp((band13+band14+band15+band16)*0.25,0.0,1.0);
                float highShimmer=clamp((band17+band18+band19+band20)*0.25,0.0,1.0);
                float trebleGlint=clamp((band21+band22+band23+band24)*0.25,0.0,1.0);
                float bassImpact=clamp(lrBass*0.58+bassContour*0.34+beat*0.78+spectralBeat*0.18,0.0,1.0);
                // The travel coordinate follows the scene's own visual orientation:
                // radial in kaleidoscopes, branch-like diagonal in neural scenes, and
                // a gentle diagonal sweep through fractal / Atlas compositions.
                float contourPath=sceneType==1?atan(plane.y,plane.x):
                    (sceneType==2?plane.x*1.35+plane.y*0.72:plane.x+plane.y*0.82);
                float travelWave=0.5+0.5*sin(contourPath*5.2-t*(0.72+lowMidFlow*0.92)+phase);
                float travelingLight=pow(travelWave,7.0)*contourCore*(0.055+lowMidFlow*0.19);
                float radialBreath=0.5+0.5*sin(length(plane)*13.0-t*(0.48+midBreath*0.38)+phase*0.12);
                float innerBreathing=midBreath*radialBreath*0.035+upperShine*0.028;
                float contourDrive=0.15+0.62*bassImpact+0.12*highShimmer;
                float lowTransient = clamp(uBandTransient.x, 0.0, 1.0);
                float lowMidTransient = clamp(uBandTransient.y, 0.0, 1.0);
                float highMidTransient = clamp(uBandTransient.z, 0.0, 1.0);
                float highTransient = clamp(uBandTransient.w, 0.0, 1.0);
                vec3 pearlWhite=mix(vec3(0.72,0.84,1.0),vec3(1.0),0.52+bassImpact*0.38);
                selectedSceneColor+=pearlWhite*(contourCore*contourDrive*0.29+
                    contourHalo*(0.025+bassImpact*0.19)+travelingLight);
                selectedSceneColor+=selectedSceneColor*innerBreathing;
                // Upper harmonics add small pearlescent edge glints; the highest four
                // bands remain pinpoint accents rather than a particle cloud.
                float glintPhase=0.5+0.5*sin(contourPath*11.0+t*1.7+phase*0.31);
                selectedSceneColor+=pearlWhite*contourCore*highShimmer*glintPhase*0.045;
                selectedSceneColor+=pearlWhite*contourCore*trebleGlint*glintPhase*0.035;
                float bassHitGlow = contourCore * lowTransient * 0.20;
                float lowMidTravel =
                    pow(travelWave, 6.0) *
                    contourCore *
                    lowMidTransient * 0.16;
                float upperBandGlow =
                    contourCore *
                    (highMidTransient * 0.12 +
                     highTransient * glintPhase * 0.18);
                selectedSceneColor += pearlWhite *
                    (bassHitGlow + lowMidTravel + upperBandGlow);
                // Do not add a generic filigree/etched overlay to authored scenes.
                // Each design must retain only the geometry it explicitly draws.
                // Removed the former full-frame fineGlint coordinate overlay. It created
                // repeated top-to-bottom wavy stripes across otherwise unrelated scenes.
                // Musical detail now comes from each authored design and localized sparks.
                // Highest bands trigger a short, smoothed sparkle envelope in Kotlin.
                // Fixed four-point placement keeps the effect deterministic and cheap.
                if(uSparkPulse>0.001 && !atlasIllusion){
                    for(int si=0;si<4;si++){
                        float sf=float(si);
                        vec2 sparkCenter=vec2((worldHash(float(cycle)*17.3+sf*31.7)-0.5)*2.0,
                            (worldHash(float(cycle)*41.9+sf*13.1)-0.5)*1.65);
                        vec2 sparkDelta=plane-sparkCenter;
                        float sparkCore=exp(-dot(sparkDelta,sparkDelta)*1850.0);
                        vec3 sparkTint=moodAccent(sf*0.31+phase*0.12+uWorldSeed);
                        // Keep the audio-reactive pinpoint, but remove crossed hairline rays
                        // that read as an unrelated web/mesh behind the composition.
                        selectedSceneColor+=sparkTint*sparkCore*1.05*uSparkPulse*0.72;
                    }
                }
                col=mix(sky,selectedSceneColor,sceneVisibility);

                // Exactly one randomized touch artwork is rendered independently of
                // the background scene: Tesla, ten established effects, ten compact effects, and fifteen mathematical events.
                vec3 touchTint=vec3(0.0);
                vec3 touchAdornment=vec3(0.0);
                for(int i=0;i<1;i++){
                    vec4 s=uSeeds[i];
                    if(s.z<0.0||s.z>6.2)continue;
                    float age=s.z;
                    int touchPacked=int(floor(fract(s.w)*1000.0+0.5))-2;
                    int touchStyle=touchPacked/36;
                    int touchRealm=touchPacked-touchStyle*36;
                    float touchVariant=worldHash(s.x*173.1+s.y*91.7+(uTime-age)*13.37);
                    float lifeFade=1.0-smoothstep(4.45,6.2,age);
                    float birthFade=smoothstep(0.0,0.14,age);
                    float fade=lifeFade*birthFade;
                    vec2 center=(vec2(s.x,1.0-s.y)-0.5)*aspect;
                    vec2 delta=lrScreenUv-center;
                    if(touchRealm==0){
                        // Ultra-fast Tesla strike: six short, irregular leader segments snap
                        // outward almost immediately, then disappear in under a second.
                        // One leader only; rapid live flicker and music response remain.
                        float touchDrive=clamp(uTouchSensitivity,0.70,1.75);
                        float touchPhase=phase+touchVariant*6.28318+
                            (lrBass*0.72+mids*0.54+highs*0.92+spectralFlux*0.90+
                             spectralBeat*0.72)*touchDrive;
                        float musicEnergy=clamp((lrBass*0.30+mids*0.24+highs*0.48+
                            spectralFlux*0.62+spectralBeat*0.44)*touchDrive,0.0,1.35);
                        float travel=smoothstep(0.004,0.22,age);
                        float dischargeFade=1.0-smoothstep(0.38,0.92,age);
                        float flicker=0.56+0.25*sin(uTime*(58.0+highs*30.0)+touchPhase*2.1)+
                            0.19*sin(uTime*121.0+touchVariant*31.0+spectralFlux*8.0);
                        flicker=clamp(flicker,0.18,1.0);

                        // Match the older, more organic direction and proportions:
                        // each short segment has its own lateral displacement, rather
                        // than a smoothed, nearly straight eight-segment stick.
                        float boltAngle=touchVariant*6.28318+touchPhase*0.23;
                        vec2 boltDir=vec2(cos(boltAngle),sin(boltAngle));
                        vec2 boltSide=vec2(-boltDir.y,boltDir.x);
                        float boltLength=(0.10+0.78*travel)*(1.0+musicEnergy*0.07);
                        float mainDistance=2.0;
                        vec2 previousPoint=vec2(0.0);
                        for(int bi=1;bi<=6;bi++){
                            float q=float(bi)/6.0;
                            float staticJitter=(worldHash(touchVariant*91.7+float(bi)*13.1)-0.5)*0.30;
                            float liveJitter=sin(uTime*(49.0+highs*24.0)+float(bi)*8.73+
                                touchPhase)*0.035;
                            float edgeEnvelope=0.72+0.28*sin(3.14159*q);
                            vec2 nextPoint=boltDir*(q*boltLength)+
                                boltSide*(staticJitter+liveJitter)*edgeEnvelope;
                            mainDistance=min(mainDistance,segmentDistance(delta,previousPoint,nextPoint));
                            previousPoint=nextPoint;
                        }

                        float boltCore=exp(-mainDistance*190.0)*travel*dischargeFade;
                        float boltHalo=exp(-mainDistance*43.0)*travel*dischargeFade;
                        float boltCorona=exp(-mainDistance*16.0)*boltHalo;
                        float contactCorona=exp(-dot(delta,delta)*470.0);
                        float contactSpark=exp(-dot(delta,delta)*1720.0);
                        float electricalGain=dischargeFade*flicker*(0.88+musicEnergy*0.78);
"""
        private const val FRAGMENT_PART_B2_2 = """                        vec3 sceneBolt=touchScenePrimary(touchVariant*2.3+touchPhase*0.08,sceneType);
                        vec3 sceneCorona=touchSceneAccent(touchVariant*1.7+touchPhase*0.05,sceneType);
                        vec3 hotWhite=vec3(0.96,0.98,1.0);
                        touchTint+=sceneBolt*(boltHalo*0.88+boltCorona*0.18)*electricalGain;
                        touchTint+=hotWhite*(boltCore*1.95)*electricalGain;
                        touchTint+=sceneCorona*contactCorona*(0.74+musicEnergy*0.54)*dischargeFade;
                        touchTint+=hotWhite*contactSpark*(1.25+musicEnergy*0.68)*dischargeFade;
                    }else if(touchRealm==1){
                        float radius=length(delta);
                        float angle=atan(delta.y,delta.x);
                        float expanding=0.045+age*0.155;
                        float mode=float(touchStyle);
                        float ringA=exp(-abs(radius-expanding)*34.0);
                        float ringB=exp(-abs(radius-expanding*0.58)*27.0);
                        float spokes=exp(-abs(sin(angle*(5.0+mod(mode,6.0))+touchVariant*6.28318+age*0.7))*22.0);
                        float scallop=exp(-abs(sin(angle*8.0+radius*18.0-age*1.4))*20.0);
                        float circleShape=(ringA*0.85+ringB*0.42+spokes*exp(-radius*1.6)*0.30+scallop*0.22);
                        vec3 circleHue=touchScenePrimary(angle*0.28+radius*2.4+age*0.16+touchVariant*4.0,sceneType);
                        touchAdornment+=circleHue*circleShape*fade*0.82;
                    }else if(touchRealm>=2&&touchRealm<=5){
                        float particleFade=fade*(1.0-smoothstep(5.2,6.2,age));
                        float scatterRadius=0.10+age*(touchRealm==2?0.105:(touchRealm==3?0.145:0.12));
                        float mode=float(touchStyle);
                        for(int pi=0;pi<14;pi++){
                            float fi=float(pi);
                            float seedA=worldHash(s.x*91.7+s.y*173.3+fi*17.17+float(touchRealm)*8.1);
                            float seedB=worldHash(s.x*211.3-s.y*67.9+fi*31.71+touchVariant*9.0);
                            float angle=seedA*6.2831853+fi*2.3999632+age*(0.18+seedB*0.34)*(mod(fi,2.0)<1.0?1.0:-1.0);
                            float particleDistance=scatterRadius*(0.28+seedB*0.82);
                            if(touchRealm==4){
                                float gather=0.5+0.5*sin(age*1.35+fi*0.61+mode);
                                particleDistance*=mix(0.34,1.12,gather);
                            }
                            vec2 particleCenter=center+vec2(cos(angle),sin(angle))*particleDistance;
                            if(touchRealm==2){
                                float orbit=0.025*sin(age*1.5+fi*0.8+mode);
                                particleCenter+=vec2(-sin(angle),cos(angle))*orbit;
                            }else if(touchRealm==4){
                                particleCenter+=vec2(-sin(angle),cos(angle))*0.018*sin(age*1.1+fi*0.43);
                            }
                            vec2 particleDelta=lrScreenUv-particleCenter;
                            float touchDrive=clamp(uTouchSensitivity,0.70,1.75);
                            float orbPulse=(touchRealm==4?(1.0+0.28*sin(age*1.7+fi*0.9)):1.0)*
                                (1.0+lrBass*0.13*touchDrive+mids*0.08*touchDrive+highs*0.05*touchDrive);
                            float particleSize=mix(0.0052,0.0118,seedA)*(1.0+0.16*sin(age*2.0+fi))*orbPulse;
                            vec2 orbCoord=particleDelta/particleSize;
                            float orbRadius=length(orbCoord);
                            float orbMask=1.0-smoothstep(0.78,1.0,orbRadius);
                            float orbDepth=sqrt(max(1.0-orbRadius*orbRadius,0.0));
                            vec2 orbLightDelta=orbCoord-vec2(-0.31,-0.34);
                            float orbHighlight=exp(-dot(orbLightDelta,orbLightDelta)*22.0);
                            float orbRim=exp(-abs(orbRadius-0.82)*18.0)*0.18;
                            float orbGlow=exp(-orbRadius*2.8)*0.22;
                            float particle=orbMask*(0.62+0.42*orbDepth)+orbRim;
                            float trail=0.0;
                            if(touchRealm==2){
                                vec2 previousCenter=center+vec2(cos(angle-0.18),sin(angle-0.18))*max(0.0,particleDistance-0.025);
                                vec2 segment=particleCenter-previousCenter;
                                float h=clamp(dot(lrScreenUv-previousCenter,segment)/(dot(segment,segment)+0.00001),0.0,1.0);
                                trail=exp(-dot(lrScreenUv-(previousCenter+segment*h),lrScreenUv-(previousCenter+segment*h))*4200.0)*0.34;
                            }else if(touchRealm==5){
                                float neighborAngle=angle-2.3999632;
                                vec2 neighborCenter=center+vec2(cos(neighborAngle),sin(neighborAngle))*particleDistance*0.88;
                                trail=exp(-segmentDistance(lrScreenUv,particleCenter,neighborCenter)*92.0)*0.42;
                            }
                            vec3 particleHue=touchScenePrimary(seedA*2.7+age*0.11+touchVariant*3.0+float(touchRealm)*0.31,sceneType);
                            vec3 orbLight=particleHue*particle+vec3(1.0,0.96,0.88)*orbHighlight*0.72;
                            touchAdornment+=orbLight*particleFade*(0.46+seedB*0.52);
                            touchAdornment+=particleHue*orbGlow*particleFade*(touchRealm==4?0.24:0.19)*
                                (1.0+highs*0.12*touchDrive);
                            touchAdornment+=particleHue*trail*particleFade*(touchRealm==5?0.62:(0.34+seedB*0.42));
                        }
                        float core=exp(-dot(delta,delta)*95.0)*particleFade*0.24;
                        touchAdornment+=touchSceneAccent(touchVariant*4.0+age*0.15,sceneType)*core;
                    }else if(touchRealm>=6&&touchRealm<=10){
                        float radius=max(length(delta),0.0001);
                        float angle=atan(delta.y,delta.x);
                        float touchDrive=clamp(uTouchSensitivity,0.70,1.75);
                        float musicShape=(lrBass*0.16+mids*0.13+highs*0.10)*touchDrive;
                        float field=0.0;
                        if(touchRealm==6){ // Prismatic flow ribbons
                            float ribbonA=abs(sin(angle*3.0+sin(delta.y*13.0+age)*0.72+age*0.85)-radius*3.2);
                            float ribbonB=abs(sin(angle*5.0-delta.x*11.0-age*0.62)-radius*2.2);
                            field=exp(-ribbonA*(17.0+musicShape*5.0))*0.72+
                                exp(-ribbonB*(20.0+musicShape*5.0))*0.48;
                        }else if(touchRealm==7){ // Harmonic / Lissajous sculpture
                            float harmonic=sin(delta.x*(18.0+musicShape*5.0)+age*0.7)*
                                cos(delta.y*(13.0+musicShape*4.0)-age*0.53);
                            float weave=abs(harmonic-0.22*sin(angle*4.0+age));
                            field=exp(-weave*25.0)*(0.65+0.35*cos(angle*8.0+age));
                        }else if(touchRealm==8){ // Crystal bloom with faceted radial petals
                            float petals=abs(sin(angle*(7.0+floor(touchVariant*5.0))+
                                sin(radius*12.0-age)*0.38));
                            float facet=abs(sin(radius*24.0-angle*3.0+age*0.55));
                            field=exp(-abs(petals-radius*2.6)*20.0)*0.72+
                                exp(-abs(facet-0.35)*22.0)*0.34;
                        }else if(touchRealm==9){ // Liquid topography contours
                            float terrain=radius*(24.0+musicShape*8.0)+
                                1.8*sin(angle*3.0+age*0.38)+1.1*cos(angle*5.0-age*0.27);
                            field=exp(-abs(sin(terrain))*23.0)*
                                (0.58+0.42*exp(-radius*0.7));
                        }else{ // Liquid Kinked Strands: drifting filaments and melting rounded-square nodes
                            float strandField=0.0;
                            float strandPulse=1.0+musicShape*0.48;
                            float stylePhase=float(touchStyle)*0.62831853;
                            for(int si=0;si<3;si++){
                                float fi=float(si);
                                float lane=(fi-1.0)*0.30;
                                float driftA=sin(age*0.48+fi*1.73+touchVariant*6.28318+stylePhase*0.35);
                                float driftB=sin(age*0.57+fi*2.11+touchVariant*3.1-stylePhase*0.27);
                                // Four anchor points create long, gently kinked paths. Their
                                // middle joints drift toward one another and then separate.
                                vec2 p0=vec2(-0.94,lane+0.075*driftA);
                                vec2 p1=vec2(-0.38,lane*0.62+0.105*driftB);
                                vec2 p2=vec2(0.22,lane*0.12+0.105*driftA+0.035*sin(age*0.36+fi));
                                vec2 p3=vec2(0.94,lane*0.78+0.095*driftB);
                                float pathDistance=min(segmentDistance(delta,p0,p1),
                                    min(segmentDistance(delta,p1,p2),segmentDistance(delta,p2,p3)));
                                float travel=fract(age*(0.15+0.002*float(touchStyle))+fi*0.287+touchVariant*0.071+stylePhase*0.018);
                                float melt=sin(PI*travel);
                                vec2 nodeCenter=mix(p1,p2,travel);
                                vec2 tangent=normalize(p2-p1+vec2(0.0001,0.00007));
                                float nodeAngle=atan(tangent.y,tangent.x);
                                float nodeSize=(0.018+0.013*melt)*(0.84+0.035*float(touchStyle));
                                vec2 nodeLocal=rot2(delta-nodeCenter,-nodeAngle);
                                float roundedSquare=roundedBoxDistance(nodeLocal,
                                    vec2(nodeSize*1.12,nodeSize*0.88),nodeSize*0.56);
                                // A short gap opens beneath the detached node; the rounded
                                // square swells mid-strand, then narrows and melts into the
                                // following filament as it reaches the next joint.
                                float gap=exp(-dot(delta-nodeCenter,delta-nodeCenter)*560.0)*melt*0.78;
                                float lineGlow=exp(-pathDistance*(126.0+musicShape*13.0))*(1.0-gap);
                                float nodeGlow=exp(-abs(roundedSquare)*172.0)*melt;
                                float jointGlow=exp(-dot(delta-p2,delta-p2)*390.0)*0.18;
                                strandField+=lineGlow+nodeGlow*0.92+jointGlow;
                            }
                            // Fine cross-links appear only as the three paths converge.
                            vec2 nexus=vec2(0.18,0.055*sin(age*0.42+touchVariant*6.28318));
                            float nexusGlow=exp(-dot(delta-nexus,delta-nexus)*260.0)*0.24;
                            field=clamp((strandField+nexusGlow)*strandPulse,0.0,1.35);
                        }
                        float touchFade=fade*(1.0-smoothstep(4.8,6.2,age));
                        float reveal=smoothstep(0.02,0.24,age);
                        vec3 proceduralHue=touchScenePrimary(touchVariant*4.1+age*0.12+
                            float(touchRealm)*0.47+angle*0.11,sceneType);
                        float pulse=1.0+lrBass*0.14*touchDrive+mids*0.10*touchDrive+
                            highs*0.13*touchDrive;
                        float edgeGlow=field*reveal*touchFade*pulse;
                        touchAdornment+=proceduralHue*edgeGlow*0.78;
                        touchAdornment+=touchSceneAccent(touchVariant+angle*0.07,sceneType)*pow(clamp(field,0.0,1.0),4.0)*
                            touchFade*(0.18+highs*0.18*touchDrive);
                    }else if(touchRealm>=11&&touchRealm<=20){
                        // Ten additional compact gestures. Each stays close to the finger,
                        // uses a fixed small field budget, and fades completely in ~2 sec.
                        float r=max(length(delta),0.0001);
                        float a=atan(delta.y,delta.x);
                        float drive=clamp(uTouchSensitivity,0.70,1.75);
                        float energy=clamp(lrBass*0.16+mids*0.13+highs*0.11,0.0,0.34)*drive;
                        float shortFade=fade*(1.0-smoothstep(1.30,2.05,age));
                        float reveal=smoothstep(0.015,0.18,age);
                        float field=0.0;
                        float accent=0.0;
                        vec3 eventColor=touchScenePrimary(touchVariant*3.1+age*0.10+a*0.08,sceneType);
                        vec3 eventAccent=touchSceneAccent(touchVariant*2.2-age*0.07+a*0.11,sceneType);
                        if(touchRealm==11){ // Liquid Glass Ripple: two fine concentric glass edges.
                            float radius=0.035+age*(0.105+energy*0.035);
                            field=exp(-abs(r-radius)*88.0)+0.48*exp(-abs(r-radius*0.62)*72.0);
                            accent=exp(-abs(r-radius*1.16)*110.0)*0.26;
                        }else if(touchRealm==12){ // Firefly Drift: four tiny lights, each on a short wandering arc.
                            for(int fi=0;fi<4;fi++){
                                float f=float(fi);
                                float seed=worldHash(touchVariant*37.1+f*19.7);
                                float ang=seed*6.28318+age*(0.45+seed*0.28);
                                float dist=0.045+seed*0.105+age*0.018;
                                vec2 q=vec2(cos(ang),sin(ang))*dist+
                                    vec2(0.018*sin(age*1.7+f),0.014*cos(age*1.3+f*2.0));
                                float dotGlow=exp(-dot(delta-q,delta-q)*(1050.0+seed*700.0));
                                field+=dotGlow*(0.52+0.18*sin(age*5.0+f));
                            }
                        }else if(touchRealm==13){ // Petal Unfold: a small six-petal translucent flower.
                            float petal=abs(sin(a*3.0+touchVariant*6.28318));
                            float petalRadius=0.055+0.065*smoothstep(0.10,1.15,age)*petal;
                            field=exp(-abs(r-petalRadius)*64.0)*(0.65+0.35*petal)+
                                exp(-abs(r-0.025)*72.0)*0.35;
                        }else if(touchRealm==14){ // Star Stitch: four pinpoints joined by hairline threads.
                            vec2 p0=vec2(-0.105,-0.025),p1=vec2(-0.035,0.075);
                            vec2 p2=vec2(0.050,-0.060),p3=vec2(0.115,0.030);
                            float stitch=min(segmentDistance(delta,p0,p1),
                                min(segmentDistance(delta,p1,p2),segmentDistance(delta,p2,p3)));
                            field=exp(-stitch*stitch*5200.0)*0.42;
                            field+=exp(-dot(delta-p0,delta-p0)*2200.0)*0.75+
                                exp(-dot(delta-p1,delta-p1)*2200.0)*0.75+
                                exp(-dot(delta-p2,delta-p2)*2200.0)*0.75+
                                exp(-dot(delta-p3,delta-p3)*2200.0)*0.75;
                        }else if(touchRealm==15){ // Suspended Dewdrop: one refractive bead with a soft rim.
                            vec2 bead=delta/vec2(0.043,0.058);
                            float br=length(bead);
                            field=exp(-abs(br-0.88)*24.0)*0.48+(1.0-smoothstep(0.72,0.92,br))*0.12;
                            accent=exp(-dot(bead-vec2(-0.27,-0.32),bead-vec2(-0.27,-0.32))*95.0)*0.72;
                        }else if(touchRealm==16){ // Pearl Orbit: one pearl follows a short elliptical orbit.
                            float orbit=age*1.65+touchVariant*6.28318;
                            vec2 pearl=vec2(cos(orbit)*0.105,sin(orbit)*0.062);
                            float trail=exp(-abs(dot(vec2(-sin(orbit),cos(orbit)),delta-pearl))*58.0)*
                                exp(-length(delta-pearl)*8.0);
                            field=exp(-dot(delta-pearl,delta-pearl)*1450.0)*0.9+trail*0.20;
                            accent=exp(-dot(delta-pearl,delta-pearl)*260.0)*0.24;
                        }else if(touchRealm==17){ // Ink Bloom: a compact soft cloud with a delicate outer contour.
                            float warp=0.018*sin(a*5.0+age*1.4+touchVariant*6.28318)+
                                0.012*cos(a*3.0-age*1.1);
                            float cloud=exp(-pow(max(r-0.075-warp,0.0)*19.0,2.0));
                            float edge=exp(-abs(r-0.105-warp)*48.0);
                            field=cloud*0.22+edge*0.42;
                        }else if(touchRealm==18){ // Prism Glint: tiny diamond and four restrained rays.
                            vec2 q=rot2(delta,-0.785398);
                            float diamond=abs(q.x)+abs(q.y);
                            field=exp(-abs(diamond-0.045)*105.0)*0.68+
                                exp(-abs(q.x)*180.0)*exp(-abs(q.y)*13.0)*0.18+
                                exp(-abs(q.y)*180.0)*exp(-abs(q.x)*13.0)*0.18;
                            accent=exp(-dot(delta,delta)*780.0)*0.40;
                        }else if(touchRealm==19){ // Light Seed: one seed with two short curling tendrils.
                            float curlA=abs(delta.y-(0.035*sin(delta.x*24.0+age*1.2)+0.018));
                            float curlB=abs(delta.y-(-0.032*sin(delta.x*21.0-age*1.1)-0.012));
                            float tendrils=exp(-curlA*95.0)*step(0.025,delta.x)*step(delta.x,0.13)+
                                exp(-curlB*95.0)*step(0.025,delta.x)*step(delta.x,0.12);
                            float seed=exp(-dot(delta-vec2(-0.015,0.0),delta-vec2(-0.015,0.0))*520.0);
                            field=tendrils*0.38+seed*0.72;
                        }else{ // Whisper Comet: one short curved flight with a fading dust tail.
                            float travel=smoothstep(0.0,1.0,age/1.75);
                            vec2 comet=mix(vec2(-0.105,0.055),vec2(0.105,-0.045),travel)+
                                vec2(0.0,0.035*sin(travel*3.14159));
                            vec2 tail=delta-comet;
                            vec2 tailAxis=normalize(vec2(1.0,-0.55));
                            float along=dot(tail,tailAxis);
                            float across=abs(tail.x*tailAxis.y-tail.y*tailAxis.x);
                            float dust=exp(-across*across*1150.0)*exp(-max(-along,0.0)*15.0)*
                                smoothstep(-0.17,-0.015,along)*0.20;
                            field=exp(-dot(delta-comet,delta-comet)*1150.0)*0.9+dust;
                        }
                        float pulse=1.0+energy*(0.42+0.25*sin(age*5.0+touchVariant*4.0));
                        touchAdornment+=(eventColor*field+eventAccent*accent)*shortFade*reveal*pulse*0.72;
                    }else if(touchRealm>=21&&touchRealm<=35){
                        // Fifteen new mathematical touch artworks. Fixed loops and analytic
                        // fields keep the workload bounded for the Pixel 8a. Five events
                        // respond strongly to bass/mids/treble, five respond gently, and
                        // five are deliberately independent of the music spectrum.
                        float highDrive=clamp(uTouchSensitivity,0.70,1.75);
                        float touchBass=clamp(lrBass,0.0,1.0);
                        float touchMids=clamp(mids,0.0,1.0);
                        float touchTreble=clamp(highs,0.0,1.0);
                        float strongMotion=(touchBass*0.17+touchMids*0.12+touchTreble*0.075)*highDrive;
                        float gentleMotion=(touchBass*0.045+touchMids*0.032+touchTreble*0.020)*highDrive;
                        float strongLight=1.0+(touchBass*0.48+touchMids*0.34+touchTreble*0.28)*highDrive;
                        float gentleLight=1.0+(touchBass*0.16+touchMids*0.12+touchTreble*0.10)*highDrive;
                        float shrink=1.0-0.28*smoothstep(0.62,2.08,age);
                        vec2 q=rot2(delta,age*(0.13+touchVariant*0.18))/shrink;
                        float r=max(length(q),0.0001);
                        float a=atan(q.y,q.x);
                        float field=0.0;
                        float accent=0.0;
                        float response=1.0;
                        float shortFade=fade*(1.0-smoothstep(1.34,2.12,age));
                        float reveal=smoothstep(0.012,0.19,age);
                        vec3 eventColor=touchScenePrimary(touchVariant*3.7+age*0.09+a*0.07,sceneType);
                        vec3 eventAccent=touchSceneAccent(touchVariant*2.6-age*0.06+a*0.10,sceneType);

                        if(touchRealm==21){ // Apollonian Crown — nested tangent-circle packing.
                            float packScale=1.0+gentleMotion*0.24;
                            float outer=exp(-abs(r-0.1545*packScale)*96.0)*0.62;
                            float packing=0.0;
                            for(int ci=0;ci<6;ci++){
                                float fi=float(ci);
                                float ca=fi*1.04719755+touchVariant*0.24;
                                float cr=0.0515*packScale;
                                vec2 cc=vec2(cos(ca),sin(ca))*(0.103*packScale);
                                float d=length(q-cc);
                                packing+=exp(-abs(d-cr)*112.0)*0.48;
                                packing+=exp(-abs(d-cr*0.48)*96.0)*0.14;
                            }
                            float heart=exp(-abs(r-0.0515*packScale)*105.0)*0.40;
                            field=outer+packing+heart;
                            accent=exp(-abs(r-0.205)*120.0)*0.22;
                            response=gentleLight;
                        }else if(touchRealm==22){ // Penrose Starfold — fivefold kite/dart star geometry.
                            float sector=1.25663706;
                            float folded=abs(mod(a+sector*0.5,sector)-sector*0.5);
                            float starRadius=0.115+0.078*cos(folded*5.0)+gentleMotion*0.10;
                            field=exp(-abs(r-starRadius)*92.0)*0.72;
                            field+=exp(-abs(sin(5.0*a+touchVariant*0.7))*54.0)*exp(-abs(r-0.12)*16.0)*0.24;
                            field+=exp(-abs(r-(0.055+0.025*cos(10.0*a)))*78.0)*0.25;
                            accent=exp(-abs(folded)*70.0)*exp(-abs(r-0.22)*24.0)*0.35;
                            response=gentleLight;
                        }else if(touchRealm==23){ // Fibonacci Seed Vortex — golden-angle phyllotaxis.
                            for(int si=0;si<18;si++){
                                float fi=float(si);
                                float theta=fi*2.39996323+age*(0.35+strongMotion*1.8)+touchVariant*6.28318;
                                float rr=sqrt((fi+0.5)/18.0)*(0.145+strongMotion*0.22);
                                vec2 seedPoint=vec2(cos(theta),sin(theta))*rr;
                                float sd=length(q-seedPoint);
                                field+=exp(-sd*sd*(1750.0+fi*24.0))*(0.55+0.025*fi);
                            }
                            field+=exp(-abs(r-(0.018+age*0.025))*70.0)*0.20;
                            accent=exp(-abs(r-0.17)*55.0)*0.18;
                            response=strongLight;
                        }else if(touchRealm==24){ // Harmonic Silk Loom — interwoven Lissajous strands.
                            float silk=0.0;
                            for(int li=0;li<12;li++){
                                float u=float(li)/12.0*6.2831853;
                                float x=0.135*sin(3.0*u+touchVariant*6.28318+age*0.8+strongMotion*2.0);
                                float y=0.105*sin(4.0*u+1.1+age*0.55+strongMotion*1.5);
                                vec2 p0=vec2(x,y);
                                float v=u+0.52359878;
                                vec2 p1=vec2(0.135*sin(3.0*v+touchVariant*6.28318+age*0.8+strongMotion*2.0),
                                    0.105*sin(4.0*v+1.1+age*0.55+strongMotion*1.5));
                                silk+=exp(-segmentDistance(q,p0,p1)*118.0);
                            }
                            field=clamp(silk*0.48,0.0,1.2);
                            accent=exp(-abs(q.x-q.y*0.72)*65.0)*0.16;
                            response=strongLight;
                        }else if(touchRealm==25){ // Möbius Light Ribbon — half-twist ribbon projection.
                            float twist=0.5*a+age*0.55+touchVariant*6.28318;
                            float ribbonRadius=0.112+0.034*cos(twist*2.0)*(1.0+gentleMotion*1.6);
                            float edgeA=exp(-abs(r-ribbonRadius-0.014*cos(twist))*105.0);
                            float edgeB=exp(-abs(r-ribbonRadius+0.014*cos(twist))*105.0);
                            float weave=0.5+0.5*cos(a*2.0+twist);
                            field=(edgeA*(0.55+0.45*weave)+edgeB*(1.0-0.38*weave))*0.66;
                            accent=exp(-abs(r-ribbonRadius)*30.0)*0.18;
                            response=gentleLight;
                        }else if(touchRealm==26){ // Inversion Halo — circle-inversion radial bands; audio independent.
                            float inverted=0.105/(r+0.018);
                            float bands=abs(sin(inverted*7.0+touchVariant*2.0+age*0.22));
                            field=exp(-bands*42.0)*exp(-r*1.2)*0.78;
                            field+=exp(-abs(r-0.165)*78.0)*0.30;
                            accent=exp(-abs(r-0.055)*90.0)*0.22;
                            response=1.0;
                        }else if(touchRealm==27){ // Sierpiński Crystal Bloom — five bounded triangle-fold iterations.
                            vec2 z=q*2.65+vec2(0.34,0.20);
                            for(int it=0;it<5;it++){
                                z=abs(z);
                                if(z.x<z.y) z=z.yx;
                                z=z*2.0-vec2(0.92,0.72);
                            }
                            float triEdge=abs(z.x+z.y-0.42);
                            field=exp(-triEdge*34.0)*exp(-length(z)*0.48)*0.78;
                            field+=exp(-abs(r-0.16)*72.0)*0.22;
                            accent=exp(-dot(q,q)*180.0)*0.24;
                            response=1.0;
                        }else if(touchRealm==28){ // Hilbert Light Passage — order-two Hilbert polyline reveal.
                            vec2 hp[16]=vec2[16](
                                vec2(-0.12,-0.12),vec2(-0.12,-0.04),vec2(-0.04,-0.04),vec2(-0.04,-0.12),
                                vec2(0.04,-0.12),vec2(0.12,-0.12),vec2(0.12,-0.04),vec2(0.04,-0.04),
                                vec2(0.04,0.04),vec2(0.12,0.04),vec2(0.12,0.12),vec2(0.04,0.12),
                                vec2(-0.04,0.12),vec2(-0.04,0.04),vec2(-0.12,0.04),vec2(-0.12,0.12));
                            float path=2.0;
                            float progress=clamp(age/1.55,0.0,1.0)*15.0;
                            for(int hi=0;hi<15;hi++){
                                if(float(hi)<=progress){
                                    path=min(path,segmentDistance(q,hp[hi],hp[hi+1]));
                                }
                            }
                            field=exp(-path*155.0)*0.88;
                            accent=exp(-dot(q-hp[15],q-hp[15])*1250.0)*0.55;
                            response=1.0;
                        }else if(touchRealm==29){ // Gosper Dragonflow — hexagonal recursive-flow ribbon.
                            float hexSector=1.04719755;
                            float hf=abs(mod(a+hexSector*0.5,hexSector)-hexSector*0.5);
                            float flowLine=abs(sin(hf*18.0-r*24.0+age*1.8+strongMotion*5.0+touchVariant));
                            field=exp(-flowLine*32.0)*exp(-abs(r-0.105)*8.0)*0.82;
                            field+=exp(-abs(sin(6.0*a-r*18.0+age*1.2))*42.0)*exp(-abs(r-0.16)*12.0)*0.26;
                            accent=exp(-abs(r-0.19)*65.0)*0.18;
                            response=strongLight;
                        }else if(touchRealm==30){ // Turing Labyrinth Bloom — analytic reaction-diffusion motifs.
                            float scale=19.0+strongMotion*18.0;
                            float u=q.x*scale+2.2*sin(q.y*7.0+age*1.8+touchVariant*6.28318);
                            float v=q.y*scale+2.0*sin(q.x*6.0-age*1.45);
                            float spots=sin(u)*sin(v)+0.42*cos(u*0.72+v*0.84);
                            field=exp(-abs(spots-0.16)*13.0)*0.82;
                            field+=exp(-abs(spots+0.42)*18.0)*0.30;
                            accent=exp(-abs(spots)*34.0)*0.22;
                            response=strongLight;
                        }else if(touchRealm==31){ // Radiolaria Mandala — Gielis superformula radial organism.
                            float m=7.0+2.0*floor(touchVariant*2.0);
                            float n1=0.62+strongMotion*0.65;
                            float n2=1.15,n3=1.15;
                            float t1=pow(abs(cos(m*a*0.25)),n2);
                            float t2=pow(abs(sin(m*a*0.25)),n3);
                            float sr=pow(max(t1+t2,0.001),-1.0/n1);
                            float target=0.105+0.050*sr*(1.0+strongMotion*1.4);
                            field=exp(-abs(r-target)*92.0)*0.84;
                            field+=exp(-abs(r-target*0.55)*68.0)*0.24;
                            accent=exp(-abs(sin(m*a*0.5))*42.0)*exp(-abs(r-target*1.12)*28.0)*0.24;
                            response=strongLight;
"""
        private const val FRAGMENT_PART_B2_3 = """                        }else if(touchRealm==32){ // Fermat Spiral Convergence — three golden-spiral traces.
                            float spiral=0.0;
                            for(int si=0;si<3;si++){
                                float offset=float(si)*2.0943951+touchVariant*6.28318;
                                float phaseSpiral=a-offset-12.0*sqrt(r+0.002)+age*0.42;
                                spiral=max(spiral,exp(-abs(sin(phaseSpiral))*45.0)*exp(-abs(r-0.105)*5.0));
                            }
                            field=spiral*0.86;
                            field+=exp(-abs(r-0.035)*80.0)*0.22;
                            accent=exp(-abs(r-0.18)*55.0)*0.18;
                            response=gentleLight;
                        }else if(touchRealm==33){ // Hyperbolic Glass Cathedral — Poincaré-disk geodesic arches.
                            float disk=exp(-abs(r-0.19)*72.0)*0.20;
                            float arches=0.0;
                            for(int gi=0;gi<4;gi++){
                                float gx=float(gi);
                                float cx=(gx-1.5)*0.075;
                                float radius=0.13+0.018*abs(gx-1.5);
                                float gd=abs(length(q-vec2(cx,0.0))-radius);
                                arches+=exp(-gd*92.0)*step(0.0,q.y+0.015)*0.55;
                            }
                            float ribs=exp(-abs(sin(a*8.0+0.35))*48.0)*exp(-abs(r-0.13)*12.0)*0.22;
                            field=disk+arches+ribs;
                            accent=exp(-abs(r-0.06)*90.0)*0.20;
                            response=1.0;
                        }else if(touchRealm==34){ // Delaunay Crystal Web — compact triangulated point network.
                            float web=0.0;
                            for(int ni=0;ni<7;ni++){
                                float na=float(ni)*0.8975979+touchVariant*0.2;
                                vec2 np=vec2(cos(na),sin(na))*(0.105+0.012*sin(age*1.4+float(ni)));
                                web+=exp(-length(q-np)*105.0)*0.32;
                                web+=exp(-segmentDistance(q,vec2(0.0),np)*118.0)*0.28;
                                float nextA=na+0.8975979;
                                vec2 nn=vec2(cos(nextA),sin(nextA))*0.105;
                                web+=exp(-segmentDistance(q,np,nn)*108.0)*0.20;
                            }
                            field=clamp(web,0.0,1.2);
                            accent=exp(-abs(r-0.17)*70.0)*0.20;
                            response=gentleLight;
                        }else{ // Caustic Wave Engraving — interference envelopes, audio independent.
                            float w1=sin(q.x*34.0+q.y*13.0+age*0.8+touchVariant*6.28318);
                            float w2=sin(q.y*31.0-q.x*11.0-age*0.65);
                            float w3=sin((q.x+q.y)*27.0+age*0.52);
                            float envelope=abs(w1+w2+w3);
                            field=exp(-envelope*13.0)*0.78;
                            field+=exp(-abs(w1-w2)*24.0)*0.22;
                            accent=exp(-abs(w2-w3)*38.0)*0.18;
                            response=1.0;
                        }
                        touchAdornment+=(eventColor*field+eventAccent*accent)*shortFade*reveal*response*0.74;
                    }
                    // Thirty-six outcomes: Tesla, ten established designs, ten compact designs, and fifteen new mathematical-art events.
                }

                // Touch adornments are independent of the active scene engine and
                // respect the camera's clean transition gap.
                col+=(touchTint+touchAdornment)*sceneVisibility;

                col=max(col,vec3(0.0));
                col=col/(vec3(1.0)+col);
                col=pow(col,vec3(0.94));
                fragColor=vec4(clamp(col,vec3(0.0),vec3(1.0)),1.0);
            }"""
        // Assemble at runtime: never let Kotlin constant-fold the complete GLSL source
        // into one JVM CONSTANT_Utf8 entry (the class-file limit is 65,535 bytes).
        private val FRAGMENT: String = buildString(FRAGMENT_PART_A.length + FRAGMENT_PART_B0.length + FRAGMENT_PART_B1.length + FRAGMENT_PART_B1A_1.length + FRAGMENT_PART_B1A_2.length + FRAGMENT_PART_B1A_3.length + FRAGMENT_PART_B1B.length + FRAGMENT_PART_B2_1.length + FRAGMENT_PART_B2_2.length + FRAGMENT_PART_B2_3.length) {
            append(FRAGMENT_PART_A)
            append(FRAGMENT_PART_B0)
            append(FRAGMENT_PART_B1)
            append(FRAGMENT_PART_B1A_1)
            append(FRAGMENT_PART_B1A_2)
            append(FRAGMENT_PART_B1A_3)
            append(FRAGMENT_PART_B1B)
            append(FRAGMENT_PART_B2_1)
            append(FRAGMENT_PART_B2_2)
            append(FRAGMENT_PART_B2_3)
        }
    }
}
