package com.cart3r.bubbleasmr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import java.util.Random

/**
 * Stillwater Sand Drift — soft-clay beach surface.
 *
 * A low-resolution deformable height field is shaded into a bitmap and enlarged by the GPU.
 * Finger input continuously displaces the surface; the center sinks while a soft berm is
 * displaced around the contact. Two-finger input shapes the shared area between the fingers.
 * This is intentionally self-contained and does not touch BubbleFieldView or audio state.
 */
class SandDriftView(context: Context) : View(context) {
    private val gridW = 180
    private val gridH = 300
    private val heights = FloatArray(gridW * gridH)
    private val pixels = IntArray(gridW * gridH)
    private val texture = FloatArray(gridW * gridH)
    private val bitmap = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val random = Random(74118L)
    private var lastCx = Float.NaN
    private var lastCy = Float.NaN
    private var lastDistance = 0f
    private var activePointers = 0
    private var needsRender = true

    init {
        isClickable = true
        isFocusable = true
        for (i in texture.indices) texture[i] = (random.nextFloat() - .5f) * .10f
        resetSurface()
    }

    /** Return the sand to a smooth, lightly rippled beach. */
    fun resetSurface() {
        for (y in 0 until gridH) {
            for (x in 0 until gridW) {
                val u = x.toFloat() / gridW
                val v = y.toFloat() / gridH
                val broad = kotlin.math.sin(v * 10.0 + u * 2.1).toFloat() * .012f
                val fine = kotlin.math.sin(u * 21.0 + v * 8.0).toFloat() * .004f
                heights[y * gridW + x] = broad + fine
            }
        }
        needsRender = true
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (needsRender) renderSurface()
        dst.set(0, 0, width, height)
        canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
    }

    private fun renderSurface() {
        // Warm, fine-grained sand with a low grazing light from the upper-left.
        for (y in 0 until gridH) {
            val ym = max(0, y - 1)
            val yp = min(gridH - 1, y + 1)
            for (x in 0 until gridW) {
                val xm = max(0, x - 1)
                val xp = min(gridW - 1, x + 1)
                val i = y * gridW + x
                val h = heights[i]
                val dx = (heights[y * gridW + xp] - heights[y * gridW + xm]) * 8.0f
                val dy = (heights[yp * gridW + x] - heights[ym * gridW + x]) * 8.0f
                val light = (0.90f - dx * .78f - dy * .48f + h * .12f).coerceIn(.52f, 1.28f)
                val grain = texture[i] + ((x * 17 + y * 31) % 7) * .002f
                val damp = (0.5f + h * 2.4f).coerceIn(0f, 1f)
                val r0 = 203f - damp * 17f + grain * 90f
                val g0 = 166f - damp * 25f + grain * 75f
                val b0 = 111f - damp * 21f + grain * 48f
                val r = (r0 * light).toInt().coerceIn(0, 255)
                val g = (g0 * light).toInt().coerceIn(0, 255)
                val b = (b0 * light).toInt().coerceIn(0, 255)
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bitmap.setPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
        needsRender = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                activePointers = event.pointerCount
                if (event.pointerCount == 1) {
                    lastCx = event.getX(0) / width.coerceAtLeast(1) * gridW
                    lastCy = event.getY(0) / height.coerceAtLeast(1) * gridH
                    sculpt(lastCx, lastCy, 0f, 0f, .075f)
                } else if (event.pointerCount >= 2) {
                    val cx = (event.getX(0) + event.getX(1)) * .5f / width.coerceAtLeast(1) * gridW
                    val cy = (event.getY(0) + event.getY(1)) * .5f / height.coerceAtLeast(1) * gridH
                    lastCx = cx; lastCy = cy
                    lastDistance = pointerDistance(event)
                    sculpt(cx, cy, 0f, 0f, .045f)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val cx = (event.getX(0) + event.getX(1)) * .5f / width.coerceAtLeast(1) * gridW
                    val cy = (event.getY(0) + event.getY(1)) * .5f / height.coerceAtLeast(1) * gridH
                    val distance = pointerDistance(event)
                    val delta = (lastDistance - distance) / min(width, height).coerceAtLeast(1) * 2.2f
                    // Pinch inward gathers sand into a rounded raised form; spread outward presses it down.
                    sculpt(cx, cy, 0f, 0f, (delta * .65f).coerceIn(-.055f, .055f))
                    if (!lastCx.isNaN()) sculpt(cx, cy, cx - lastCx, cy - lastCy, .018f)
                    lastCx = cx; lastCy = cy; lastDistance = distance
                } else if (event.pointerCount == 1) {
                    val x = event.getX(0) / width.coerceAtLeast(1) * gridW
                    val y = event.getY(0) / height.coerceAtLeast(1) * gridH
                    val dx = if (lastCx.isNaN()) 0f else x - lastCx
                    val dy = if (lastCy.isNaN()) 0f else y - lastCy
                    val travel = sqrt(dx * dx + dy * dy)
                    val steps = max(1, (travel / 2.2f).toInt())
                    for (step in 1..steps) {
                        val t = step.toFloat() / steps
                        sculpt(lastCx + dx * t, lastCy + dy * t, dx, dy, .0f)
                    }
                    lastCx = x; lastCy = y
                }
                needsRender = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Continue seamlessly with the remaining finger instead of dropping the gesture.
                val remaining = if (event.actionIndex == 0) 1 else 0
                if (event.pointerCount > 1) {
                    lastCx = event.getX(remaining) / width.coerceAtLeast(1) * gridW
                    lastCy = event.getY(remaining) / height.coerceAtLeast(1) * gridH
                }
                activePointers = 1
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointers = 0
                lastCx = Float.NaN; lastCy = Float.NaN; lastDistance = 0f
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun pointerDistance(e: MotionEvent): Float {
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return sqrt(dx * dx + dy * dy)
    }

    /** Gaussian displacement with a shallow crater and a broader displaced berm. */
    private fun sculpt(cx: Float, cy: Float, dragX: Float, dragY: Float, pinchDelta: Float) {
        val radius = 18f
        val x0 = max(0, (cx - radius * 2.6f).toInt())
        val x1 = min(gridW - 1, (cx + radius * 2.6f).toInt())
        val y0 = max(0, (cy - radius * 2.6f).toInt())
        val y1 = min(gridH - 1, (cy + radius * 2.6f).toInt())
        val dragLen = sqrt(dragX * dragX + dragY * dragY).coerceAtLeast(.001f)
        val nx = dragX / dragLen
        val ny = dragY / dragLen
        for (y in y0..y1) for (x in x0..x1) {
            val dx = x - cx
            val dy = y - cy
            val d2 = dx * dx + dy * dy
            val dist = sqrt(d2)
            val core = exp((-d2 / (2f * radius * radius)).toDouble()).toFloat()
            val bermDist = dist - radius * 1.15f
            val berm = exp(-(bermDist * bermDist / (2f * 8f * 8f)).toDouble()).toFloat()
            val directional = if (dragLen > .01f) (1f + ((dx * nx + dy * ny) / (dist + 1f)).coerceIn(-1f, 1f) * .38f) else 1f
            val i = y * gridW + x
            // Normal one-finger press makes a soft bowl and rolls displaced material into a lip.
            val displacement = (-.090f * core + .052f * berm * directional) + pinchDelta * core * 2.4f
            heights[i] = (heights[i] + displacement).coerceIn(-.48f, .62f)
        }
        needsRender = true
    }
}
