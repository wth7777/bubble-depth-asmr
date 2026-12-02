package com.cart3r.bubbleasmr

import android.content.Context
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.view.GestureDetector
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.min

/** Hardware-accelerated renderer and multi-touch state machine for a dense, layered bubble field. */
class BubbleFieldView(context: Context, private var audio: AsmrAudioEngine) : View(context) {
    private data class Bubble(
        val x: Float,
        val y: Float,
        val phase: Float,
        val radius: Float,
        var depth: Int = 0,
        var heldNanos: Long = 0L,
        var completed: Boolean = false,
        var revealStartNs: Long = 0L
    )

    private val bubbles = ArrayList<Bubble>(1100)
    private val pointerToBubble = HashMap<Int, Int>(5)
    private val occupiedBubbles = HashSet<Int>()
    private val vibration: Vibrator? = obtainVibrator()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleRect = RectF()
    private val depthColors = IntArray(21) { depth -> makeDepthColor(depth) }
    private var backgroundShader: android.graphics.Shader? = null

    private var spacing = 0f
    private var radius = 0f
    private var lastFrameNs = 0L
    private var lastHapticMs = 0L
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onLongPress(e: MotionEvent) {
            val corner = 64f * resources.displayMetrics.density
            if (e.x >= width - corner && e.y <= corner) showSettings()
        }
    })
    private val holdDurationNs = 10_000_000_000L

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
            intArrayOf(Color.rgb(8, 8, 20), Color.rgb(20, 10, 31), Color.rgb(7, 8, 18)),
            null, android.graphics.Shader.TileMode.CLAMP
        )
        backgroundPaint.shader = backgroundShader
        createField(w.toFloat(), h.toFloat())
    }

    private fun createField(w: Float, h: Float) {
        bubbles.clear()
        val density = resources.displayMetrics.density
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
        drawBackground(canvas, w, h)
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0L else (now - lastFrameNs).coerceIn(0L, 50_000_000L)
        lastFrameNs = now

        // Progress is advanced only for bubbles currently attached to a live pointer.
        val activeIndices = pointerToBubble.values.toSet()
        for (index in activeIndices) {
            val bubble = bubbles.getOrNull(index) ?: continue
            if (!bubble.completed) {
                bubble.heldNanos = (bubble.heldNanos + dt).coerceAtMost(holdDurationNs)
                if (bubble.heldNanos >= holdDurationNs) completeBubble(index)
            }
        }

        val elapsed = now / 1_000_000_000.0
        for (index in bubbles.indices) {
            val b = bubbles[index]
            val bob = sin(elapsed * 0.34 + b.phase).toFloat() * spacing * 0.055f
            val sway = cos(elapsed * 0.22 + b.phase * 1.7).toFloat() * spacing * 0.045f
            val pulse = 1f + sin(elapsed * 0.48 + b.phase).toFloat() * 0.012f
            val reveal = if (b.revealStartNs == 0L) 1f else ((now - b.revealStartNs) / 520_000_000f).coerceIn(0f, 1f)
            val revealScale = 0.82f + 0.18f * reveal
            val cx = b.x + sway
            val cy = b.y + bob - (1f - reveal) * spacing * 0.28f
            val r = b.radius * pulse * revealScale
            val color = depthColor(b.depth)

            fillPaint.color = Color.argb((25 * reveal).toInt(), Color.red(color), Color.green(color), Color.blue(color))
            fillPaint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, r, fillPaint)

            edgePaint.color = Color.argb((88 * reveal).toInt(), Color.red(color), Color.green(color), Color.blue(color))
            edgePaint.strokeWidth = (spacing * 0.045f).coerceAtLeast(0.7f)
            canvas.drawCircle(cx, cy, r, edgePaint)

            // Small, offset crescent highlight gives the translucent soap-film impression.
            shinePaint.color = Color.argb((82 * reveal).toInt(), 238, 242, 255)
            shinePaint.strokeWidth = (spacing * 0.075f).coerceAtLeast(0.9f)
            bubbleRect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            canvas.drawArc(bubbleRect, 205f, 66f, false, shinePaint)
            fillPaint.color = Color.argb((65 * reveal).toInt(), 255, 255, 255)
            canvas.drawCircle(cx - r * 0.42f, cy - r * 0.46f, r * 0.075f, fillPaint)

            if (b.heldNanos > 0L && !b.completed) {
                val progress = b.heldNanos.toFloat() / holdDurationNs
                progressPaint.color = Color.argb(160, 255, 255, 255)
                progressPaint.strokeWidth = (spacing * 0.085f).coerceAtLeast(1.2f)
                bubbleRect.set(cx - r * 1.14f, cy - r * 1.14f, cx + r * 1.14f, cy + r * 1.14f)
                canvas.drawArc(bubbleRect, -90f, progress * 360f, false, progressPaint)
            }
        }
        updateAudioAndHaptics()
        postInvalidateOnAnimation()
    }

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        // Cached gradient: no shader allocation on animation frames.
        canvas.drawRect(0f, 0f, w, h, backgroundPaint)
    }

    /** Surface is golden yellow; each successively revealed depth shifts toward black-violet. */
    private fun depthColor(depth: Int): Int = depthColors[depth.coerceIn(0, 20)]

    private fun makeDepthColor(depth: Int): Int {
        val hues = floatArrayOf(52f, 42f, 30f, 18f, 7f, 350f, 326f, 304f, 286f, 276f, 270f)
        val hue = if (depth < hues.size) hues[depth] else 270f
        val fraction = (depth / 19f).coerceIn(0f, 1f)
        val saturation = 0.58f + 0.30f * fraction
        val value = 1f - 0.66f * fraction
        return Color.HSVToColor(floatArrayOf(hue, saturation, value))
    }

    private fun completeBubble(index: Int) {
        val bubble = bubbles.getOrNull(index) ?: return
        if (bubble.completed) return
        bubble.completed = true
        bubble.depth = (bubble.depth + 1).coerceAtMost(20)
        bubble.revealStartNs = System.nanoTime()
        bubble.heldNanos = 0L
        audio.playPop()
        // Remove any pointer still attached to the popped surface. A fresh touch is needed
        // to begin working on the newly revealed layer.
        val owners = pointerToBubble.filterValues { it == index }.keys.toList()
        owners.forEach { pointerToBubble.remove(it) }
        occupiedBubbles.remove(index)
        bubble.completed = false
    }

    private fun findBubble(x: Float, y: Float): Int {
        var best = -1
        var bestDistance = Float.MAX_VALUE
        for (i in bubbles.indices) {
            val b = bubbles[i]
            val dx = x - b.x
            val dy = y - b.y
            val d2 = dx * dx + dy * dy
            val hit = b.radius * b.radius * 1.18f
            if (d2 <= hit && d2 < bestDistance) { best = i; bestDistance = d2 }
        }
        return best
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val p = event.actionIndex
                val id = event.getPointerId(p)
                val corner = 64f * resources.displayMetrics.density
                val inSettingsCorner = event.getX(p) >= width - corner && event.getY(p) <= corner
                val index = if (inSettingsCorner) -1 else findBubble(event.getX(p), event.getY(p))
                if (index >= 0 && index !in occupiedBubbles && !bubbles[index].completed) {
                    pointerToBubble[id] = index
                    occupiedBubbles += index
                    performClick()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                // Moving outside the original collider pauses that bubble; it never silently
                // transfers progress to a neighboring bubble.
                val ids = pointerToBubble.keys.toList()
                for (id in ids) {
                    val p = (0 until event.pointerCount).firstOrNull { event.getPointerId(it) == id } ?: continue
                    val index = pointerToBubble[id] ?: continue
                    val b = bubbles[index]
                    val dx = event.getX(p) - b.x
                    val dy = event.getY(p) - b.y
                    if (dx * dx + dy * dy > b.radius * b.radius * 1.18f) {
                        pointerToBubble.remove(id)
                        occupiedBubbles.remove(index)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val p = event.actionIndex
                val id = event.getPointerId(p)
                pointerToBubble.remove(id)?.let { occupiedBubbles.remove(it) }
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    pointerToBubble.clear()
                    occupiedBubbles.clear()
                }
                if (pointerToBubble.isEmpty()) vibration?.cancel()
            }
        }
        updateAudioAndHaptics()
        invalidate()
        return true
    }

    private fun updateAudioAndHaptics() {
        val active = pointerToBubble.values.mapNotNull { bubbles.getOrNull(it) }
        val deepestProgress = active.maxOfOrNull { it.heldNanos.toFloat() / holdDurationNs } ?: 0f
        audio.updateHolds(active.size, deepestProgress)
        val hapticDepth = active.maxOfOrNull { it.depth } ?: 0
        if (hapticDepth <= 0 || active.isEmpty()) {
            vibration?.cancel()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastHapticMs >= 185L) {
            lastHapticMs = now
            val amplitude = (18 + hapticDepth * 2).coerceIn(18, 72)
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
        val density = resources.displayMetrics.density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * density).toInt(), (12 * density).toInt(), (22 * density).toInt(), (8 * density).toInt())
        }
        fun addControl(label: String, initial: Int, onChange: (Int) -> Unit) {
            layout.addView(TextView(context).apply { text = label; textSize = 14f })
            layout.addView(SeekBar(context).apply {
                max = 100
                progress = initial
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { onChange(progress) }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            })
        }
        addControl("Ambient music", (audio.ambientVolume * 100).toInt()) { audio.ambientVolume = it / 100f * 0.45f }
        addControl("Bubble hiss and pop", (audio.hissVolume * 100).toInt()) { audio.hissVolume = it / 100f * 0.75f }
        AlertDialog.Builder(context)
            .setTitle("Quiet settings")
            .setView(layout)
            .setPositiveButton("Done", null)
            .show()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
