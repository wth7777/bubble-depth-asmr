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
    private var renderer: LuminousSurfaceRenderer? = null
    private var sceneDriver: LuminousSceneDriverImpl? = null
    private var worldSource: LuminousWorldSourceImpl? = null
    private var touchResponse: RealmTouchResponse? = null
    private var touchInteraction: RealmTouchInteraction? = null
    private var disposed = false
    private var hostResumed = false
    private var audioPermissionRequested = false
    private val audioPoller: Runnable = Runnable {
        if (!disposed && hostResumed && sceneDriver != null) {
            val snap = FractalAudioBus.snapshot()
            sceneDriver?.setAudioLevels(snap.bass, snap.mids, snap.highs)
            mainHandler.postDelayed(audioPoller, 16)
        }
    }

    init {
        setBackgroundColor(Color.rgb(7, 13, 31))
        addView(fallback, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fallback.visibility = GONE
        if (!supportsGles3(context)) {
            showFallback("This device does not report OpenGL ES 3.0 support.")
        } else {
            try {
                val packetBuilder = LuminousWorldPacketBuilderImpl()
                val ws = LuminousWorldSourceImpl(packetBuilder) { error ->
                    mainHandler.post { showFallback(error) }
                }
                val driver = LuminousSceneDriverImpl(ws) { error ->
                    mainHandler.post { showFallback(error) }
                }
                val scene = LuminousSurfaceRenderer(context, driver) { error ->
                    mainHandler.post { showFallback(error) }
                }
                worldSource = ws
                sceneDriver = driver
                touchResponse = RealmTouchResponse()
                touchInteraction = RealmTouchInteraction()
                renderer = scene

                val gl = TouchGLSurfaceView(context) { x, y, dx, dy, phase ->
                    touchResponse?.let { tr ->
                        val nx = x.coerceIn(0f, 1f) * 2f - 1f
                        val ny = 1f - y.coerceIn(0f, 1f) * 2f
                        when (phase) {
                            0 -> tr.pointerDown(nx, ny)
                            1 -> tr.pointerMove(nx, ny)
                            2 -> tr.pointerUp()
                        }
                        touchInteraction?.let { ti ->
                            when (phase) {
                                0 -> ti.pointerDown(nx, ny)
                                1 -> ti.pointerMove(nx, ny)
                                2 -> ti.pointerUp()
                            }
                        }
                    }
                    driver?.let { d ->
                        when (phase) {
                            0 -> d.setTouchInteractionPointerDown(x.coerceIn(0f, 1f) * 2f - 1f, 1f - y.coerceIn(0f, 1f) * 2f)
                            1 -> d.setTouchInteractionPointerMove(x.coerceIn(0f, 1f) * 2f - 1f, 1f - y.coerceIn(0f, 1f) * 2f)
                            2 -> {
                                d.setTouchInteractionPointerUp()
                                d.releaseSteering()
                            }
                        }
                    }
                }
                gl.setEGLContextClientVersion(3)
                gl.setEGLConfigChooser(Es3ConfigChooser())
                gl.preserveEGLContextOnPause = false
                gl.setRenderer(scene)
                gl.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                glView = gl
                addView(gl, 0, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } catch (t: Throwable) {
                Log.e("FractalDrift", "Unable to create GLES3 view", t)
                showFallback("The 3D graphics surface could not be created.", t)
            }
        }
    }


    /** Call from the host Activity/Compose lifecycle when the screen becomes visible. */
    fun onHostResume() {
        if (disposed || hostResumed) return
        hostResumed = true
        requestPlaybackAnalysisPermission()
        FractalOutputMixAnalyzer.configure(context)
        FractalAudioBus.setEnabled(glView != null)
        mainHandler.removeCallbacks(audioPoller)
        mainHandler.post(audioPoller)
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
        mainHandler.removeCallbacks(audioPoller)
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
        mainHandler.removeCallbacks(audioPoller)
        FractalAudioBus.setEnabled(false)
        val gl = glView
        val scene = renderer
        val driver = sceneDriver
        val source = worldSource
        val touch = touchResponse
        if (gl != null && scene != null) {
            runCatching { gl.queueEvent { scene.release() } }
            runCatching { gl.onPause() }
        }
        source?.close()
        touch?.reset()
        touchInteraction?.reset()
        glView = null
        renderer = null
        sceneDriver = null
        worldSource = null
        touchResponse = null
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
        sceneDriver = null
        touchResponse = null
        touchInteraction = null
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
                onGesture(
                    (event.x / w).coerceIn(0f, 1f),
                    (event.y / h).coerceIn(0f, 1f),
                    0f,
                    0f,
                    2
                )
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

}
