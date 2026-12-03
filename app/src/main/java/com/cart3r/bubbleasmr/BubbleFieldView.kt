package com.cart3r.bubbleasmr

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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


/** Explicit motor test so device vibration can be separated from speaker bass. */
object StillwaterHapticTest {
    @Suppress("DEPRECATION")
    fun run(context: Context): String {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (vibrator == null || !vibrator.hasVibrator()) return "No vibration motor was reported by Android."
        return try {
            vibrator.cancel()
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(
                    longArrayOf(0L, 95L, 70L, 95L, 70L, 150L),
                    intArrayOf(0, 230, 0, 180, 0, 230), -1
                ))
            } else vibrator.vibrate(410L)
            "Motor detected. Amplitude control: ${if (Build.VERSION.SDK_INT >= 26 && vibrator.hasAmplitudeControl()) "supported" else "not supported"}. If you felt nothing, check Android vibration intensity and touch-feedback settings."
        } catch (error: SecurityException) {
            "Android blocked vibration: check the app's VIBRATE permission."
        } catch (error: Throwable) {
            "Vibration test failed: ${error.javaClass.simpleName}."
        }
    }
}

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
    private data class WaterRipple(val x: Float, val y: Float, val dirX: Float, val dirY: Float, val createdNs: Long, val strength: Float)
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
    private val ripplePath = Path()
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
        nextRippleNs = System.nanoTime() + 5_000_000_000L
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
        waterRipples.removeAll { now - it.createdNs > 18_000_000_000L }
        val elapsed = now / 1_000_000_000.0
        val interactionChop = if (activeBubbleCount > 0) (0.22f + deepestProgress * 0.78f).coerceIn(0.22f, 1f) else 0f
        for (b in bubbles) {
            // Gentle buoyancy: slow, low-amplitude drift with neighboring bubbles
            // sharing part of the same wave so the field feels supported by water.
            val bob = sin(elapsed * 0.19 + b.phase).toFloat() * spacing * 0.035f
            val sway = cos(elapsed * 0.13 + b.phase * 1.35).toFloat() * spacing * 0.027f
            val localChop = touchChopAt(b.x, b.y, now)
            val water = waterMotionAt(b.x, b.y, b.phase, now, elapsed, max(interactionChop, localChop))
            val pulse = 1f + sin(elapsed * 0.31 + b.phase).toFloat() * (0.006f + localChop * 0.012f)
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

        drawWaterRipples(canvas, now)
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
            lastHapticMs = 0L
            return
        }
        val now = SystemClock.elapsedRealtime()
        // A short two-part tactile texture is easier to perceive than a tiny single tick.
        // Surface remains gentle; the deepest plum layer is clearly present, never maxed out.
        if (now - lastHapticMs >= 285L) {
            lastHapticMs = now
            val depth = deepestLayer.coerceIn(0, 20) / 20f
            val amplitude = (62f + depth * 112f).toInt().coerceIn(62, 174)
            runCatching { pulseVibration(amplitude, 46L) }
        }
    }

    private fun popHaptic() {
        val vibrator = vibration ?: return
        if (!vibrator.hasVibrator()) return
        lastHapticMs = SystemClock.elapsedRealtime()
        runCatching {
            vibrator.cancel()
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(
                    longArrayOf(0L, 68L, 42L, 48L),
                    intArrayOf(0, 225, 0, 158), -1
                ))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(110L)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pulseVibration(amplitude: Int, durationMs: Long) {
        val vibrator = vibration ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val a = amplitude.coerceIn(1, 255)
            if (vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createWaveform(
                    longArrayOf(0L, durationMs, 34L, 24L),
                    intArrayOf(0, a, 0, (a * 0.62f).toInt().coerceAtLeast(1)), -1
                ))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs.coerceAtMost(55L), VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } else vibrator.vibrate(durationMs.coerceAtMost(55L))
    }

    private fun scheduleWaterRipples(now: Long) {
        if (nextRippleNs == 0L) nextRippleNs = now + 5_000_000_000L
        if (now >= nextRippleNs) {
            val margin = spacing * 2.5f
            val side = rippleRandom.nextInt(5)
            val along = rippleRandom.nextFloat() * (if (side <= 1) height else width).coerceAtLeast(1).toFloat()
            val ripple = when (side) {
                0 -> WaterRipple(-margin, along, 1f, (rippleRandom.nextFloat() - 0.5f) * 0.30f, now, 0.9f)
                1 -> WaterRipple(width + margin, along, -1f, (rippleRandom.nextFloat() - 0.5f) * 0.30f, now, 0.9f)
                2 -> WaterRipple(along, -margin, (rippleRandom.nextFloat() - 0.5f) * 0.30f, 1f, now, 0.9f)
                3 -> WaterRipple(along, height + margin, (rippleRandom.nextFloat() - 0.5f) * 0.30f, -1f, now, 0.9f)
                else -> WaterRipple(-margin, height + margin, 0.72f, -0.69f, now, 1f)
            }
            val length = sqrt(ripple.dirX * ripple.dirX + ripple.dirY * ripple.dirY).coerceAtLeast(0.001f)
            waterRipples += ripple.copy(dirX = ripple.dirX / length, dirY = ripple.dirY / length)
            while (waterRipples.size > 1) waterRipples.removeAt(0)
            nextRippleNs = now + (14L + rippleRandom.nextInt(0, 10).toLong()) * 1_000_000_000L
        }
    }

    private fun touchChopAt(x: Float, y: Float, now: Long): Float {
        var amount = 0f
        for (finger in fingers.values) {
            val dx = (x - finger.x) / (spacing * 3.8f).coerceAtLeast(1f)
            val dy = (y - finger.y) / (spacing * 3.8f).coerceAtLeast(1f)
            amount = max(amount, exp((-(dx * dx + dy * dy) * 0.72f).toDouble()).toFloat())
        }
        for (mark in indentMarks) {
            val age = (now - mark.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val fade = (1f - age / (indentDurationNs / 1_000_000_000f)).coerceIn(0f, 1f)
            val dx = (x - mark.x) / (spacing * 4.4f).coerceAtLeast(1f)
            val dy = (y - mark.y) / (spacing * 4.4f).coerceAtLeast(1f)
            amount = max(amount, exp((-(dx * dx + dy * dy) * 0.68f).toDouble()).toFloat() * fade * 0.72f)
        }
        return amount.coerceIn(0f, 1f)
    }

    private fun waterMotionAt(x: Float, y: Float, phase: Float, now: Long, elapsed: Double, chop: Float): WaterMotion {
        var dx = sin(elapsed * 0.105 + phase * 1.6).toFloat() * spacing * 0.014f
        var dy = cos(elapsed * 0.12 + phase * 1.1).toFloat() * spacing * 0.017f
        val wobble = sin(elapsed * (1.05 + chop * 3.4) + phase * 2.3).toFloat()
        val secondary = cos(elapsed * 1.7 + phase * 1.4).toFloat()
        dy += wobble * spacing * (0.006f + chop * 0.075f)
        dx += secondary * spacing * (0.004f + chop * 0.038f)
        for (ripple in waterRipples) {
            val age = (now - ripple.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val along = (x - ripple.x) * ripple.dirX + (y - ripple.y) * ripple.dirY
            val travel = age * spacing * 4.0f
            val offset = along - travel
            val band = exp(-((offset / (spacing * 1.35f)).toDouble().let { it * it })).toFloat()
            val fade = exp(-age * 0.10f).toFloat() * ripple.strength
            val wave = sin(offset / spacing * 1.85f) * band * fade
            dx += ripple.dirX * wave * spacing * (0.075f + chop * 0.025f)
            dy += ripple.dirY * wave * spacing * (0.075f + chop * 0.025f)
        }
        return WaterMotion(dx, dy)
    }

    private fun drawWaterRipples(canvas: Canvas, now: Long) {
        val halfSpan = sqrt((width * width + height * height).toFloat()) * 0.72f
        for (ripple in waterRipples) {
            val age = (now - ripple.createdNs).coerceAtLeast(0L) / 1_000_000_000f
            val travel = age * spacing * 4.0f
            val centerX = ripple.x + ripple.dirX * travel
            val centerY = ripple.y + ripple.dirY * travel
            val px = -ripple.dirY
            val py = ripple.dirX
            val fade = (1f - age / 18f).coerceIn(0f, 1f)
            if (fade <= 0f) continue
            // A broad, gently irregular travelling crest, with a faint trailing line.
            for (line in 0..1) {
                ripplePath.reset()
                val offset = if (line == 0) 0f else -spacing * 0.72f
                val steps = 28
                for (step in 0..steps) {
                    val u = -halfSpan + (2f * halfSpan * step / steps)
                    val rippleBend = sin(u / spacing * 0.16f + age * 1.1f).toFloat() * spacing * 0.10f
                    val x = centerX + px * u + ripple.dirX * (rippleBend + offset)
                    val y = centerY + py * u + ripple.dirY * (rippleBend + offset)
                    if (step == 0) ripplePath.moveTo(x, y) else ripplePath.lineTo(x, y)
                }
                ripplePaint.color = Color.argb(((if (line == 0) 48f else 24f) * fade).toInt(), 190, 226, 232)
                ripplePaint.strokeWidth = if (line == 0) (spacing * 0.075f).coerceAtLeast(1.2f) else (spacing * 0.045f).coerceAtLeast(0.8f)
                canvas.drawPath(ripplePath, ripplePaint)
            }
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
