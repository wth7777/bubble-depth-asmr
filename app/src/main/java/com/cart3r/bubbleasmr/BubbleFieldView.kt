package com.cart3r.bubbleasmr

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Hardware-accelerated renderer for a dense, multi-layer ASMR bubble field. */
class BubbleFieldView(context: Context, private var audio: AsmrAudioEngine) : View(context) {
    private data class Bubble(
        val x: Float,
        val y: Float,
        val phase: Float,
        val radius: Float,
        var depth: Int = 0,
        var heldNanos: Long = 0L,
        var revealStartNs: Long = 0L
    )

    private data class Finger(val x: Float, val y: Float, val radius: Float)
    private data class IndentMark(val x: Float, val y: Float, val radius: Float, val createdNs: Long)
    private data class Deformation(val dx: Float, val dy: Float, val strength: Float)

    private val bubbles = ArrayList<Bubble>(1100)
    // A pointer is a contact patch, not a one-bubble lock. Each patch may cover many bubbles.
    private val fingers = LinkedHashMap<Int, Finger>(5)
    private val indentMarks = ArrayList<IndentMark>(8)
    private val vibration: Vibrator? = obtainVibrator()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val underPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleRect = RectF()
    private val depthColors = IntArray(21) { depth -> makeDepthColor(depth) }
    private var backgroundShader: android.graphics.Shader? = null

    private var spacing = 0f
    private var radius = 0f
    private var lastFrameNs = 0L
    private var lastHapticMs = 0L
    private val holdDurationNs = 5_000_000_000L
    private val density get() = resources.displayMetrics.density

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onLongPress(e: MotionEvent) {
            val corner = 64f * density
            if (e.x >= width - corner && e.y <= corner) showSettings()
        }
    })

    init {
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isFocusable = true
        isClickable = true
    }

    fun setAudioEngine(engine: AsmrAudioEngine) { audio = engine }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        backgroundShader = android.graphics.LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Color.rgb(8, 8, 20), Color.rgb(23, 11, 31), Color.rgb(7, 8, 18)),
            null, android.graphics.Shader.TileMode.CLAMP
        )
        backgroundPaint.shader = backgroundShader
        createField(w.toFloat(), h.toFloat())
    }

    private fun createField(w: Float, h: Float) {
        bubbles.clear()
        fingers.clear()
        indentMarks.clear()
        spacing = (min(w, h) / if (w > h) 22f else 21f).coerceIn(16f * density, 22f * density)
        radius = spacing * 0.425f
        val cols = (w / spacing).toInt().coerceAtLeast(1)
        val rows = (h / spacing).toInt().coerceAtLeast(1)
        val startX = (w - (cols - 1) * spacing) * 0.5f
        val startY = (h - (rows - 1) * spacing) * 0.5f
        var seed = 0x4C41524D
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                seed = seed * 1664525 + 1013904223
                val phase = ((seed ushr 8) and 0xFFFF) / 65535f * (2f * PI.toFloat())
                val stagger = if (row % 2 == 0) 0f else spacing * 0.18f
                bubbles += Bubble(startX + col * spacing + stagger, startY + row * spacing, phase, radius)
            }
        }
        lastFrameNs = 0L
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, backgroundPaint)

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0L else (now - lastFrameNs).coerceIn(0L, 50_000_000L)
        lastFrameNs = now

        var activeBubbleCount = 0
        var deepestProgress = 0f
        var deepestLayer = 0
        for (index in bubbles.indices) {
            val b = bubbles[index]
            if (isCovered(b)) {
                activeBubbleCount++
                if (b.depth > deepestLayer) deepestLayer = b.depth
                if (b.depth < 20) {
                    b.heldNanos = (b.heldNanos + dt).coerceAtMost(holdDurationNs)
                    val p = b.heldNanos.toFloat() / holdDurationNs
                    if (p > deepestProgress) deepestProgress = p
                    if (b.heldNanos >= holdDurationNs) completeBubble(index, now)
                }
            }
        }

        // Expired release impressions are discarded; recent ones leave a soft, temporary dent.
        indentMarks.removeAll { now - it.createdNs > 1_650_000_000L }
        val elapsed = now / 1_000_000_000.0
        for (b in bubbles) {
            val bob = sin(elapsed * 0.34 + b.phase).toFloat() * spacing * 0.055f
            val sway = cos(elapsed * 0.22 + b.phase * 1.7).toFloat() * spacing * 0.045f
            val pulse = 1f + sin(elapsed * 0.48 + b.phase).toFloat() * 0.012f
            val reveal = if (b.revealStartNs == 0L) 1f else ((now - b.revealStartNs) / 560_000_000f).coerceIn(0f, 1f)
            val revealScale = 0.78f + 0.22f * reveal
            val baseX = b.x + sway
            val baseY = b.y + bob - (1f - reveal) * spacing * 0.22f
            val deformation = deformationAt(baseX, baseY, now)
            val cx = baseX + deformation.dx
            val cy = baseY + deformation.dy
            val r = b.radius * pulse * revealScale * (1f - deformation.strength * 0.13f)
            val color = depthColor(b.depth)

            // The offset, smaller bubble is the next layer physically visible behind the surface.
            val underColor = depthColor((b.depth + 1).coerceAtMost(20))
            underPaint.style = Paint.Style.FILL
            underPaint.color = Color.argb((48 * reveal).toInt(), Color.red(underColor), Color.green(underColor), Color.blue(underColor))
            canvas.drawCircle(cx + spacing * 0.105f, cy + spacing * 0.12f, r * 0.91f, underPaint)

            // A subtle displaced shadow adds volume to the local depression without drawing a hole.
            if (deformation.strength > 0.015f) {
                shadowPaint.color = Color.argb((24f * deformation.strength).toInt(), 3, 2, 12)
                canvas.drawCircle(cx, cy + spacing * 0.10f, r * 0.96f, shadowPaint)
            }

            fillPaint.style = Paint.Style.FILL
            fillPaint.color = Color.argb((52 * reveal).toInt(), Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawCircle(cx, cy, r, fillPaint)

            edgePaint.color = Color.argb((148 * reveal).toInt(), Color.red(color), Color.green(color), Color.blue(color))
            edgePaint.strokeWidth = (spacing * 0.055f).coerceAtLeast(0.9f)
            canvas.drawCircle(cx, cy, r, edgePaint)

            // Bright, offset crescent and glint retain the frosted soap-film appearance.
            shinePaint.color = Color.argb((112 * reveal).toInt(), 255, 247, 218)
            shinePaint.strokeWidth = (spacing * 0.075f).coerceAtLeast(1.0f)
            bubbleRect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            canvas.drawArc(bubbleRect, 205f, 66f, false, shinePaint)
            fillPaint.color = Color.argb((92 * reveal).toInt(), 255, 255, 255)
            canvas.drawCircle(cx - r * 0.42f, cy - r * 0.46f, r * 0.075f, fillPaint)

            if (b.heldNanos > 0L && b.depth < 20) {
                val progress = b.heldNanos.toFloat() / holdDurationNs
                progressPaint.color = Color.argb(145, 255, 248, 225)
                progressPaint.strokeWidth = (spacing * 0.075f).coerceAtLeast(1.2f)
                bubbleRect.set(cx - r * 1.14f, cy - r * 1.14f, cx + r * 1.14f, cy + r * 1.14f)
                canvas.drawArc(bubbleRect, -90f, progress * 360f, false, progressPaint)
            }
        }

        audio.updateHolds(activeBubbleCount, deepestProgress)
        updateHaptics(activeBubbleCount, deepestLayer)
        postInvalidateOnAnimation()
    }

    private fun isCovered(bubble: Bubble): Boolean {
        for (finger in fingers.values) {
            val dx = bubble.x - finger.x
            val dy = bubble.y - finger.y
            val reach = finger.radius + bubble.radius * 0.72f
            if (dx * dx + dy * dy <= reach * reach) return true
        }
        return false
    }

    private fun deformationAt(x: Float, y: Float, now: Long): Deformation {
        var total = 0f
        var vx = 0f
        var vy = 0f
        val influenceRadius = spacing * 3.0f

        fun addInfluence(px: Float, py: Float, sourceRadius: Float, strength: Float) {
            val dx = x - px
            val dy = y - py
            val d2 = dx * dx + dy * dy
            val range = max(influenceRadius, sourceRadius * 2.6f)
            if (d2 > range * range * 2.5f) return
            val weight = exp((-d2 / (2f * range * range)).toDouble()).toFloat() * strength
            total += weight
            val distance = sqrt(d2).coerceAtLeast(1f)
            vx += dx / distance * weight
            vy += dy / distance * weight
        }

        for (finger in fingers.values) addInfluence(finger.x, finger.y, finger.radius, 1f)
        for (mark in indentMarks) {
            val age = (now - mark.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val fade = (1f - age / 1.65f).coerceIn(0f, 1f)
            addInfluence(mark.x, mark.y, mark.radius, fade * 0.82f)
        }
        val strength = total.coerceIn(0f, 1f)
        if (strength <= 0.005f) return Deformation(0f, 0f, 0f)
        val vectorLength = sqrt(vx * vx + vy * vy)
        val outward = if (vectorLength > 0.001f) spacing * 0.22f * strength / vectorLength.coerceAtLeast(1f) else 0f
        // At the center of the fingertip, a slight downward displacement sells the pressed-in depth.
        val centerWeight = (strength - vectorLength * 0.25f).coerceIn(0f, 1f)
        return Deformation(vx * outward, vy * outward + centerWeight * spacing * 0.12f, strength)
    }

    private fun depthColor(depth: Int): Int = depthColors[depth.coerceIn(0, 20)]

    private fun makeDepthColor(depth: Int): Int {
        // Strong, unmistakable yellow on the surface, then gold/orange/red and deep violet.
        val hues = floatArrayOf(
            53f, 46f, 37f, 28f, 19f, 10f, 2f, 350f, 338f, 326f,
            314f, 302f, 292f, 284f, 278f, 274f, 272f, 270f, 268f, 267f, 266f
        )
        val fraction = (depth / 20f).coerceIn(0f, 1f)
        val saturation = (0.88f + 0.08f * fraction).coerceAtMost(0.98f)
        val value = 1f - 0.76f * fraction
        return Color.HSVToColor(floatArrayOf(hues[depth.coerceIn(0, 20)], saturation, value))
    }

    private fun completeBubble(index: Int, now: Long) {
        val bubble = bubbles.getOrNull(index) ?: return
        if (bubble.depth >= 20 || bubble.heldNanos < holdDurationNs) return
        bubble.depth++
        bubble.revealStartNs = now
        bubble.heldNanos = 0L
        audio.playPop()
        // Keep the finger contact active: it can continue pressing through the newly revealed layer.
    }

    private fun fingerRadius(event: MotionEvent, pointerIndex: Int): Float {
        val minimum = 19f * density
        val maximum = 34f * density
        val reported = event.getTouchMajor(pointerIndex) * 0.46f
        return if (reported.isFinite() && reported > 0f) reported.coerceIn(minimum, maximum) else 24f * density
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val p = event.actionIndex
                val id = event.getPointerId(p)
                val corner = 64f * density
                val inSettingsCorner = event.getX(p) >= width - corner && event.getY(p) <= corner
                if (!inSettingsCorner) {
                    fingers[id] = Finger(event.getX(p), event.getY(p), fingerRadius(event, p))
                    performClick()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (p in 0 until event.pointerCount) {
                    val id = event.getPointerId(p)
                    if (fingers.containsKey(id)) {
                        fingers[id] = Finger(event.getX(p), event.getY(p), fingerRadius(event, p))
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val p = event.actionIndex
                val id = event.getPointerId(p)
                fingers.remove(id)?.let { finger ->
                    indentMarks += IndentMark(finger.x, finger.y, finger.radius, System.nanoTime())
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) fingers.clear()
                if (fingers.isEmpty()) vibration?.cancel()
            }
            MotionEvent.ACTION_CANCEL -> {
                val now = System.nanoTime()
                fingers.values.forEach { indentMarks += IndentMark(it.x, it.y, it.radius, now) }
                fingers.clear()
                vibration?.cancel()
            }
        }
        invalidate()
        return true
    }

    private fun updateHaptics(activeCount: Int, deepestLayer: Int) {
        if (activeCount <= 0 || deepestLayer <= 0) {
            vibration?.cancel()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastHapticMs >= 190L) {
            lastHapticMs = now
            val amplitude = (18 + deepestLayer * 2).coerceIn(18, 76)
            runCatching { pulseVibration(amplitude) }
        }
    }

    @Suppress("DEPRECATION")
    private fun pulseVibration(amplitude: Int) {
        if (Build.VERSION.SDK_INT >= 26) vibration?.vibrate(VibrationEffect.createOneShot(145L, amplitude))
        else vibration?.vibrate(145L)
    }

    @Suppress("DEPRECATION")
    private fun obtainVibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    /** Hidden, unobtrusive controls: press and hold the top-right corner. */
    private fun showSettings() {
        val d = density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), (8 * d).toInt())
        }
        fun addControl(label: String, initial: Int, onChange: (Int) -> Unit) {
            layout.addView(TextView(context).apply { text = label; textSize = 14f })
            layout.addView(SeekBar(context).apply {
                max = 100
                progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { onChange(progress) }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            })
        }
        addControl("Ambient music", (audio.ambientVolume * 100).toInt()) { audio.ambientVolume = it / 100f * 0.55f }
        addControl("Bubble air and pop", (audio.hissVolume * 100).toInt()) { audio.hissVolume = it / 100f * 0.75f }
        AlertDialog.Builder(context).setTitle("Quiet settings").setView(layout).setPositiveButton("Done", null).show()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
