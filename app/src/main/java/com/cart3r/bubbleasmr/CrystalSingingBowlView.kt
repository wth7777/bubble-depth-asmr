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
 * Crystal-only singing-bowl instrument. Presents one large quartz vessel at a time
 * in a dark, candlelit meditation scene; horizontal swipes select the next voice.
 * Audio is independent of the app's existing ASMR engine.
 */
class CrystalSingingBowlView(context: Context) : View(context) {
    private val instrument = CrystalBowlInstrument()
    private val bowls = arrayOf(
        BowlSpec("ROOT", "C3", 0xFFB96C78.toInt(), "GROUND"),
        BowlSpec("SACRAL", "D3", 0xFFE5A36B.toInt(), "FLOW"),
        BowlSpec("SOLAR", "E3", 0xFFD9C16D.toInt(), "WARMTH"),
        BowlSpec("HEART", "F3", 0xFF83B99A.toInt(), "BALANCE"),
        BowlSpec("THROAT", "G3", 0xFF79B9CC.toInt(), "VOICE"),
        BowlSpec("THIRD EYE", "A3", 0xFF898BCB.toInt(), "CLARITY"),
        BowlSpec("CROWN", "B3", 0xFFB49AD8.toInt(), "STILLNESS")
    )
    private val preferences = context.getSharedPreferences("stillwater_preferences", Context.MODE_PRIVATE)
    private var selected = preferences.getInt("crystal_selected_bowl", 3).coerceIn(0, 6)
    private var masterVolume = preferences.getFloat("crystal_master_volume", 1.0f).coerceIn(0f, 1.5f)
    private var transitionStartMs = 0L
    private var animationStartMs = SystemClock.uptimeMillis()

    private var bowlCx = 0f
    private var bowlCy = 0f
    private var bowlRx = 0f
    private var bowlRy = 0f
    private var sliderLeft = 0f
    private var sliderRight = 0f
    private var sliderY = 0f
    private var volumePointerId = -1
    private var navPointerId = -1
    private var navStartX = 0f
    private var navStartY = 0f
    private var bowlPointerId = -1
    private var rimTouch = false
    private var previousAngle = 0.0
    private var previousMoveMs = 0L
    private var accumulatedAngle = 0.0
    private var rimStrength = 0f
    private var lastStrikeMs = 0L

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleFlameGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleCupPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleTopPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val candleFlamePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleWickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fineRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val facetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG)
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
    private val innerLipOval = RectF()
    private val candleCupRect = RectF()
    private val candleCupTop = RectF()
    private val candleCupInner = RectF()
    private val ringOvals = Array(3) { RectF() }
    private val candleFlamePath = Path()

    init {
        contentDescription = "One quartz singing bowl at a time. Swipe left or right to change bowls. Tap to strike or trace the rim to sustain the tone."
        isFocusable = true
        instrument.setMasterVolume(masterVolume)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        bowlCx = wf * .5f
        bowlCy = hf * .475f
        bowlRx = min(wf * .365f, hf * .205f)
        bowlRy = bowlRx * .275f
        sliderLeft = wf * .22f
        sliderRight = wf * .78f
        sliderY = hf * .835f
        backgroundPaint.shader = LinearGradient(0f, 0f, 0f, hf,
            intArrayOf(0xFF07080B.toInt(), 0xFF111116.toInt(), 0xFF08090D.toInt()),
            floatArrayOf(0f, .52f, 1f), Shader.TileMode.CLAMP)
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
        val transition = ((now - transitionStartMs).toFloat() / 360f).coerceIn(0f, 1f)
        val scale = if (transition < 1f) .94f + .06f * (1f - (1f - transition) * (1f - transition)) else 1f

        canvas.drawRect(0f, 0f, w, h, backgroundPaint)
        canvas.drawCircle(bowlCx, bowlCy, bowlRx * 2.15f, haloPaint)
        drawCandleAtmosphere(canvas, time)

        textPaint.textSize = w * .055f
        textPaint.color = 0xFFF2E9D8.toInt()
        canvas.drawText("CRYSTAL SINGING BOWLS", w * .5f, h * .095f, textPaint)
        subTextPaint.textSize = w * .029f
        canvas.drawText("PURE QUARTZ  ·  SEVEN RESONANT VOICES", w * .5f, h * .132f, subTextPaint)

        canvas.save()
        canvas.translate(bowlCx, bowlCy)
        canvas.scale(scale, scale)
        canvas.translate(-bowlCx, -bowlCy)
        drawHeroBowl(canvas, spec, time, now)
        canvas.restore()

        // Swipe affordances and a seven-position index make the collection discoverable.
        val arrowY = bowlCy + bowlRx * .38f
        subTextPaint.textSize = w * .105f
        subTextPaint.color = 0x889FB6C2.toInt()
        canvas.drawText("‹", w * .075f, arrowY, subTextPaint)
        canvas.drawText("›", w * .925f, arrowY, subTextPaint)
        val dotY = h * .735f
        val dotGap = w * .035f
        for (i in bowls.indices) {
            val x = w * .5f + (i - 3) * dotGap
            sparklePaint.color = if (i == selected) spec.color else 0x667D929C
            canvas.drawCircle(x, dotY, if (i == selected) w * .009f else w * .006f, sparklePaint)
        }

        textPaint.textSize = w * .052f
        textPaint.color = spec.color
        canvas.drawText("${spec.name}  ·  ${spec.note}", w * .5f, h * .785f, textPaint)
        subTextPaint.textSize = w * .027f
        subTextPaint.color = 0xFFD0DCE0.toInt()
        canvas.drawText("MASTER VOLUME  ${(masterVolume * 100f).toInt()}%  ·  BOOST TO 150%", w * .5f, h * .812f, subTextPaint)
        canvas.drawLine(sliderLeft, sliderY, sliderRight, sliderY, sliderTrack)
        sliderFill.color = spec.color
        val thumbX = sliderLeft + (sliderRight - sliderLeft) * (masterVolume / 1.5f)
        canvas.drawLine(sliderLeft, sliderY, thumbX, sliderY, sliderFill)
        canvas.drawCircle(thumbX, sliderY, w * .018f, sliderThumb)
        subTextPaint.textSize = w * .028f
        subTextPaint.color = 0xFFC4B9A8.toInt()
        canvas.drawText("SWIPE TO CHANGE  ·  TAP TO CHIME  ·  TRACE THE RIM TO SING", w * .5f, h * .925f, subTextPaint)
        canvas.drawText("Lift to release · let the quartz resonance fade", w * .5f, h * .963f, subTextPaint)

        if (rimTouch && bowlPointerId != -1) {
            val rrX = bowlRx * 1.04f
            val rrY = bowlRy * 1.12f
            val x = bowlCx + cos(previousAngle).toFloat() * rrX
            val y = bowlCy - bowlRx * .19f + sin(previousAngle).toFloat() * rrY
            highlightPaint.color = 0xDDEFE8D9.toInt()
            highlightPaint.strokeWidth = w * .008f
            canvas.drawLine(x - 13f, y - 13f, x + 13f, y + 13f, highlightPaint)
        }
        if (now - lastStrikeMs < 1000L || rimTouch || transition < 1f) postInvalidateOnAnimation()
    }

    /** Rebuild only on size/selection changes; no shader or RectF churn per frame. */
    private fun updateBowlShaders() {
        if (bowlRx <= 0f) return
        val spec = bowls[selected]
        val r = bowlRx
        val top = bowlCy - r * .19f
        val bottom = bowlCy + r * .88f
        haloPaint.shader = RadialGradient(bowlCx, bowlCy + r * .08f, r * 2.15f,
            intArrayOf((spec.color and 0x00FFFFFF) or 0x241A1008, (spec.color and 0x00FFFFFF) or 0x100B0805, 0x0007080B),
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)
        basePaint.shader = RadialGradient(bowlCx + r * .08f, bottom - r * .03f, r * 1.05f,
            intArrayOf(0x66D99A4B, 0x2E9A602F, 0x0007080B), null, Shader.TileMode.CLAMP)
        bodyPaint.shader = LinearGradient(bowlCx - r, bowlCy, bowlCx + r, bottom,
            intArrayOf(0xDDF4EBDD.toInt(), (spec.color and 0x00FFFFFF) or 0x8A30271F.toInt(), 0xB9C9B8A8.toInt(), 0x8C786F68.toInt(), 0xE9F6E8CF.toInt()),
            floatArrayOf(0f, .22f, .49f, .78f, 1f), Shader.TileMode.CLAMP)
        innerPaint.shader = RadialGradient(bowlCx - r * .18f, top + r * .08f, r * 1.12f,
            intArrayOf(0xE8F5E9D7.toInt(), 0xD5D9C9B7.toInt(), 0xB99B8979.toInt(), 0xD8E7D9C5.toInt()),
            floatArrayOf(0f, .37f, .78f, 1f), Shader.TileMode.CLAMP)
        wellPaint.shader = RadialGradient(bowlCx - r * .12f, top + r * .10f, r * .88f,
            intArrayOf(0xB8F4E3C4.toInt(), 0x788D8172, 0x66736A61), null, Shader.TileMode.CLAMP)

        val candleX = bowlCx + r * .79f
        val candleY = top - r * .075f
        candleGlowPaint.shader = RadialGradient(candleX, candleY, r * .88f,
            intArrayOf(0x70FFB85C, 0x35F18A38, 0x12D66B28, 0x0007080B),
            floatArrayOf(0f, .28f, .62f, 1f), Shader.TileMode.CLAMP)
        candleFlameGlowPaint.shader = RadialGradient(candleX, candleY - r * .17f, r * .34f,
            intArrayOf(0xA0FFD98A.toInt(), 0x55FF9A42.toInt(), 0x00FF762B.toInt()), null, Shader.TileMode.CLAMP)
        candleCupPaint.shader = LinearGradient(candleX - r * .14f, candleY, candleX + r * .14f, candleY + r * .14f,
            intArrayOf(0xFFE5D2AD.toInt(), 0xFF80694F.toInt(), 0xFFD6BD91.toInt()), null, Shader.TileMode.CLAMP)
        candleTopPaint.color = 0xFFFFE7B8.toInt()
        candleRimPaint.color = 0xD9E6C99C.toInt()
        candleRimPaint.strokeWidth = r * .012f
        candleFlamePaint.shader = LinearGradient(candleX, candleY - r * .34f, candleX, candleY - r * .02f,
            intArrayOf(0xFFFFF4CF.toInt(), 0xFFFFC35E.toInt(), 0xFFE9782E.toInt()), null, Shader.TileMode.CLAMP)
        candleWickPaint.color = 0xFF3D2A1D.toInt()
        candleWickPaint.strokeWidth = r * .018f
    }

    /** A small tea light sits behind the quartz rim; its warm spill does the lighting. */
    private fun drawCandleAtmosphere(canvas: Canvas, time: Float) {
        val r = bowlRx
        val top = bowlCy - r * .19f
        val x = bowlCx + r * .79f
        val y = top - r * .075f
        val flicker = .94f + .06f * sin(time * 7.1f) + .025f * sin(time * 13.7f + .8f)
        candleGlowPaint.alpha = (220f * flicker).toInt().coerceIn(0, 255)
        candleFlameGlowPaint.alpha = (230f * flicker).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, r * .88f, candleGlowPaint)
        canvas.drawCircle(x, y - r * .13f, r * .34f, candleFlameGlowPaint)

        // Shallow brushed-metal cup and wax surface; the bowl naturally occludes its lower half.
        candleCupRect.set(x - r * .14f, y - r * .035f, x + r * .14f, y + r * .14f)
        canvas.drawRoundRect(candleCupRect, r * .035f, r * .035f, candleCupPaint)
        candleCupTop.set(x - r * .145f, y - r * .065f, x + r * .145f, y + r * .055f)
        candleTopPaint.alpha = 245
        canvas.drawOval(candleCupTop, candleTopPaint)
        candleRimPaint.alpha = 225
        canvas.drawOval(candleCupTop, candleRimPaint)
        candleCupInner.set(x - r * .112f, y - r * .045f, x + r * .112f, y + r * .035f)
        candleTopPaint.alpha = 255
        canvas.drawOval(candleCupInner, candleTopPaint)

        val flameHeight = r * (.265f + .012f * sin(time * 8.3f))
        val flameWidth = r * (.078f + .006f * sin(time * 6.2f + .4f))
        candleFlamePath.reset()
        candleFlamePath.moveTo(x, y - r * .035f)
        candleFlamePath.cubicTo(x - flameWidth * 1.08f, y - flameHeight * .42f,
            x + flameWidth * .60f, y - flameHeight * .78f, x + flameWidth * .12f, y - flameHeight)
        candleFlamePath.cubicTo(x + flameWidth * 1.15f, y - flameHeight * .67f,
            x + flameWidth * .92f, y - flameHeight * .25f, x, y - r * .035f)
        candleFlamePath.close()
        canvas.drawPath(candleFlamePath, candleFlamePaint)
        canvas.drawLine(x, y - r * .015f, x, y - r * .075f, candleWickPaint)
    }

    private fun drawHeroBowl(canvas: Canvas, spec: BowlSpec, time: Float, now: Long) {
        val r = bowlRx
        val top = bowlCy - r * .19f
        val bottom = bowlCy + r * .88f
        val active = rimTouch
        val pulse = if (active) .5f + .5f * sin(time * 5.4f) else (1f - ((now - lastStrikeMs).coerceAtLeast(0L) / 1000f)).coerceIn(0f, 1f)

        // Soft contact shadow and a luminous quartz pedestal/base ring.
        canvas.drawOval(bowlCx - r * 1.08f, bottom - r * .12f, bowlCx + r * 1.08f, bottom + r * .22f, basePaint)

        bowlPath.reset()
        bowlPath.moveTo(bowlCx - r * .98f, top)
        bowlPath.cubicTo(bowlCx - r * .93f, bowlCy + r * .34f, bowlCx - r * .67f, bottom, bowlCx, bottom)
        bowlPath.cubicTo(bowlCx + r * .67f, bottom, bowlCx + r * .93f, bowlCy + r * .34f, bowlCx + r * .98f, top)
        bowlPath.cubicTo(bowlCx + r * .70f, bowlCy - r * .02f, bowlCx + r * .36f, bowlCy + r * .06f, bowlCx, bowlCy + r * .06f)
        bowlPath.cubicTo(bowlCx - r * .36f, bowlCy + r * .06f, bowlCx - r * .70f, bowlCy - r * .02f, bowlCx - r * .98f, top)
        bowlPath.close()
        canvas.drawPath(bowlPath, bodyPaint)

        // Inner well: layered optical depth, not a flat painted disk.
        innerOval.set(bowlCx - r * .98f, top - r * .055f, bowlCx + r * .98f, top + r * .52f)
        canvas.drawOval(innerOval, innerPaint)
        wellOval.set(bowlCx - r * .77f, top + r * .045f, bowlCx + r * .77f, top + r * .40f)
        canvas.drawOval(wellOval, wellPaint)

        // Thick polished lip with three distinct refractive edges.
        rimOval.set(bowlCx - r, top - r * .055f, bowlCx + r, top + r * .53f)
        rimPaint.color = 0xEAF5E6CF.toInt(); rimPaint.strokeWidth = r * .075f
        canvas.drawOval(rimOval, rimPaint)
        rimPaint.color = 0xC9FFE8BD.toInt(); rimPaint.strokeWidth = r * .025f
        canvas.drawOval(rimOval, rimPaint)
        innerLipOval.set(rimOval); innerLipOval.inset(r * .075f, r * .055f)
        fineRimPaint.color = 0xAAAD967A.toInt(); fineRimPaint.strokeWidth = r * .012f
        canvas.drawOval(innerLipOval, fineRimPaint)

        // Faceted caustic bands and long, soft studio reflections.
        facetPaint.color = 0x668C806D.toInt(); facetPaint.strokeWidth = r * .012f
        canvas.drawLine(bowlCx - r * .72f, bowlCy + r * .20f, bowlCx - r * .48f, bottom - r * .08f, facetPaint)
        canvas.drawLine(bowlCx + r * .72f, bowlCy + r * .20f, bowlCx + r * .48f, bottom - r * .08f, facetPaint)
        canvas.drawLine(bowlCx - r * .42f, bottom - r * .12f, bowlCx, bottom - r * .025f, facetPaint)
        canvas.drawLine(bowlCx + r * .42f, bottom - r * .12f, bowlCx, bottom - r * .025f, facetPaint)
        highlightPath.reset()
        highlightPath.moveTo(bowlCx - r * .78f, top + r * .25f)
        highlightPath.cubicTo(bowlCx - r * .73f, bowlCy + r * .34f, bowlCx - r * .55f, bottom - r * .17f, bowlCx - r * .30f, bottom - r * .10f)
        highlightPaint.color = 0xDDFBE7CA.toInt(); highlightPaint.strokeWidth = r * .035f
        canvas.drawPath(highlightPath, highlightPaint)
        highlightPath.reset()
        highlightPath.moveTo(bowlCx + r * .77f, top + r * .30f)
        highlightPath.cubicTo(bowlCx + r * .72f, bowlCy + r * .38f, bowlCx + r * .57f, bottom - r * .18f, bowlCx + r * .35f, bottom - r * .12f)
        highlightPaint.color = 0x77E8B978.toInt(); highlightPaint.strokeWidth = r * .022f
        canvas.drawPath(highlightPath, highlightPaint)

        // Fine internal rings shimmer gently when the bowl is excited.
        for (i in 0..2) {
            val inset = r * (.16f + i * .12f)
            val ring = ringOvals[i]
            ring.set(innerOval); ring.inset(inset, inset * .52f)
            fineRimPaint.color = ((0x26 + (pulse * 0x25).toInt()) shl 24) or 0x00E9C58D
            fineRimPaint.strokeWidth = r * .009f
            canvas.drawOval(ring, fineRimPaint)
        }
        if (pulse > .04f) {
            sparklePaint.color = ((pulse * 115f).toInt() shl 24) or (spec.color and 0x00FFFFFF)
            val sx = bowlCx + sin(time * 1.8f) * r * .52f
            val sy = top + r * (.18f + .06f * cos(time * 2.1f))
            canvas.drawCircle(sx, sy, r * (.025f + pulse * .018f), sparklePaint)
            canvas.drawCircle(bowlCx - r * .57f, top + r * .28f, r * .012f, sparklePaint)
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
                if (isNavigationStart(x, y)) {
                    navPointerId = id
                    navStartX = x
                    navStartY = y
                    return true
                }
                if (isInsideBowl(x, y)) {
                    bowlPointerId = id
                    val dx = (x - bowlCx) / bowlRx
                    val dy = (y - (bowlCy - bowlRx * .19f)) / (bowlRx * .275f)
                    val ellipticalRadius = sqrt(dx * dx + dy * dy)
                    rimTouch = ellipticalRadius in .78f..1.23f
                    previousAngle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                    previousMoveMs = event.eventTime
                    accumulatedAngle = 0.0
                    rimStrength = if (rimTouch) .22f else 0f
                    if (rimTouch) instrument.setRim(selected, rimStrength) else {
                        instrument.strike(selected)
                        lastStrikeMs = event.eventTime
                    }
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    invalidate()
                    return true
                }
                navPointerId = id
                navStartX = x
                navStartY = y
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
                    if (rimTouch) instrument.setRim(selected, 0f)
                    bowlPointerId = -1
                    rimTouch = false
                    rimStrength = 0f
                }
                if (id == navPointerId) {
                    val dx = event.getX(event.actionIndex) - navStartX
                    val dy = event.getY(event.actionIndex) - navStartY
                    if (abs(dx) > max(width * .14f, 52f) && abs(dy) < height * .19f) {
                        selectBowl(if (dx < 0f) 1 else -1)
                    }
                    navPointerId = -1
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (rimTouch) instrument.setRim(selected, 0f)
                volumePointerId = -1
                navPointerId = -1
                bowlPointerId = -1
                rimTouch = false
                rimStrength = 0f
                invalidate()
                return true
            }
        }
        return true
    }

    private fun updateRim(x: Float, y: Float, eventTime: Long) {
        val dx = (x - bowlCx) / bowlRx
        val dy = (y - (bowlCy - bowlRx * .19f)) / (bowlRx * .275f)
        val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
        var delta = angle - previousAngle
        while (delta > PI) delta -= 2.0 * PI
        while (delta < -PI) delta += 2.0 * PI
        accumulatedAngle += abs(delta)
        val elapsed = (eventTime - previousMoveMs).coerceAtLeast(1L).toFloat() / 1000f
        val angularSpeed = (abs(delta) / elapsed).toFloat()
        val target = (.28f + (angularSpeed / 4.6f).coerceIn(0f, .62f) + (accumulatedAngle / (2.0 * PI)).toFloat().coerceAtMost(.18f)).coerceIn(.25f, 1f)
        rimStrength += (target - rimStrength) * .42f
        instrument.setRim(selected, rimStrength)
        previousAngle = angle
        previousMoveMs = eventTime
    }

    private fun selectBowl(step: Int) {
        val next = (selected + step + bowls.size) % bowls.size
        if (next == selected) return
        if (rimTouch) instrument.setRim(selected, 0f)
        bowlPointerId = -1
        rimTouch = false
        selected = next
        transitionStartMs = SystemClock.uptimeMillis()
        preferences.edit().putInt("crystal_selected_bowl", selected).apply()
        updateBowlShaders()
        invalidate()
    }

    private fun isNavigationStart(x: Float, y: Float): Boolean =
        x < width * .14f || x > width * .86f || y < height * .19f || y > height * .70f

    private fun isInsideBowl(x: Float, y: Float): Boolean {
        val dx = (x - bowlCx) / (bowlRx * 1.04f)
        val dy = (y - (bowlCy + bowlRx * .29f)) / (bowlRx * .63f)
        return dx * dx + dy * dy <= 1.12f
    }

    private fun isOnVolumeSlider(y: Float): Boolean = y in (height * .80f)..(height * .875f)

    private fun updateMasterVolume(x: Float) {
        masterVolume = (((x - sliderLeft) / (sliderRight - sliderLeft)).coerceIn(0f, 1f) * 1.5f)
        instrument.setMasterVolume(masterVolume)
        preferences.edit().putFloat("crystal_master_volume", masterVolume).apply()
    }

    private data class BowlSpec(val name: String, val note: String, val color: Int, val quality: String)
}

/** Independent float-PCM output; no changes to AsmrAudioEngine or other drift buses. */
private class CrystalBowlInstrument {
    private val sampleRate = 44_100
    private val dsp = CrystalBowlDsp(sampleRate)
    @Volatile private var running = false
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    fun start() {
        if (running) return
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val audio = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(minBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = audio
        running = true
        audio.play()
        worker = Thread({
            val out = FloatArray(384 * 2)
            while (running && audio.playState == AudioTrack.PLAYSTATE_PLAYING) {
                dsp.render(out, 384)
                if (audio.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING) < 0) break
            }
        }, "Stillwater-Crystal-Bowls").apply { priority = Thread.NORM_PRIORITY + 1; start() }
    }

    fun strike(index: Int) = dsp.strike(index)
    fun setRim(index: Int, amount: Float) = dsp.setRim(index, amount)
    fun setMasterVolume(amount: Float) = dsp.setMasterVolume(amount)

    fun close() {
        running = false
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        worker?.join(250)
        worker = null
    }
}
