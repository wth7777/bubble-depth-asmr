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
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Crystal-only singing-bowl drift. One custom View owns its renderer and its
 * independent seven-voice PCM instrument; existing Stillwater audio is untouched.
 */
class CrystalSingingBowlView(context: Context) : View(context) {
    private val instrument = CrystalBowlInstrument()
    private val bowls = arrayOf(
        BowlSpec("ROOT", "C3", 0xFFB85D62.toInt(), "Ground"),
        BowlSpec("SACRAL", "D3", 0xFFE59A54.toInt(), "Flow"),
        BowlSpec("SOLAR", "E3", 0xFFD6B75D.toInt(), "Warmth"),
        BowlSpec("HEART", "F3", 0xFF79A98A.toInt(), "Balance"),
        BowlSpec("THROAT", "G3", 0xFF72AFC2.toInt(), "Voice"),
        BowlSpec("THIRD EYE", "A3", 0xFF7779B7.toInt(), "Clarity"),
        BowlSpec("CROWN", "B3", 0xFFAA8CC8.toInt(), "Stillness")
    )
    private val centers = Array(7) { 0f to 0f }
    private val radii = FloatArray(7)
    private var selected = 3
    private data class ActiveTouch(
        val bowl: Int,
        val rim: Boolean,
        var previousAngle: Double,
        var previousMoveMs: Long,
        var accumulatedAngle: Double = 0.0,
        var strength: Float = 0f
    )
    private val activeTouches = HashMap<Int, ActiveTouch>()
    private val preferences = context.getSharedPreferences("stillwater_preferences", Context.MODE_PRIVATE)
    private val bowlVolumes = FloatArray(7) { index -> preferences.getFloat("crystal_bowl_volume_$index", .78f).coerceIn(0f, 1f) }
    private val lastTapMs = LongArray(7)
    private var volumePointerId = -1
    private var volumePointerBowl = -1
    private var animationStartMs = SystemClock.uptimeMillis()

    private val bodyPaints = Array(7) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val innerPaints = Array(7) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val bowlGlowPaints = Array(7) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val bowlRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f }
    private val backgroundGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE8E5E0.toInt(); textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val fineText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB9C8D0.toInt(); textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
    private val wandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 5f }
    private val oval = RectF()
    private val bowlPath = Path()
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val volumeTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x667D929C; strokeWidth = 4f; strokeCap = Paint.Cap.ROUND }
    private val volumeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f; strokeCap = Paint.Cap.ROUND }
    private val volumeThumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE7E7DE.toInt() }

    init {
        contentDescription = "Seven quartz crystal singing bowls. Tap a bowl to strike it, or drag around its rim to sustain its singing tone."
        isFocusable = true
        bowlVolumes.indices.forEach { instrument.setVolume(it, bowlVolumes[it]) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat(); val hf = h.toFloat()
        val diameter = min(wf * .205f, hf * .135f)
        val gap = wf * .235f
        val firstX = (wf - gap * 3f) * .5f
        val upperY = hf * .405f
        val lowerY = hf * .625f
        val lowerStart = (wf - gap * 2f) * .5f
        val positions = arrayOf(
            firstX to upperY, (firstX + gap) to upperY, (firstX + gap * 2f) to upperY, (firstX + gap * 3f) to upperY,
            lowerStart to lowerY, (lowerStart + gap) to lowerY, (lowerStart + gap * 2f) to lowerY
        )
        backgroundGlowPaint.shader = RadialGradient(wf * .5f, hf * .39f, wf * .78f,
            intArrayOf(0x443A6680, 0x182B5266, 0x0007131F), null, Shader.TileMode.CLAMP)
        for (i in bowls.indices) {
            val (cx, cy) = positions[i]
            centers[i] = cx to cy
            val r = diameter * .5f
            radii[i] = r
            val color = bowls[i].color
            bowlGlowPaints[i].shader = RadialGradient(cx, cy, r * 1.75f,
                intArrayOf((color and 0x00FFFFFF) or 0x33000000, 0x00111F2C), null, Shader.TileMode.CLAMP)
            bodyPaints[i].shader = LinearGradient(cx - r, cy - r * .2f, cx + r, cy + r * .72f,
                intArrayOf(0xDDEAF0F1.toInt(), 0xA8C5D9DE.toInt(), 0x6697B9C7, 0xBBDCE5E5.toInt()), null, Shader.TileMode.CLAMP)
            innerPaints[i].shader = RadialGradient(cx - r * .22f, cy - r * .12f, r * 1.1f,
                intArrayOf(0xD9F4F7F3.toInt(), 0xB6AFC8D1.toInt(), 0x8B7896A7.toInt()), null, Shader.TileMode.CLAMP)
        }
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
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = SystemClock.uptimeMillis()
        val t = (now - animationStartMs) / 1000f
        canvas.drawColor(0xFF07131F.toInt())
        canvas.drawCircle(w * .5f, h * .39f, w * .78f, backgroundGlowPaint)

        text.textSize = w * .061f
        text.color = 0xFFECE8DF.toInt()
        canvas.drawText("CRYSTAL SINGING BOWLS", w * .5f, h * .115f, text)
        fineText.textSize = w * .031f
        canvas.drawText("QUARTZ  ·  SEVEN RESONANT VOICES", w * .5f, h * .151f, fineText)

        // All seven quartz bowls share a stable geometry; selection is shown with a soft rim highlight.
        for (i in bowls.indices) {
            val (cx, cy) = centers[i]
            drawBowl(canvas, i, cx, cy, radii[i], t, now)
        }

        val spec = bowls[selected]
        text.textSize = w * .047f
        text.color = spec.color
        canvas.drawText("${spec.chakra}  ·  ${spec.note}", w * .5f, h * .805f, text)
        fineText.textSize = w * .032f
        fineText.color = 0xFFD0DCE0.toInt()
        canvas.drawText(spec.quality, w * .5f, h * .842f, fineText)
        val sliderLeft = w * .22f
        val sliderRight = w * .78f
        val sliderY = h * .885f
        canvas.drawLine(sliderLeft, sliderY, sliderRight, sliderY, volumeTrackPaint)
        volumeFillPaint.color = spec.color
        val sliderX = sliderLeft + (sliderRight - sliderLeft) * bowlVolumes[selected]
        canvas.drawLine(sliderLeft, sliderY, sliderX, sliderY, volumeFillPaint)
        canvas.drawCircle(sliderX, sliderY, w * .014f, volumeThumbPaint)
        fineText.textSize = w * .027f
        fineText.color = 0xFFB9C8D0.toInt()
        canvas.drawText("BOWL LEVEL  ${(bowlVolumes[selected] * 100f).toInt()}%", w * .5f, h * .858f, fineText)
        text.textSize = w * .027f
        text.color = 0xFFB7C7CC.toInt()
        canvas.drawText("TAP TO CHIME     ·     TRACE THE RIM TO SING", w * .5f, h * .94f, text)
        canvas.drawText("Lift to release · resonance fades naturally", w * .5f, h * .972f, fineText)

        // A soft suede wand cue follows every active rim gesture; multiple bowls can sing together.
        for (touch in activeTouches.values) {
            if (touch.rim) {
                val (cx, cy) = centers[touch.bowl]
                val rr = radii[touch.bowl] * 1.04f
                val x = cx + cos(touch.previousAngle).toFloat() * rr
                val y = cy + sin(touch.previousAngle).toFloat() * rr
                wandPaint.color = 0xDDE9E2D2.toInt()
                canvas.drawLine(x - 16f, y - 16f, x + 16f, y + 16f, wandPaint)
            }
        }
        if (lastTapMs.any { now - it in 0L..850L } || activeTouches.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun drawBowl(canvas: Canvas, index: Int, cx: Float, cy: Float, r: Float, time: Float, now: Long) {
        val spec = bowls[index]
        val active = activeTouches.values.any { it.bowl == index && it.rim }
        val selectedBowl = index == selected
        val bowlGlow = bowlGlowPaints[index]
        bowlGlow.alpha = if (active) 255 else if (selectedBowl) 220 else 165
        canvas.drawCircle(cx, cy, r * 1.75f, bowlGlow)

        // Thick-walled frosted quartz vessel: rounded body, heavy lip and translucent inner well.
        bowlPath.reset()
        bowlPath.moveTo(cx - r * .82f, cy - r * .12f)
        bowlPath.cubicTo(cx - r * .72f, cy + r * .52f, cx - r * .45f, cy + r * .70f, cx, cy + r * .72f)
        bowlPath.cubicTo(cx + r * .45f, cy + r * .70f, cx + r * .72f, cy + r * .52f, cx + r * .82f, cy - r * .12f)
        bowlPath.close()
        canvas.drawPath(bowlPath, bodyPaints[index])
        oval.set(cx - r, cy - r * .31f, cx + r, cy + r * .28f)
        canvas.drawOval(oval, innerPaints[index])
        bowlRim.color = if (selectedBowl) 0xFFE9E5D9.toInt() else 0xFFBFCFD3.toInt()
        bowlRim.alpha = if (selectedBowl) 235 else 175
        bowlRim.strokeWidth = if (selectedBowl) 3.1f else 2.0f
        canvas.drawOval(oval, bowlRim)
        oval.inset(r * .105f, r * .075f)
        bowlRim.color = 0x99FFFFFF.toInt(); bowlRim.strokeWidth = 1.1f
        canvas.drawOval(oval, bowlRim)
        // Soft concentric refraction lines are subtle rather than neon outlines.
        oval.inset(r * .07f, r * .05f)
        bowlRim.color = 0x3389D6E4; bowlRim.strokeWidth = 1f
        canvas.drawOval(oval, bowlRim)

        text.textSize = r * .245f
        text.color = if (selectedBowl) spec.color else 0xFFD3DEE0.toInt()
        canvas.drawText(spec.chakra, cx, cy + r * 1.02f, text)
        fineText.textSize = r * .205f
        fineText.color = 0xFFB7C7CC.toInt()
        canvas.drawText(spec.note, cx, cy + r * 1.25f, fineText)
        if (active) {
            ripplePaint.color = 0x557DE4E5
            ripplePaint.alpha = 255
            ripplePaint.strokeWidth = 1.6f
            canvas.drawCircle(cx, cy, r * (1.25f + .12f * sin(time * 3f)), ripplePaint)
        } else if (now - lastTapMs[index] in 0L..850L) {
            val age = ((now - lastTapMs[index]).toFloat() / 850f).coerceIn(0f, 1f)
            ripplePaint.color = 0x557DE4E5
            ripplePaint.alpha = ((1f - age) * 100f).toInt()
            ripplePaint.strokeWidth = 1.5f
            canvas.drawCircle(cx, cy, r * (1.10f + age * .62f), ripplePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                val x = event.getX(pointerIndex)
                val y = event.getY(pointerIndex)
                if (isOnVolumeSlider(y)) {
                    volumePointerId = pointerId
                    volumePointerBowl = selected
                    updateBowlVolume(x, volumePointerBowl)
                    invalidate()
                    return true
                }
                val index = findBowl(x, y)
                if (index >= 0) {
                    selected = index
                    val (cx, cy) = centers[index]
                    val dx = x - cx; val dy = y - cy
                    val radius = sqrt(dx * dx + dy * dy)
                    val bowlRadius = radii[index].coerceAtLeast(1f)
                    val rim = radius in (bowlRadius * .62f)..(bowlRadius * 1.30f)
                    val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                    activeTouches[pointerId] = ActiveTouch(index, rim, angle, event.eventTime)
                    if (rim) instrument.setRim(index, .10f)
                    else { instrument.strike(index); lastTapMs[index] = event.eventTime }
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (pointerIndex in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(pointerIndex)
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    if (pointerId == volumePointerId) {
                        updateBowlVolume(x, volumePointerBowl)
                        continue
                    }
                    val touch = activeTouches[pointerId] ?: continue
                    if (touch.rim) {
                        val (cx, cy) = centers[touch.bowl]
                        val dx = x - cx; val dy = y - cy
                        val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                        var delta = angle - touch.previousAngle
                        while (delta > PI) delta -= 2.0 * PI
                        while (delta < -PI) delta += 2.0 * PI
                        touch.accumulatedAngle += abs(delta)
                        val elapsed = (event.eventTime - touch.previousMoveMs).coerceAtLeast(1L).toFloat() / 1000f
                        val angularSpeed = (abs(delta) / elapsed).toFloat()
                        val target = (.12f + (angularSpeed / 5.2f).coerceIn(0f, .55f) + (touch.accumulatedAngle / (2.0 * PI)).toFloat().coerceAtMost(.12f)).coerceIn(.12f, .78f)
                        touch.strength += (target - touch.strength) * .35f
                        instrument.setRim(touch.bowl, touch.strength)
                        touch.previousAngle = angle
                        touch.previousMoveMs = event.eventTime
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                releasePointer(pointerId)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                for (index in 0..6) instrument.setRim(index, 0f)
                activeTouches.clear()
                volumePointerId = -1
                volumePointerBowl = -1
                invalidate()
                return true
            }
        }
        return true
    }

    private fun isOnVolumeSlider(y: Float): Boolean = y in (height * .865f)..(height * .905f)

    private fun updateBowlVolume(x: Float, bowl: Int) {
        if (bowl !in 0..6) return
        val left = width * .22f
        val right = width * .78f
        bowlVolumes[bowl] = ((x - left) / (right - left)).coerceIn(0f, 1f)
        instrument.setVolume(bowl, bowlVolumes[bowl])
        preferences.edit().putFloat("crystal_bowl_volume_$bowl", bowlVolumes[bowl]).apply()
    }

    private fun releasePointer(pointerId: Int) {
        if (pointerId == volumePointerId) { volumePointerId = -1; volumePointerBowl = -1 }
        val touch = activeTouches.remove(pointerId) ?: return
        if (touch.rim && activeTouches.values.none { it.bowl == touch.bowl && it.rim }) {
            instrument.setRim(touch.bowl, 0f)
        }
    }

    private fun findBowl(x: Float, y: Float): Int {
        var best = -1; var bestDistance = Float.MAX_VALUE
        for (i in bowls.indices) {
            val (cx, cy) = centers[i]
            val dx = x - cx; val dy = y - cy
            val d = dx * dx + dy * dy
            val limit = radii[i] * 1.45f
            if (d <= limit * limit && d < bestDistance) { best = i; bestDistance = d }
        }
        return best
    }

    private data class BowlSpec(val chakra: String, val note: String, val color: Int, val quality: String)
}

/**
 * Small bounded PCM modal synthesizer. Quartz bowls are intentionally cleaner than
 * metal bowls: strong near-pure fundamentals, a few quiet slightly inharmonic modes,
 * and two closely split fundamental modes for a slow natural shimmer.
 */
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
    fun setVolume(index: Int, amount: Float) = dsp.setVolume(index, amount)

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

