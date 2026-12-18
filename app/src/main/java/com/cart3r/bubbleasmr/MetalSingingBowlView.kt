package com.cart3r.bubbleasmr

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.os.Process
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Seven traditional metal singing bowls arranged on an elliptical orbit. The selected
 * instrument is closest in the foreground; touch strikes, rim tracing sings, and swipes rotate.
 * Audio remains independent of the app's existing ASMR engine and sleep-timer group.
 */
class MetalSingingBowlView(context: Context) : View(context) {
    private val instrument = MetalBowlInstrument()
    private val bowls = arrayOf(
        BowlSpec("SMALL", "A2", 0xFFC58B52.toInt(), "BRIGHT"),
        BowlSpec("SMALL-MED", "B2", 0xFFD2A36C.toInt(), "CLEAR"),
        BowlSpec("MEDIUM", "D3", 0xFFB87945.toInt(), "WARM"),
        BowlSpec("MEDIUM-LARGE", "E3", 0xFFD0A06A.toInt(), "BALANCED"),
        BowlSpec("LARGE", "G3", 0xFF9D6844.toInt(), "FULL"),
        BowlSpec("DEEP", "A3", 0xFFB88B5C.toInt(), "DARK"),
        BowlSpec("GRAND", "B3", 0xFFD5B17B.toInt(), "LONG TAIL")
    )
    private val preferences = context.getSharedPreferences("stillwater_preferences", Context.MODE_PRIVATE)
    private var selected = preferences.getInt("metal_selected_bowl", 0).coerceIn(0, 6)
    private var masterVolume = preferences.getFloat("metal_master_volume", 1.0f).coerceIn(0f, 1.5f)
    private var animationStartMs = SystemClock.uptimeMillis()

    private var bowlCx = 0f
    private var bowlCy = 0f
    private var bowlRx = 0f
    private var orbitCx = 0f
    private var orbitCy = 0f
    private var orbitRx = 0f
    private var orbitRy = 0f
    private var rotationStartAngle = 0f
    private var rotationTargetAngle = 0f
    private var rotationStartMs = SystemClock.uptimeMillis()
    private var navTappedIndex = -1
    private var lastHapticAngle = 0.0
    private val orbitAngles = DoubleArray(7)
    private val orbitDepths = FloatArray(7)
    private val orbitDrawOrder = IntArray(7)
    private var sliderLeft = 0f
    private var sliderRight = 0f
    private var sliderY = 0f
    private var volumePointerId = -1
    private var navPointerId = -1
    private var navStartX = 0f
    private var navStartY = 0f
    private var bowlPointerId = -1
    private var rimTouch = false
    private var rimDriveActive = false
    private var previousAngle = 0.0
    private var previousMoveMs = 0L
    private var accumulatedAngle = 0.0
    private var rimStrength = 0f
    private var lastStrikeMs = 0L

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frontVeilPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeCap = Paint.Cap.ROUND }
    private val rimInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x397E9BA6
        strokeWidth = 2f
    }
    private val orbitNodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x667E9BA6 }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF0EEE9.toInt(); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB8C8D0.toInt(); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val sliderTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x667D929C; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND }
    private val sliderFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 5f; strokeCap = Paint.Cap.ROUND }
    private val sliderThumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F1E9.toInt() }
    private val bowlPath = Path()
    private val highlightPath = Path()
    private val innerOval = RectF()
    private val wellOval = RectF()
    private val rimOval = RectF()
    private val rimInnerOval = RectF()

    init {
        contentDescription = "Seven traditional metal singing bowls arranged in an oval. Tap the front bowl to strike, trace its rim to sing, or swipe to rotate the next bowl forward."
        isFocusable = true
        instrument.setMasterVolume(masterVolume)
        rotationStartAngle = (PI * .5 - selected * (2.0 * PI / bowls.size)).toFloat()
        rotationTargetAngle = rotationStartAngle
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        bowlCx = wf * .5f
        bowlCy = hf * .525f
        bowlRx = min(wf * .26f, hf * .125f)
        orbitCx = wf * .5f
        orbitCy = hf * .385f
        orbitRx = wf * .40f
        orbitRy = hf * .14f
        sliderLeft = wf * .22f
        sliderRight = wf * .78f
        sliderY = hf * .835f
        backgroundPaint.shader = LinearGradient(0f, 0f, 0f, hf,
            intArrayOf(0xFF020306.toInt(), 0xFF07080B.toInt(), 0xFF030407.toInt()),
            floatArrayOf(0f, .52f, 1f), Shader.TileMode.CLAMP)
        orbitPaint.strokeWidth = max(1.2f, wf * .0018f)
        updateBowlShaders()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        instrument.start()
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        instrument.close()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || bowlRx <= 0f) return
        val now = SystemClock.uptimeMillis()
        val time = (now - animationStartMs) / 1000f
        val spec = bowls[selected]
        val rotation = currentCarouselAngle(now)
        if (rimTouch && rimDriveActive && now - previousMoveMs > 180L) {
            instrument.setRim(selected, 0f, previousAngle.toFloat())
            rimDriveActive = false
        }

        canvas.drawRect(0f, 0f, w, h, backgroundPaint)
        textPaint.textSize = w * .055f
        textPaint.color = 0xFFF2E9D8.toInt()
        canvas.drawText("HIMALAYAN METAL SINGING BOWLS", w * .5f, h * .075f, textPaint)
        subTextPaint.textSize = w * .027f
        subTextPaint.color = 0xFFB8C8D0.toInt()
        canvas.drawText("HAND-HAMMERED BRONZE  ·  SEVEN INDIVIDUAL VOICES", w * .5f, h * .108f, subTextPaint)

        // Elliptical orbit: the selected bowl is always at the front/lower point.
        canvas.drawOval(orbitCx - orbitRx, orbitCy - orbitRy,
            orbitCx + orbitRx, orbitCy + orbitRy, orbitPaint)
        canvas.drawCircle(orbitCx, orbitCy, w * .004f, orbitNodePaint)

        val stepAngle = 2.0 * PI / bowls.size
        var orderCount = 0
        for (i in bowls.indices) {
            val angle = rotation.toDouble() + i * stepAngle
            orbitAngles[i] = angle
            orbitDepths[i] = sin(angle).toFloat()
            if (i != selected) orbitDrawOrder[orderCount++] = i
        }
        // Tiny in-place insertion sort avoids per-frame list/Triple allocations.
        for (i in 1 until orderCount) {
            val key = orbitDrawOrder[i]
            val keyDepth = orbitDepths[key]
            var j = i - 1
            while (j >= 0 && orbitDepths[orbitDrawOrder[j]] > keyDepth) {
                orbitDrawOrder[j + 1] = orbitDrawOrder[j]
                j--
            }
            orbitDrawOrder[j + 1] = key
        }
        // Draw rear bowls first and nearer bowls later so the orbit has real depth.
        for (position in 0 until orderCount) {
            val index = orbitDrawOrder[position]
            val angle = orbitAngles[index]
            val depth = orbitDepths[index]
            val x = orbitCx + cos(angle).toFloat() * orbitRx
            val y = orbitCy + sin(angle).toFloat() * orbitRy
            val scale = .275f + .105f * ((depth + 1f) * .5f)
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(scale, scale)
            canvas.translate(-bowlCx, -bowlCy)
            drawHeroBowl(canvas, bowls[index], time, now, false)
            canvas.restore()
        }

        // The selected instrument is the closest and largest bowl in the orbit.
        canvas.drawCircle(bowlCx, bowlCy, bowlRx * 2.0f, haloPaint)
        drawHeroBowl(canvas, spec, time, now, true)

        val dotY = h * .715f
        val dotGap = w * .035f
        for (i in bowls.indices) {
            val x = w * .5f + (i - 3) * dotGap
            sparklePaint.color = if (i == selected) spec.color else 0x667D929C
            canvas.drawCircle(x, dotY, if (i == selected) w * .009f else w * .006f, sparklePaint)
        }

        textPaint.textSize = w * .050f
        textPaint.color = spec.color
        canvas.drawText("${spec.name}  ·  ${spec.note}", w * .5f, h * .755f, textPaint)
        subTextPaint.textSize = w * .026f
        subTextPaint.color = 0xFFD0DCE0.toInt()
        canvas.drawText("${spec.quality} RESONANCE  ·  SPLIT METAL MODES", w * .5f, h * .781f, subTextPaint)
        canvas.drawText("MASTER VOLUME  ${(masterVolume * 100f).toInt()}%  ·  BOOST TO 150%", w * .5f, h * .812f, subTextPaint)
        canvas.drawLine(sliderLeft, sliderY, sliderRight, sliderY, sliderTrack)
        sliderFill.color = spec.color
        val thumbX = sliderLeft + (sliderRight - sliderLeft) * (masterVolume / 1.5f)
        canvas.drawLine(sliderLeft, sliderY, thumbX, sliderY, sliderFill)
        canvas.drawCircle(thumbX, sliderY, w * .018f, sliderThumb)
        subTextPaint.textSize = w * .027f
        subTextPaint.color = 0xFFC4B9A8.toInt()
        canvas.drawText("TAP THE BOWL TO STRIKE  ·  TRACE ITS RIM TO SING", w * .5f, h * .925f, subTextPaint)
        canvas.drawText("SWIPE AROUND THE OVAL TO ROTATE THE NEXT BOWL FORWARD", w * .5f, h * .962f, subTextPaint)

        val rotationProgress = ((now - rotationStartMs).toFloat() / 520f).coerceIn(0f, 1f)
        if ((rimTouch && rimDriveActive) || rotationProgress < 1f || now - lastStrikeMs < 850L) {
            postInvalidateOnAnimation()
        }
    }

    /** Rebuild only on size/selection changes; no shader or RectF churn per frame. */
    private fun updateBowlShaders() {
        if (bowlRx <= 0f) return
        val spec = bowls[selected]
        val r = bowlRx
        val top = bowlCy - r * .62f
        val bottom = bowlCy + r * .92f
        haloPaint.shader = RadialGradient(bowlCx, bowlCy + r * .08f, r * 2.15f,
            intArrayOf((spec.color and 0x00FFFFFF) or 0x241A1008, (spec.color and 0x00FFFFFF) or 0x100B0805, 0x0007080B),
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)
        // No luminous ground pool: the bowl casts only a tight, nearly invisible contact shadow.
        basePaint.shader = RadialGradient(bowlCx, bottom + r * .025f, r * .72f,
            intArrayOf(0x16000000, 0x0A000000, 0x00000000), null, Shader.TileMode.CLAMP)
        // Brushed bronze body: alternating warm/cool metallic reflections, not translucent glass.
        bodyPaint.shader = LinearGradient(bowlCx - r, top, bowlCx + r, bottom,
            intArrayOf(0xFF6D4227.toInt(), 0xFFE0B77F.toInt(), 0xFF80502F.toInt(), 0xFFC18D56.toInt(), 0xFF4B3022.toInt()),
            floatArrayOf(0f, .19f, .48f, .76f, 1f), Shader.TileMode.CLAMP)
        innerPaint.shader = LinearGradient(bowlCx, top, bowlCx, top + r * .48f,
            intArrayOf(0xFFB17B4A.toInt(), 0xFF543522.toInt(), 0xFF241911.toInt()), null, Shader.TileMode.CLAMP)
        wellPaint.shader = LinearGradient(bowlCx, top, bowlCx, top + r * .34f,
            intArrayOf(0xFF302015.toInt(), 0xFF21160F.toInt(), 0xFF130E0A.toInt()), null, Shader.TileMode.CLAMP)
        rimFillPaint.color = 0x99D6AA70.toInt()
        rimEdgePaint.color = 0xFFE5BD84.toInt()
        rimInnerPaint.color = 0xFF4A2F1D.toInt()

        // Restrained brushed-metal reflections follow the vessel's curved surface.
        frontVeilPaint.shader = LinearGradient(bowlCx - r, top + r * .2f, bowlCx + r, bottom,
            intArrayOf(0x16FFFFFF, 0x22F2D2A1, 0x087A4A28, 0x18FFFFFF),
            floatArrayOf(0f, .35f, .68f, 1f), Shader.TileMode.CLAMP)

    }

    private fun drawHeroBowl(canvas: Canvas, spec: BowlSpec, time: Float, now: Long, isHero: Boolean) {
        val r = bowlRx
        val top = bowlCy - r * .62f
        val bottom = bowlCy + r * .92f
        val left = bowlCx - r * .96f
        val right = bowlCx + r * .96f
        val active = isHero && rimTouch && rimDriveActive
        val pulse = if (!isHero) 0f else if (active) .5f + .5f * sin(time * 5.4f) else
            (1f - ((now - lastStrikeMs).coerceAtLeast(0L) / 1200f)).coerceIn(0f, 1f)

        // Tight contact shadow only; remove the old oversized luminous oval under the bowl.
        canvas.drawOval(bowlCx - r * .70f, bottom + r * .005f,
            bowlCx + r * .70f, bottom + r * .075f, basePaint)

        // A bowl is a hollow vessel, not a capped cylinder. The body silhouette
        // follows the FRONT half of the mouth ellipse; there is deliberately no
        // straight close-line across the top and therefore no 90-degree corners.
        bowlPath.reset()
        bowlPath.moveTo(left, top + r * .13f)
        bowlPath.cubicTo(left - r * .015f, top + r * .48f,
            bowlCx - r * .91f, bottom - r * .22f,
            bowlCx - r * .72f, bottom - r * .065f)
        bowlPath.cubicTo(bowlCx - r * .48f, bottom + r * .025f,
            bowlCx + r * .48f, bottom + r * .025f,
            bowlCx + r * .72f, bottom - r * .065f)
        bowlPath.cubicTo(bowlCx + r * .91f, bottom - r * .22f,
            right + r * .015f, top + r * .48f,
            right, top + r * .13f)
        // Front rim is an arc, not a straight horizontal cap.
        bowlPath.cubicTo(bowlCx + r * .60f, top + r * .34f,
            bowlCx - r * .60f, top + r * .34f,
            left, top + r * .13f)
        bowlPath.close()

        // Back wall/opening first. Its top edge is a single soft ellipse, with a
        // dark cavity so the viewer reads a genuinely hollow metal bowl.
        innerOval.set(left, top - r * .055f, right, top + r * .30f)
        canvas.drawOval(innerOval, innerPaint)
        wellOval.set(bowlCx - r * .72f, top + r * .045f,
            bowlCx + r * .72f, top + r * .255f)
        canvas.drawOval(wellOval, wellPaint)

        // Solid metal body with restrained warm reflection; no crystal translucence or candle.
        canvas.drawPath(bowlPath, bodyPaint)

        // One restrained, rounded metal lip. The outer ellipse defines the rim;
        // the dark inner surface defines thickness without extra decorative rings.
        rimOval.set(left - r * .008f, top - r * .055f,
            right + r * .008f, top + r * .285f)
        canvas.drawOval(rimOval, rimFillPaint)
        rimInnerOval.set(left + r * .045f, top + r * .005f,
            right - r * .045f, top + r * .235f)
        canvas.drawOval(rimInnerOval, rimInnerPaint)
        rimEdgePaint.strokeWidth = max(1.4f, r * .012f)
        canvas.drawArc(rimOval, 0f, 360f, false, rimEdgePaint)
        // Slightly brighter front edge gives a finger-traceable rounded lip.
        canvas.drawArc(rimOval, 0f, 180f, false, rimEdgePaint)

        // Soft front-wall transmission veil. It removes any hard source edge and lets
        // the warm light emerge naturally through the frosted material.
        highlightPath.reset()
        highlightPath.moveTo(left + r * .025f, top + r * .20f)
        highlightPath.cubicTo(left + r * .04f, top + r * .76f,
            bowlCx - r * .88f, bottom - r * .17f,
            bowlCx - r * .70f, bottom - r * .055f)
        highlightPath.cubicTo(bowlCx - r * .40f, bottom + r * .025f,
            bowlCx + r * .40f, bottom + r * .025f,
            bowlCx + r * .70f, bottom - r * .055f)
        highlightPath.cubicTo(bowlCx + r * .88f, bottom - r * .17f,
            right - r * .04f, top + r * .76f,
            right - r * .025f, top + r * .20f)
        highlightPath.close()
        canvas.drawPath(highlightPath, frontVeilPaint)

        // The opening is defined by the elliptical lip above; no side streaks or extra body contours.

        if (pulse > .08f) {
            sparklePaint.color = ((pulse * 35f).toInt() shl 24) or (spec.color and 0x00FFFFFF)
            val sx = bowlCx + sin(time * 1.3f) * r * .43f
            val sy = top + r * (.18f + .025f * cos(time * 1.7f))
            canvas.drawCircle(sx, sy, r * (.009f + pulse * .006f), sparklePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val x = event.getX(index)
                val y = event.getY(index)
                if (isOnVolumeSlider(y)) {
                    volumePointerId = id
                    updateMasterVolume(x)
                    invalidate()
                    return true
                }
                if (isInsideBowl(x, y)) {
                    bowlPointerId = id
                    val dx = (x - bowlCx) / bowlRx
                    val rimCenterY = bowlCy - bowlRx * .62f + bowlRx * .12f
                    val dy = (y - rimCenterY) / (bowlRx * .15f)
                    val ellipticalRadius = sqrt(dx * dx + dy * dy)
                    rimTouch = ellipticalRadius in .78f..1.23f
                    rimDriveActive = rimTouch
                    previousAngle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                    previousMoveMs = event.eventTime
                    accumulatedAngle = 0.0
                    lastHapticAngle = 0.0
                    rimStrength = if (rimTouch) .22f else 0f
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    if (rimTouch) {
                        instrument.setRim(selected, rimStrength, previousAngle.toFloat())
                    } else {
                        instrument.strike(selected, event.getPressure(index).coerceIn(.18f, 1f))
                        lastStrikeMs = event.eventTime
                    }
                    invalidate()
                    return true
                }
                navPointerId = id
                navStartX = x
                navStartY = y
                navTappedIndex = hitTestOrbitBowl(x, y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    when (id) {
                        volumePointerId -> updateMasterVolume(x)
                        bowlPointerId -> if (rimTouch) updateRim(x, y, event.eventTime)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val id = event.getPointerId(event.actionIndex)
                if (id == volumePointerId) volumePointerId = -1
                if (id == bowlPointerId) {
                    if (rimTouch && rimDriveActive) instrument.setRim(selected, 0f, previousAngle.toFloat())
                    bowlPointerId = -1
                    rimTouch = false
                    rimDriveActive = false
                    rimStrength = 0f
                }
                if (id == navPointerId) {
                    val dx = event.getX(event.actionIndex) - navStartX
                    val dy = event.getY(event.actionIndex) - navStartY
                    if (abs(dx) > max(width * .12f, 44f) && abs(dy) < height * .20f) {
                        selectBowl(if (dx < 0f) 1 else -1)
                    } else if (navTappedIndex >= 0) {
                        val target = navTappedIndex
                        selectBowlTo(target)
                        instrument.strike(target, .72f)
                        lastStrikeMs = event.eventTime
                    }
                    navPointerId = -1
                    navTappedIndex = -1
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (rimTouch && rimDriveActive) instrument.setRim(selected, 0f, previousAngle.toFloat())
                volumePointerId = -1
                navPointerId = -1
                bowlPointerId = -1
                navTappedIndex = -1
                rimTouch = false
                rimDriveActive = false
                rimStrength = 0f
                invalidate()
                return true
            }
        }
        return true
    }

    private fun updateRim(x: Float, y: Float, eventTime: Long) {
        val dx = (x - bowlCx) / bowlRx
        val dy = (y - (bowlCy - bowlRx * .62f + bowlRx * .12f)) / (bowlRx * .15f)
        val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
        var delta = angle - previousAngle
        while (delta > PI) delta -= 2.0 * PI
        while (delta < -PI) delta += 2.0 * PI
        val movement = abs(delta)
        accumulatedAngle += movement
        val elapsed = (eventTime - previousMoveMs).coerceAtLeast(1L).toFloat() / 1000f
        val angularSpeed = (movement / elapsed).toFloat()
        val target = (.24f + (angularSpeed / 4.8f).coerceIn(0f, .58f) +
            (accumulatedAngle / (2.0 * PI)).toFloat().coerceAtMost(.18f)).coerceIn(.22f, 1f)
        rimStrength += (target - rimStrength) * .38f
        instrument.setRim(selected, rimStrength, angle.toFloat())
        rimDriveActive = true

        // A gentle tick follows actual rim travel, not a constant notification buzz.
        if (accumulatedAngle - lastHapticAngle >= .48 && movement > .015) {
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            lastHapticAngle = accumulatedAngle
        }
        previousAngle = angle
        previousMoveMs = eventTime
    }

    private fun selectBowl(step: Int) {
        if (step == 0) return
        if (rimTouch && rimDriveActive) instrument.setRim(selected, 0f, previousAngle.toFloat())
        bowlPointerId = -1
        rimTouch = false
        rimDriveActive = false
        rimStrength = 0f
        val now = SystemClock.uptimeMillis()
        rotationStartAngle = currentCarouselAngle(now)
        selected = (selected + step + bowls.size) % bowls.size
        rotationTargetAngle = rotationStartAngle - step * (2.0 * PI / bowls.size).toFloat()
        rotationStartMs = now
        preferences.edit().putInt("metal_selected_bowl", selected).apply()
        updateBowlShaders()
        invalidate()
    }

    private fun currentCarouselAngle(now: Long): Float {
        val t = ((now - rotationStartMs).toFloat() / 520f).coerceIn(0f, 1f)
        val eased = 1f - (1f - t) * (1f - t) * (1f - t)
        return rotationStartAngle + (rotationTargetAngle - rotationStartAngle) * eased
    }

    private fun hitTestOrbitBowl(x: Float, y: Float): Int {
        val rotation = currentCarouselAngle(SystemClock.uptimeMillis())
        for (i in bowls.indices) {
            if (i == selected) continue
            val angle = rotation.toDouble() + i * (2.0 * PI / bowls.size)
            val depth = sin(angle).toFloat()
            val scale = .275f + .105f * ((depth + 1f) * .5f)
            val cx = orbitCx + cos(angle).toFloat() * orbitRx
            val cy = orbitCy + sin(angle).toFloat() * orbitRy
            val dx = (x - cx) / (bowlRx * scale * 1.06f)
            val dy = (y - (cy + bowlRx * scale * .12f)) / (bowlRx * scale * .80f)
            if (dx * dx + dy * dy <= 1.18f) return i
        }
        return -1
    }

    private fun isInsideBowl(x: Float, y: Float): Boolean {
        val dx = (x - bowlCx) / (bowlRx * 1.04f)
        val dy = (y - (bowlCy + bowlRx * .12f)) / (bowlRx * .78f)
        return dx * dx + dy * dy <= 1.12f
    }

    private fun selectBowlTo(index: Int) {
        if (index !in bowls.indices || index == selected) return
        var step = (index - selected + bowls.size) % bowls.size
        if (step > bowls.size / 2) step -= bowls.size
        selectBowl(step)
    }

    private fun isOnVolumeSlider(y: Float): Boolean = y in (height * .80f)..(height * .875f)

    private fun updateMasterVolume(x: Float) {
        masterVolume = (((x - sliderLeft) / (sliderRight - sliderLeft)).coerceIn(0f, 1f) * 1.5f)
        instrument.setMasterVolume(masterVolume)
        preferences.edit().putFloat("metal_master_volume", masterVolume).apply()
    }

    private data class BowlSpec(val name: String, val note: String, val color: Int, val quality: String)
}

/** Independent float-PCM output; no changes to AsmrAudioEngine or other drift buses. */
private class MetalBowlInstrument {
    private val sampleRate = 44_100
    private val dsp = MetalBowlDsp(sampleRate)
    @Volatile private var running = false
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val audio = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(minBytes * 4)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = audio
        running = true
        audio.play()
        worker = Thread({
            val out = FloatArray(384 * 2)
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (running && audio.playState == AudioTrack.PLAYSTATE_PLAYING) {
                dsp.render(out, 384)
                var offset = 0
                while (running && offset < out.size) {
                    val written = audio.write(out, offset, out.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) { running = false; break }
                    if (written == 0) break
                    offset += written
                }
            }
        }, "Stillwater-Metal-Bowls").apply { priority = Thread.NORM_PRIORITY + 1; start() }
    }

    fun strike(index: Int, intensity: Float = .82f) = dsp.strike(index, intensity)
    fun setRim(index: Int, amount: Float, angleRadians: Float = 0f) = dsp.setRim(index, amount, angleRadians)
    fun setMasterVolume(amount: Float) = dsp.setMasterVolume(amount)

    fun close() {
        running = false
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { worker?.join(350) }
        runCatching { track?.release() }
        track = null
        worker = null
    }
}
