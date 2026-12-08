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
                val gl = TouchGLSurfaceView(context) { x, y -> scene.enqueueSeed(x, y) }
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
    private val onSeed: (Float, Float) -> Unit
) : GLSurfaceView(context) {
    private val lastPositions = HashMap<Int, Pair<Float, Float>>()
    private val spacingPx = 24f * resources.displayMetrics.density

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        fun emit(px: Float, py: Float) {
            val nx = (px / width.coerceAtLeast(1)).coerceIn(0f, 1f)
            val ny = (py / height.coerceAtLeast(1)).coerceIn(0f, 1f)
            onSeed(nx, ny)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val id = event.getPointerId(i)
                val px = event.getX(i)
                val py = event.getY(i)
                lastPositions[id] = px to py
                emit(px, py)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val px = event.getX(i)
                    val py = event.getY(i)
                    val previous = lastPositions[id]
                    if (previous == null) {
                        lastPositions[id] = px to py
                        emit(px, py)
                        continue
                    }
                    val dx = px - previous.first
                    val dy = py - previous.second
                    val distance = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (distance >= spacingPx) {
                        val segments = (distance / spacingPx).toInt().coerceIn(1, 24)
                        for (step in 1..segments) {
                            val fraction = (step * spacingPx / distance).coerceAtMost(1f)
                            emit(previous.first + dx * fraction, previous.second + dy * fraction)
                        }
                        val consumed = (segments * spacingPx / distance).coerceAtMost(1f)
                        lastPositions[id] = (previous.first + dx * consumed) to (previous.second + dy * consumed)
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                lastPositions.remove(event.getPointerId(event.actionIndex))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastPositions.clear()
                return true
            }
        }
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
    private data class SeedRequest(val x: Float, val y: Float)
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
        val t=(System.nanoTime()-startNs)/1_000_000_000f
        val a=if(audioReactive) FractalAudioBus.snapshot() else FractalAudioBus.Snapshot(0f,0f,0f,0f)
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
                        Random.nextFloat()
                    )
                )
            }

            drainedThisFrame++
        }
        synchronized(seeds) { seeds.removeAll { t-it.born > 8.5f } }
        GLES30.glUseProgram(program)
        quad.position(0)
        val pos=GLES30.glGetAttribLocation(program,"aPosition")
        check(pos >= 0) { "Required fractal vertex attribute aPosition is missing" }
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos,2,GLES30.GL_FLOAT,false,0,quad)
        uniform1f("uTime",t); uniform2f("uResolution",width.toFloat(),height.toFloat())
        uniform3f("uAudio",a.bass,a.mids,a.highs)
        uniform1f("uMood",mood.toFloat())
        val packed=FloatArray(32)
        for (i in 0 until 8) packed[i*4+2] = -1f
        synchronized(seeds) {
            seeds.take(8).forEachIndexed { i,s -> packed[i*4]=s.x; packed[i*4+1]=s.y; packed[i*4+2]=t-s.born; packed[i*4+3]=s.kind }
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
    fun release() {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
    }
    fun enqueueSeed(x: Float, y: Float) {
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
        y.coerceIn(0f, 1f)
    )

    if (!pendingSeeds.offer(request)) {
        pendingSeedCount.decrementAndGet()
    }
}
    private fun uniform1f(n:String,v:Float)=GLES30.glUniform1f(GLES30.glGetUniformLocation(program,n),v)
    private fun uniform2f(n:String,a:Float,b:Float)=GLES30.glUniform2f(GLES30.glGetUniformLocation(program,n),a,b)
    private fun uniform3f(n:String,a:Float,b:Float,c:Float)=GLES30.glUniform3f(GLES30.glGetUniformLocation(program,n),a,b,c)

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
            uniform float uTime; uniform vec2 uResolution; uniform vec3 uAudio; uniform float uMood;
            uniform vec4 uSeeds[8];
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





                        void main() {
    vec2 uv = (vUv - 0.5) * vec2(
        uResolution.x / uResolution.y,
        1.0
    );

    float t = uTime;

    float bassPulse = smoothstep(0.008, 0.22, uAudio.x);
    float midPulse = smoothstep(0.008, 0.20, uAudio.y);
    float highPulse = smoothstep(0.006, 0.18, uAudio.z);

    float cycle = floor(t / 40.0);
    float localTime = mod(t, 40.0);

    int fromKind = (int(cycle) == 0)
        ? 0
        : luminousSpeciesForCycle(int(cycle));

    int toKind = luminousSpeciesForCycle(int(cycle) + 1);

    if (toKind == fromKind) {
        toKind = (toKind + 1) % 4;
    }

    float fromSpecies = float(fromKind);
    float toSpecies = float(toKind);

    float morph = smoothstep(32.0, 40.0, localTime);
    float activeSpecies = mix(fromSpecies, toSpecies, morph);

    float phase = fract(
        float(int(cycle) + 1) * 0.61803398875
    ) * 6.2831853;

    // Gentle, non-accumulating travel.
    float breathing =
        1.0
        + 0.018 * sin(t * 0.12)
        + bassPulse * 0.045;

    float travelZoom =
        1.0
        + 0.035 * sin(t * 0.014)
        + bassPulse * 0.018;

    vec2 world = rot(
        uv * travelZoom / breathing,
        0.018 * sin(t * 0.025)
        + 0.012 * sin(t * 0.017 + 1.4)
    );

    world += vec2(
        t * 0.002,
        t * 0.003
    );

    // Low-cost organic domain warp.
    vec2 warped = world + vec2(
        sin(world.y * 2.2 + t * 0.024),
        cos(world.x * 2.0 - t * 0.020)
    ) * 0.035;

    // Main mathematical surface.
    float mandelAxis;
    float mandelCircle;

    float mandel = mandelbrotField(
        warped * 1.48 + vec2(-0.34, 0.0),
        mandelAxis,
        mandelCircle
    );

    float juliaAxis;
    float juliaCircle;

    float julia = livingJuliaField(
        warped * 1.72,
        phase + t * 0.018,
        activeSpecies,
        juliaAxis,
        juliaCircle
    );

    float mandelGlow =
        exp(-mandelAxis * 19.0) * 0.75
        + exp(-mandelCircle * 13.0) * 0.40;

    float juliaGlow =
        exp(-juliaAxis * 18.0) * 0.80
        + exp(-juliaCircle * 15.0) * 0.45;

    float combinedGlow = clamp(
        mandelGlow * 0.62
        + juliaGlow * 0.72,
        0.0,
        1.8
    );

    // A colorful mathematical spectrum, not a single blue palette.
    float colorCoordinate =
        mandel * 0.43
        + julia * 0.37
        + combinedGlow * 0.22
        + phase * 0.045
        + midPulse * 0.075;
vec3 coreColor = realmSpectrum(
        colorCoordinate,
        activeSpecies
    );

    vec3 filamentColor = realmSpectrum(
        colorCoordinate + 0.29 + highPulse * 0.06,
        activeSpecies + 1.0
    );

    vec3 col = vec3(0.003, 0.006, 0.018);

    // Main Julia/Mandelbrot luminous structure.
    col += coreColor * combinedGlow * 0.43;

    col += filamentColor
        * pow(clamp(combinedGlow, 0.0, 1.0), 2.0)
        * 0.20;

    // Soft internal contour detail.
    float contour = exp(
        -abs(fract(mandel * 7.0) - 0.5) * 13.0
    );

    col += realmSpectrum(
        colorCoordinate + 0.48,
        activeSpecies + 2.0
    ) * contour * 0.045;

    // Hundreds of tiny moving procedural dust points.
    float dustNear = dustLayer(
        world + vec2(t * 0.004, -t * 0.006),
        t,
        30.0
    );

    float dustFar = dustLayer(
        world * 0.63 + vec2(-t * 0.002, t * 0.003),
        t * 0.7,
        17.0
    );

    vec3 dustColor = realmSpectrum(
        0.20 + phase * 0.07 + highPulse * 0.10,
        activeSpecies + 1.0
    );

    col += dustColor * dustNear * 0.15;
    col += dustColor * dustFar * 0.09;

    // Subtle breathing sacred-geometry accent.
    float radial = length(world);

    float sacredRing = exp(
        -abs(radial - (
            0.76 + 0.025 * sin(t * 0.07)
        )) * 35.0
    );

    col += realmSpectrum(
        0.55 + phase * 0.04,
        activeSpecies + 2.0
    ) * sacredRing * 0.035;

    // Audio remains restrained and atmospheric.
    col *= 1.0 + bassPulse * 0.085;

    col += vec3(0.035, 0.018, 0.050)
        * midPulse * 0.085;

    col += vec3(0.045, 0.035, 0.060)
        * highPulse * 0.055;

    // Touch-created satellites.
    for (int i = 0; i < 8; i++) {
        vec4 s = uSeeds[i];

        if (s.z < 0.0 || s.z > 8.5) {
            continue;
        }

        float age = s.z;

        float merge = smoothstep(0.8, 7.8, age);
        float fade = 1.0 - smoothstep(6.0, 8.5, age);
        float growth = smoothstep(0.0, 0.9, age);

        vec2 start = vec2(s.x, 1.0 - s.y);
        vec2 radialTouch = start - vec2(0.5);

        vec2 tangent = vec2(
            -radialTouch.y,
            radialTouch.x
        );

        vec2 center = mix(
            start,
            vec2(0.5),
            merge
        );

        center += tangent * 0.12 * sin(PI * merge);

        center += vec2(
            sin(age * 0.65 + s.w * 6.28),
            cos(age * 0.58 + s.w * 4.0)
        ) * 0.008 * (1.0 - merge);

        float radius =
            (0.018 + 0.034 * growth)
            * (1.0 - 0.25 * merge)
            * fade;

        vec2 local = (
            vUv - center
        ) * vec2(
            uResolution.x / uResolution.y,
            1.0
        ) / max(radius, 0.001);

        float localR2 = dot(local, local);

        if (localR2 < 2.0 && fade > 0.001) {
            float variant = fract(s.w * 13.37);
            float hue = fract(s.w * 7.31);

            float kind = floor(s.w * 4.0);

            float spin =
                age * (0.10 + variant * 0.12)
                + s.w * 6.2831853;

            vec2 creatureUV = rot(local, spin);

            float creature = satelliteForm(
                creatureUV * 1.12,
                s.w * 6.2831853 + age * 0.14,
                kind
            );

            vec3 creatureColor = realmSpectrum(
                hue + creature * 0.22 + age * 0.025,
                kind + 1.0
            );

            float glow = exp(-localR2 * 1.65);

            float pulse =
                0.96
                + 0.035 * sin(age * 0.75 + s.w * 12.0)
                + bassPulse * 0.02;

            col += creatureColor
                * creature
                * fade
                * 0.43
                * pulse;

            col += creatureColor
                * glow
                * fade
                * 0.045;
        }
    }

    // Soft vignette.
    float vignette = 1.0 - smoothstep(
        0.38,
        1.05,
        length(uv)
    );

    col *= 0.74 + 0.26 * vignette;
// Gentle display response.
    col = pow(
        max(col, vec3(0.0)),
        vec3(0.90)
    );

    fragColor = vec4(
        clamp(col, vec3(0.0), vec3(1.0)),
        1.0
    );
}"""
    }
}
