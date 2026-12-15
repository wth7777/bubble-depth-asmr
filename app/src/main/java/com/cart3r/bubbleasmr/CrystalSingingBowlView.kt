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
    private var lastTouchHapticMs = 0L

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val candleFlameGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frontVeilPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeCap = Paint.Cap.ROUND }
    private val rimInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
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
    private val rimInnerOval = RectF()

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
        bowlCy = hf * .455f
        // Match the reference: an upright quartz vessel, not a shallow dish.
        bowlRx = min(wf * .315f, hf * .165f)
        sliderLeft = wf * .22f
        sliderRight = wf * .78f
        sliderY = hf * .835f
        backgroundPaint.shader = LinearGradient(0f, 0f, 0f, hf,
            intArrayOf(0xFF020306.toInt(), 0xFF07080B.toInt(), 0xFF030407.toInt()),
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

        // Keep gentle tactile pulses going only while a finger is physically down
        // on the bowl. The pointer is cleared on UP, POINTER_UP, and CANCEL.
        if (bowlPointerId != -1 && now - lastTouchHapticMs >= 95L) {
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            lastTouchHapticMs = now
        }
        if (now - lastStrikeMs < 1000L || bowlPointerId != -1 || transition < 1f) postInvalidateOnAnimation()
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
        basePaint.shader = RadialGradient(bowlCx, bottom - r * .02f, r * 1.05f,
            intArrayOf(0x553A3028, 0x263A3028, 0x0007080B), null, Shader.TileMode.CLAMP)
        // Frosted quartz: mostly neutral milky translucence, with only a restrained
        // warm transmission where the hidden internal light reaches the walls.
        bodyPaint.shader = LinearGradient(bowlCx - r, top, bowlCx + r, bottom,
            intArrayOf(0xD9E8E5DE.toInt(), 0xB9D5D0C5.toInt(), 0xAFC8C3B8.toInt(), 0xC9E5E0D5.toInt()),
            floatArrayOf(0f, .28f, .70f, 1f), Shader.TileMode.CLAMP)
        innerPaint.shader = LinearGradient(bowlCx, top, bowlCx, top + r * .48f,
            intArrayOf(0xE7D9D5CB.toInt(), 0xAFAFA69A.toInt(), 0x7A8A8178), null, Shader.TileMode.CLAMP)
        wellPaint.shader = RadialGradient(bowlCx, bottom - r * .23f, r * .48f,
            intArrayOf(0x20D99B5A, 0x12A96F3E, 0x006D5540), null, Shader.TileMode.CLAMP)
        rimFillPaint.color = 0x55F5F0E8
        rimEdgePaint.color = 0x88F4F0E8.toInt()
        rimInnerPaint.color = 0x66443E37

        // The candle itself is deliberately occluded. Only its tiny warm source and
        // the light transmitted through the frosted quartz should be perceived.
        frontVeilPaint.shader = LinearGradient(bowlCx - r, top + r * .2f, bowlCx + r, bottom,
            intArrayOf(0x18FFFFFF, 0x22F3E9D8, 0x35F1E7D7, 0x24FFFFFF),
            floatArrayOf(0f, .35f, .68f, 1f), Shader.TileMode.CLAMP)
        val candleX = bowlCx
        val candleY = bottom - r * .23f
        candleGlowPaint.shader = RadialGradient(candleX, candleY, r * .82f,
            intArrayOf(0x35FFD08B, 0x24EBA968, 0x12D18A50, 0x0007080B),
            floatArrayOf(0f, .26f, .62f, 1f), Shader.TileMode.CLAMP)
        candleFlameGlowPaint.shader = RadialGradient(candleX, candleY - r * .035f, r * .22f,
            intArrayOf(0x35FFE0A0, 0x18FFB95F, 0x00FF762B), null, Shader.TileMode.CLAMP)
    }

    /**
     * A concealed tea-light illusion: no visible cup, wick, or flame silhouette.
     * Low-amplitude irregular flicker softly transmits through the frosted quartz.
     */
    private fun drawCandleAtmosphere(canvas: Canvas, time: Float) {
        val r = bowlRx
        val top = bowlCy - r * .62f
        val bottom = bowlCy + r * .92f
        val x = bowlCx
        val y = bottom - r * .23f
        val flicker = (0.94f + 0.025f * sin(time * 4.1f) +
            0.014f * sin(time * 9.7f + 1.2f) + 0.008f * sin(time * 15.3f + 0.4f)).coerceIn(0.89f, 1.0f)
        candleGlowPaint.alpha = (255f * flicker).toInt().coerceIn(0, 255)
        candleFlameGlowPaint.alpha = (255f * flicker).toInt().coerceIn(0, 255)
        // Broad, low-opacity inner bounce; the source is below the visible opening.
        canvas.drawCircle(x, y, r * .48f, candleGlowPaint)
        canvas.drawCircle(x, y - r * .012f, r * .105f, candleFlameGlowPaint)
    }

    private fun drawHeroBowl(canvas: Canvas, spec: BowlSpec, time: Float, now: Long) {
        val r = bowlRx
        val top = bowlCy - r * .62f
        val bottom = bowlCy + r * .92f
        val left = bowlCx - r * .96f
        val right = bowlCx + r * .96f
        val active = rimTouch
        val pulse = if (active) .5f + .5f * sin(time * 5.4f) else
            (1f - ((now - lastStrikeMs).coerceAtLeast(0L) / 1000f)).coerceIn(0f, 1f)

        // Soft contact shadow only; no pedestal ring or decorative contour.
        canvas.drawOval(bowlCx - r * .84f, bottom - r * .04f,
            bowlCx + r * .84f, bottom + r * .13f, basePaint)

        // Reference-matched vessel: open cylindrical mouth, tall near-vertical walls,
        // slight inward taper, and a broad rounded quartz heel.
        bowlPath.reset()
        bowlPath.moveTo(left, top + r * .035f)
        bowlPath.cubicTo(left - r * .015f, top + r * .42f,
            bowlCx - r * .91f, bottom - r * .20f,
            bowlCx - r * .70f, bottom - r * .055f)
        bowlPath.cubicTo(bowlCx - r * .48f, bottom + r * .035f,
            bowlCx + r * .48f, bottom + r * .035f,
            bowlCx + r * .70f, bottom - r * .055f)
        bowlPath.cubicTo(bowlCx + r * .91f, bottom - r * .20f,
            right + r * .015f, top + r * .42f,
            right, top + r * .035f)
        bowlPath.close()
        canvas.drawPath(bowlPath, bodyPaint)

        // Open interior: one soft ellipse, no concentric decorative rings.
        innerOval.set(left, top - r * .025f, right, top + r * .36f)
        canvas.drawOval(innerOval, innerPaint)
        wellOval.set(bowlCx - r * .78f, top + r * .055f,
            bowlCx + r * .78f, top + r * .315f)
        canvas.drawOval(wellOval, wellPaint)

        // Internal candlelight is placed behind the translucent front wall and kept
        // deliberately faint, so it reads as light inside the quartz, not an LED.
        drawCandleAtmosphere(canvas, time)

        // A real open mouth with visible wall thickness: a soft back lip, a dark
        // inner wall, and a rounded foreground lip. The double ellipse is narrow,
        // continuous and follows the bowl's circular rim rather than forming corners.
        rimOval.set(left - r * .012f, top - r * .045f,
            right + r * .012f, top + r * .285f)
        canvas.drawOval(rimOval, rimFillPaint)
        rimInnerOval.set(left + r * .055f, top + r * .015f,
            right - r * .055f, top + r * .245f)
        canvas.drawOval(rimInnerOval, rimInnerPaint)
        canvas.drawOval(rimOval, rimEdgePaint)
        // The lower half of the ellipse is the near edge the player can trace.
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
                if (isNavigationStart(x, y)) {
                    navPointerId = id
                    navStartX = x
                    navStartY = y
                    return true
                }
                if (isInsideBowl(x, y)) {
                    bowlPointerId = id
                    val dx = (x - bowlCx) / bowlRx
                    val dy = (y - (bowlCy - bowlRx * .62f + bowlRx * .12f)) / (bowlRx * .15f)
                    val ellipticalRadius = sqrt(dx * dx + dy * dy)
                    rimTouch = ellipticalRadius in .78f..1.23f
                    previousAngle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                    previousMoveMs = event.eventTime
                    accumulatedAngle = 0.0
                    rimStrength = if (rimTouch) .22f else 0f
                    // Immediate contact feedback, followed by gentle pulses from onDraw
                    // for as long as this pointer remains on the bowl.
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    lastTouchHapticMs = event.eventTime
                    if (rimTouch) {
                        instrument.setRim(selected, rimStrength)
                    } else {
                        instrument.strike(selected)
                        lastStrikeMs = event.eventTime
                    }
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
        val dy = (y - (bowlCy - bowlRx * .62f + bowlRx * .12f)) / (bowlRx * .15f)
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
        val dy = (y - (bowlCy + bowlRx * .12f)) / (bowlRx * .78f)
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
