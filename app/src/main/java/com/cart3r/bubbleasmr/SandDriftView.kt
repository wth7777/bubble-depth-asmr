package com.cart3r.bubbleasmr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Color as AndroidColor
import android.view.MotionEvent
import android.view.View
import android.view.HapticFeedbackConstants
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.sin

/**
 * Stillwater Sand Drift — multi-pointer soft-clay sculpting surface.
 * Each active pointer owns an independent sculpting trail. A shared multi-finger
 * gesture additionally gathers/spreads the material around the fingers' centroid.
 */
class SandDriftView(context: Context) : View(context) {
    private data class Point(var x: Float, var y: Float)
    private data class SandGrain(var x: Float, var y: Float, var vx: Float, var vy: Float, var life: Float, val radius: Float, val shade: Int)

    private val gridW = 288
    private val gridH = 480
    private val heights = FloatArray(gridW * gridH)
    private val pixels = IntArray(gridW * gridH)
    private val texture = FloatArray(gridW * gridH)
    private val grainTone = ByteArray(gridW * gridH)
    private val seep = FloatArray(gridW * gridH)
    // Shoreline moisture is independent of hand-digging seepage and slowly dries after retreat.
    private val shorelineWet = FloatArray(gridW * gridH)
    private var shorelineEnabled = false
    private var shorelineStartMs = SystemClock.uptimeMillis()
    private val shorelinePreviousEdge = FloatArray(gridW) { Float.NaN }
    private val shorelineCurrentEdge = FloatArray(gridW)
    private var lastShorelineWetUpdateMs = 0L
    private var lastShorelineWetRenderMs = 0L
    private var shorelineWetDirty = false
    private var shorelineWetHasMoisture = false

    private val shorelineEdgeDelta = FloatArray(gridW)
    private val shorelineSmoothScratch = FloatArray(gridW * gridH)
    private var lastShorelineTerrainUpdateMs = 0L

    private val shorelineAdvanceAccum = FloatArray(gridW)

    private val foamFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.WHITE
    }

    private val foamLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = AndroidColor.WHITE
    }
    private val foamPath = android.graphics.Path()
    private val foamDetailPath = android.graphics.Path()

    private val shorelinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shorelineBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val foamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Persistent excavation memory ensures the exposed bottom layer stays dark even
    // after the height field locally smooths or settles toward a flatter profile.
    private val excavation = FloatArray(gridW * gridH)
    private var lastHapticAt = 0L
    private val bitmap = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        // The higher-resolution field keeps bilinear scaling crisp without a soft-focus look.
        isDither = true
    }
    private val dst = Rect()
    private val lastByPointer = HashMap<Int, Point>()
    private val grains = ArrayList<SandGrain>(240)
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastParticleFrameNs = 0L
    private var particleRandom = 0x3A71C5E9

    private var previousPinchDistance = Float.NaN
    private var needsRender = true
    private var sandSoundEnabled = true
    private val sandAudio = SandDriftAudioEngine()

    init {
        // No pressed/focus drawable: the surface must not display a touch rectangle or ripple.
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        isHapticFeedbackEnabled = true
        background = null
        foreground = null
        // The rendered field is always opaque; do not inherit a platform pressed/ripple layer.
        scaleX = 1f
        scaleY = 1f
        translationX = 0f
        translationY = 0f
        setWillNotDraw(false)
        seedTexture()
        resetSurface()
    }

    private fun seedTexture() {
        var seed = 0x51A7D12
        var batchPosition = 0
        val batch = ByteArray(50) { if (it < 40) 0 else if (it < 47) 1 else 2 }
        for (i in texture.indices) {
            seed = seed * 1664525 + 1013904223
            texture[i] = (((seed ushr 8) and 0xFFFF) / 65535f - .5f) * .095f
            if (batchPosition == 0) {
                for (j in batch.lastIndex downTo 1) {
                    seed = seed * 1664525 + 1013904223
                    val k = ((seed ushr 1) and 0x7fffffff) % (j + 1)
                    val temp = batch[j]; batch[j] = batch[k]; batch[k] = temp
                }
            }
            grainTone[i] = batch[batchPosition]
            batchPosition = (batchPosition + 1) % 50
        }
    }

    /** Reset to a softly rippled, untouched beach. */
    fun resetSurface() {
        for (y in 0 until gridH) {
            val v = y.toFloat() / (gridH - 1)
            for (x in 0 until gridW) {
                val u = x.toFloat() / (gridW - 1)
                val broad = kotlin.math.sin(v * 8.5 + u * 1.7).toFloat() * .010f
                val fine = kotlin.math.sin(u * 19.0 + v * 7.0).toFloat() * .003f
                heights[y * gridW + x] = broad + fine
            }
        }
        seep.fill(0f)
        shorelineWet.fill(0f)
        shorelineWetHasMoisture = false
        shorelineWetDirty = false
        shorelinePreviousEdge.fill(Float.NaN)
        shorelineAdvanceAccum.fill(0f)
        shorelineStartMs = SystemClock.uptimeMillis()
        lastShorelineWetUpdateMs = shorelineStartMs
        lastShorelineWetRenderMs = 0L
        excavation.fill(0f)
        grains.clear()
        lastParticleFrameNs = 0L
        lastByPointer.clear()
        previousPinchDistance = Float.NaN
        stopSandSound()
        needsRender = true
        invalidate()
    }

    /** Shoreline is an optional sand-scene layer; disabled preserves the dry-sand experience. */
    fun setShorelineEnabled(enabled: Boolean) {
        if (shorelineEnabled == enabled) return

        shorelineEnabled = enabled
        shorelineStartMs = SystemClock.uptimeMillis()
        lastShorelineWetUpdateMs = shorelineStartMs
        lastShorelineWetRenderMs = 0L
        shorelinePreviousEdge.fill(Float.NaN)
        shorelineWetDirty = false

        if (!enabled) {
            shorelineWet.fill(0f)
            shorelineWetHasMoisture = false
            shorelineAdvanceAccum.fill(0f)
            needsRender = true
        }

        invalidate()
    }

    /** Crabs can connect this to the app's master sound mix. */
    fun setSandSoundVolume(volume: Float) = sandAudio.setVolume(volume)

    fun setSandSoundEnabled(enabled: Boolean) {
        sandSoundEnabled = enabled
        if (!enabled) sandAudio.stopImmediately()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (needsRender) renderSurface()
        val saveCount = canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        dst.set(0, 0, width, height)
        canvas.drawColor(AndroidColor.rgb(188, 145, 91), PorterDuff.Mode.SRC)
        canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
        if (shorelineEnabled) drawShoreline(canvas)
        drawSandGrains(canvas)
        canvas.restoreToCount(saveCount)
    }

    /**
     * A shallow, translucent wash with a time-warped, non-periodic-feeling surge.
     * Several incommensurate oscillations create pauses, quicker returns and varied run-up.
     * The center of the frame reaches farther up the beach than either side.
     */
    private fun shorelineEdgeAt(x: Int, nowSeconds: Float): Float {
        val nx = x.toFloat() / (gridW - 1)
        val t = nowSeconds

        // A 9.2-second wave cycle with a slight phase difference
        // across the shoreline creates a traveling, irregular front.
        val rawPhase = t / 9.2f +
            nx * .08f +
            .018f * sin(nx * (Math.PI.toFloat() * 2f * 1.4f) + t * .13f)

        val phase = ((rawPhase % 1f) + 1f) % 1f

        // Water advances relatively quickly, then retreats more slowly.
        // Sharpened transition curve: steeper in the middle, flat at turning points,
        // same 9.2-second period preserved.
        val runUp = if (phase < .34f) {
            val u = phase / .34f
            // 6th-order smootherstep: flat at endpoints, steeper in the middle
            u * u * u * (u * (u * 6f - 15f) + 10f)
        } else {
            val u = (phase - .34f) / .66f
            1f - u * u * u * (u * (u * 6f - 15f) + 10f)
        }

        // Gentle long-period variation in wave-group strength.
        val group = .92f + .08f *
            (.5f + .5f * sin(t * .24f + nx * 2.8f))

        // The center reaches a little farther up the beach.
        val centerOffset = nx - .5f
        val centerBowl = kotlin.math.exp(
            (-(centerOffset * centerOffset) / .075f).toDouble()
        ).toFloat()

        // Short ripples and small irregularities keep the edge organic.
        val shortWave = sin(t * 1.15f + nx * 4.7f) * .007f

        val irregular =
            sin(nx * 17f + t * .17f) * .005f +
            sin(nx * 31f - t * .12f) * .003f

        val normalizedEdge =
            .345f +
            centerBowl * .025f +
            runUp * .13f * group +
            shortWave +
            irregular

        // Wide safety bounds; normal wave motion must not hit either clamp.
        return (normalizedEdge * gridH)
            .coerceIn(gridH * .30f, gridH * .54f)
    }

    private fun drawShoreline(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val elapsed = (now - shorelineStartMs) * .001f
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val edge = shorelineCurrentEdge
        for (x in 0 until gridW) {
            val yEdge = shorelineEdgeAt(x, elapsed)
            edge[x] = yEdge

            val previous = shorelinePreviousEdge[x]
            shorelineEdgeDelta[x] =
                if (previous.isFinite()) yEdge - previous else 0f

            if (previous.isFinite()) {
                // Only an advancing wave should work the sand beneath it.
                // Retreating water leaves moisture, but must not trigger a second
                // smoothing pass over terrain it is uncovering.
                val incomingMovement = (yEdge - previous).coerceAtLeast(0f)
                if (incomingMovement > .002f) {
                    shorelineAdvanceAccum[x] = (
                        shorelineAdvanceAccum[x] + incomingMovement
                    ).coerceAtMost(6f)
                }
            }

            if (previous.isFinite() && yEdge < previous - .12f) {
                // The wave is retreating. Leave a damp band behind.
                val from = max(0, yEdge.toInt())
                val to = min(gridH - 1, (previous + 1f).toInt())

                for (gy in from..to) {
                    val distance =
                        (gy - yEdge) / max(1f, previous - yEdge)

                    val bandShape = (
                        1f - abs(distance - .35f) / .65f
                    ).coerceIn(0f, 1f)

                    val fade = .62f + .38f * bandShape

                    val idx = gy * gridW + x
                    val wetValue = fade * .92f

                    if (wetValue > shorelineWet[idx] + .002f) {
                        shorelineWet[idx] = wetValue
                        shorelineWetDirty = true
                        shorelineWetHasMoisture = true
                    }
                }
            }

            shorelinePreviousEdge[x] = yEdge
        }

        // Update moisture at 10 Hz, not on every display frame.
        if (lastShorelineWetUpdateMs == 0L) {
            lastShorelineWetUpdateMs = now
        }

        if (now - lastShorelineWetUpdateMs >= 100L) {
            val dryDt = ((now - lastShorelineWetUpdateMs) * .001f)
                .coerceIn(.001f, .5f)

            lastShorelineWetUpdateMs = now

            if (shorelineWetHasMoisture) {
                val dryFactor = kotlin.math.exp(-dryDt / 34f)
                var anyWet = false

                for (i in shorelineWet.indices) {
                    val before = shorelineWet[i]

                    if (before > .003f) {
                        val after = before * dryFactor

                        if (after > .003f) {
                            shorelineWet[i] = after
                            anyWet = true
                        } else {
                            shorelineWet[i] = 0f
                        }
                    }
                }

                shorelineWetHasMoisture = anyWet
                shorelineWetDirty = true
            }
        }

        // Throttle expensive sand bitmap rebuilds.
        if (
            shorelineWetDirty &&
            (lastShorelineWetRenderMs == 0L ||
                now - lastShorelineWetRenderMs >= 180L)
        ) {
            needsRender = true
            lastShorelineWetRenderMs = now
            shorelineWetDirty = false
        }

        // Schedule conservative wave-driven terrain smoothing (~5-6 updates/sec).
        if (
            now - lastShorelineTerrainUpdateMs >= 180L
        ) {
            lastShorelineTerrainUpdateMs = now
            updateShorelineTerrain()
        }

        // The water sheet is translucent so the underlying sand remains visible.
        val path = android.graphics.Path().apply {
            moveTo(0f, 0f)
            lineTo(width.toFloat(), 0f)
            for (x in gridW - 1 downTo 0) {
                lineTo(x.toFloat() / (gridW - 1) * width, edge[x] / gridH * height)
            }
            close()
        }
        // Keep the water almost clear. The sand should remain the dominant surface;
        // the cool tint is only a hint of shallow water, not a painted blue sheet.
        shorelinePaint.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, height * .58f,
            intArrayOf(
                AndroidColor.argb(17, 112, 174, 174),
                AndroidColor.argb(25, 112, 180, 177),
                AndroidColor.argb(10, 145, 198, 190)
            ),
            floatArrayOf(0f, .68f, 1f), android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, shorelinePaint)
        shorelinePaint.shader = null

        // A narrow moving waterline distinguishes the incoming water from the
        // warmer exposed wet-sand edge left behind by a receding wave.
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH
        shorelineBandPaint.strokeWidth = 4.2f * density
        for (x in 0 until gridW - 1) {
            val delta = (shorelineEdgeDelta[x] + shorelineEdgeDelta[x + 1]) * .5f
            shorelineBandPaint.color = when {
                delta > .012f -> AndroidColor.argb(54, 54, 116, 119)
                delta < -.012f -> AndroidColor.argb(42, 184, 145, 99)
                else -> AndroidColor.argb(24, 130, 166, 151)
            }
            canvas.drawLine(
                x * scaleX,
                (edge[x] + edge[x + 1]) * .5f * scaleY,
                (x + 1) * scaleX,
                (edge[x] + edge[x + 1]) * .5f * scaleY,
                shorelineBandPaint
            )
        }

        // Broken, clustered foam: irregular ribbon patches tied to local wave phase.
        drawShorelineFoam(canvas, edge, elapsed, density)

        // Keep shoreline animation advancing even when no sand particles are active.
        postInvalidateOnAnimation()
    }

    private fun drawShorelineFoam(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float
    ) {
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH

        for (x in 5 until gridW - 8 step 9) {
            val nx = x.toFloat() / (gridW - 1)

            // Match the same local wave phase used by the shoreline.
            val rawPhase = elapsed / 9.2f +
                nx * .08f +
                .018f * sin(
                    nx * (Math.PI.toFloat() * 2f * 1.4f) +
                        elapsed * .13f
                )

            val phase = ((rawPhase % 1f) + 1f) % 1f

            // Foam forms during the final fraction of the incoming run-up and
            // peaks just before the wave turns. It then vanishes rapidly as retreat
            // begins instead of lingering across the receding water.
            val approach = ((phase - .292f) / (.34f - .292f)).coerceIn(0f, 1f)
            val approachSmooth = approach * approach * (3f - 2f * approach)
            val retreat = ((phase - .34f) / .024f).coerceIn(0f, 1f)
            val retreatSmooth = retreat * retreat * (3f - 2f * retreat)
            val waveAlpha = (approachSmooth * (1f - retreatSmooth)).coerceIn(0f, 1f)

            if (waveAlpha < .035f) continue

            // Stable spatial breakup avoids the old half-second pattern flicker.
            val seed = sin(x * 12.9898f + 78.233f) * 43758.5453f

            val noise = seed - kotlin.math.floor(seed)

            if (noise < .22f) continue

            val nextX = min(gridW - 1, x + 5)
            val centerY = (edge[x] + edge[nextX]) * .5f * scaleY
            val centerX = x * scaleX

            val halfWidth = (2.8f + noise * 6.2f) * scaleX
            val thickness = (.65f + noise * 1.55f) * density

            val alpha = (
                waveAlpha * (42f + noise * 76f)
            ).toInt().coerceIn(0, 118)

            foamPath.reset()

            // Irregular upper edge.
            foamPath.moveTo(
                centerX - halfWidth,
                centerY + thickness * .15f
            )

            foamPath.cubicTo(
                centerX - halfWidth * .55f,
                centerY - thickness * 1.15f,
                centerX - halfWidth * .10f,
                centerY - thickness * .65f,
                centerX + halfWidth * .25f,
                centerY - thickness * .85f
            )

            foamPath.cubicTo(
                centerX + halfWidth * .65f,
                centerY - thickness * 1.05f,
                centerX + halfWidth * .80f,
                centerY - thickness * .20f,
                centerX + halfWidth,
                centerY + thickness * .10f
            )

            // Broken lower edge.
            foamPath.cubicTo(
                centerX + halfWidth * .65f,
                centerY + thickness * .65f,
                centerX + halfWidth * .15f,
                centerY + thickness * .45f,
                centerX - halfWidth * .20f,
                centerY + thickness * .75f
            )

            foamPath.cubicTo(
                centerX - halfWidth * .65f,
                centerY + thickness * .85f,
                centerX - halfWidth * .85f,
                centerY + thickness * .35f,
                centerX - halfWidth,
                centerY + thickness * .15f
            )

            foamPath.close()

            foamFillPaint.alpha = alpha
            canvas.drawPath(foamPath, foamFillPaint)

            // A fine internal white-water streak gives the patch a foamy,
            // connected appearance without making a solid white stripe.
            foamDetailPath.reset()
            foamDetailPath.moveTo(
                centerX - halfWidth * .55f,
                centerY
            )
            foamDetailPath.quadTo(
                centerX,
                centerY - thickness * .25f,
                centerX + halfWidth * .55f,
                centerY + thickness * .12f
            )

            foamLinePaint.strokeWidth = (.35f + noise * .48f) * density
            foamLinePaint.alpha = (alpha * .42f).toInt()
            canvas.drawPath(foamDetailPath, foamLinePaint)
        }

        foamFillPaint.alpha = 255
        foamLinePaint.alpha = 255
    }

    private fun updateShorelineTerrain() {
        heights.copyInto(shorelineSmoothScratch)

        var changed = false

        for (x in 1 until gridW - 1) {
            val accumulatedAdvance = shorelineAdvanceAccum[x]
            shorelineAdvanceAccum[x] = 0f

            if (accumulatedAdvance < .02f) continue

            val strength = (
                accumulatedAdvance / .42f
            ).coerceIn(.10f, 1f)

            val edgeY = shorelineCurrentEdge[x].toInt()

            // The water works a shallow swath around the moving edge. Include a
            // little more of the newly submerged side, while avoiding the whole beach.
            val y0 = max(1, edgeY - 38)
            val y1 = min(gridH - 2, edgeY + 22)

            for (y in y0..y1) {
                val i = y * gridW + x

                val center = shorelineSmoothScratch[i]
                val left = shorelineSmoothScratch[i - 1]
                val right = shorelineSmoothScratch[i + 1]
                val up = shorelineSmoothScratch[i - gridW]
                val down = shorelineSmoothScratch[i + gridW]

                val localExcavation = maxOf(
                    excavation[i],
                    excavation[i - 1],
                    excavation[i + 1],
                    excavation[i - gridW],
                    excavation[i + gridW]
                )

                // Only relax terrain that has actually been sculpted.
                if (localExcavation < .004f) continue

                val laplacian = left + right + up + down - 4f * center

                // A small diffusion step redistributes nearby sand: raised lips
                // relax downward while adjacent hollows rise toward their neighbors.
                // Because the whole local neighborhood is updated from the same
                // snapshot, this behaves more like sediment settling than a blur.
                val movement = (
                    laplacian * .30f * strength
                ).coerceIn(-.0045f, .0045f)

                if (abs(movement) > .000008f) {
                    heights[i] = (
                        center + movement
                    ).coerceIn(-.82f, .66f)

                    // Water gradually erases the visual memory of hand-cut edges
                    // as the underlying height field is naturally reworked.
                    if (excavation[i] > 0f) {
                        val softened = abs(movement) * .52f + strength * .00012f
                        excavation[i] = (excavation[i] - softened).coerceAtLeast(0f)
                    }

                    changed = true
                }
            }
        }

        if (changed) {
            needsRender = true
        }
    }

    /** Small displaced grains make the finger visibly move material, not just recolour it. */
    private fun emitSandGrains(x: Float, y: Float, dragX: Float, dragY: Float) {
        val speed = sqrt(dragX * dragX + dragY * dragY)
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val count = (3 + speed / (density * 1.8f)).toInt().coerceIn(3, 12)
        repeat(count) {
            particleRandom = particleRandom * 1664525 + 1013904223
            val rx = ((particleRandom ushr 8) and 0xFFFF) / 65535f
            particleRandom = particleRandom * 1664525 + 1013904223
            val ry = ((particleRandom ushr 8) and 0xFFFF) / 65535f
            val angle = rx * (Math.PI * 2.0).toFloat()
            val kick = (38f + ry * 92f) * density
            val directionX = if (speed > .1f) -dragX / speed else 0f
            val directionY = if (speed > .1f) -dragY / speed else -0.2f
            val vx = kotlin.math.cos(angle) * kick + directionX * min(speed * 3.8f, 150f * density)
            val vy = kotlin.math.sin(angle) * kick + directionY * min(speed * 2.2f, 90f * density) - density * (18f + ry * 22f)
            val shade = when ((particleRandom ushr 16) and 3) {
                0 -> AndroidColor.rgb(238, 204, 151)
                1 -> AndroidColor.rgb(219, 177, 119)
                2 -> AndroidColor.rgb(191, 143, 88)
                else -> AndroidColor.rgb(160, 111, 66)
            }
            if (grains.size >= 220) grains.removeAt(0)
            grains.add(SandGrain(x + (rx - .5f) * 10f * density, y + (ry - .5f) * 7f * density,
                vx, vy, .55f + ry * .45f, (.65f + rx * 1.15f) * density, shade))
        }
        postInvalidateOnAnimation()
    }

    private fun drawSandGrains(canvas: Canvas) {
        if (grains.isEmpty()) return
        val now = System.nanoTime()
        val dt = if (lastParticleFrameNs == 0L) 0.016f else ((now - lastParticleFrameNs) / 1_000_000_000f).coerceIn(.001f, .04f)
        lastParticleFrameNs = now
        // Android View does not expose Compose's Density receiver. Read the
        // display scale from this View's Resources so all particle physics use px.
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val gravity = 420f * density
        val iterator = grains.iterator()
        while (iterator.hasNext()) {
            val grain = iterator.next()
            grain.life -= dt
            if (grain.life <= 0f) { iterator.remove(); continue }
            grain.x += grain.vx * dt
            grain.y += grain.vy * dt
            grain.vy += gravity * dt * .45f
            grain.vx *= 0.986f
            grainPaint.color = grain.shade
            grainPaint.alpha = (255f * (grain.life / 0.95f).coerceIn(0f, 1f)).toInt()
            canvas.drawCircle(grain.x, grain.y, grain.radius, grainPaint)
            grainPaint.color = AndroidColor.WHITE
            grainPaint.alpha = (grainPaint.alpha * .24f).toInt()
            canvas.drawCircle(grain.x - grain.radius * .28f, grain.y - grain.radius * .3f, grain.radius * .28f, grainPaint)
        }
        if (grains.isNotEmpty()) postInvalidateOnAnimation() else lastParticleFrameNs = 0L
    }

    private fun renderSurface() {
        // A lower height exposes darker, damp compacted sand. Concave areas receive
        // extra ambient occlusion, while raised lips catch a warm grazing highlight.
        val waterPhase = SystemClock.uptimeMillis() * .0012f
        for (y in 0 until gridH) {
            val ym = max(0, y - 1)
            val yp = min(gridH - 1, y + 1)
            for (x in 0 until gridW) {
                val xm = max(0, x - 1)
                val xp = min(gridW - 1, x + 1)
                val i = y * gridW + x
                val h = heights[i]
                val left = heights[y * gridW + xm]
                val right = heights[y * gridW + xp]
                val up = heights[ym * gridW + x]
                val down = heights[yp * gridW + x]
                val dx = (right - left) * 10.5f
                val dy = (down - up) * 10.5f
                val slope = sqrt(dx * dx + dy * dy)
                val laplacian = left + right + up + down - 4f * h
                val light = (.94f - dx * .66f - dy * .78f).coerceIn(.48f, 1.32f)
                val depthMemory = excavation[i].coerceIn(0f, 1f)
                val damp = max(((-.004f - h) / .075f).coerceIn(0f, 1f), ((depthMemory - .025f) / .24f).coerceIn(0f, 1f))
                val cavity = (laplacian * -6.2f).coerceIn(0f, .42f)
                val ridge = (h / .20f).coerceIn(0f, 1f)
                val grain = texture[i] + ((x * 17 + y * 31) % 11) * .0011f

                // Deeper sculpted layers shift to rich wet umber, not pale dry sand.
                val baseR = 207f - damp * 132f + ridge * 7f + grain * 72f
                val baseG = 169f - damp * 132f + ridge * 5f + grain * 58f
                val baseB = 113f - damp * 92f + ridge * 3f + grain * 42f
                val ao = (1f - cavity).coerceIn(.54f, 1f)
                val edgeShade = (1f - (slope * .052f).coerceIn(0f, .20f))
                var r = baseR * light * ao * edgeShade
                var g = baseG * light * ao * edgeShade
                var b = baseB * light * ao * edgeShade
                when (grainTone[i].toInt()) {
                    1 -> { // pale quartz grains: scattered, restrained highlights
                        r += 22f; g += 23f; b += 25f
                    }
                    2 -> { // dark mineral grains: subtle charcoal flecks
                        r -= 19f; g -= 20f; b -= 19f
                    }
                }

                // Water slowly seeps into the deepest compacted pockets. A restrained
                // blue-green tint and narrow highlight make it read as damp sheen, not paint.
                val basin = ((cavity - .035f) / .25f).coerceIn(0f, 1f)
                val targetSeep = max(
                    max(((-.13f - h) / .30f).coerceIn(0f, 1f), ((depthMemory - .18f) / .42f).coerceIn(0f, 1f)),
                    basin * .42f
                )
                seep[i] = (seep[i] + (targetSeep - seep[i]) * .022f).coerceIn(0f, 1f)
                val wet = seep[i]
                val ripplePhase = x * .115f + y * .073f - waterPhase
                val ripple = (1f - abs(sin(ripplePhase))).coerceIn(0f, 1f) * wet * .045f
                val waterSheen = (wet * (0.12f + (1f - slope.coerceIn(0f, 1f)) * .16f) + ripple).coerceIn(0f, .30f)
                r = r * (1f - wet * .34f) + 54f * waterSheen
                g = g * (1f - wet * .20f) + 125f * waterSheen
                b = b * (1f - wet * .08f) + 158f * waterSheen
                // Water occupies the area above the shoreline edge.
                // The exposed beach is below it. Fade the wet-sand darkening
                // completely out beneath the advancing water.
                val currentEdge = shorelineCurrentEdge[x]

                val exposedAmount = if (shorelineEnabled && currentEdge > 0f) {
                    val exposure = (
                        (y.toFloat() - currentEdge + .3f) / 1.25f
                    ).coerceIn(0f, 1f)

                    exposure * exposure * (3f - 2f * exposure)
                } else {
                    1f
                }

                val shoreDamp = (
                    shorelineWet[i].coerceIn(0f, 1f) * exposedAmount
                )
                // A thin, warm umber darkening: visibly wet, but still recognisably sand.
                val wetShade = shoreDamp * .27f
                r *= 1f - wetShade
                g *= 1f - wetShade * .82f
                b *= 1f - wetShade * .62f
                pixels[i] = (0xFF shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or
                    (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
            }
        }
        bitmap.setPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
        needsRender = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val p = toGrid(event.getX(index), event.getY(index))
                lastByPointer[id] = Point(p.x, p.y)
                sculptPress(p.x, p.y, event.getPressure(index).coerceIn(.35f, 1.2f))
                emitSandGrains(event.getX(index), event.getY(index), 0f, 0f)
                resetPinchBaseline(event)
                updateSandSound(.22f)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                var totalTravel = 0f
                // Crucial: process EVERY pointer ID, not just index 0 / index 1.
                for (index in 0 until event.pointerCount) {
                    val id = event.getPointerId(index)
                    val current = toGrid(event.getX(index), event.getY(index))
                    val previous = lastByPointer[id]
                    if (previous == null) {
                        lastByPointer[id] = Point(current.x, current.y)
                        sculptPress(current.x, current.y, event.getPressure(index).coerceIn(.35f, 1.2f))
                        continue
                    }
                    val dx = current.x - previous.x
                    val dy = current.y - previous.y
                    val distance = sqrt(dx * dx + dy * dy)
                    totalTravel += distance
                    val steps = max(1, (distance / 1.7f).toInt())
                    for (step in 1..steps) {
                        val t = step.toFloat() / steps
                        val x = previous.x + dx * t
                        val y = previous.y + dy * t
                        sculptDrag(x, y, dx, dy, event.getPressure(index).coerceIn(.35f, 1.2f))
                    }
                    emitSandGrains(event.getX(index), event.getY(index), dx * width / (gridW - 1), dy * height / (gridH - 1))
                    previous.x = current.x
                    previous.y = current.y
                }

                // With two or more fingers, changing their average spread gathers or
                // compresses a broad patch of sand around the live centroid.
                if (event.pointerCount >= 2) applyMultiTouchShape(event)
                val intensity = (.18f + totalTravel / max(1f, event.pointerCount * 8f)).coerceIn(.18f, .72f)
                updateSandSound(intensity)
                if (totalTravel > .45f) giveSiftingHaptic()
                needsRender = true
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val liftedId = event.getPointerId(event.actionIndex)
                lastByPointer.remove(liftedId)
                // Keep the other pointers' last positions intact so all remaining
                // fingers continue their own paths without a jump or lost capture.
                resetPinchBaseline(event, ignoreIndex = event.actionIndex)
                if (lastByPointer.isEmpty()) stopSandSound() else updateSandSound(.2f)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastByPointer.clear()
                previousPinchDistance = Float.NaN
                stopSandSound()
                needsRender = true
                invalidate()
                return true
            }
        }
        return true
    }

    private fun toGrid(x: Float, y: Float): Point = Point(
        x / width.coerceAtLeast(1) * (gridW - 1),
        y / height.coerceAtLeast(1) * (gridH - 1)
    )

    private fun resetPinchBaseline(event: MotionEvent, ignoreIndex: Int = -1) {
        var count = 0
        var sx = 0f
        var sy = 0f
        val points = ArrayList<Point>(event.pointerCount)
        for (i in 0 until event.pointerCount) {
            if (i == ignoreIndex) continue
            val p = toGrid(event.getX(i), event.getY(i))
            points.add(p); sx += p.x; sy += p.y; count++
        }
        if (count >= 2) {
            val cx = sx / count
            val cy = sy / count
            var sum = 0f
            for (p in points) {
                val dx = p.x - cx; val dy = p.y - cy
                sum += sqrt(dx * dx + dy * dy)
            }
            previousPinchDistance = sum / count
        } else {
            previousPinchDistance = Float.NaN
        }
    }

    private fun applyMultiTouchShape(event: MotionEvent) {
        val points = ArrayList<Point>(event.pointerCount)
        var sx = 0f; var sy = 0f
        for (i in 0 until event.pointerCount) {
            val p = toGrid(event.getX(i), event.getY(i))
            points.add(p); sx += p.x; sy += p.y
        }
        val cx = sx / points.size
        val cy = sy / points.size
        var sum = 0f
        for (p in points) {
            val dx = p.x - cx; val dy = p.y - cy
            sum += sqrt(dx * dx + dy * dy)
        }
        val spread = sum / points.size
        if (!previousPinchDistance.isNaN()) {
            val delta = (previousPinchDistance - spread).coerceIn(-3.5f, 3.5f)
            if (abs(delta) > .015f) sculptGather(cx, cy, delta * .018f)
        }
        previousPinchDistance = spread
    }

    private fun sculptPress(cx: Float, cy: Float, pressure: Float) {
        sculptBrush(cx, cy, 0f, 0f, pressure, .034f)
    }

    private fun sculptDrag(cx: Float, cy: Float, dx: Float, dy: Float, pressure: Float) {
        sculptBrush(cx, cy, dx, dy, pressure, .0125f)
    }

    /** Soft indentation plus a broad, rounded berm displaced around and behind the finger. */
    private fun sculptBrush(cx: Float, cy: Float, dragX: Float, dragY: Float, pressure: Float, strength: Float) {
        val radius = 18f
        val reach = radius * 2.35f
        val x0 = max(0, (cx - reach).toInt())
        val x1 = min(gridW - 1, (cx + reach).toInt())
        val y0 = max(0, (cy - reach).toInt())
        val y1 = min(gridH - 1, (cy + reach).toInt())
        val len = sqrt(dragX * dragX + dragY * dragY)
        val nx = if (len > .02f) dragX / len else 0f
        val ny = if (len > .02f) dragY / len else 0f
        val force = pressure.coerceIn(.35f, 1.2f)
        for (y in y0..y1) for (x in x0..x1) {
            val dx = x - cx; val dy = y - cy
            val d2 = dx * dx + dy * dy
            val dist = sqrt(d2)
            val core = exp((-d2 / (2f * radius * radius)).toDouble()).toFloat()
            val ringD = dist - radius * 1.22f
            val ring = exp(-(ringD * ringD / (2f * 7.5f * 7.5f)).toDouble()).toFloat()
            val trailing = if (len > .02f) {
                val tx = dx + nx * radius * .72f
                val ty = dy + ny * radius * .72f
                exp(-((tx * tx + ty * ty) / (2f * 8.5f * 8.5f)).toDouble()).toFloat()
            } else 0f
            val i = y * gridW + x
            val delta = (-strength * .58f * core + strength * .42f * ring + strength * .72f * trailing) * force
            heights[i] = (heights[i] + delta).coerceIn(-.82f, .66f)
            if (delta < 0f) excavation[i] = (excavation[i] + (-delta * 3.2f)).coerceIn(0f, 1f)
            else if (delta > 0f) excavation[i] = (excavation[i] - delta * .10f).coerceAtLeast(0f)
        }
        needsRender = true
    }

    /** Pinch inward gathers material into a soft mound; spreading compresses it outward. */
    private fun sculptGather(cx: Float, cy: Float, amount: Float) {
        val radius = 31f
        val x0 = max(0, (cx - radius * 2.2f).toInt())
        val x1 = min(gridW - 1, (cx + radius * 2.2f).toInt())
        val y0 = max(0, (cy - radius * 2.2f).toInt())
        val y1 = min(gridH - 1, (cy + radius * 2.2f).toInt())
        for (y in y0..y1) for (x in x0..x1) {
            val dx = x - cx; val dy = y - cy
            val d2 = dx * dx + dy * dy
            val center = exp((-d2 / (2f * radius * radius)).toDouble()).toFloat()
            val outer = exp(-((sqrt(d2) - radius * 1.55f).let { it * it } / (2f * 12f * 12f)).toDouble()).toFloat()
            val i = y * gridW + x
            val delta = amount * (center - outer * .55f)
            heights[i] = (heights[i] + delta).coerceIn(-.82f, .66f)
            if (delta < 0f) excavation[i] = (excavation[i] + (-delta * 3.2f)).coerceIn(0f, 1f)
        }
        needsRender = true
    }

    private fun giveSiftingHaptic() {
        val now = SystemClock.uptimeMillis()
        if (now - lastHapticAt >= 85L) {
            lastHapticAt = now
            // Uses the system haptic channel; no VIBRATE permission or custom motor pulse.
            performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        }
    }

    private fun updateSandSound(intensity: Float) {
        if (sandSoundEnabled) sandAudio.startOrUpdate(intensity)
    }

    private fun stopSandSound() {
        sandAudio.fadeOut()
    }

    override fun onDetachedFromWindow() {
        sandAudio.release()
        super.onDetachedFromWindow()
    }
}
