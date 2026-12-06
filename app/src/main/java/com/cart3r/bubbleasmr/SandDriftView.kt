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
    private val shorelineTerrainDelta = FloatArray(gridW * gridH)
    private val shorelineTerrainStrength = FloatArray(gridW)
    // Persistent foam: values remain at their deposited grid locations.
    private val foamMemory = FloatArray(gridW * gridH)
    // Shallow-water state.
    private val waterDepth = FloatArray(gridW * gridH)
    private val waterDepthDelta = FloatArray(gridW * gridH)
    private val waterFlowX = FloatArray(gridW * gridH)
    private val waterFlowY = FloatArray(gridW * gridH)
    // Suspended sediment and conservative transport buffers.
    private val suspendedSediment = FloatArray(gridW * gridH)
    private val sedimentDelta = FloatArray(gridW * gridH)
    // Terrain redistribution buffer.
    private val v5TerrainDelta = FloatArray(gridW * gridH)
    private var lastShorelineTerrainUpdateMs = 0L

    private val shorelineAdvanceAccum = FloatArray(gridW)

    private val foamPath = android.graphics.Path()
    private val foamDetailPath = android.graphics.Path()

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
    private val shorelinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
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
        shorelineTerrainDelta.fill(0f)
        shorelineTerrainStrength.fill(0f)
        foamMemory.fill(0f)

        waterDepth.fill(0f)
        waterDepthDelta.fill(0f)
        waterFlowX.fill(0f)
        waterFlowY.fill(0f)

        suspendedSediment.fill(0f)
        sedimentDelta.fill(0f)
        v5TerrainDelta.fill(0f)

        shorelineStartMs = SystemClock.uptimeMillis()
        lastShorelineWetUpdateMs = shorelineStartMs
        lastShorelineWetRenderMs = 0L
        lastShorelineTerrainUpdateMs = 0L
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
            foamMemory.fill(0f)
            waterDepth.fill(0f)
            waterFlowX.fill(0f)
            waterFlowY.fill(0f)
            suspendedSediment.fill(0f)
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

            if (previous.isFinite() && yEdge > previous + .008f) {
                // Deposit foam at the actual moving water boundary.
                // The stored grid position does not follow the wave afterward.
                val depositY = yEdge.toInt()

                for (offset in 0..5) {
                    val fy = depositY + offset
                    if (fy !in 1 until gridH - 1) continue

                    val noise = shorelineFoamNoise(x * 7 + offset * 19, 71)
                    if (noise < .16f) continue

                    val index = fy * gridW + x
                    val strength = (
                        .58f + noise * .34f
                    ).coerceIn(0f, 1f)

                    foamMemory[index] = max(
                        foamMemory[index],
                        strength
                    )
                }
            }

            if (previous.isFinite()) {
                // Only an advancing wave should work the sand beneath it.
                // Retreating water leaves moisture, but must not trigger a second
                // smoothing pass over terrain it is uncovering.
                // Accumulate even tiny per-frame advances. The previous threshold
                // discarded slow movement frame-by-frame, so most later waves never
                // delivered enough work to reshape an already-disturbed patch.
                val incomingMovement = (yEdge - previous).coerceAtLeast(0f)
                if (incomingMovement > .0001f) {
                    shorelineAdvanceAccum[x] = (
                        shorelineAdvanceAccum[x] + incomingMovement
                    ).coerceAtMost(8f)

                    // Newly submerged sand is fully re-wetted. This resets its
                    // local drying clock whenever another wave reaches it.
                    val wetFrom = max(0, previous.toInt() - 1)
                    val wetTo = min(gridH - 1, yEdge.toInt() + 1)
                    if (wetTo >= wetFrom) {
                        for (gy in wetFrom..wetTo) {
                            val wetIndex = gy * gridW + x
                            if (shorelineWet[wetIndex] < .995f) {
                                shorelineWet[wetIndex] = 1f
                                shorelineWetDirty = true
                                shorelineWetHasMoisture = true
                            }
                        }
                    }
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

        // Update per-cell shoreline moisture at 10 Hz; re-wetting resets individual cells.
        if (lastShorelineWetUpdateMs == 0L) {
            lastShorelineWetUpdateMs = now
        }

        if (now - lastShorelineWetUpdateMs >= 100L) {
            val dryDt = ((now - lastShorelineWetUpdateMs) * .001f)
                .coerceIn(.001f, .5f)

            lastShorelineWetUpdateMs = now

            if (shorelineWetHasMoisture) {
                // 5s exponential time constant: about 95% dry-color recovery by 15s.
                val dryFactor = kotlin.math.exp(-dryDt / 5.0f)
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

        // Schedule localized wave-driven terrain smoothing (~5-6 updates/sec).
        if (
            now - lastShorelineTerrainUpdateMs >= 180L
        ) {
            val simDt = if (lastShorelineTerrainUpdateMs == 0L) {
                .18f
            } else {
                ((now - lastShorelineTerrainUpdateMs) * .001f)
                    .coerceIn(.12f, .24f)
            }

            lastShorelineTerrainUpdateMs = now
            updateShorelineSimulation(simDt)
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
                AndroidColor.argb(27, 91, 164, 165),
                AndroidColor.argb(39, 91, 171, 168),
                AndroidColor.argb(22, 126, 190, 183)
            ),
            floatArrayOf(0f, .68f, 1f), android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, shorelinePaint)
        shorelinePaint.shader = null

        // No continuous shoreline stroke: the edge is defined by the translucent
        // water sheet and separated foam bubbles, avoiding the artificial traveling line.
        drawShorelineFoam(canvas, edge, elapsed, density)

        // Keep shoreline animation advancing even when no sand particles are active.
        postInvalidateOnAnimation()
    }

    private fun shorelineFoamNoise(x: Int, salt: Int): Float {
        var n = x * 0x45d9f3b + salt * 0x119de1f3
        n = (n xor (n ushr 16)) * 0x45d9f3b
        n = (n xor (n ushr 16)) * 0x45d9f3b
        n = n xor (n ushr 16)
        return (n and 0x7fffffff) / 2147483647f
    }

    private fun drawShorelineFoam(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float
    ) {
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH

        for (x in 1 until gridW - 1 step 2) {
            // Hide foam while it is covered by the water.
            // Do not impose an upper limit: stranded foam remains
            // visible anywhere on the exposed beach until it fades.
            val firstVisibleY = max(
                0,
                edge[x].toInt() - 1
            )

            for (y in firstVisibleY until gridH step 2) {
                val i = y * gridW + x
                val amount = foamMemory[i]

                if (amount < .025f) continue

                val noise = shorelineFoamNoise(x + y * 3, 113)

                val px = x * scaleX
                val py = y * scaleY

                val radius = (
                    .65f + noise * 1.35f
                ) * density

                foamFillPaint.alpha = (
                    amount * 210f
                ).toInt().coerceIn(0, 210)

                canvas.drawCircle(
                    px,
                    py,
                    radius,
                    foamFillPaint
                )

                if (amount > .30f && noise > .25f) {
                    canvas.drawCircle(
                        px + radius * 1.05f,
                        py - radius * .25f,
                        radius * .68f,
                        foamFillPaint
                    )
                }
            }
        }

        foamFillPaint.alpha = 255
    }

    private fun updateShorelineSimulation(dt: Float) {
        val decay = exp(-dt / .85f)

        waterDepthDelta.fill(0f)
        sedimentDelta.fill(0f)

        // Foam remains where it was deposited.
        // Only its intensity changes with time.
        for (i in foamMemory.indices) {
            foamMemory[i] *= decay
            if (foamMemory[i] < .012f) foamMemory[i] = 0f
        }

        // Build the water-depth field from the moving shoreline
        // and the actual underlying sand elevation.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = max(1, edge.toInt() - 48)
            val y1 = min(gridH - 2, edge.toInt() + 42)

            for (y in y0..y1) {
                val i = y * gridW + x

                val surfaceLevel =
                    .012f + (edge - y) * .0048f

                val terrainBed = heights[i] * .58f

                val targetDepth = (
                    surfaceLevel - terrainBed
                ).coerceIn(0f, .38f)

                waterDepth[i] += (
                    targetDepth - waterDepth[i]
                ) * .24f

                if (waterDepth[i] < .0005f) {
                    waterDepth[i] = 0f
                    waterFlowX[i] *= .65f
                    waterFlowY[i] *= .65f
                }
            }
        }

        // Calculate flow from water-depth gradients, not total surface
        // elevation. Adding terrain elevation back to calculated depth
        // cancels the trench shape and prevents water entering depressions.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            val y0 = max(1, edge.toInt() - 48)
            val y1 = min(gridH - 2, edge.toInt() + 42)

            // Incoming wave momentum is accumulated between simulation steps.
            val incomingPush = (
                shorelineAdvanceAccum[x] * .28f
            ).coerceIn(0f, .55f)

            val retreatPush = if (shorelineEdgeDelta[x] < -.02f) {
                shorelineEdgeDelta[x] * .8f
            } else {
                0f
            }

            for (y in y0..y1) {
                val i = y * gridW + x

                val gradientX = (
                    waterDepth[i + 1] - waterDepth[i - 1]
                ) * .5f

                val gradientY = (
                    waterDepth[i + gridW] -
                        waterDepth[i - gridW]
                ) * .5f

                waterFlowX[i] = (
                    waterFlowX[i] - gradientX * 2.8f * dt
                ).coerceIn(-.8f, .8f) * .88f

                waterFlowY[i] = (
                    waterFlowY[i] -
                        gradientY * 2.8f * dt +
                        incomingPush +
                        retreatPush
                ).coerceIn(-.8f, .8f) * .88f
            }
        }

        // Conservative water and sediment exchange between neighbors.
        // Each pair is processed once, with equal and opposite transfers.
        for (x in 1 until gridW - 2) {
            val edge = shorelineCurrentEdge[x]
            val y0 = max(1, edge.toInt() - 48)
            val y1 = min(gridH - 2, edge.toInt() + 42)

            for (y in y0..y1) {
                val i = y * gridW + x

                val right = i + 1
                val below = i + gridW

                val centerSurface =
                    heights[i] * .58f + waterDepth[i]

                for (direction in 0..1) {
                    val n = if (direction == 0) right else below

                    val neighborSurface =
                        heights[n] * .58f + waterDepth[n]

                    val difference = centerSurface - neighborSurface

                    if (abs(difference) < .0001f) continue

                    val donor = if (difference > 0f) i else n
                    val receiver = if (difference > 0f) n else i

                    val available = waterDepth[donor]
                    if (available <= .001f) continue

                    val transfer = min(
                        available * .12f,
                        abs(difference) * .22f * dt
                    )

                    if (transfer <= .000001f) continue

                    waterDepthDelta[donor] -= transfer
                    waterDepthDelta[receiver] += transfer

                    val concentration =
                        suspendedSediment[donor] /
                            max(.001f, available)

                    val sedimentTransfer = min(
                        suspendedSediment[donor] * .12f,
                        concentration * transfer * .65f
                    )

                    sedimentDelta[donor] -= sedimentTransfer
                    sedimentDelta[receiver] += sedimentTransfer
                }
            }
        }

        // Apply water and sediment transfers.
        for (i in waterDepth.indices) {
            waterDepth[i] = (
                waterDepth[i] + waterDepthDelta[i]
            ).coerceIn(0f, .42f)

            suspendedSediment[i] = (
                suspendedSediment[i] + sedimentDelta[i]
            ).coerceAtLeast(0f)
        }

        // Erosion and deposition.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            val y0 = max(1, edge.toInt() - 48)
            val y1 = min(gridH - 2, edge.toInt() + 42)

            for (y in y0..y1) {
                val i = y * gridW + x

                val depth = waterDepth[i]
                if (depth <= .002f) continue

                val speed = sqrt(
                    waterFlowX[i] * waterFlowX[i] +
                        waterFlowY[i] * waterFlowY[i]
                )

                // Only disturbed, loose sand is eligible for erosion.
                if (excavation[i] > .004f && speed > .045f) {
                    val erosion = min(
                        excavation[i] * .00035f,
                        speed * depth * dt * .018f
                    )

                    heights[i] = (
                        heights[i] - erosion
                    ).coerceIn(-.82f, .66f)

                    suspendedSediment[i] += erosion
                }

                // Slower water deposits the material it was carrying.
                val retreating =
                    shorelineEdgeDelta[x] < -.02f

                val depositRate = if (retreating) .42f else .18f

                if (
                    suspendedSediment[i] > .000001f &&
                        (speed < .12f || retreating)
                ) {
                    val deposit = min(
                        suspendedSediment[i],
                        suspendedSediment[i] *
                            depositRate * dt
                    )

                    heights[i] = (
                        heights[i] + deposit
                    ).coerceIn(-.82f, .66f)

                    suspendedSediment[i] -= deposit
                }
            }
        }

        // Final slope settling: move excess material from steep,
        // disturbed areas into neighboring lower cells.
        heights.copyInto(shorelineSmoothScratch)
        v5TerrainDelta.fill(0f)

        for (x in 1 until gridW - 2) {
            val edge = shorelineCurrentEdge[x]
            val y0 = max(1, edge.toInt() - 42)
            val y1 = min(gridH - 2, edge.toInt() + 38)

            for (y in y0..y1) {
                val i = y * gridW + x

                for (direction in 0..1) {
                    val n = if (direction == 0) i + 1 else i + gridW

                    if (
                        max(excavation[i], excavation[n]) < .003f
                    ) continue

                    val wet = max(
                        max(shorelineWet[i], shorelineWet[n]),
                        max(waterDepth[i], waterDepth[n]) * 4f
                    ).coerceIn(0f, 1f)

                    val disturbed = max(
                        excavation[i],
                        excavation[n]
                    )

                    if (wet < .08f && disturbed < .003f) continue

                    val reposeDifference =
                        if (wet > .20f) .008f else .017f

                    val difference =
                        shorelineSmoothScratch[i] -
                            shorelineSmoothScratch[n]

                    val excess =
                        abs(difference) - reposeDifference

                    if (excess <= 0f) continue

                    val transfer = min(
                        excess * if (wet > .20f) .28f else .12f,
                        if (wet > .20f) .004f else .0012f
                    )

                    if (difference > 0f) {
                        v5TerrainDelta[i] -= transfer
                        v5TerrainDelta[n] += transfer
                    } else {
                        v5TerrainDelta[i] += transfer
                        v5TerrainDelta[n] -= transfer
                    }
                }
            }
        }

        for (i in heights.indices) {
            val movement = v5TerrainDelta[i]
            if (abs(movement) < .000001f) continue

            heights[i] = (
                shorelineSmoothScratch[i] + movement
            ).coerceIn(-.82f, .66f)
        }

        needsRender = true

        shorelineAdvanceAccum.fill(0f)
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