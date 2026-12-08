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
                val scene = FractalRenderer { message, error ->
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

private class FractalRenderer(private val onFailure: (String, Throwable?) -> Unit) : GLSurfaceView.Renderer {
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

    private var lastFrameNs = 0L
    private var lastTouchParticleNs = 0L
    private var lastCreationNs = 0L
    private var lastAudioLogNs = 0L'''
    private var smoothedFrameMs = 16.7f
    private var slowFrameCount = 0
    private var severeFrameCount = 0
    private var healthyFrameCount = 0
    private var qualityLevel = 1

    private var realmMode = 0
    private var realmFrom = 0
    private var realmTransitionStart = 0f
    private var nextRealmAt = 65f
    private var realmInitialized = false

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

            realmInitialized = true
            realmMode = 3
            realmFrom = 3
            realmTransitionStart = 0f
            nextRealmAt = 72f + Random.nextFloat() * 18f

            Log.i(
                "FractalDrift",
                "REALM initial=3D_JOURNEY quality=$qualityLevel"
            )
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
        val frameNow = System.nanoTime()
        updateQuality(frameNow)

        val t = (frameNow - startNs) / 1_000_000_000f
        updateRealm(t)

        val a=if(audioReactive) FractalAudioBus.snapshot() else FractalAudioBus.Snapshot(0f,0f,0f,0f)

        if (frameNow - lastAudioLogNs >= 5_000_000_000L) {
            Log.i(
                "FractalDrift",
                "AUDIO enabled=$audioReactive bass=${a.bass} mids=${a.mids} highs=${a.highs}"
            )
            lastAudioLogNs = frameNow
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
        uniform3f("uAudio",a.bass,a.mids,a.highs)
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
            Log.d("FractalDrift", "TOUCH creation accepted")
        } else {'''
            uniform4f(
                "uCreation",
                0.5f,
                0.5f,
                -1f,
                0f
            )
        }

        uniform1f("uQuality", qualityLevel.toFloat())
        uniform1f("uRealmMode", realmMode.toFloat())
        uniform1f("uRealmFrom", realmFrom.toFloat())

        val realmBlend = if (realmMode == realmFrom) {
            1f
        } else {
            ((t - realmTransitionStart) / 3f).coerceIn(0f, 1f).let {
                it * it * (3f - 2f * it)
            }
        }

        uniform1f("uRealmBlend", realmBlend)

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
    fun release() {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
    }
    private fun updateQuality(nowNs: Long) {
        if (lastFrameNs != 0L) {
            val frameMs = ((nowNs - lastFrameNs) / 1_000_000.0)
                .toFloat()
                .coerceIn(1f, 100f)

            smoothedFrameMs += (frameMs - smoothedFrameMs) * 0.08f

            if (smoothedFrameMs > 32f) {
                severeFrameCount++
            } else {
                severeFrameCount = 0
            }

            if (smoothedFrameMs > 24f) {
                slowFrameCount++
                healthyFrameCount = 0
            } else if (smoothedFrameMs < 18f) {
                healthyFrameCount++
                slowFrameCount = 0
            } else {
                slowFrameCount = 0
                healthyFrameCount = 0
            }

            val previous = qualityLevel

            if (severeFrameCount >= 20) {
                qualityLevel = 0
                severeFrameCount = 0
                slowFrameCount = 0
                healthyFrameCount = 0
            } else if (slowFrameCount >= 45 && qualityLevel > 0) {
                qualityLevel--
                slowFrameCount = 0
                healthyFrameCount = 0
            } else if (healthyFrameCount >= 240 && qualityLevel < 2) {
                qualityLevel++
                healthyFrameCount = 0
                slowFrameCount = 0
            }

            if (previous != qualityLevel) {
                Log.i(
                    "FractalDrift",
                    "QUALITY level=$qualityLevel frameMs=${smoothedFrameMs}"
                )
            }
        }

        lastFrameNs = nowNs
    }

    private fun chooseRealm(exclude: Int, allow3d: Boolean): Int {
        val modes = intArrayOf(0, 1, 2, 3)
        val weights = floatArrayOf(30f, 25f, 25f, if (allow3d) 20f else 0f)

        var total = 0f
        for (i in modes.indices) {
            if (modes[i] != exclude) total += weights[i]
        }

        if (total <= 0f) return 0

        var roll = Random.nextFloat() * total

        for (i in modes.indices) {
            if (modes[i] == exclude) continue
            roll -= weights[i]
            if (roll <= 0f) return modes[i]
        }

        return if (allow3d && exclude != 3) 3 else 0
    }

    private fun updateRealm(t: Float) {
        if (!realmInitialized) {
            realmInitialized = true
            realmMode = 3
            realmFrom = 3
            realmTransitionStart = t - 3f
            nextRealmAt = t + 42f + Random.nextFloat() * 12f
            Log.i("FractalDrift", "REALM initialized=3D_JOURNEY")
        }

        // Never interrupt a realm while its 3-second crossfade is active.
        if (t - realmTransitionStart < 3f || t < nextRealmAt) {
            return
        }

        val previous = realmMode

        if (realmMode != 3) {
            // After a short 2D interlude, return to the flying journey.
            realmFrom = realmMode
            realmMode = 3
            nextRealmAt = t + 72f + Random.nextFloat() * 18f
        } else {
            // The 3D journey periodically opens into a different 2D realm.
            realmFrom = realmMode
            realmMode = chooseRealm(realmMode, false)
            nextRealmAt = t + 8f + Random.nextFloat() * 4f
        }

        realmTransitionStart = t

        Log.i(
            "FractalDrift",
            "REALM transition from=$previous to=$realmMode quality=$qualityLevel"
        )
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
                val nowNs = System.nanoTime()
                val choice = Random.nextFloat()

                val canCreate =
                    nowNs - lastCreationNs >= 1_800_000_000L

                val eventKind = when {
                    choice < 0.32f && canCreate -> {
                        lastCreationNs = nowNs
                        2f
                    }
                    choice < 0.72f -> 1f
                    choice < 0.90f -> 0f
                    else -> 3f
                }

                enqueueSeed(x, y, eventKind)'''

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

                val nowNs = System.nanoTime()
                if (nowNs - lastTouchParticleNs >= 90_000_000L) {
                    enqueueSeed(x, y, 1f)
                    lastTouchParticleNs = nowNs
                }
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
            uniform float uMood;
            uniform vec4 uSeeds[8];
            uniform vec4 uCamera;
            uniform vec4 uCreation;
            uniform float uQuality;
            uniform float uRealmMode;
            uniform float uRealmFrom;
            uniform float uRealmBlend;
            const float PI=3.14159265359;
            vec2 rot(vec2 p,float a){float c=cos(a),s=sin(a);return mat2(c,-s,s,c)*p;}
            
            int luminousSpeciesForCycle(int cycle){
                float h=fract(sin(float(cycle)*127.1+311.7)*43758.5453);
                return int(floor(h*4.0));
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
                    float bulbIterations =
                        uQuality > 1.5 ? 7.0 :
                        uQuality > 0.5 ? 5.0 : 3.0;

                    if (float(j) >= bulbIterations) break;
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
                    float boxIterations =
                        uQuality > 1.5 ? 9.0 :
                        uQuality > 0.5 ? 6.0 : 4.0;

                    if (float(j) >= boxIterations) break;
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
                float phase,
                out float trap
            ) {
                const float spacing = 8.0;

                // Repeat the world at a slower, more spacious interval.
                float cell = floor(
                    (p.z + spacing * 0.5) / spacing
                );

                float localZ = p.z - cell * spacing;

                // Every world cell receives a deterministic identity.
                float cellHash = hash21(
                    vec2(cell, cell * 1.73 + 9.2)
                );

                float cellHashB = hash21(
                    vec2(cell + 31.7, cell * 2.41 + 5.3)
                );

                float cellHashC = hash21(
                    vec2(cell + 71.3, cell * 3.17 + 11.8)
                );

                // Different fractal species, scale and orientation per formation.
                int cellKind = int(floor(cellHash * 4.0));

                float cellPhase =
                    phase + cellHashB * 6.28318;

                float cellScale =
                    0.80 + cellHashC * 0.08;

                float cellRotation =
                    (cellHash - 0.5) * 1.10;

                vec2 center = vec2(
                    sin(p.z * 0.025 + cellHashB * 2.0) * 0.72
                        + (cellHashC - 0.5) * 0.32,
                    cos(p.z * 0.019 + cellHash * 2.0) * 0.48
                        + (cellHashB - 0.5) * 0.24
                );

                vec3 q = vec3(
                    p.xy - center,
                    localZ
                );

                q.xy = rot(q.xy, cellRotation);

                float baseTrap = 10.0;

                float baseDistance = miniBulbDE(
                    q * cellScale,
                    6.8,
                    cellKind,
                    cellPhase,
                    baseTrap
                ) / cellScale;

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
                        -2.9 + birthTime * 0.50 + 5.0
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
                float phase
            ) {
                float e = 0.0028;
                vec3 k1 = vec3(1.0, -1.0, -1.0);
                vec3 k2 = vec3(-1.0, -1.0, 1.0);
                vec3 k3 = vec3(-1.0, 1.0, -1.0);
                vec3 k4 = vec3(1.0, 1.0, 1.0);

                float a, b, c, d;

                journeyDE(p + k1 * e, kind, phase, a);
                journeyDE(p + k2 * e, kind, phase, b);
                journeyDE(p + k3 * e, kind, phase, c);
                journeyDE(p + k4 * e, kind, phase, d);

                return normalize(k1 * a + k2 * b + k3 * c + k4 * d);
            }

                        float fibonacciGlow(vec2 p, float time) {
    float r = max(length(p), 0.012);
    float a = atan(p.y, p.x);
    float spiral = 0.0;

    for (int i = 0; i < 5; i++) {
        float theta = a + float(i) * 6.2831853;
        float target = 0.035 * exp(0.22 * theta);
        float d = abs(log(r / max(target, 0.008)));
        spiral = max(spiral, exp(-d * 9.0));
    }

    float petals = 0.5 + 0.5 * cos(
        a * 13.0 - log(r) * 3.0 + time * 0.055
    );

    float flower = pow(max(petals, 0.0), 7.0);
    float rings = exp(-abs(fract(r * 8.0 - time * 0.025) - 0.5) * 13.0);

    return clamp(
        spiral * 0.75 + flower * 0.30 + rings * 0.12,
        0.0,
        1.4
    );
}

vec3 render2DRealm(
    int mode,
    vec2 uv,
    float time,
    float phase,
    float bass,
    float mids,
    float highs
) {
    float breathing = 1.0 + bass * 0.10;
    vec2 p = uv * (1.32 / breathing);
    p = rot(p, sin(time * 0.018) * 0.035);

    float ambientWave = 0.5 + 0.5 * sin(
        p.x * 3.2
        + sin(p.y * 2.1 + time * 0.045) * 1.4
        + time * 0.035
    );

    float ambientGlow = exp(-dot(p, p) * 1.35);

    vec3 realmBed = realmSpectrum(
        phase + time * 0.012 + length(p) * 0.12,
        float(mode) + 2.0
    ) * (
        0.045
        + ambientGlow * 0.055
        + ambientWave * 0.018
    );

    if (mode == 0) {'''
        float axisA, circleA, axisB, circleB;

        float m = mandelbrotField(
            p * 1.12 + vec2(-0.18, 0.0),
            axisA,
            circleA
        );

        float j = livingJuliaField(
            p * 1.08,
            phase + time * 0.018,
            1.0 + mids,
            axisB,
            circleB
        );

        float boundaryA = exp(-axisA * 16.0);
        float boundaryB = exp(-circleB * 11.0);
        float detail = exp(-axisB * 13.0);

        vec3 base = realmSpectrum(
            m * 0.85 + phase * 0.08,
            0.0
        );

        vec3 secondary = realmSpectrum(
            j * 0.92 + circleA * 0.22 + phase,
            1.5
        );

        float structure = clamp(
            boundaryA * 0.65 + boundaryB * 0.45 + detail * 0.20,
            0.0,
            1.0
        );

        vec3 color = mix(base * 0.22, secondary, structure);
        color += base * smoothstep(0.25, 0.85, m) * 0.32;
        color += secondary * highs * 0.12;

        return color * (0.78 + mids * 0.35) + realmBed;
    }

    if (mode == 1) {'''
        float spiral = fibonacciGlow(p, time);

        float radius = length(p);
        float angle = atan(p.y, p.x);
float branching = pow(
            max(0.0, 0.5 + 0.5 * cos(
                angle * 8.0 + log(max(radius, 0.012)) * 5.0
                - time * 0.035
            )),
            5.0
        );

        vec3 gold = realmSpectrum(
            spiral * 0.65 + angle * 0.08 + phase,
            2.0
        );

        vec3 color = gold * (spiral * 0.85 + branching * 0.30);
        color += realmSpectrum(radius * 0.55 + phase, 3.0)
            * spiral * 0.20;

        return color * (0.82 + bass * 0.20 + mids * 0.20)
            + vec3(0.04, 0.025, 0.07) * highs
            + realmBed;
    }

    // Eye-candy realm: folded radial geometry and Julia orbit traps.
    float folded = realmPattern(
        p * 1.35,
        phase + time * 0.025,
        5.0 + mids
    );

    float orbit = juliaOrbit(
        p * 1.05,
        phase + time * 0.018,
        2.0
    );

    float angle = atan(p.y, p.x);
    float symmetry = abs(cos(angle * 6.0 + time * 0.012));
    float radius = length(p);

    float halo = exp(-abs(radius - (
        0.48 + 0.08 * sin(angle * 5.0 + phase)
    )) * 17.0);

    vec3 color = realmSpectrum(
        folded * 0.48 + orbit * 0.55 + phase,
        4.0
    );

    color *= 0.20 + folded * 0.70 + orbit * 0.30;
    color += realmSpectrum(symmetry + phase, 5.0)
        * halo * 0.30;
    color += vec3(0.08, 0.04, 0.12) * highs;

    return color * (0.82 + bass * 0.18 + mids * 0.28) + realmBed;
}

vec3 render3DRealm(
    vec2 uv,
    float time,
    float phase,
    float bass,
    float mids,
    float highs
) {
    int kind = luminousSpeciesForCycle(int(floor(time / 110.0)));

    vec3 rd = normalize(vec3(uv.x * 1.08, uv.y * 1.08, 1.32));

    float yaw = uCamera.x + sin(time * 0.018) * 0.025;
    float pitch = uCamera.y + cos(time * 0.014) * 0.018;

    float cy = cos(yaw);
    float sy = sin(yaw);
    rd.xz = mat2(cy, -sy, sy, cy) * rd.xz;

    float cp = cos(pitch);
    float sp = sin(pitch);
    rd.yz = mat2(cp, -sp, sp, cp) * rd.yz;
    rd = normalize(rd);

    vec3 ro = vec3(
        sin(time * 0.045) * 0.28,
        cos(time * 0.038) * 0.18,
        -2.9 + time * 0.50
    );

    float travel = 0.0;
    float hit = 0.0;
    float passage = 0.0;
    float trap = 10.0;
    float accumulatedGlow = 0.0;
    float nearCount = 0.0;

    vec3 hitPoint = ro;
    float hitDepth = 1.0;

    float startTrap = 10.0;
    float startDistance = journeyDE(ro, kind, phase, startTrap);

    // A camera already very close to a fractal surface enters
    // protected passage mode instead of attempting unstable shading.
    if (startDistance < -0.06) {
        passage = 1.0;
    }

    int maxSteps =
        uQuality > 1.5 ? 30 :
        uQuality > 0.5 ? 24 : 18;

    for (int i = 0; i < 32; i++) {
        if (i >= maxSteps) break;

        vec3 p = ro + rd * travel;
        float localTrap = 10.0;

        float d = journeyDE(p, kind, phase, localTrap);
        trap = min(trap, localTrap);

        accumulatedGlow += exp(-max(d, 0.0) * 4.0) * 0.0038;

        if (d < 0.014) {
            nearCount += 1.0;
        } else {
            nearCount = max(nearCount - 1.0, 0.0);
        }

        // Only enter protected passage when genuinely inside a structure.
        if (d < -0.035) {
            passage = 1.0;
            break;
        }

        // A near-surface run is a visible surface encounter, not a reason
        // to hide the entire fractal behind the background.
        if (d < 0.008 || nearCount >= 5.0) {
            hit = 1.0;
            hitPoint = p;
            hitDepth = d;
            break;
        }

        travel += clamp(d * 0.62, 0.016, 0.42);

        if (travel > 18.0) break;
    }

    vec3 sky = vec3(0.012, 0.018, 0.045);

    float nearDust = dustLayer(
        uv * 1.1 + vec2(time * 0.014, -time * 0.008),
        time,
        24.0
    );

    float farDust = dustLayer(
        uv * 0.72 + vec2(-time * 0.006, time * 0.004),
        time * 0.55,
        58.0
    );

    float midDust = dustLayer(
        uv * 0.86 + vec2(time * 0.009, time * 0.006),
        time * 0.72,
        13.0
    );

    sky += vec3(0.28, 0.40, 0.72) * nearDust * 0.18;
    sky += vec3(0.38, 0.25, 0.65) * farDust * 0.14;
    sky += vec3(0.22, 0.62, 0.72) * midDust * 0.09;

    float nebula = exp(-dot(uv, uv) * 2.2);
    vec3 atmosphere = realmSpectrum(
        phase + time * 0.008,
        float(kind)
    );
sky += atmosphere * nebula * 0.055;

vec2 cloudA = uv * vec2(1.15, 1.75);
vec2 cloudB = (
    uv - vec2(
        sin(time * 0.035) * 0.22,
        cos(time * 0.029) * 0.18
    )
) * vec2(0.85, 1.35);

float nebulaA = exp(-dot(cloudA, cloudA) * 1.65);
float nebulaB = exp(-dot(cloudB, cloudB) * 3.8);

float streamWave = 0.5 + 0.5 * sin(
    uv.x * 8.0
    + sin(uv.y * 3.0 + time * 0.035) * 2.0
    - time * 0.12
);

float auroraFilament = pow(max(streamWave, 0.0), 9.0);

sky += atmosphere * (nebulaA * 0.12 + nebulaB * 0.09);
sky += realmSpectrum(phase + time * 0.012, float(kind) + 1.0)
    * auroraFilament * 0.035;

    vec3 color = sky;

    // Volumetric light from nearby fractal structures.
    // This remains visible even when a ray does not produce a surface hit.
    color += atmosphere * accumulatedGlow * 0.85;

    if (hit > 0.5) {
        float diffuse = 0.62;
        float rim = 0.0;

        // Four additional distance-estimator evaluations are expensive.
        // Keep full normal-based lighting at Balanced and High quality.
        if (uQuality > 0.5 && hitDepth >= 0.0 && passage < 0.5) {
            vec3 normal = journeyNormal(hitPoint, kind, phase);

            vec3 lightDirection = normalize(vec3(-0.42, 0.72, -0.55));
            diffuse = max(dot(normal, lightDirection), 0.0);
            rim = pow(
                1.0 - max(dot(normal, -rd), 0.0),
                2.3
            );
        }

        float coordinate = trap * 2.7
            + travel * 0.075
            + phase * 0.06
            + mids * 0.15;

        vec3 surface = miniSpeciesPalette(
            coordinate,
            kind,
            phase + mids * 0.12
        );

        vec3 secondary = realmSpectrum(
            coordinate + 0.31 + highs * 0.12,
            float(kind) + 1.0
        );

        color = surface * (0.25 + diffuse * 0.78);
        color += secondary * rim * 0.38;
        color += secondary * accumulatedGlow * 1.8;

        color = mix(sky, color, exp(-travel * 0.045));
    }

    color *= 1.0 + bass * 0.12;'''
    color += atmosphere * mids * 0.10;
    color += vec3(0.06, 0.05, 0.10) * highs * 0.08;

    return color;
}

            void main() {
    float t = uTime;

    vec2 uv = (vUv - 0.5) * vec2(
        uResolution.x / uResolution.y,
        1.0
    );

    float bassPulse = smoothstep(0.003, 0.10, uAudio.x);
    float midPulse = smoothstep(0.003, 0.09, uAudio.y);
    float highPulse = smoothstep(0.002, 0.075, uAudio.z);

    // Slowly evolving species cycle.
    float cycle = floor(t / 110.0);
    int kind = luminousSpeciesForCycle(int(cycle));

    float phase =
        fract(float(int(cycle) + 1) * 0.61803398875)
        * 6.2831853
        + sin(t * 0.025) * 0.035
        + midPulse * 0.025;

    // Touch events bend the view in different ways.
    // Their effects are temporary and naturally dissolve.
    vec2 rayUV = uv;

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
            // Particle bloom is drawn in the second event pass,
            // after col and eventColor have been declared.
            // No ray distortion is needed for this event.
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

    int fromMode = int(floor(uRealmFrom + 0.5));
    int toMode = int(floor(uRealmMode + 0.5));

    // Quality level adjusts rendering cost, not realm selection.
    // Every quality tier can render the selected realm (2D or 3D).

    vec3 fromColor;
    vec3 toColor;

    if (fromMode == 3) {
        fromColor = render3DRealm(rayUV, t, phase, bassPulse, midPulse, highPulse);
    } else {
        fromColor = render2DRealm(fromMode, rayUV, t, phase, bassPulse, midPulse, highPulse);
    }

    if (toMode == 3) {
        if (fromMode == 3) {
            toColor = fromColor;
        } else {
            toColor = render3DRealm(rayUV, t, phase, bassPulse, midPulse, highPulse);
        }
    } else {
        toColor = render2DRealm(toMode, rayUV, t, phase, bassPulse, midPulse, highPulse);
    }

    vec3 col = mix(fromColor, toColor, uRealmBlend);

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
            // Six soft particles bloom outward, rotate gently,
            // then contract toward their point of origin.
            float expansion = smoothstep(0.0, 0.65, age);
            float absorption =
                1.0 - 0.38 * smoothstep(1.0, 3.2, age);

            float spread =
                (0.035 + 0.18 * expansion) * absorption;

            for (int particle = 0; particle < 6; particle++) {
                float fi = float(particle);

                float randomValue = hash21(
                    vec2(
                        fi + s.x * 17.0,
                        s.y * 31.0 + s.w
                    )
                );

                float angle =
                    fi * 2.399963
                    + s.w * 6.28318
                    + age * (0.42 + randomValue * 0.28);

                float particleDistance =
                    spread * (0.72 + randomValue * 0.55);

                vec2 particlePosition = center
                    + vec2(cos(angle), sin(angle))
                    * particleDistance;

                float particleRadius = 0.010 + randomValue * 0.012;

                vec2 particleDelta = uv - particlePosition;
                float particleD2 = dot(particleDelta, particleDelta);

                float core = exp(
                    -particleD2
                    / (particleRadius * particleRadius * 2.0)
                );

                float halo = exp(
                    -particleD2
                    / (particleRadius * particleRadius * 15.0)
                );

                col += eventColor
                    * (core * 0.42 + halo * 0.12)
                    * fade;
            }

        } else if (eventKind < 3.0) {
            // Kind 2: real 3D fractal creation handled by journeyDE via uCreation
            // in render3DRealm. In 2D realms, render a temporary satelliteForm.
            if (uRealmMode < 3.0) {
                float satellite = satelliteForm(
                    delta * 1.12,
                    s.w * 6.2831853 + age * 0.14,
                    floor(s.w * 4.0)
                );

                float hue = fract(s.w * 7.31);
                vec3 creatureColor = realmSpectrum(
                    hue + satellite * 0.22 + age * 0.025,
                    floor(s.w * 4.0) + 1.0
                );

                float glow = exp(-radius * radius * 1.65);

                col += creatureColor * satellite * fade * 0.43;
                col += creatureColor * glow * fade * 0.045;
            } else {
                // Kind 2 in 3D mode: creation object handled by uCreation in journeyDE
                float creationGlow = exp(-radius * radius * 6.0) * fade * 0.15;
                col += eventColor * creationGlow;
            }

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

    // Music remains atmospheric, never strobing.
    col *= 1.0 + bassPulse * 0.025;

    col += realmSpectrum(
        0.55 + phase * 0.03,
        float(kind) + 2.0
    ) * midPulse * 0.012;

    col += vec3(0.05, 0.04, 0.08)
        * highPulse * 0.012;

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
