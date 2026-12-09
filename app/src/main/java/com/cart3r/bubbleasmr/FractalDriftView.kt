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
import android.view.ViewGroup
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import android.Manifest
import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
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

private data class LuminousSessionSeed(
    val seed: Float,
    val openingSpecies: Int,
    val openingFamily: Int
)

private fun nextLuminousSessionSeed(context: Context): LuminousSessionSeed {
    val prefs = context.getSharedPreferences("luminous_realms_session", Context.MODE_PRIVATE)
    val previousSpecies = prefs.getInt("last_opening_species", -1)
    val previousFamily = prefs.getInt("last_opening_family", -1)
    var species = Random.nextInt(0, 4)
    var family = Random.nextInt(0, 7)
    if (species == previousSpecies) species = (species + Random.nextInt(1, 4)) % 4
    if (family == previousFamily) family = (family + Random.nextInt(1, 7)) % 7
    // Commit synchronously: this is a tiny preference record and guarantees
    // the next renderer session can reject the previous opening combination.
    val saved = prefs.edit()
        .putInt("last_opening_species", species)
        .putInt("last_opening_family", family)
        .commit()
    if (!saved) Log.w("FractalDrift", "Could not persist the previous opening selection")
    return LuminousSessionSeed(Random.nextFloat(), species, family)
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
        text = "LUMINOUS REALMS\n\nThis device could not start the 3D fractal renderer.\nYour other Drift modes are unaffected."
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
                showFallback("The 3D graphics surface could not be created.", t)
            }
        }
    }

    fun setAudioReactive(value: Boolean) { renderer?.audioReactive = value }
    fun setMood(value: Int) { renderer?.mood = value.coerceIn(0, 3) }

    /** Call from the host Activity/Compose lifecycle when the screen becomes visible. */
    fun onHostResume() {
        if (disposed || hostResumed) return
        hostResumed = true
        requestPlaybackAnalysisPermission()
        FractalOutputMixAnalyzer.configure(context)
        FractalAudioBus.setEnabled(glView != null)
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

    /** Call from the host Activity/Compose lifecycle when the screen is no longer visible. */
    fun onHostPause() {
        if (!hostResumed) return
        hostResumed = false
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
                    EGL14.EGL_ALPHA_SIZE, 8,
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
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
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
    @Volatile var mood = 0
    private var program = 0
    private var startNs = 0L
    private var width = 1
    private var height = 1
    private val seeds = ArrayList<Seed>(12)
    private val pendingSeeds = ConcurrentLinkedQueue<SeedRequest>()
    private val pendingSeedCount = AtomicInteger(0)
    @Volatile private var targetYaw = 0f
    @Volatile private var targetPitch = 0f

    private var cameraYaw = 0f
    private var cameraPitch = 0f
    // A new seed is generated for each renderer/session so the opening realm,
    // fractal family order, parameters and palette are not fixed between launches.
    private val worldSeed = sessionSeed.seed
    private var lastAudioSampleNs = 0L
    private var smoothBass = 0f
    private var smoothMids = 0f
    private var smoothHighs = 0f
    private var lastAudioLogNs = 0L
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
            startNs = System.nanoTime()
            Log.i("FractalDrift", "REALM_SESSION seed=${sessionSeed.seed} openingSpecies=${sessionSeed.openingSpecies} openingFamily=${sessionSeed.openingFamily}")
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
        val audio = if (audioReactive) FractalAudioBus.snapshot()
            else FractalAudioBus.Snapshot(0f, 0f, 0f, 0f)
        val audioDt = if (lastAudioSampleNs == 0L) 0.016f
            else ((nowNs - lastAudioSampleNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastAudioSampleNs = nowNs
        // Smooth attack/release envelopes: musical changes reshape the world
        // gradually instead of producing beat-synchronous bouncing.
        smoothBass = smoothAudioBand(smoothBass, audio.bass, audioDt)
        smoothMids = smoothAudioBand(smoothMids, audio.mids, audioDt)
        smoothHighs = smoothAudioBand(smoothHighs, audio.highs, audioDt)
        if (nowNs - lastAudioLogNs >= 5_000_000_000L) {
            lastAudioLogNs = nowNs
            Log.i(
                "FractalDrift",
                "AUDIO_BANDS enabled=$audioReactive raw=${audio.bass},${audio.mids},${audio.highs} " +
                    "smoothed=$smoothBass,$smoothMids,$smoothHighs"
            )
        }

        cameraYaw += (targetYaw - cameraYaw) * 0.035f
        cameraPitch += (targetPitch - cameraPitch) * 0.035f
        // Process a bounded number of touch requests per frame.
        // This prevents a burst of movement events from monopolizing
        // the GL thread and creating sudden rendering stalls.
        var drainedThisFrame = 0

        while (drainedThisFrame < 3) {
            val request = pendingSeeds.poll() ?: break
            pendingSeedCount.decrementAndGet()

            synchronized(seeds) {
                if (seeds.size >= 6) {
                    seeds.removeAt(0)
                }

                seeds.add(
                    Seed(
                        request.x,
                        request.y,
                        t,
                        request.kind
                    )
                )
            }

            drainedThisFrame++
        }
        synchronized(seeds) { seeds.removeAll { t - it.born > 30f } }
        GLES30.glUseProgram(program)
        quad.position(0)
        val pos=GLES30.glGetAttribLocation(program,"aPosition")
        check(pos >= 0) { "Required fractal vertex attribute aPosition is missing" }
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos,2,GLES30.GL_FLOAT,false,0,quad)
        uniform1f("uTime",t); uniform2f("uResolution",width.toFloat(),height.toFloat())
        uniform3f("uAudio", smoothBass, smoothMids, smoothHighs)
        uniform1f("uWorldSeed", worldSeed)
        uniform1f("uOpeningSpecies", sessionSeed.openingSpecies.toFloat())
        uniform1f("uOpeningFamily", sessionSeed.openingFamily.toFloat())
        uniform1f("uMood",mood.toFloat())
        uniform4f(
            "uCamera",
            cameraYaw,
            cameraPitch,
            0f,
            0f
        )
        val packed=FloatArray(32)
        for (i in 0 until 8) packed[i*4+2] = -1f
        synchronized(seeds) {
            seeds.take(8).forEachIndexed { i,s -> packed[i*4]=s.x; packed[i*4+1]=s.y; packed[i*4+2]=t-s.born; packed[i*4+3]=s.kind }
        }
        val creation = synchronized(seeds) {
            seeds.lastOrNull { it.kind == 2f }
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

        GLES30.glUniform4fv(GLES30.glGetUniformLocation(program,"uSeeds[0]"),8,packed,0)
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
    // Keep no more than 18 requests waiting for the GL thread.
    // Dropping excess requests is preferable to allowing an
    // unbounded queue during fast finger movement.
    while (true) {
        val current = pendingSeedCount.get()

        if (current >= 18) {
            return
        }

        if (pendingSeedCount.compareAndSet(current, current + 1)) {
            break
        }
    }

    val request = SeedRequest(
        x.coerceIn(0f, 1f),
        y.coerceIn(0f, 1f),
        kind
    )

    if (!pendingSeeds.offer(request)) {
        pendingSeedCount.decrementAndGet()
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
                // Controlled randomness: every touch has a chance to
                // introduce a different kind of world event.
                val choice = Random.nextFloat()

                val eventKind = when {
                    choice < 0.32f -> 2f  // Create a new 3D fractal
                    choice < 0.60f -> 1f  // Release a particle bloom
                    choice < 0.82f -> 0f  // Gentle portal disturbance
                    else -> 3f            // Soft atmospheric bloom
                }

                enqueueSeed(x, y, eventKind)

                // Directional surprises remain, but happen less often
                // and use smaller, gentler camera adjustments.
                val steeringChoice = Random.nextFloat()

                if (steeringChoice < 0.16f) {
                    targetYaw = (
                        targetYaw +
                        if (Random.nextBoolean()) 0.24f else -0.24f
                    ).coerceIn(-0.85f, 0.85f)
                } else if (steeringChoice < 0.23f) {
                    targetPitch = (
                        targetPitch +
                        if (Random.nextBoolean()) 0.15f else -0.15f
                    ).coerceIn(-0.52f, 0.52f)
                }
            }

            1 -> {
                // Smooth accumulated directional steering.
                targetYaw = (targetYaw + dx * 1.45f)
                    .coerceIn(-0.85f, 0.85f)

                targetPitch = (targetPitch - dy * 1.20f)
                    .coerceIn(-0.52f, 0.52f)
            }

            2 -> {
                // Preserve the current heading after release.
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
        private const val FRAGMENT = """
            #version 300 es
            precision highp float;
            precision highp int;
            in vec2 vUv; out vec4 fragColor;
            uniform float uTime;
            uniform vec2 uResolution;
            uniform vec3 uAudio;
            uniform float uWorldSeed;
            uniform float uOpeningSpecies;
            uniform float uOpeningFamily;
            uniform float uMood;
            uniform vec4 uSeeds[8];
            uniform vec4 uCamera;
            uniform vec4 uCreation;
            const float PI=3.14159265359;
            vec2 rot(vec2 p,float a){float c=cos(a),s=sin(a);return mat2(c,-s,s,c)*p;}
            
            float worldHash(float x) {
                return fract(sin(x * 127.1 + uWorldSeed * 311.7) * 43758.5453);
            }

            int luminousSpeciesForCycle(int cycle){
                int opening = int(uOpeningSpecies + 0.5);
                if (cycle == 0) return opening;
                // A launch-randomized forward or reverse permutation guarantees
                // adjacent destinations never reuse the same 3D base species.
                int step = worldHash(71.9) < 0.5 ? 1 : 3;
                return (opening + cycle * step) % 4;
            }

            // Seven bounded complex-plane families. Their orbit fields provide
            // detail and drive distinct spatial coordinate warps in the 3D realm.
            vec2 cmul(vec2 a, vec2 b) {
                return vec2(a.x*b.x-a.y*b.y, a.x*b.y+a.y*b.x);
            }

            float fractalFamilyField(vec2 point, int family, float phase) {
                vec2 c = point * 0.78;
                vec2 z = (family == 5) ? vec2(0.0) : c;
                vec2 previous = vec2(0.0);
                vec2 zBeforePrevious = vec2(0.0);
                vec2 juliaC = vec2(-0.19 + 0.11*cos(phase), 0.66 + 0.10*sin(phase*0.73));
                float trap = 4.0;
                float escaped = 0.0;
                for (int i=0; i<12; i++) {
                    previous = z;
                    if (family == 0) {
                        // Burning Ship: fold both components before squaring.
                        z = abs(z);
                        z = cmul(z,z) + c;
                    } else if (family == 1) {
                        // Tricorn: conjugate before squaring.
                        z = vec2(z.x*z.x-z.y*z.y, -2.0*z.x*z.y) + c;
                    } else if (family == 2) {
                        // Cubic Multibrot.
                        vec2 z2 = cmul(z,z);
                        z = cmul(z2,z) + c;
                    } else if (family == 3) {
                        // Phoenix recurrence with a bounded previous-orbit term.
                        z = cmul(z,z) + c + cmul(vec2(-0.19,0.08), zBeforePrevious);
                    } else if (family == 4) {
                        // Nova-style relaxed Newton iteration for z^3-1.
                        vec2 z2 = cmul(z,z);
                        vec2 z3 = cmul(z2,z) - vec2(1.0,0.0);
                        float denom = max(dot(z2,z2), 0.025);
                        vec2 quotient = vec2(
                            (z3.x*z2.x + z3.y*z2.y)/denom,
                            (z3.y*z2.x - z3.x*z2.y)/denom
                        ) / 3.0;
                        z = z - quotient * 0.78 + c * 0.035;
                    } else if (family == 5) {
                        // Classic Mandelbrot.
                        z = cmul(z,z) + c;
                    } else {
                        // Julia set with a launch-specific parameter.
                        z = cmul(z,z) + juliaC;
                    }
                    zBeforePrevious = previous;
                    float r2 = dot(z,z);
                    trap = min(trap, abs(r2 - (0.58 + 0.08*sin(phase))));
                    if (r2 > 36.0) { escaped = float(i+1)/12.0; break; }
                }
                float filaments = exp(-trap * 7.5);
                return clamp(filaments * 0.78 + escaped * 0.42, 0.0, 1.0);
            }

            // Each 2D family now deforms the actual 3D realm coordinates before
            // the 3D distance estimator is evaluated. This changes silhouettes
            // and folds, not merely a decorative color overlay.
            vec3 applyFractalFamilyWarp(vec3 q, int family, float phase) {
                vec2 base = q.xy * 0.42;
                vec2 z = base;
                vec2 c = base * 0.22 + vec2(
                    -0.16 + 0.08 * cos(phase),
                     0.12 + 0.07 * sin(phase * 0.73)
                );

                if (family == 0) {
                    // Burning Ship: repeated absolute-value folds.
                    z = base;
                    for (int i = 0; i < 3; i++) {
                        z = abs(z);
                        z = rot(z, 0.38 + phase * 0.035 + float(i) * 0.17);
                        z = clamp(z * 1.18 - vec2(0.16, 0.12), vec2(-1.8), vec2(1.8));
                    }
                    q.xy += (z - base) * 0.92;
                    q.z += abs(base.x * base.y) * 0.16;
                } else if (family == 1) {
                    // Tricorn: conjugate-square reflection gives a mirrored fold.
                    z = vec2(base.x, -base.y);
                    for (int i = 0; i < 3; i++) {
                        z = vec2(z.x*z.x-z.y*z.y, -2.0*z.x*z.y) + c * 0.42;
                        z = clamp(z, vec2(-1.7), vec2(1.7));
                    }
                    q.xy += (z - base) * 0.78;
                    q.z += (base.x * base.x - base.y * base.y) * 0.10;
                } else if (family == 2) {
                    // Cubic Multibrot: threefold angular branching.
                    float radius = max(length(base), 0.0001);
                    float angle = atan(base.y, base.x);
                    vec2 cubic = vec2(cos(angle * 3.0), sin(angle * 3.0)) * pow(radius, 1.12);
                    q.xy += (cubic - base) * 0.88;
                    q.z += sin(angle * 3.0 + phase) * radius * 0.12;
                } else if (family == 3) {
                    // Phoenix: bounded two-step recurrence with memory.
                    z = base * 0.48;
                    vec2 previous = vec2(0.0);
                    for (int i = 0; i < 3; i++) {
                        vec2 nextZ = cmul(z, z) + c * 0.55 + cmul(vec2(-0.16, 0.07), previous);
                        previous = z;
                        z = clamp(nextZ, vec2(-1.65), vec2(1.65));
                    }
                    q.xy += (z - base * 0.48) * 0.92;
                    q.z += (z.x - z.y) * 0.10;
                } else if (family == 4) {
                    // Nova-style relaxed Newton transform for z^3 - 1.
                    z = base * 0.52 + vec2(0.12, 0.04);
                    for (int i = 0; i < 3; i++) {
                        vec2 z2 = cmul(z, z);
                        vec2 z3m1 = cmul(z2, z) - vec2(1.0, 0.0);
                        float denom = max(dot(z2, z2), 0.09);
                        vec2 quotient = vec2(
                            (z3m1.x*z2.x + z3m1.y*z2.y) / denom,
                            (z3m1.y*z2.x - z3m1.x*z2.y) / denom
                        ) / 3.0;
                        z = clamp(z - quotient * 0.16 + base * 0.018, vec2(-1.7), vec2(1.7));
                    }
                    q.xy += (z - base * 0.52) * 0.78;
                    q.z += length(z) * 0.09;
                } else if (family == 5) {
                    // Mandelbrot: parameter-plane orbit drives broad ridges.
                    z = vec2(0.0);
                    for (int i = 0; i < 4; i++) {
                        z = clamp(cmul(z, z) + c, vec2(-1.8), vec2(1.8));
                    }
                    q.xy += z * 0.48;
                    q.z += (z.x * z.y) * 0.14;
                } else {
                    // Julia: launch-specific constant and orbit-driven lobes.
                    z = base * 0.48;
                    vec2 juliaC = vec2(-0.18 + 0.10*cos(phase), 0.64 + 0.08*sin(phase*0.7));
                    for (int i = 0; i < 4; i++) {
                        z = clamp(cmul(z, z) + juliaC * 0.48, vec2(-1.8), vec2(1.8));
                    }
                    q.xy += (z - base * 0.48) * 0.88;
                    q.z += (z.x + z.y) * 0.10;
                }

                return q;
            }

            float miniBulbDE(vec3 p, float power, int kind, float phase, out float trap);

            float fractalMorphDE(vec3 p){
                float cycleFloat=floor(uTime/40.0);
                int cycle=int(cycleFloat);
                float localTime=mod(uTime,40.0);

                int fromKind=(cycle==0)?0:luminousSpeciesForCycle(cycle);
                int toKind=luminousSpeciesForCycle(cycle+1);

                if(toKind==fromKind){
                    toKind=(toKind+1)%4;
                }

                // Preserve the existing eight-second cross-morph.
                float morph=smoothstep(32.0,40.0,localTime);

                float power=7.2+0.55*sin(uTime*0.021);
                float phase=fract(float(cycle+1)*0.61803398875);

                // Outside the actual crossfade, only calculate the visible species.
                // This avoids running two complete distance estimators on every
                // raymarch sample for the first 32 seconds of each cycle.
                if(morph<=0.0001){
                    float trap=10.0;
                    return miniBulbDE(p,power,fromKind,phase,trap);
                }

                if(morph>=0.9999){
                    float trap=10.0;
                    return miniBulbDE(p,power,toKind,phase+0.37,trap);
                }

                // Both estimators are required only during the actual crossfade.
                float trapA=10.0;
                float trapB=10.0;

                float da=miniBulbDE(p,power,fromKind,phase,trapA);
                float db=miniBulbDE(p,power,toKind,phase+0.37,trapB);

                return mix(da,db,morph);
            }

            float bulbDE(vec3 p){
                return fractalMorphDE(p);
            }

            float miniBulbCore(vec3 p,float power,vec3 constant,out float trap){
                vec3 z=p; float dr=1.0; float r=0.0; trap=10.0;
                for(int j=0;j<7;j++){
                    r=length(z);
                    trap=min(trap,min(abs(z.x),min(abs(z.y),abs(z.z))));
                    if(r>3.0) break;
                    float theta=acos(clamp(z.z/max(r,0.00001),-1.0,1.0));
                    float phi=atan(z.y,z.x);
                    dr=pow(max(r,0.00001),power-1.0)*power*dr+1.0;
                    float zr=pow(max(r,0.00001),power);
                    theta*=power; phi*=power;
                    z=zr*vec3(sin(theta)*cos(phi),sin(phi)*sin(theta),cos(theta))+constant;
                }
                return 0.5*log(max(r,0.00001))*r/max(dr,0.00001);
            }
            float miniBoxDE(vec3 p,out float trap){
                vec3 z=p; float dr=1.0; trap=10.0;
                for(int j=0;j<9;j++){
                    z=clamp(z,-1.0,1.0)*2.0-z;
                    float r2=dot(z,z);
                    if(r2<0.25){ z*=4.0; dr*=4.0; }
                    else if(r2<1.0){ z/=r2; dr/=r2; }
                    z=2.0*z+p; dr=abs(dr)*2.0+1.0;
                    trap=min(trap,min(abs(z.x),min(abs(z.y),abs(z.z))));
                }
                return length(z)/max(abs(dr),0.0001);
            }
            float miniBulbDE(vec3 p,float power,int kind,float phase,out float trap){

                // Mandelbox does not need any Mandelbulb calculations.
                // Return directly instead of calculating and discarding a bulb.
                if(kind==1){
                    return miniBoxDE(p,trap);
                }

                vec3 juliaC=vec3(
                    0.20*cos(phase*6.28318),
                    0.20*sin(phase*6.28318),
                    0.12*cos(phase*3.14159)
                );

                float bulbTrap=10.0;
                float bulb=miniBulbCore(
                    p,
                    power,
                    kind==2?juliaC:p,
                    bulbTrap
                );

                if(kind==3){
                    float boxTrap=10.0;
                    float box=miniBoxDE(p,boxTrap);

                    trap=min(bulbTrap,boxTrap);
                    return min(bulb,box*0.92);
                }

                trap=bulbTrap;
                return bulb;
            }
            vec3 miniNormal(vec3 p,float power,int kind,float phase){
    float e=0.0022;

    vec3 k1=vec3(1.0,-1.0,-1.0);
    vec3 k2=vec3(-1.0,-1.0,1.0);
    vec3 k3=vec3(-1.0,1.0,-1.0);
    vec3 k4=vec3(1.0,1.0,1.0);

    float t1,t2,t3,t4;

    float d1=miniBulbDE(p+k1*e,power,kind,phase,t1);
    float d2=miniBulbDE(p+k2*e,power,kind,phase,t2);
    float d3=miniBulbDE(p+k3*e,power,kind,phase,t3);
    float d4=miniBulbDE(p+k4*e,power,kind,phase,t4);
return normalize(k1*d1+k2*d2+k3*d3+k4*d4);
}
            vec3 miniSpeciesPalette(float x,int kind,float hue){
                vec3 a; vec3 b; vec3 c;
                if(kind==0){ a=vec3(0.025,0.10,0.20); b=vec3(0.12,0.76,0.78); c=vec3(0.48,0.28,0.92); }
                else if(kind==1){ a=vec3(0.16,0.035,0.10); b=vec3(0.98,0.48,0.20); c=vec3(0.95,0.20,0.58); }
                else if(kind==2){ a=vec3(0.025,0.13,0.18); b=vec3(0.24,0.82,0.96); c=vec3(0.96,0.48,0.72); }
                else { a=vec3(0.07,0.13,0.035); b=vec3(0.58,0.90,0.30); c=vec3(0.48,0.35,0.95); }
                return a+b*(0.5+0.5*cos(6.28318*(x+vec3(0.0,0.18,0.34)+hue*0.22)))+c*0.20;
            }
            vec3 normalAt(vec3 p){
    float e=0.0015;

    vec3 k1=vec3(1.0,-1.0,-1.0);
    vec3 k2=vec3(-1.0,-1.0,1.0);
    vec3 k3=vec3(-1.0,1.0,-1.0);
    vec3 k4=vec3(1.0,1.0,1.0);

    float d1=bulbDE(p+k1*e);
    float d2=bulbDE(p+k2*e);
    float d3=bulbDE(p+k3*e);
    float d4=bulbDE(p+k4*e);

    return normalize(
        k1*d1+k2*d2+k3*d3+k4*d4
    );
}
            vec3 palette(float x){
                vec3 a=uMood<0.5?vec3(0.025,0.10,0.19):(uMood<1.5?vec3(0.18,0.10,0.20):(uMood<2.5?vec3(0.24,0.20,0.28):vec3(0.025,0.17,0.12)));
                vec3 b=uMood<0.5?vec3(0.08,0.72,0.76):(uMood<1.5?vec3(0.88,0.63,0.34):(uMood<2.5?vec3(0.55,0.76,0.88):vec3(0.28,0.76,0.48)));
                vec3 c=uMood<0.5?vec3(0.55,0.32,0.90):(uMood<1.5?vec3(0.74,0.53,0.78):(uMood<2.5?vec3(0.92,0.66,0.78):vec3(0.10,0.48,0.42)));
                return a+b*(0.5+0.5*cos(6.28318*(x+vec3(0.0,0.18,0.34))))+c*0.22;
            }
                        float realmPattern(vec2 p,float phase,float species){

    float glow=0.0;
    float sectors=5.0+2.0*mod(species,4.0);

    for(int i=0;i<7;i++){

        float r=length(p);
        float a=atan(p.y,p.x);

        float wedge=2.0*PI/sectors;

        a=abs(
            mod(a+0.5*wedge,wedge)-0.5*wedge
        );

        float ridge=abs(
            r-(0.28+0.10*cos(
                a*sectors*2.0+phase+float(i)*0.71
            ))
        );

        glow+=exp(
            -ridge*(24.0+float(i)*2.0)
        )*(0.45/(1.0+float(i)*0.28));

        vec2 folded=vec2(cos(a),sin(a))*r;

        p=abs(folded);

        p=rot(
            p,
            0.42+phase*0.08+float(i)*0.13
        );

        p=p*1.52-vec2(0.46,0.31);
    }

    return clamp(glow,0.0,2.0);
}
            float juliaOrbit(vec2 p, float phase, float species) {
    float angle = species * 1.5707963 + phase * 0.11;

    vec2 c = vec2(
        -0.18 + 0.09 * cos(angle),
         0.66 + 0.08 * sin(angle)
    );

    vec2 z = p * 0.82;

    float orbitTrap = 4.0;
    float maximumRadius = 0.0;

    // Fixed, bounded iteration budget for mobile GPU safety.
    for (int i = 0; i < 8; i++) {
        float x2 = z.x * z.x;
        float y2 = z.y * z.y;

        z = vec2(
            x2 - y2,
            2.0 * z.x * z.y
        ) + c;

        float radiusSquared = dot(z, z);

        orbitTrap = min(
            orbitTrap,
            abs(radiusSquared - 0.72)
        );

        maximumRadius = max(
            maximumRadius,
            radiusSquared
        );

        if (radiusSquared > 12.0) {
            break;
        }
    }

    float orbitGlow = exp(-orbitTrap * 8.0);

    float escapeGlow = smoothstep(
        1.2,
        12.0,
        maximumRadius
    );

    return clamp(
        orbitGlow * 0.80 + escapeGlow * 0.10,
        0.0,
        1.0
    );
}
            float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

vec3 realmSpectrum(float x, float species) {
    float hue = x + species * 0.137 + uMood * 0.075;

    vec3 color = 0.5 + 0.5 * cos(
        6.2831853 * (
            hue + vec3(0.0, 0.32, 0.67)
        )
    );

    return mix(
        color,
        color * color * 0.82 + color * 0.18,
        0.22
    );
}

// Mandelbrot parameter-plane orbit.
// Fourteen simple complex iterations maximum.
float mandelbrotField(
    vec2 c,
    out float axisTrap,
    out float circleTrap
) {
    vec2 z = vec2(0.0);

    axisTrap = 4.0;
    circleTrap = 4.0;

    float iteration = 0.0;

    for (int i = 0; i < 14; i++) {
        float x2 = z.x * z.x;
        float y2 = z.y * z.y;

        z = vec2(
            x2 - y2,
            2.0 * z.x * z.y
        ) + c;

        float r2 = dot(z, z);

        axisTrap = min(
            axisTrap,
            min(abs(z.x), abs(z.y))
        );

        circleTrap = min(
            circleTrap,
            abs(r2 - 0.72)
        );

        iteration = float(i);

        if (r2 > 64.0) {
            break;
        }
    }

    return iteration / 14.0;
}

// Julia parameter-plane orbit.
// Ten simple complex iterations maximum.
float livingJuliaField(
    vec2 p,
    float phase,
    float species,
    out float axisTrap,
    out float circleTrap
) {
    float angle = phase + species * 1.17;

    vec2 c = vec2(
        -0.17 + 0.105 * cos(angle),
         0.66 + 0.115 * sin(angle * 0.73)
    );

    vec2 z = p;

    axisTrap = 4.0;
    circleTrap = 4.0;

    float iteration = 0.0;

    for (int i = 0; i < 10; i++) {
        float x2 = z.x * z.x;
        float y2 = z.y * z.y;

        z = vec2(
            x2 - y2,
            2.0 * z.x * z.y
        ) + c;

        float r2 = dot(z, z);

        axisTrap = min(
            axisTrap,
            min(abs(z.x), abs(z.y))
        );

        circleTrap = min(
            circleTrap,
            abs(r2 - 0.62)
        );

        iteration = float(i);

        if (r2 > 64.0) {
            break;
        }
    }

    return iteration / 10.0;
}

// A procedural star/particle layer.
// One hash evaluation per grid cell, no particle loop.
float dustLayer(vec2 p, float time, float scale) {
    vec2 q = p * scale;

    vec2 cell = floor(q);
    vec2 local = fract(q) - 0.5;

    float seed = hash21(cell);

    vec2 drift = vec2(
        sin(time * 0.075 + seed * 6.28318),
        cos(time * 0.061 + seed * 6.28318)
    ) * 0.19;

    float distanceToParticle = length(local - drift);

    float glow = 1.0 - smoothstep(
        0.012,
        0.105,
        distanceToParticle
    );

    float visibility = smoothstep(
        0.77,
        0.96,
        seed
    );

    return glow * visibility;
}

// Four cheap touch-created satellite forms.
// These are deliberately not full Julia calculations.
float satelliteForm(
    vec2 p,
    float phase,
    float kind
) {
    float radius = length(p);
    float angle = atan(p.y, p.x);

    if (kind < 0.5) {
        // Folded organic Julia-like bloom.
        vec2 q = p;

        for (int i = 0; i < 4; i++) {
            q = abs(q);
            q = rot(
                q,
                0.42 + phase * 0.08 + float(i) * 0.19
            );
            q = q * 1.48 - vec2(0.43, 0.31);
        }

        return exp(-abs(length(q) - 0.38) * 13.0);
    }

    if (kind < 1.5) {
        // Interlocking luminous ring cluster.
        float ringA = abs(radius - 0.46);
        float ringB = abs(
            length(p - vec2(0.24, 0.0)) - 0.27
        );
        float ringC = abs(
            length(p + vec2(0.24, 0.0)) - 0.27
        );

        return
            exp(-ringA * 20.0) * 0.55
            + exp(-ringB * 22.0) * 0.30
            + exp(-ringC * 22.0) * 0.30;
    }

    if (kind < 2.5) {
        // Soft triangular IFS-like structure.
        float sector = abs(
            sin(angle * 3.0 + phase)
        );

        float edge = abs(
            radius - (0.30 + sector * 0.19)
        );

        return exp(-edge * 23.0);
    }

    // Organic breathing blob with a delicate outer halo.
    float warpedRadius = radius
        - 0.045 * sin(angle * 5.0 + phase)
        - 0.025 * cos(angle * 3.0 - phase);

    return exp(-abs(warpedRadius - 0.38) * 17.0);
}



                                    // Repeated 3D fractal structures create the illusion of an endless world.
            // The camera physically travels through successive instances.
            float journeyDE(
                vec3 p,
                int kind,
                int family,
                float phase,
                out float trap
            ) {
                const float spacing = 8.6;

                // Repeat the world at a slower, more spacious interval.
                float cell = floor(
                    (p.z + spacing * 0.5) / spacing
                );

                float localZ = p.z - cell * spacing;

                // Slowly meandering fractal structures.
                // This stays continuous rather than jumping at cell boundaries.
                vec2 center = vec2(
                    sin(p.z * 0.025) * 0.72,
                    cos(p.z * 0.019) * 0.48
                );

                vec3 q = vec3(
                    p.xy - center,
                    localZ
                );

                // Continuous musical deformation of the actual 3D field.
                // Bass bends broad structures; mids twist/fold them; highs
                // add a restrained fine-scale surface displacement.
                float bassShape = clamp(uAudio.x, 0.0, 1.0);
                float midShape = clamp(uAudio.y, 0.0, 1.0);
                float highDetail = clamp(uAudio.z, 0.0, 1.0);
                q.xy += vec2(
                    sin(q.z * 0.72 + phase * 2.0),
                    cos(q.z * 0.61 - phase * 1.7)
                ) * bassShape * 0.20;
                q.xy = rot(q.xy, midShape * 0.24 +
                    sin(q.z * 0.34 + phase) * midShape * 0.075);
                q.z += sin(length(q.xy) * 3.1 + phase * 2.0)
                    * bassShape * 0.085;
                q += normalize(q + vec3(0.0001)) *
                    sin(q.x * 8.0 + q.y * 6.0 + phase) * highDetail * 0.032;

                // Distinct fractal family transforms are part of the 3D field.
                q = applyFractalFamilyWarp(q, family, phase);

                float baseTrap = 10.0;

                float baseDistance = miniBulbDE(
                    q * 0.82,
                    6.8,
                    kind,
                    phase,
                    baseTrap
                ) / 0.82;

                float result = baseDistance;
                trap = baseTrap;

                // A touch-created fractal is a real 3D object positioned
                // in the world ahead of the camera.
                if (uCreation.w > 0.5 &&
                    uCreation.z >= 0.0 &&
                    uCreation.z < 30.0) {

                    float birthTime = uTime - uCreation.z;

                    // Reconstruct the camera's ambient position when
                    // the creation event occurred.
                    vec2 birthDrift = vec2(
                        sin(birthTime * 0.045) * 0.28,
                        cos(birthTime * 0.038) * 0.18
                    );

                    vec2 touchOffset = vec2(
                        (uCreation.x - 0.5) * 3.0,
                        (0.5 - uCreation.y) * 2.2
                    );

                    vec3 creationCenter = vec3(
                        birthDrift + touchOffset,
                        -2.9 + birthTime * 0.20 + 5.0
                    );

                    vec3 creationPoint = p - creationCenter;

                    // Avoid an extra fractal calculation when this point
                    // is nowhere near the created object.
                    if (dot(creationPoint, creationPoint) < 12.0) {
                        float creationTrap = 10.0;

                        int creationKind = int(
                            mod(floor(birthTime / 90.0), 4.0)
                        );

                        float creationDistance = miniBulbDE(
                            creationPoint * 0.78,
                            6.5,
                            creationKind,
                            phase + birthTime * 0.008,
                            creationTrap
                        ) / 0.78;

                        result = min(result, creationDistance);
                        trap = min(trap, creationTrap);
                    }
                }

                return result;
            }

            vec3 journeyNormal(
                vec3 p,
                int kind,
                int family,
                float phase
            ) {
                float e = 0.0028;
                vec3 k1 = vec3(1.0, -1.0, -1.0);
                vec3 k2 = vec3(-1.0, -1.0, 1.0);
                vec3 k3 = vec3(-1.0, 1.0, -1.0);
                vec3 k4 = vec3(1.0, 1.0, 1.0);

                float a, b, c, d;

                journeyDE(p + k1 * e, kind, family, phase, a);
                journeyDE(p + k2 * e, kind, family, phase, b);
                journeyDE(p + k3 * e, kind, family, phase, c);
                journeyDE(p + k4 * e, kind, family, phase, d);

                return normalize(k1 * a + k2 * b + k3 * c + k4 * d);
            }

            void main() {
    float t = uTime;

    vec2 uv = (vUv - 0.5) * vec2(
        uResolution.x / uResolution.y,
        1.0
    );

    float bassPulse = smoothstep(0.008, 0.22, uAudio.x);
    float midPulse = smoothstep(0.008, 0.20, uAudio.y);
    float highPulse = smoothstep(0.006, 0.18, uAudio.z);

    // Each 43-second leg advances exactly one 8.6-unit realm interval.
    // The camera approaches from the front, stays outside the structure,
    // turns away at closest approach, and arcs toward the next destination.
    const float realmSpacing = 8.6;
    const float legDuration = 43.0;
    float cycle = floor(t / legDuration);
    int cycleIndex = int(cycle);
    float journeyPhase = fract(t / legDuration);
    int kind = luminousSpeciesForCycle(cycleIndex);
    int family = cycleIndex == 0
        ? int(uOpeningFamily + 0.5)
        : int(mod(floor(uWorldSeed * 7.0) + float(cycleIndex) * 3.0, 7.0));
    if (cycleIndex > 0 && family == int(uOpeningFamily + 0.5)) {
        family = (family + 1) % 7;
    }
    float destinationSeed = worldHash(float(cycleIndex) * 2.17 + 4.9);
    float currentSide = worldHash(float(cycleIndex) + 18.3) < 0.5 ? -1.0 : 1.0;
    float nextSide = worldHash(float(cycleIndex + 1) + 18.3) < 0.5 ? -1.0 : 1.0;
    float sideTransition = smoothstep(0.72, 1.0, journeyPhase);
    float routeSide = mix(currentSide, nextSide, sideTransition);

    float realmCenterZ = float(cycleIndex) * realmSpacing;
    float realmCenterX = sin(realmCenterZ * 0.025) * 0.72;
    float realmCenterY = cos(realmCenterZ * 0.019) * 0.48;
    float relativeZ = -realmSpacing * 0.5 + journeyPhase * realmSpacing;
    float cameraZ = realmCenterZ + relativeZ;
    // Follow the same slow centreline drift used by the realm geometry. The
    // lateral offset creates a real fly-by path with a minimum 3.15-unit
    // clearance from the realm centre instead of a straight collision course.
    float cameraCenterX = sin(cameraZ * 0.025) * 0.72;
    float cameraCenterY = cos(cameraZ * 0.019) * 0.48;
    float cameraX = cameraCenterX + routeSide * 3.15;
    float cameraY = cameraCenterY + sin(t * 0.037 + uWorldSeed * 6.28318) * 0.20;

    // The GLSL yaw/pitch convention rotates +Z toward +X/+Y for positive
    // angles, so aim vectors use target-minus-camera in both components.
    float approachYaw = atan(realmCenterX - cameraX, realmCenterZ - cameraZ);
    float approachPitch = atan(realmCenterY - cameraY, realmCenterZ - cameraZ);
    float nextCenterZ = realmCenterZ + realmSpacing;
    float nextCenterX = sin(nextCenterZ * 0.025) * 0.72;
    float nextCenterY = cos(nextCenterZ * 0.019) * 0.48;
    float departureYaw = atan(nextCenterX - cameraX, nextCenterZ - cameraZ);
    float departurePitch = atan(nextCenterY - cameraY, nextCenterZ - cameraZ);
    float turnProgress = smoothstep(0.34, 0.72, journeyPhase);
    float routeYaw = mix(approachYaw, departureYaw, turnProgress);
    float routePitch = mix(approachPitch, departurePitch, turnProgress);

    float phase =
        worldHash(float(cycleIndex) + 0.61) * 6.2831853
        + sin(t * 0.025 + destinationSeed * 6.28318) * 0.035
        + midPulse * 0.12;
    float familyDetail = fractalFamilyField(
        uv * (1.35 + destinationSeed * 0.42) +
        vec2(destinationSeed * 1.7, phase * 0.11),
        family,
        phase
    );

    // Touch events bend the view in different ways.
    // Their effects are temporary and naturally dissolve.
    vec2 rayUV = uv;
    rayUV += vec2(
        sin(uv.y * 5.0 + phase + familyDetail * 2.0),
        cos(uv.x * 4.0 - phase + familyDetail * 2.0)
    ) * (familyDetail - 0.32) * 0.018;

    for (int i = 0; i < 8; i++) {
        vec4 s = uSeeds[i];

        if (s.z < 0.0 || s.z > 8.5) {
            continue;
        }

        float age = s.z;
        float fade = 1.0 - smoothstep(5.5, 8.5, age);

        vec2 center = (
            vec2(s.x, 1.0 - s.y) - 0.5
        ) * vec2(
            uResolution.x / uResolution.y,
            1.0
        );

        vec2 delta = rayUV - center;
        float influence = exp(-dot(delta, delta) * 13.0) * fade;

        float eventKind = floor(s.w + 0.5);

        if (eventKind < 1.0) {
            // Organic rotational portal disturbance.
            rayUV += vec2(-delta.y, delta.x)
                * influence
                * 0.24
                * sin(age * 1.4);
        } else if (eventKind < 2.0) {
            // Attraction toward the touched location.
            rayUV -= delta * influence * 0.20;
        } else if (eventKind < 3.0) {
            // Expanding radial wave.
            rayUV += normalize(delta + vec2(0.0001))
                * influence
                * 0.12
                * sin(age * 2.0);
        } else {
            // Chaotic sideways displacement.
            rayUV += vec2(
                sin(delta.y * 9.0 + age * 2.0),
                cos(delta.x * 8.0 - age * 1.7)
            ) * influence * 0.055;
        }
    }

    // Camera ray with genuine yaw and pitch.
    vec3 rd = normalize(vec3(
        rayUV.x * 1.08,
        rayUV.y * 1.08,
        1.32
    ));

    // Camera orientation follows the actual curved flight path. Touch input
    // remains additive and can still steer the journey.
    float gentleYaw = uCamera.x + routeYaw + sin(t * 0.018) * 0.018;
    float gentlePitch = uCamera.y + routePitch + cos(t * 0.014) * 0.014;

    float cy = cos(gentleYaw);
    float sy = sin(gentleYaw);

    rd.xz = mat2(cy, -sy, sy, cy) * rd.xz;

    float cp = cos(gentlePitch);
    float sp = sin(gentlePitch);

    rd.yz = mat2(cp, -sp, sp, cp) * rd.yz;

    rd = normalize(rd);

    // This is the camera's world-space position, not just a rotated view ray.
    // Its lateral clearance keeps it outside the fractal while it passes by.
    vec3 ro = vec3(cameraX, cameraY, cameraZ);

    // Bounded mobile raymarch.
    float travel = 0.0;
    float hit = 0.0;
    float trap = 10.0;
    float accumulatedGlow = 0.0;

    vec3 hitPoint = ro;

    for (int i = 0; i < 32; i++) {
        vec3 p = ro + rd * travel;

        float localTrap = 10.0;

        float distanceField = journeyDE(
            p,
            kind,
            family,
            phase,
            localTrap
        );

        trap = min(trap, localTrap);

        // Accumulate restrained glow without allowing
        // interior samples to create excessive brightness.
        accumulatedGlow += exp(
            -max(distanceField, 0.0) * 5.0
        ) * 0.0008;

        if (distanceField < 0.0035) {
            hit = 1.0;
            hitPoint = p;
            break;
        }

        float safeStep = clamp(
            distanceField * 0.42,
            0.008,
            0.20
        );

        travel += safeStep;

        if (travel > 16.0) {
            break;
        }
    }

    // Atmospheric deep-space background.
    vec3 sky = vec3(0.003, 0.006, 0.018);

    float starsNear = dustLayer(
        uv * 1.15 + vec2(t * 0.014, -t * 0.008),
        t,
        43.0
    );

    float starsFar = dustLayer(
        uv * 0.62 + vec2(-t * 0.005, t * 0.003),
        t * 0.55,
        22.0
    );

    sky += vec3(0.24, 0.42, 0.76) * starsNear * 0.18;
    sky += vec3(0.65, 0.30, 0.78) * starsFar * 0.12;

    // Very subtle colored nebula atmosphere.
    float nebula = exp(
        -dot(uv + vec2(
            sin(t * 0.035) * 0.18,
            cos(t * 0.027) * 0.14
        ), uv + vec2(
            sin(t * 0.035) * 0.18,
            cos(t * 0.027) * 0.14
        )) * 2.2
    );

    sky += realmSpectrum(
        0.18 + phase * 0.05,
        float(kind)
    ) * nebula * 0.045;

    vec3 col = sky;

    if (hit > 0.5) {
        vec3 normal = journeyNormal(
            hitPoint,
            kind,
            family,
            phase
        );

        vec3 lightDirection = normalize(
            vec3(-0.42, 0.72, -0.55)
        );

        float diffuse = max(
            dot(normal, lightDirection),
            0.0
        );

        float rim = pow(
            1.0 - max(dot(normal, -rd), 0.0),
            2.3
        );

        float surfaceCoordinate =
            trap * 2.7
            + travel * 0.075
            + phase * 0.06
            + midPulse * 0.24
            + familyDetail * 0.62
            + highPulse * 0.11;

        vec3 surfaceColor = miniSpeciesPalette(
            surfaceCoordinate,
            kind,
            phase
        );

        vec3 secondaryColor = realmSpectrum(
            surfaceCoordinate + 0.31 + highPulse * 0.06,
            float(kind) + 1.0
        );

        float lighting = 0.25 + diffuse * 0.78;
        lighting *= 1.0 + bassPulse * 0.045 + midPulse * 0.035;

        col = surfaceColor * lighting;
        col += secondaryColor * rim * 0.38;

        // Soft volumetric light around the fractal surface.
        col += secondaryColor * accumulatedGlow * (1.8 + highPulse * 0.22);
        vec3 familyTint = realmSpectrum(
            familyDetail * 0.72 + phase * 0.04 + float(family) * 0.13,
            float(family) + 2.0
        );
        col += familyTint * familyDetail * (0.10 + midPulse * 0.065 + highPulse * 0.075);

        // Distance fog preserves the sense of depth.
        float fog = exp(-travel * 0.045);
        col = mix(sky, col, fog);
    } else {
        col += realmSpectrum(
            0.34 + phase * 0.04,
            float(kind)
        ) * accumulatedGlow * 0.65;
    }

    // Randomized touch-created environmental events.
    for (int i = 0; i < 8; i++) {
        vec4 s = uSeeds[i];

        if (s.z < 0.0 || s.z > 8.5) {
            continue;
        }

        float age = s.z;
        float fade = 1.0 - smoothstep(5.5, 8.5, age);

        vec2 center = (
            vec2(s.x, 1.0 - s.y) - 0.5
        ) * vec2(
            uResolution.x / uResolution.y,
            1.0
        );

        vec2 delta = uv - center;
        float radius = length(delta);
        float eventKind = floor(s.w + 0.5);

        vec3 eventColor = realmSpectrum(
            s.w * 2.3 + age * 0.035 + phase,
            eventKind + 1.0
        );

        if (eventKind < 1.0) {
            float organicRadius =
                0.30
                + 0.075 * sin(
                    atan(delta.y, delta.x) * 5.0
                    + age * 1.2
                    + s.w * 12.0
                );

            float portal = exp(
                -abs(radius - organicRadius) * 24.0
            );

            col += eventColor * portal * fade * 0.20;

        } else if (eventKind < 2.0) {
            float burst = dustLayer(
                delta * 3.0 + vec2(age * 0.12, -age * 0.16),
                age * 1.8,
                19.0
            );

            float expansion = smoothstep(
                0.04,
                0.42,
                age
            );

            col += eventColor
                * burst
                * expansion
                * fade
                * 0.30;

        } else if (eventKind < 3.0) {
            // Kind 2: real 3D fractal creation handled by journeyDE via uCreation.
            // Only a subtle temporary glow around the touched position.
            float creationGlow = exp(-radius * radius * 6.0) * fade * 0.15;

            col += eventColor * creationGlow;

        } else {
            float bloom = exp(
                -radius * radius * 8.0
            );
            float breathing = 0.8
                + 0.2 * sin(age * 1.6 + s.w * 9.0);

            col += eventColor
                * bloom
                * breathing
                * fade
                * 0.25;
        }
    }

    // Music response is slow and structural, never beat-bouncy or strobing.
    // Each band contributes to a different visual scale.
    col *= 1.0 + bassPulse * 0.035;
    col += realmSpectrum(
        0.55 + phase * 0.03 + familyDetail * 0.18,
        float(kind) + 2.0
    ) * midPulse * 0.045;
    col += realmSpectrum(
        familyDetail * 0.8 + phase * 0.07,
        float(family) + 3.0
    ) * highPulse * (0.018 + familyDetail * 0.025);

    // Gentle vignette and display response.
    float vignette = 1.0 - smoothstep(
        0.48,
        1.25,
        length(uv)
    );

    col *= 0.78 + 0.22 * vignette;

    col = max(col, vec3(0.0));
    col = col / (vec3(1.0) + col);

    col = pow(
        col,
        vec3(0.95)
    );

    fragColor = vec4(
        clamp(col, vec3(0.0), vec3(1.0)),
        1.0
    );
}"""
    }
}