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

enum class BubbleColorMode { OPAL, RAINBOW_DRIFT, DARK_TOUCH_GLOW, NEON }

/** Dense layered bubble field. Each grid cell owns a stack of 21 individually colored bubbles. */
class BubbleFieldView(context: Context, private var audio: AsmrAudioEngine) : View(context) {
    private data class Bubble(
        val x: Float,
        val y: Float,
        val phase: Float,
        val radius: Float,
        var depth: Int = 0,
        var heldNanos: Long = 0L,
        var revealStartNs: Long = 0L,
        var glowUntilNs: Long = 0L
    )

    // rx/ry describe a fingertip contact ellipse, deliberately larger than Android's
    // sometimes unreliable getTouchMajor() report on capacitive screens.
    private data class Finger(val x: Float, val y: Float, val rx: Float, val ry: Float)
    private data class IndentMark(val x: Float, val y: Float, val rx: Float, val ry: Float, val createdNs: Long)
    private data class WaterRipple(val x: Float, val y: Float, val createdNs: Long, val strength: Float)
    private data class Deformation(val dx: Float, val dy: Float, val strength: Float)
    private data class WaterMotion(val dx: Float, val dy: Float)

    private val bubbles = ArrayList<Bubble>(1100)
    private val fingers = LinkedHashMap<Int, Finger>(5)
    private val indentMarks = ArrayList<IndentMark>(8)
    private val waterRipples = ArrayList<WaterRipple>(3)
    private val rippleRandom = kotlin.random.Random(0x51A7E)
    private var nextRippleNs = 0L
    private val vibration: Vibrator? = obtainVibrator()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleRect = RectF()
    private val depthColors = IntArray(21) { makeDepthColor(it) }
    @Volatile private var colorMode: BubbleColorMode = BubbleColorMode.OPAL
    private var spacing = 0f
    private var radius = 0f
    private var lastFrameNs = 0L
    private var lastHapticMs = 0L
    private val holdDurationNs = 2_000_000_000L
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
    fun setColorMode(mode: BubbleColorMode) {
        if (colorMode != mode) {
            colorMode = mode
            updateBackground()
            postInvalidateOnAnimation()
        }
    }

    private fun updateBackground() {
        val colors = when (colorMode) {
            BubbleColorMode.OPAL -> intArrayOf(Color.rgb(8, 7, 19), Color.rgb(25, 10, 28), Color.rgb(7, 8, 19))
            BubbleColorMode.RAINBOW_DRIFT -> intArrayOf(Color.rgb(8, 7, 19), Color.rgb(25, 10, 28), Color.rgb(7, 8, 19))
            BubbleColorMode.DARK_TOUCH_GLOW -> intArrayOf(Color.rgb(1, 2, 7), Color.rgb(3, 5, 14), Color.rgb(1, 2, 7))
            BubbleColorMode.NEON -> intArrayOf(Color.rgb(2, 4, 15), Color.rgb(8, 4, 25), Color.rgb(2, 4, 15))
        }
        backgroundPaint.shader = android.graphics.LinearGradient(
            0f, 0f, width.toFloat().coerceAtLeast(1f), height.toFloat().coerceAtLeast(1f),
            colors, null, android.graphics.Shader.TileMode.CLAMP
        )
    }

    private fun colorFor(bubble: Bubble, depth: Int, now: Long): Int {
        if (colorMode == BubbleColorMode.OPAL) return depthColors[depth.coerceIn(0, 20)]
        val horizontalHue = (bubble.x / width.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f) * 360f
        val hue = (horizontalHue + depth * (360f / 20f)) % 360f
        if (colorMode == BubbleColorMode.DARK_TOUCH_GLOW) {
            val lit = isCovered(bubble) || now < bubble.glowUntilNs
            if (!lit) return Color.rgb(5, 7, 15)
            return Color.HSVToColor(floatArrayOf(hue, 0.72f, 1f))
        }
        val saturation = if (colorMode == BubbleColorMode.NEON) 1f else 0.56f
        val value = if (colorMode == BubbleColorMode.NEON) 1f else 0.96f
        return Color.HSVToColor(floatArrayOf(hue, saturation, value))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBackground()
        createField(w.toFloat(), h.toFloat())
    }

    private fun createField(w: Float, h: Float) {
        bubbles.clear(); fingers.clear(); indentMarks.clear(); waterRipples.clear()
        nextRippleNs = System.nanoTime() + 7_000_000_000L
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
        // inherits the same contact and immediately begins its own two-second hold.
        for (i in bubbles.indices) {
            val b = bubbles[i]
            if (isCovered(b)) {
                b.glowUntilNs = now + 1_500_000_000L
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
        scheduleWaterRipples(now)
        waterRipples.removeAll { now - it.createdNs > 5_800_000_000L }
        val elapsed = now / 1_000_000_000.0
        drawWaterRipples(canvas, now)
        for (b in bubbles) {
            // Gentle buoyancy: slow, low-amplitude drift with neighboring bubbles
            // sharing part of the same wave so the field feels supported by water.
            val bob = sin(elapsed * 0.19 + b.phase).toFloat() * spacing * 0.035f
            val sway = cos(elapsed * 0.13 + b.phase * 1.35).toFloat() * spacing * 0.027f
            val water = waterMotionAt(b.x, b.y, b.phase, now, elapsed)
            val pulse = 1f + sin(elapsed * 0.31 + b.phase).toFloat() * 0.006f
            val reveal = if (b.revealStartNs == 0L) 1f else ((now - b.revealStartNs) / 520_000_000f).coerceIn(0f, 1f)
            val baseX = b.x + sway + water.dx
            val baseY = b.y + bob + water.dy
            val deform = deformationAt(baseX, baseY, now)
            val cx = baseX + deform.dx
            val cy = baseY + deform.dy
            val r = b.radius * pulse * (0.78f + 0.22f * reveal) * (1f - deform.strength * 0.20f)
            val touchedGlow = isCovered(b) || now < b.glowUntilNs
            val surfaceColor = colorFor(b, b.depth, now)

            if ((colorMode == BubbleColorMode.NEON || (colorMode == BubbleColorMode.DARK_TOUCH_GLOW && touchedGlow)) &&
                (colorMode == BubbleColorMode.NEON || touchedGlow)) {
                val glowColor = if (colorMode == BubbleColorMode.NEON) surfaceColor else Color.rgb(Color.red(surfaceColor), Color.green(surfaceColor), Color.blue(surfaceColor))
                shadowPaint.style = Paint.Style.STROKE
                shadowPaint.color = Color.argb(if (colorMode == BubbleColorMode.NEON) 48 else 34, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
                shadowPaint.strokeWidth = spacing * if (colorMode == BubbleColorMode.NEON) 0.30f else 0.22f
                canvas.drawCircle(cx, cy, r * 1.13f, shadowPaint)
                shadowPaint.color = Color.argb(if (colorMode == BubbleColorMode.NEON) 78 else 55, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
                shadowPaint.strokeWidth = spacing * 0.10f
                canvas.drawCircle(cx, cy, r * 1.08f, shadowPaint)
            }

            // Three translucent colored layers sit behind the surface, like overlapping
            // soap-film bubbles. Their low fill alpha lets the dark background show through.
            for (layer in 3 downTo 1) {
                val d = (b.depth + layer).coerceAtMost(20)
                val offsetX = spacing * (0.040f * layer) + deform.dx * (0.18f * layer)
                val offsetY = spacing * (0.125f * layer) + deform.dy * (0.22f * layer)
                val backR = r * (1f - layer * 0.065f)
                drawBubble(canvas, cx + offsetX, cy + offsetY, backR, colorFor(b, d, now),
                    ((48 - layer * 7) * reveal).toInt(), 78 - layer * 10, false)
            }

            // Soft opal/champagne surface tint with a translucent fill and readable glass rim.
            drawBubble(canvas, cx, cy, r, surfaceColor,
                (if (colorMode == BubbleColorMode.DARK_TOUCH_GLOW && !touchedGlow) 12f else 88f * reveal).toInt(),
                (if (colorMode == BubbleColorMode.DARK_TOUCH_GLOW && !touchedGlow) 28 else 152 * reveal).toInt(),
                colorMode != BubbleColorMode.DARK_TOUCH_GLOW || touchedGlow)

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
            shinePaint.color = Color.argb(112, 255, 250, 235)
            shinePaint.strokeWidth = (spacing * 0.065f).coerceAtLeast(1f)
            bubbleRect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            canvas.drawArc(bubbleRect, 205f, 66f, false, shinePaint)
            fillPaint.color = Color.argb(118, 255, 255, 250)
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
        // Soft opal palette: a restrained champagne surface transitions through
        // apricot, coral, rose, violet, blue, teal and finally deep plum.
        val colors = intArrayOf(
            Color.rgb(239, 213, 126), Color.rgb(238, 185, 133), Color.rgb(231, 147, 128),
            Color.rgb(215, 119, 145), Color.rgb(194, 105, 164), Color.rgb(166, 101, 184),
            Color.rgb(135, 100, 190), Color.rgb(109, 104, 184), Color.rgb(91, 116, 174),
            Color.rgb(77, 133, 160), Color.rgb(69, 145, 139), Color.rgb(76, 151, 117),
            Color.rgb(108, 151, 98), Color.rgb(139, 143, 86), Color.rgb(147, 118, 80),
            Color.rgb(132, 89, 91), Color.rgb(111, 68, 105), Color.rgb(86, 51, 102),
            Color.rgb(61, 38, 83), Color.rgb(38, 25, 60), Color.rgb(18, 13, 31)
        )
        return colors[depth.coerceIn(0, 20)]
    }

    private fun completeBubble(b: Bubble, now: Long) {
        if (b.depth >= 20 || b.heldNanos < holdDurationNs) return
        b.depth++
        b.revealStartNs = now
        b.heldNanos = 0L
        audio.playPop()
        popHaptic()
        // Do not remove the finger or require a new DOWN event. The next layer is
        // immediately eligible and will pop after another two seconds of continuous hold.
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
        val vibrator = vibration
        if (activeCount <= 0 || vibrator?.hasVibrator() != true) {
            vibrator?.cancel()
            lastHapticMs = 0L
            return
        }
        val now = SystemClock.elapsedRealtime()
        // Barely-there at the surface, gradually more distinct toward the deep-purple layers.
        if (now - lastHapticMs >= 280L) {
            lastHapticMs = now
            val depth = deepestLayer.coerceIn(0, 20) / 20f
            val amplitude = (28 + depth * 107f).toInt().coerceIn(28, 135)
            val duration = (24 + depth * 20f).toLong().coerceIn(24L, 44L)
            runCatching { pulseVibration(amplitude, duration) }
        }
    }

    private fun popHaptic() {
        val vibrator = vibration ?: return
        if (!vibrator.hasVibrator()) return
        vibrator.cancel()
        lastHapticMs = SystemClock.elapsedRealtime()
        runCatching {
            if (Build.VERSION.SDK_INT >= 26 && vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createOneShot(52L, 190))
            } else if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(42L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(42L)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pulseVibration(amplitude: Int, durationMs: Long) {
        val vibrator = vibration ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            if (vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255)))
            } else {
                // Short on/off pulses are a more predictable fallback on motors without amplitude control.
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs.coerceAtMost(32L), VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } else vibrator.vibrate(durationMs.coerceAtMost(32L))
    }

    private fun scheduleWaterRipples(now: Long) {
        if (nextRippleNs == 0L) nextRippleNs = now + 7_000_000_000L
        if (now >= nextRippleNs) {
            val margin = spacing * 2f
            val x = margin + rippleRandom.nextFloat() * (width - margin * 2f).coerceAtLeast(1f)
            val y = margin + rippleRandom.nextFloat() * (height - margin * 2f).coerceAtLeast(1f)
            waterRipples += WaterRipple(x, y, now, 0.75f + rippleRandom.nextFloat() * 0.25f)
            while (waterRipples.size > 2) waterRipples.removeAt(0)
            nextRippleNs = now + (15L + rippleRandom.nextInt(0, 11).toLong()) * 1_000_000_000L
        }
    }

    private fun waterMotionAt(x: Float, y: Float, phase: Float, now: Long, elapsed: Double): WaterMotion {
        var dx = sin(elapsed * 0.105 + phase * 1.6).toFloat() * spacing * 0.010f
        var dy = cos(elapsed * 0.12 + phase * 1.1).toFloat() * spacing * 0.012f
        for (ripple in waterRipples) {
            val age = (now - ripple.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val distance = sqrt((x - ripple.x) * (x - ripple.x) + (y - ripple.y) * (y - ripple.y))
            val waveFront = age * spacing * 1.28f
            val normalized = (distance - waveFront) / (spacing * 1.55f)
            val band = exp(-(normalized * normalized).toDouble()).toFloat()
            val fade = exp(-age * 0.24f).toFloat() * ripple.strength
            val wave = sin((distance - waveFront) / spacing * 2.1f) * band * fade
            dy += wave * spacing * 0.052f
            dx += wave * cos(phase) * spacing * 0.014f
        }
        return WaterMotion(dx, dy)
    }

    private fun drawWaterRipples(canvas: Canvas, now: Long) {
        for (ripple in waterRipples) {
            val age = (now - ripple.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val radius = age * spacing * 1.28f
            val alpha = ((1f - age / 5.8f).coerceIn(0f, 1f) * 25f * ripple.strength).toInt()
            if (alpha <= 0) continue
            ripplePaint.color = Color.argb(alpha, 188, 221, 226)
            ripplePaint.strokeWidth = (spacing * 0.025f).coerceAtLeast(0.7f)
            canvas.drawCircle(ripple.x, ripple.y, radius, ripplePaint)
            ripplePaint.color = Color.argb((alpha * 0.55f).toInt(), 188, 221, 226)
            canvas.drawCircle(ripple.x, ripple.y, radius * 0.82f, ripplePaint)
        }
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
