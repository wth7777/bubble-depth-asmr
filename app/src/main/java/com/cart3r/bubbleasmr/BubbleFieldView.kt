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

/** Dense layered bubble field. Each grid cell owns a stack of 21 individually colored bubbles. */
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

    // rx/ry describe a fingertip contact ellipse, deliberately larger than Android's
    // sometimes unreliable getTouchMajor() report on capacitive screens.
    private data class Finger(val x: Float, val y: Float, val rx: Float, val ry: Float)
    private data class IndentMark(val x: Float, val y: Float, val rx: Float, val ry: Float, val createdNs: Long)
    private data class Deformation(val dx: Float, val dy: Float, val strength: Float)

    private val bubbles = ArrayList<Bubble>(1100)
    private val fingers = LinkedHashMap<Int, Finger>(5)
    private val indentMarks = ArrayList<IndentMark>(8)
    private val vibration: Vibrator? = obtainVibrator()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleRect = RectF()
    private val depthColors = IntArray(21) { makeDepthColor(it) }
    private var spacing = 0f
    private var radius = 0f
    private var lastFrameNs = 0L
    private var lastHapticMs = 0L
    private val holdDurationNs = 5_000_000_000L
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onLongPress(e: MotionEvent) {
            val corner = 64f * density
            if (e.x >= width - corner && e.y <= corner) showSettings()
        }
    })
    private val indentDurationNs = 2_500_000_000L
    private val density get() = resources.displayMetrics.density

    init {
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isFocusable = true
        isClickable = true
    }

    fun setAudioEngine(engine: AsmrAudioEngine) { audio = engine }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        backgroundPaint.shader = android.graphics.LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Color.rgb(8, 7, 19), Color.rgb(25, 10, 28), Color.rgb(7, 8, 19)),
            null, android.graphics.Shader.TileMode.CLAMP
        )
        createField(w.toFloat(), h.toFloat())
    }

    private fun createField(w: Float, h: Float) {
        bubbles.clear(); fingers.clear(); indentMarks.clear()
        spacing = (min(w, h) / if (w > h) 22f else 21f).coerceIn(16f * density, 23f * density)
        radius = spacing * 0.43f
        val cols = (w / spacing).toInt().coerceAtLeast(1)
        val rows = (h / spacing).toInt().coerceAtLeast(1)
        val startX = (w - (cols - 1) * spacing) * 0.5f
        val startY = (h - (rows - 1) * spacing) * 0.5f
        var seed = 0x4C41524D
        for (row in 0 until rows) for (col in 0 until cols) {
            seed = seed * 1664525 + 1013904223
            val phase = ((seed ushr 8) and 0xFFFF) / 65535f * (2f * PI.toFloat())
            val stagger = if (row % 2 == 0) 0f else spacing * 0.20f
            bubbles += Bubble(startX + col * spacing + stagger, startY + row * spacing, phase, radius)
        }
        lastFrameNs = 0L
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0L else (now - lastFrameNs).coerceIn(0L, 50_000_000L)
        lastFrameNs = now
        var activeBubbleCount = 0
        var deepestProgress = 0f
        var deepestLayer = 0

        // The finger stays latched to the field. After a layer pops, the next layer
        // inherits the same contact and immediately begins its own five-second hold.
        for (i in bubbles.indices) {
            val b = bubbles[i]
            if (isCovered(b)) {
                activeBubbleCount++
                deepestLayer = max(deepestLayer, b.depth)
                if (b.depth < 20) {
                    b.heldNanos = (b.heldNanos + dt).coerceAtMost(holdDurationNs)
                    deepestProgress = max(deepestProgress, b.heldNanos.toFloat() / holdDurationNs)
                    if (b.heldNanos >= holdDurationNs) completeBubble(b, now)
                }
            }
        }

        indentMarks.removeAll { now - it.createdNs > indentDurationNs }
        val elapsed = now / 1_000_000_000.0
        for (b in bubbles) {
            val bob = sin(elapsed * 0.34 + b.phase).toFloat() * spacing * 0.045f
            val sway = cos(elapsed * 0.22 + b.phase * 1.7).toFloat() * spacing * 0.035f
            val pulse = 1f + sin(elapsed * 0.48 + b.phase).toFloat() * 0.009f
            val reveal = if (b.revealStartNs == 0L) 1f else ((now - b.revealStartNs) / 520_000_000f).coerceIn(0f, 1f)
            val baseX = b.x + sway
            val baseY = b.y + bob
            val deform = deformationAt(baseX, baseY, now)
            val cx = baseX + deform.dx
            val cy = baseY + deform.dy
            val r = b.radius * pulse * (0.78f + 0.22f * reveal) * (1f - deform.strength * 0.20f)

            // Four real, differently colored bubbles are rendered behind every cell.
            // Pressing shifts the front layer down and spreads neighbors, exposing these layers.
            for (layer in 3 downTo 1) {
                val d = (b.depth + layer).coerceAtMost(20)
                val offsetX = spacing * (0.035f * layer) + deform.dx * (0.18f * layer)
                val offsetY = spacing * (0.115f * layer) + deform.dy * (0.22f * layer)
                val backR = r * (1f - layer * 0.075f)
                drawBubble(canvas, cx + offsetX, cy + offsetY, backR, depthColors[d],
                    ((118 - layer * 13) * reveal).toInt(), 150 - layer * 9, false)
            }

            // Surface bubble: saturated tint and a bright rim keep yellow from washing to grey.
            drawBubble(canvas, cx, cy, r, depthColors[b.depth], (188 * reveal).toInt(), (244 * reveal).toInt(), true)

            if (b.heldNanos > 0L && b.depth < 20) {
                progressPaint.color = Color.argb(175, 255, 255, 235)
                progressPaint.strokeWidth = (spacing * 0.055f).coerceAtLeast(1.2f)
                bubbleRect.set(cx - r * 1.12f, cy - r * 1.12f, cx + r * 1.12f, cy + r * 1.12f)
                canvas.drawArc(bubbleRect, -90f, b.heldNanos.toFloat() / holdDurationNs * 360f, false, progressPaint)
            }
        }

        audio.updateHolds(activeBubbleCount, deepestProgress)
        updateHaptics(activeBubbleCount, deepestLayer)
        postInvalidateOnAnimation()
    }

    private fun drawBubble(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillAlpha: Int, edgeAlpha: Int, shine: Boolean) {
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = Color.argb(fillAlpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(cx, cy, r, fillPaint)
        edgePaint.color = Color.argb(edgeAlpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        edgePaint.strokeWidth = (spacing * 0.052f).coerceAtLeast(1f)
        canvas.drawCircle(cx, cy, r, edgePaint)
        if (shine) {
            shinePaint.color = Color.argb(155, 255, 250, 225)
            shinePaint.strokeWidth = (spacing * 0.065f).coerceAtLeast(1f)
            bubbleRect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            canvas.drawArc(bubbleRect, 205f, 66f, false, shinePaint)
            fillPaint.color = Color.argb(165, 255, 255, 245)
            canvas.drawCircle(cx - r * 0.40f, cy - r * 0.43f, r * 0.075f, fillPaint)
        }
    }

    private fun isCovered(b: Bubble): Boolean {
        for (f in fingers.values) {
            val dx = (b.x - f.x) / f.rx
            val dy = (b.y - f.y) / f.ry
            // Expand the ellipse by the bubble radius so every bubble actually under
            // the fingertip footprint participates, not only its center point.
            val pad = b.radius * 0.82f / min(f.rx, f.ry).coerceAtLeast(1f)
            if (dx * dx + dy * dy <= (1f + pad) * (1f + pad)) return true
        }
        return false
    }

    private fun deformationAt(x: Float, y: Float, now: Long): Deformation {
        var strength = 0f
        var vx = 0f
        var vy = 0f
        val range = spacing * 2.55f
        fun add(px: Float, py: Float, rx: Float, ry: Float, amount: Float) {
            val dx = x - px; val dy = y - py
            val rangeX = max(range, rx * 1.7f)
            val rangeY = max(range, ry * 1.7f)
            val nx = dx / rangeX; val ny = dy / rangeY
            val d2 = nx * nx + ny * ny
            if (d2 > 2.2f) return
            val weight = exp((-d2 * 0.5f).toDouble()).toFloat() * amount
            strength += weight
            val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
            vx += dx / dist * weight
            vy += dy / dist * weight
        }
        fingers.values.forEach { add(it.x, it.y, it.rx, it.ry, 1f) }
        indentMarks.forEach {
            val age = (now - it.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val fade = (1f - age / (indentDurationNs / 1_000_000_000f)).coerceIn(0f, 1f)
            add(it.x, it.y, it.rx, it.ry, fade * 0.88f)
        }
        val s = strength.coerceIn(0f, 1.35f) / 1.35f
        if (s < 0.004f) return Deformation(0f, 0f, 0f)
        val vlen = sqrt(vx * vx + vy * vy)
        val outward = if (vlen > 0.001f) spacing * 0.34f * s / vlen.coerceAtLeast(1f) else 0f
        // Stronger downward displacement creates a visible bowl; neighbors fan outward.
        return Deformation(vx * outward, vy * outward + spacing * 0.34f * s, s)
    }

    private fun makeDepthColor(depth: Int): Int {
        // Explicit palette with high saturation and value. Surface yellow is deliberately vivid.
        val colors = intArrayOf(
            Color.rgb(255, 226, 35), Color.rgb(255, 195, 28), Color.rgb(255, 157, 22),
            Color.rgb(255, 116, 18), Color.rgb(250, 78, 22), Color.rgb(239, 45, 35),
            Color.rgb(220, 30, 65), Color.rgb(203, 25, 100), Color.rgb(183, 24, 133),
            Color.rgb(158, 24, 158), Color.rgb(135, 25, 174), Color.rgb(112, 24, 179),
            Color.rgb(91, 22, 164), Color.rgb(72, 19, 139), Color.rgb(57, 17, 111),
            Color.rgb(43, 14, 84), Color.rgb(34, 12, 66), Color.rgb(26, 10, 51),
            Color.rgb(20, 8, 39), Color.rgb(15, 7, 29), Color.rgb(10, 5, 20)
        )
        return colors[depth.coerceIn(0, 20)]
    }

    private fun completeBubble(b: Bubble, now: Long) {
        if (b.depth >= 20 || b.heldNanos < holdDurationNs) return
        b.depth++
        b.revealStartNs = now
        b.heldNanos = 0L
        audio.playPop()
        // Do not remove the finger or require a new DOWN event. The next layer is
        // immediately eligible and will pop after another five seconds of continuous hold.
    }

    private fun fingerContact(event: MotionEvent, index: Int): Finger {
        val minRadius = max(42f * density, spacing * 0.92f)
        val maxRadius = spacing * 1.42f
        val major = event.getTouchMajor(index).takeIf { it.isFinite() && it > 0f }?.times(0.66f) ?: 0f
        val minor = event.getTouchMinor(index).takeIf { it.isFinite() && it > 0f }?.times(0.66f) ?: 0f
        val rx = max(minRadius, major).coerceAtMost(maxRadius)
        val ry = max(minRadius * 0.88f, minor).coerceAtMost(maxRadius)
        return Finger(event.getX(index), event.getY(index), rx, ry)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val p = event.actionIndex
                val corner = 64f * density
                if (!(event.getX(p) >= width - corner && event.getY(p) <= corner)) {
                    fingers[event.getPointerId(p)] = fingerContact(event, p)
                    performClick()
                }
            }
            MotionEvent.ACTION_MOVE -> for (p in 0 until event.pointerCount) {
                val id = event.getPointerId(p)
                if (fingers.containsKey(id)) fingers[id] = fingerContact(event, p)
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val p = event.actionIndex
                val id = event.getPointerId(p)
                fingers.remove(id)?.let { indentMarks += IndentMark(it.x, it.y, it.rx, it.ry, System.nanoTime()) }
                if (fingers.isEmpty()) vibration?.cancel()
            }
            MotionEvent.ACTION_CANCEL -> {
                val now = System.nanoTime()
                fingers.values.forEach { indentMarks += IndentMark(it.x, it.y, it.rx, it.ry, now) }
                fingers.clear(); vibration?.cancel()
            }
        }
        invalidate()
        return true
    }

    private fun updateHaptics(activeCount: Int, deepestLayer: Int) {
        if (activeCount <= 0 || deepestLayer <= 0) { vibration?.cancel(); return }
        val now = SystemClock.elapsedRealtime()
        if (now - lastHapticMs >= 235L) {
            lastHapticMs = now
            val amplitude = (12 + deepestLayer * 2).coerceIn(12, 62)
            runCatching { pulseVibration(amplitude) }
        }
    }

    @Suppress("DEPRECATION")
    private fun pulseVibration(amplitude: Int) {
        if (Build.VERSION.SDK_INT >= 26) vibration?.vibrate(VibrationEffect.createOneShot(105L, amplitude))
        else vibration?.vibrate(105L)
    }

    @Suppress("DEPRECATION")
    private fun obtainVibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    private fun showSettings() {
        val d = density
        val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding((22*d).toInt(), (12*d).toInt(), (22*d).toInt(), (8*d).toInt()) }
        fun addControl(label: String, initial: Int, onChange: (Int) -> Unit) {
            layout.addView(TextView(context).apply { text = label; textSize = 14f })
            layout.addView(SeekBar(context).apply {
                max = 100; progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { onChange(progress) }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            })
        }
        addControl("Ambient music", (audio.ambientVolume / 0.85f * 100).toInt()) { audio.ambientVolume = it / 100f * 0.85f }
        addControl("Bubble air and pop", (audio.hissVolume * 100).toInt()) { audio.hissVolume = it / 100f * 0.75f }
        AlertDialog.Builder(context).setTitle("Quiet settings").setView(layout).setPositiveButton("Done", null).show()
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
