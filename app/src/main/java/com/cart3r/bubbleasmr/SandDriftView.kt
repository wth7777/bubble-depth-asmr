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
    private data class ShoreFoamParticle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var age: Float,
        val lifetime: Float,
        val radius: Float,
        val seed: Int,
        var stranded: Boolean = false,
        var strandedAge: Float = 0f
    )
    private data class BioPlanktonParticle(
        var x: Float,
        var y: Float,
        val driftX: Float,
        val driftY: Float,
        val phase: Float,
        val radius: Float,
        val brightness: Float
    )

    // SHORELINE_FLOW_V2_3: water-advected foam + balanced mineral grains + bio wake
    private val shorelineFoam = ArrayList<ShoreFoamParticle>(900)
    private var foamRandom = 0x61C88647
    private var lastFoamUpdateMs = 0L

    private var bioluminescentNightEnabled = false

    private val bioParticles = ArrayList<BioPlanktonParticle>(540)

    private var bioRandom = 0x2C9277B5

    private var lastBioParticleUpdateMs = 0L
    private var lastBioTrailUpdateMs = 0L
    private var lastBioRenderMs = 0L

    private var bioWaveVolume = 0.36f

    private val bioPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val bioGlowPath = android.graphics.Path()

    private val bioGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val bioTouchBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val bioTouchPoints = HashMap<Int, Point>()
    private val lastBioTouchExcitation = HashMap<Int, Point>()

    private fun nextFoamRandom(): Float {
        foamRandom = foamRandom * 1664525 + 1013904223
        return ((foamRandom ushr 8) and 0x00FFFFFF) / 16777215f
    }

    private fun nextBioRandom(): Float {
        bioRandom = bioRandom * 1664525 + 1013904223
        return ((bioRandom ushr 8) and 0x00FFFFFF) / 16777215f
    }

    /** Stable, allocation-free event randomness: no per-frame flicker or Random objects. */
    private fun breakerHash(index: Int, salt: Int): Float {
        var value = index * 0x45D9F3B + salt * 0x119DE1F3
        value = (value xor (value ushr 16)) * 0x45D9F3B
        value = value xor (value ushr 16)
        return ((value ushr 8) and 0x00FFFFFF) / 16777215f
    }

    private fun seedBioParticles() {
        bioParticles.clear()
        repeat(500) {
            val x = nextBioRandom() * (gridW - 1)
            val y = gridH * (
                0.145f + nextBioRandom() * 0.245f
            )

            bioParticles.add(
                BioPlanktonParticle(
                    x = x,
                    y = y,
                    driftX = (nextBioRandom() - 0.5f) * 0.42f,
                    driftY = (nextBioRandom() - 0.5f) * 0.20f,
                    phase = nextBioRandom() * 6.283185f,
                    radius = 0.22f + nextBioRandom() * 0.70f,
                    brightness = 0.35f + nextBioRandom() * 0.65f
                )
            )
        }
    }

    private val gridW = 288
    private val gridH = 480
    private val bioTrail = FloatArray(gridW * gridH)
    // Short-lived excitation from wave impact and direct finger disturbance.
    private val bioImpact = FloatArray(gridW * gridH)
    private val bioTouch = FloatArray(gridW * gridH)
    // Tracks which pointer last excited each cell, for overlap suppression.
    private val bioTouchPointer = IntArray(gridW * gridH) { -1 }
    private var lastBioExcitationUpdateMs = 0L
    private val heights = FloatArray(gridW * gridH)
    private val pixels = IntArray(gridW * gridH)
    private val texture = FloatArray(gridW * gridH)
    private val grainTone = ByteArray(gridW * gridH)
    private val seep = FloatArray(gridW * gridH)
    // Shoreline moisture is independent of hand-digging seepage and slowly dries after retreat.
    private val shorelineWet = FloatArray(gridW * gridH)
    private var shorelineEnabled = false
    // Visual nearshore wave strength; independent from the Ocean Waves audio volume.
    private var shorelineWaveMotion = 0.62f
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

    // Signed shoreline displacement queued between terrain-simulation ticks.
    // Separate queues prevent incoming and retreating motion from cancelling.
    private val shorelineAdvanceAccum = FloatArray(gridW)
    private val shorelineRetreatAccum = FloatArray(gridW)
    private val shorelineStepAdvance = FloatArray(gridW)
    private val shorelineStepRetreat = FloatArray(gridW)
    private val shorelineFoamAdvance = FloatArray(gridW)
    private var shorelineSimulationTimeDebt = 0f
    private val shorelineFoamCycleSpawned = BooleanArray(gridW)

    private val foamPath = android.graphics.Path()
    private val foamDetailPath = android.graphics.Path()
    // Reused paths and paints for the small offshore wave fronts. These are deliberately
    // separate from shoreline foam particles so the pre-shore breakers never disturb
    // the proven v2.5 shoreline foam transport or terrain timing.
    private val nearshoreWavePath = android.graphics.Path()
    private val nearshoreWaveHighlightPath = android.graphics.Path()
    // Per-event contact memory: once a secondary-breaker foam patch reaches exposed
    // sand, its Y position is latched so later shoreline retreat cannot pull it along.
    private val breakerFoamContactY = Array(3) { FloatArray(gridW) { Float.NaN } }
    private val breakerFoamBaseEdge = Array(3) { FloatArray(gridW) { Float.NaN } }
    private val breakerFoamContactSlot = IntArray(3) { Int.MIN_VALUE }
    private val nearshoreWaveWashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val nearshoreWaveHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val nearshoreWaveFoamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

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
    // Lightweight procedural water optics. These are Canvas primitives clipped
    // to the existing water sheet; they do not allocate a bitmap or simulation grid.
    private val waterCausticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val waterGlintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    // Low-contrast paired contours add shallow-water depth without introducing
    // another simulation or a second full-resolution render pass.
    private val waterContourPath = android.graphics.Path()
    private val waterContourShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val waterContourLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        val batch = ByteArray(50) { when { it < 30 -> 0; it < 40 -> 1; it < 47 -> 2; else -> 3 } }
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
        shorelineRetreatAccum.fill(0f)
        shorelineStepAdvance.fill(0f)
        shorelineStepRetreat.fill(0f)
        shorelineFoamAdvance.fill(0f)
        shorelineSimulationTimeDebt = 0f
        shorelineFoamCycleSpawned.fill(false)
        shorelineTerrainDelta.fill(0f)
        shorelineTerrainStrength.fill(0f)
        shorelineFoam.clear()
        foamRandom = 0x61C88647
        lastFoamUpdateMs = 0L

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
        bioTouchPoints.clear()
        lastBioTouchExcitation.clear()
        previousPinchDistance = Float.NaN
        bioTrail.fill(0f)
        bioTouchPointer.fill(-1)
        bioImpact.fill(0f)
        bioTouch.fill(0f)
        lastBioExcitationUpdateMs = 0L
        lastBioParticleUpdateMs = 0L
        lastBioTrailUpdateMs = 0L
        lastBioRenderMs = 0L

        if (bioluminescentNightEnabled) {
            seedBioParticles()
        }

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
        shorelineAdvanceAccum.fill(0f)
        shorelineRetreatAccum.fill(0f)
        shorelineStepAdvance.fill(0f)
        shorelineStepRetreat.fill(0f)
        shorelineFoamAdvance.fill(0f)
        shorelineSimulationTimeDebt = 0f
        breakerFoamContactY.forEach { it.fill(Float.NaN) }
        breakerFoamBaseEdge.forEach { it.fill(Float.NaN) }
        breakerFoamContactSlot.fill(Int.MIN_VALUE)
        lastShorelineTerrainUpdateMs = 0L
        shorelineFoamCycleSpawned.fill(false)
        shorelineWetDirty = false

        if (!enabled) {
            shorelineWet.fill(0f)
            shorelineWetHasMoisture = false
            shorelineAdvanceAccum.fill(0f)
            shorelineFoam.clear()
            foamRandom = 0x61C88647
            lastFoamUpdateMs = 0L
            waterDepth.fill(0f)
            waterFlowX.fill(0f)
            waterFlowY.fill(0f)
            suspendedSediment.fill(0f)
            needsRender = true
        }

        sandAudio.setWaveAmbience(enabled, bioWaveVolume)
        invalidate()
    }

    fun setBioluminescentNightEnabled(enabled: Boolean) {
        if (bioluminescentNightEnabled == enabled) return

        if (enabled) {
            setShorelineEnabled(true)
            bioluminescentNightEnabled = true
            seedBioParticles()
            lastBioParticleUpdateMs = 0L
            lastBioTrailUpdateMs = 0L
            lastBioRenderMs = 0L
        } else {
            bioluminescentNightEnabled = false
            bioParticles.clear()
            bioTrail.fill(0f)
            bioTouchPoints.clear()
            lastBioTouchExcitation.clear()
            lastBioParticleUpdateMs = 0L
            lastBioTrailUpdateMs = 0L
            lastBioRenderMs = 0L
            bioTouchPointer.fill(-1)
        }

        needsRender = true
        invalidate()
    }

    /** Controls only the visible, gentle wave fronts; audio volume remains independent. */
    fun setShorelineWaveMotion(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (abs(next - shorelineWaveMotion) < 0.005f) return
        shorelineWaveMotion = next
        invalidate()
    }

    fun setWaveAmbienceVolume(volume: Float) {
        bioWaveVolume = volume.coerceIn(0f, 1f)
        sandAudio.setWaveAmbience(
            shorelineEnabled,
            bioWaveVolume
        )
    }
    /** Deposit a localized, short-lived plankton excitation in simulation coordinates. */
    private fun exciteBioAt(x: Float, y: Float, strength: Float, radius: Float, field: FloatArray) {
        if (!bioluminescentNightEnabled || width <= 0 || height <= 0) return
        val cx = x.toInt().coerceIn(1, gridW - 2)
        val cy = y.toInt().coerceIn(1, gridH - 2)
        val r = radius.toInt().coerceAtLeast(1)
        val r2 = radius * radius
        for (gy in max(1, cy - r)..min(gridH - 2, cy + r)) {
            for (gx in max(1, cx - r)..min(gridW - 2, cx + r)) {
                val dx = gx - x
                val dy = gy - y
                val d2 = dx * dx + dy * dy
                if (d2 > r2) continue
                val falloff = 1f - d2 / r2
                val irregular = 0.72f + 0.28f * (((gx * 73856093) xor (gy * 19349663)) and 255) / 255f
                val index = gy * gridW + gx
                field[index] = max(field[index], strength * falloff * falloff * irregular)
            }
        }
        needsRender = true
    }

    /** Touch only excites plankton in the water or in recently wetted shoreline sand. */
    private fun exciteBioTouch(pointerId: Int, x: Float, y: Float, strength: Float) {
        if (!bioluminescentNightEnabled) return

        // Check if we excited near this location recently for this pointer
        val lastPos = lastBioTouchExcitation[pointerId]
        if (lastPos != null) {
            val dx = x - lastPos.x
            val dy = y - lastPos.y
            if (sqrt(dx * dx + dy * dy) < 8.5f) return
        }

        val gx = x.toInt().coerceIn(0, gridW - 1)
        val edge = shorelineCurrentEdge[gx]
        val inWaterOrWash = edge > 0f && (y <= edge + 11f ||
            shorelineWet[(y.toInt().coerceIn(0, gridH - 1)) * gridW + gx] > 0.08f)
        if (inWaterOrWash) {
            val reach = 9
            val cx = x.toInt().coerceIn(1, gridW - 2)
            val cy = y.toInt().coerceIn(1, gridH - 2)
            val bloomStrength = strength.coerceIn(0.42f, 0.52f)

            for (gy in max(1, cy - reach)..min(gridH - 2, cy + reach)) {
                for (gx in max(1, cx - reach)..min(gridW - 2, cx + reach)) {
                    val dx = gx - x
                    val dy = gy - y
                    val distance = sqrt(dx * dx + dy * dy)
                    if (distance > reach) continue

                    val angle = kotlin.math.atan2(dy, dx)
                    val organicRadius =
                        18.5f +
                        kotlin.math.sin(angle * 3f + x * 0.09f) * 2.5f +
                        kotlin.math.sin(angle * 5f - y * 0.07f) * 1.3f

                    val normalized = distance / organicRadius.coerceAtLeast(1f)
                    val radialGlow = exp(
                        -(normalized * normalized) * 2.15f
                    ).toFloat()

                    val hash = ((gx * 73856093) xor (gy * 19349663)) and 255
                    val irregular = 0.78f + 0.22f * (hash / 255f)

                    val value = (
                        bloomStrength * radialGlow * irregular
                    ).coerceIn(0f, 1f)

                    val index = gy * gridW + gx
                    // Geometric overlap suppression: check whether any other
                    // currently active pointer's touch field also covers this
                    // cell. If so, suppress the overlap region so two nearby
                    // fingers do not build up a single solid bright patch.
                    // Outer portions of each field remain at full strength.
                    var overlapFactor = 1.0f
                    for ((otherId, otherPoint) in bioTouchPoints) {
                        if (otherId == pointerId) continue
                        val qDx = gx - otherPoint.x
                        val qDy = gy - otherPoint.y
                        val qDistance = sqrt(qDx * qDx + qDy * qDy)
                        if (qDistance <= reach) {
                            // This cell lies within another pointer's field too.
                            // Suppress proportional to how strongly the other
                            // pointer glows here (stronger near its center).
                            val qNormalized = qDistance / reach.toFloat().coerceAtLeast(1f)
                            val qGlow = exp(-(qNormalized * qNormalized) * 2.15f).toFloat()
                            overlapFactor = min(overlapFactor, 1.0f - qGlow * 0.65f)
                        }
                    }
                    val suppressedValue = (value * overlapFactor.coerceIn(0.35f, 1.0f))
                        .coerceIn(0f, 1f)
                    bioTouch[index] = max(bioTouch[index], suppressedValue)
                    bioTouchPointer[index] = pointerId
                }
            }

            lastBioTouchExcitation[pointerId] = Point(x, y)
            needsRender = true
        }
    }

    /** Decay independent excitation fields without touching shoreline moisture or terrain. */
    private fun updateBioExcitation(now: Long) {
        if (!bioluminescentNightEnabled) return
        if (lastBioExcitationUpdateMs == 0L) {
            lastBioExcitationUpdateMs = now
            return
        }
        val dt = ((now - lastBioExcitationUpdateMs) * 0.001f).coerceIn(0.001f, 0.12f)
        if (dt < 0.045f) return
        lastBioExcitationUpdateMs = now
        val impactFade = exp(-dt / 1.05f)
        val touchFade = exp(-dt / 1.15f)
        var active = false
        for (i in bioImpact.indices) {
            val a = bioImpact[i] * impactFade
            val b = bioTouch[i] * touchFade
            bioImpact[i] = if (a > 0.012f) a else 0f
            bioTouch[i] = if (b > 0.012f) b else 0f
            if (bioImpact[i] > 0f || bioTouch[i] > 0f) active = true
        }
        if (active) needsRender = true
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
        if (bioluminescentNightEnabled) drawBioluminescentSparkles(canvas)
        if (bioluminescentNightEnabled) {
            drawBioluminescentTouchBlooms(canvas)
        }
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
            nx * .025f +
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

        // Resting shoreline averages about 44% shallow water / 56% sculptable sand.
        val normalizedEdge =
            .365f +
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
                // Accumulate even tiny per-frame advances. The previous threshold
                // discarded slow movement frame-by-frame, so most later waves never
                // delivered enough work to reshape an already-disturbed patch.
                val movement = yEdge - previous
                val incomingMovement = movement.coerceAtLeast(0f)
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
                } else if (movement < -0.0001f) {
                    shorelineRetreatAccum[x] = (
                        shorelineRetreatAccum[x] - movement
                    ).coerceAtMost(8f)
                }
            }

            // Plankton excitation is no longer deposited by the gentle shoreline
            // wash. The offshore secondary breaker/foam event is the primary source.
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
                // No retreat-edge plankton deposits: shoreline glow stays minimal.
            }

            shorelinePreviousEdge[x] = yEdge
        }

        if (
            bioluminescentNightEnabled &&
            (
                lastBioTrailUpdateMs == 0L ||
                now - lastBioTrailUpdateMs >= 100L
            )
        ) {
            val fadeDt = if (lastBioTrailUpdateMs == 0L) {
                0.10f
            } else {
                ((now - lastBioTrailUpdateMs) * 0.001f)
                    .coerceIn(0.05f, 0.30f)
            }

            lastBioTrailUpdateMs = now

            var hasGlow = false

            for (i in bioTrail.indices) {
                val before = bioTrail[i]

                if (before > 0.002f) {
                    // Deterministic per-cell lifetimes: each organism vanishes on its own schedule.
                    val hash = ((i * 1664525 + 1013904223) ushr 16) and 1023
                    val lifetime = 0.38f + (hash / 1023f) * 1.95f
                    val fade = kotlin.math.exp(-fadeDt / lifetime)
                    val after = before * fade

                    if (after > 0.002f) {
                        bioTrail[i] = after
                        hasGlow = true
                    } else {
                        bioTrail[i] = 0f
                    }
                }
            }

            if (
                hasGlow &&
                (
                    lastBioRenderMs == 0L ||
                    now - lastBioRenderMs >= 180L
                )
            ) {
                needsRender = true
                lastBioRenderMs = now
            }
        }

        updateBioExcitation(now)

        // Update per-cell shoreline moisture at 10 Hz; re-wetting resets individual cells.
        if (lastShorelineWetUpdateMs == 0L) {
            lastShorelineWetUpdateMs = now
        }

        if (now - lastShorelineWetUpdateMs >= 100L) {
            val dryDt = ((now - lastShorelineWetUpdateMs) * .001f)
                .coerceIn(.001f, .5f)

            lastShorelineWetUpdateMs = now

            if (shorelineWetHasMoisture) {
                // Slow moisture memory: wet sand visibly darkens, then dries gradually.
                val dryFactor = kotlin.math.exp(-dryDt / 22.0f)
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

        // Keep simulation time and sampled boundary travel in step. A delayed
        // render callback is split into bounded substeps; unprocessed time and
        // displacement remain queued for the next callback.
        val elapsedMs = if (lastShorelineTerrainUpdateMs == 0L) {
            180L
        } else {
            now - lastShorelineTerrainUpdateMs
        }
        if (elapsedMs > 750L) {
            // A long suspension is not a real wave impulse. Rebase the clock and
            // discard stale queued travel rather than injecting a giant catch-up.
            lastShorelineTerrainUpdateMs = now
            shorelineSimulationTimeDebt = 0f
            shorelineAdvanceAccum.fill(0f)
            shorelineRetreatAccum.fill(0f)
            shorelineStepAdvance.fill(0f)
            shorelineStepRetreat.fill(0f)
            shorelineFoamAdvance.fill(0f)
        } else if (elapsedMs >= 180L) {
            lastShorelineTerrainUpdateMs = now
            val pendingTime = shorelineSimulationTimeDebt + elapsedMs * .001f
            val processedTime = min(pendingTime, .44f)
            val substeps = kotlin.math.ceil(processedTime / .22f)
                .toInt().coerceIn(1, 2)
            val simStep = processedTime / substeps
            val consumedFraction = (processedTime / pendingTime).coerceIn(0f, 1f)
            val perStepFraction = consumedFraction / substeps

            for (stepIndex in 0 until substeps) {
                for (x in 0 until gridW) {
                    shorelineStepAdvance[x] = shorelineAdvanceAccum[x] * perStepFraction
                    shorelineStepRetreat[x] = shorelineRetreatAccum[x] * perStepFraction
                    shorelineFoamAdvance[x] = if (stepIndex == 0) {
                        shorelineAdvanceAccum[x] * consumedFraction
                    } else {
                        0f
                    }
                }
                updateShorelineSimulation(simStep)
                updateShorelineFoam(simStep, allowSpawn = stepIndex == 0)
            }

            val remainingFraction = 1f - consumedFraction
            for (x in 0 until gridW) {
                shorelineAdvanceAccum[x] *= remainingFraction
                shorelineRetreatAccum[x] *= remainingFraction
                shorelineStepAdvance[x] = 0f
                shorelineStepRetreat[x] = 0f
                shorelineFoamAdvance[x] = 0f
            }
            shorelineSimulationTimeDebt = (pendingTime - processedTime).coerceAtLeast(0f)
        }

        // The water sheet is translucent so the underlying sand remains visible.
        val horizonGrid = if (bioluminescentNightEnabled) {
            gridH * 0.135f
        } else {
            0f
        }

        val horizonPx = horizonGrid / gridH * height

        val path = android.graphics.Path().apply {
            moveTo(0f, horizonPx)
            lineTo(width.toFloat(), horizonPx)
            for (x in gridW - 1 downTo 0) {
                lineTo(x.toFloat() / (gridW - 1) * width, edge[x] / gridH * height)
            }
            close()
        }
        // Keep the water almost clear. The sand should remain the dominant surface;
        // the cool tint is only a hint of shallow water, not a painted blue sheet.
        shorelinePaint.shader = if (bioluminescentNightEnabled) {
            android.graphics.LinearGradient(
                0f,
                horizonPx,
                0f,
                height * 0.54f,
                intArrayOf(
                    AndroidColor.rgb(3, 19, 30),
                    AndroidColor.rgb(4, 38, 48),
                    AndroidColor.rgb(5, 54, 61)
                ),
                floatArrayOf(0f, 0.62f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
        } else {
            android.graphics.LinearGradient(
                0f, 0f, 0f, height * .58f,
                intArrayOf(
                    AndroidColor.argb(36, 66, 177, 164),
                    AndroidColor.argb(52, 76, 190, 174),
                    AndroidColor.argb(30, 112, 205, 185)
                ),
                floatArrayOf(0f, .68f, 1f), android.graphics.Shader.TileMode.CLAMP
            )
        }

        if (bioluminescentNightEnabled) {
            drawNightSky(canvas, elapsed, density)
        }

        canvas.drawPath(path, shorelinePaint)
        shorelinePaint.shader = null

        if (bioluminescentNightEnabled) {
            drawBioluminescentWater(
                canvas,
                edge,
                elapsed,
                density,
                now
            )
        }

        // Reuse the exact water-sheet boundary and clip; caustics/glints remain
        // inside the translucent water and never spill onto exposed sand.
        drawWaterOptics(canvas, path, elapsed, density)
        drawSecondaryBreakingWaves(canvas, edge, elapsed, density)

        // No continuous shoreline stroke: the edge is defined by the translucent
        // water sheet and separated foam bubbles, avoiding the artificial traveling line.
        drawShorelineFoam(canvas, edge, elapsed, density)

        // Keep shoreline animation advancing even when no sand particles are active.
        postInvalidateOnAnimation()
    }

    /**
     * Subtle, moving light fragments inspired by physically focused shoreline
     * caustics. A pair of low-frequency wave fields gates each fragment, so the
     * highlights appear, drift and disappear instead of scrolling as a texture.
     * The effect is intentionally sparse and uses only a few dozen Canvas marks.
     */
    private fun drawWaterOptics(
        canvas: Canvas,
        waterClip: android.graphics.Path,
        elapsed: Float,
        density: Float
    ) {
        if (width <= 0 || height <= 0) return
        val night = bioluminescentNightEnabled
        val phaseTime = elapsed.coerceAtLeast(0f)
        canvas.save()
        canvas.clipPath(waterClip)

        // Soft caustic fragments: two crossing ripple fields create intermittent
        // focused patches. Their positions drift slowly with the surface motion.
        waterCausticPaint.color = if (night) {
            AndroidColor.rgb(70, 211, 207)
        } else {
            AndroidColor.rgb(174, 238, 219)
        }
        waterCausticPaint.strokeWidth = (if (night) 0.72f else 0.82f) * density
        for (i in 0 until 56) {
            val seedX = breakerHash(i, 0xCA01)
            val seedY = breakerHash(i, 0xCA02)
            val drift = phaseTime * (0.010f + breakerHash(i, 0xCA03) * 0.012f)
            val nx = (seedX + drift) % 1f
            val ny = (seedY + sin(phaseTime * 0.42f + seedX * 6.283185f) * 0.009f)
                .coerceIn(0.015f, 0.985f)
            val phase = breakerHash(i, 0xCA04) * 6.283185f
            val waveA = sin((nx * 31f + ny * 17f) * 3.1415927f + phaseTime * 1.05f + phase)
            val waveB = sin((nx * 19f - ny * 37f) * 3.1415927f - phaseTime * 0.82f + phase * 1.71f)
            val focus = waveA * waveB
            if (focus < 0.48f) continue
            val strength = ((focus - 0.48f) / 0.52f).coerceIn(0f, 1f)
            waterCausticPaint.alpha = ((if (night) 10f else 13f) + strength *
                (if (night) 27f else 37f)).toInt().coerceIn(0, if (night) 38 else 50)
            val px = nx * width
            val py = ny * height
            val len = (2.2f + strength * 5.4f) * density
            val bend = sin(phaseTime * 0.9f + phase + nx * 9f) * 1.15f * density
            canvas.drawLine(px, py, px + len, py + bend, waterCausticPaint)
        }

        // Tiny specular fragments are rarer and sharper than the caustics. Day
        // mode gets a restrained sun-white glint; night uses the same motion in cyan.
        waterGlintPaint.color = if (night) {
            AndroidColor.rgb(151, 255, 239)
        } else {
            AndroidColor.rgb(250, 255, 245)
        }
        waterGlintPaint.strokeWidth = (if (night) 0.82f else 0.92f) * density
        for (i in 0 until 22) {
            val seedX = breakerHash(i, 0x61A1)
            val seedY = breakerHash(i, 0x61A2)
            val nx = (seedX + phaseTime * (0.006f + breakerHash(i, 0x61A3) * 0.008f)) % 1f
            val ny = (seedY + sin(phaseTime * 0.68f + seedX * 8f) * 0.006f)
                .coerceIn(0.01f, 0.99f)
            val phase = breakerHash(i, 0x61A4) * 6.283185f
            val sparkle = sin(nx * 39f + phaseTime * 1.72f + phase) *
                sin(ny * 51f - phaseTime * 1.23f + phase * 1.37f)
            if (sparkle < 0.73f) continue
            val strength = ((sparkle - 0.73f) / 0.27f).coerceIn(0f, 1f)
            waterGlintPaint.alpha = ((if (night) 18f else 22f) + strength *
                (if (night) 54f else 68f)).toInt().coerceIn(0, if (night) 74 else 90)
            val px = nx * width
            val py = ny * height
            val len = (2.0f + strength * 3.2f) * density
            canvas.drawLine(px, py, px + len, py - len * 0.12f, waterGlintPaint)
        }
        waterCausticPaint.alpha = 255
        waterGlintPaint.alpha = 255
        canvas.restore()
    }

    /**
     * Very soft, broken-looking depth contours follow the underwater slope.
     * They are clipped to the translucent water sheet and remain deliberately
     * low contrast so the beach still reads as calm shallow water, not stripes.
     */
    private fun drawShallowWaterContours(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float,
        waterClip: android.graphics.Path
    ) {
        val sx = width.toFloat() / (gridW - 1)
        val sy = height.toFloat() / gridH
        val offsets = floatArrayOf(18f, 34f, 55f, 79f)
        val horizon = if (bioluminescentNightEnabled) gridH * 0.135f else 0f
        val save = canvas.save()
        canvas.clipPath(waterClip)

        for (band in offsets.indices) {
            waterContourPath.reset()
            var started = false
            for (x in 2 until gridW - 2 step 2) {
                val nx = x.toFloat() / (gridW - 1)
                val offset = offsets[band]
                val swell = sin(nx * 10.5f + elapsed * (0.19f + band * 0.025f)) * (1.2f + band * 0.28f)
                val cross = sin(nx * 25.0f - elapsed * 0.11f + band * 1.7f) * 0.62f
                val gy = edge[x] - offset + swell + cross
                if (gy <= horizon + 5f || gy >= edge[x] - 7f) continue
                val px = x * sx
                val py = gy * sy
                if (!started) {
                    waterContourPath.moveTo(px, py)
                    started = true
                } else {
                    waterContourPath.lineTo(px, py)
                }
            }
            if (!started) continue

            val depthFade = 1f - band * 0.13f
            waterContourShadowPaint.color = if (bioluminescentNightEnabled) {
                AndroidColor.argb((7f * depthFade).toInt(), 0, 9, 18)
            } else {
                AndroidColor.argb((8f * depthFade).toInt(), 25, 78, 82)
            }
            waterContourShadowPaint.strokeWidth = (1.8f - band * 0.12f) * density
            canvas.save()
            canvas.translate(0f, 1.15f * density)
            canvas.drawPath(waterContourPath, waterContourShadowPaint)
            canvas.restore()

            waterContourLightPaint.color = if (bioluminescentNightEnabled) {
                AndroidColor.argb((10f * depthFade).toInt(), 100, 205, 213)
            } else {
                AndroidColor.argb((13f * depthFade).toInt(), 218, 246, 229)
            }
            waterContourLightPaint.strokeWidth = (0.72f + (3 - band) * 0.08f) * density
            canvas.drawPath(waterContourPath, waterContourLightPaint)
        }
        canvas.restoreToCount(save)
    }

    /** Sparse, independently twinkling plankton flashes on the retreating wet film and touch wake. */
    private fun drawBioluminescentSparkles(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val sx = width.toFloat() / (gridW - 1)
        val sy = height.toFloat() / gridH
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val time = now * 0.001f
        for (y in 1 until gridH - 1 step 3) {
            for (x in 1 until gridW - 1 step 3) {
                val i = y * gridW + x
                // Impact excitation is deposited on the beach side and remains
                // at the location where the breaking event occurred.
                val impactEnergy = bioImpact[i]
                val trailEnergy = bioTrail[i]
                val touchEnergy = bioTouch[i]
                val energy = max(
                    trailEnergy,
                    max(impactEnergy, touchEnergy)
                )
                if (energy < 0.035f) continue
                val hash = ((i * 1103515245 + 12345) ushr 16) and 0x7fff
                val phase = (hash % 6283) * 0.001f
                val twinkle = (0.24f + 0.76f * abs(sin(time * (2.0f + (hash % 9) * 0.19f) + phase)))
                val brightness = (energy * twinkle).coerceIn(0f, 1f)
                val px = x * sx
                val py = y * sy
                val radius = (0.42f + (hash % 5) * 0.12f) * density
                val touchFlash = (touchEnergy * twinkle).coerceIn(0f, 1f)
                val haloScale = if (touchEnergy > 0.08f) 5.2f else 3.1f
                bioPaint.color = AndroidColor.argb(
                    (brightness * if (touchEnergy > 0.08f) 92f else 62f).toInt(),
                    20, 190, 255
                )
                canvas.drawCircle(px, py, radius * haloScale, bioPaint)
                if (touchEnergy > 0.08f) {
                    bioPaint.color = AndroidColor.argb((touchFlash * 92f).toInt(), 28, 214, 255)
                    canvas.drawCircle(px, py, radius * 2.25f, bioPaint)
                }
                bioPaint.color = AndroidColor.argb(
                    (max(brightness, touchFlash * 1.12f).coerceAtMost(1f) * 225f).toInt(),
                    110, 244, 255
                )
                canvas.drawCircle(px, py, radius * (if (touchEnergy > 0.08f) 1.18f else 1f), bioPaint)
                if (brightness > 0.58f && hash % 4 == 0) {
                    bioPaint.color = AndroidColor.argb((brightness * 125f).toInt(), 205, 255, 255)
                    canvas.drawCircle(px, py, radius * 0.38f, bioPaint)
                }
            }
        }
    }

    private fun drawNightSky(canvas: Canvas, elapsed: Float, density: Float) {
        if (!bioluminescentNightEnabled) return

        for (i in 0 until 48) {
            val fx = ((i * 73 + 19) % 997) / 997f
            val fy = ((i * 37 + 11) % 101) / 101f

            val twinkle = (
                0.55f + 0.45f * sin(elapsed * 0.32f + i * 1.71f)
            ).coerceIn(0f, 1f)

            val alpha = (14f + twinkle * 24f).toInt()

            bioPaint.color = AndroidColor.argb(
                alpha,
                155,
                208,
                224
            )

            canvas.drawCircle(
                fx * width,
                fy * height * 0.125f,
                (0.45f + (i % 3) * 0.18f) * density,
                bioPaint
            )
        }
    }

    private fun drawBioluminescentWater(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float,
        now: Long
    ) {
        if (!bioluminescentNightEnabled) return

        val dt = if (lastBioParticleUpdateMs == 0L) {
            0.016f
        } else {
            ((now - lastBioParticleUpdateMs) * 0.001f)
                .coerceIn(0.001f, 0.05f)
        }

        lastBioParticleUpdateMs = now

        val horizon = gridH * 0.135f
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH

        for (particle in bioParticles) {
            particle.x += particle.driftX * dt
            particle.y += particle.driftY * dt

            particle.y += sin(
                elapsed * 0.65f + particle.phase
            ) * 0.035f * dt

            if (particle.x < 0f) particle.x += gridW - 1f
            if (particle.x >= gridW - 1f) particle.x -= gridW - 1f

            val pxIndex = particle.x.toInt().coerceIn(0, gridW - 1)
            val localEdge = edge[pxIndex]

            if (
                particle.y < horizon + 1f ||
                particle.y > localEdge - 2f
            ) {
                particle.y = horizon + nextBioRandom() *
                    max(2f, localEdge - horizon - 4f)
            }

            val shimmer = (
                0.48f + 0.52f * sin(
                    elapsed * 1.25f + particle.phase
                )
            ).coerceIn(0.08f, 1f)

            val intensity = particle.brightness * shimmer
            val px = particle.x * scaleX
            val py = particle.y * scaleY
            val radius = particle.radius * density

            // Soft surrounding halo.
            bioPaint.color = AndroidColor.argb(
                (2f + intensity * 5f).toInt(),
                24,
                150,
                190
            )

            canvas.drawCircle(
                px,
                py,
                radius * 3.8f,
                bioPaint
            )

            // Small luminous plankton core.
            bioPaint.color = AndroidColor.argb(
                (5f + intensity * 13f).toInt(),
                75,
                190,
                210
            )

            canvas.drawCircle(
                px,
                py,
                radius,
                bioPaint
            )
        }
    }

    /** Draw a visible glow that follows each active fingertip during touch. */
    private fun drawBioluminescentTouchBlooms(canvas: Canvas) {
        if (!bioluminescentNightEnabled || bioTouchPoints.isEmpty()) return

        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val sx = width.toFloat() / (gridW - 1)
        val sy = height.toFloat() / gridH
        val radius = 42f * density
        val now = SystemClock.uptimeMillis() * 0.001f

        for ((pointerId, point) in bioTouchPoints) {
            val gx = point.x.toInt().coerceIn(0, gridW - 1)
            val gy = point.y.toInt().coerceIn(0, gridH - 1)
            val edge = shorelineCurrentEdge[gx]

            val inWaterOrWash = edge > 0f && (
                point.y <= edge + 11f ||
                    shorelineWet[gy * gridW + gx] > 0.08f
            )
            if (!inWaterOrWash) continue

            val px = point.x * sx
            val py = point.y * sy

            // Main filled glow: brightest directly around the fingertip.
            bioTouchBloomPaint.shader = android.graphics.RadialGradient(
                px,
                py,
                radius,
                intArrayOf(
                    AndroidColor.argb(78, 22, 205, 255),
                    AndroidColor.argb(42, 25, 190, 255),
                    AndroidColor.argb(15, 20, 160, 235),
                    AndroidColor.TRANSPARENT
                ),
                floatArrayOf(0f, 0.38f, 0.72f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawCircle(px, py, radius, bioTouchBloomPaint)

            // Three soft overlapping lobes create a living, irregular perimeter.
            for (lobe in 0..2) {
                val angle =
                    now * 0.32f +
                    pointerId * 1.71f +
                    lobe * 2.094f

                val wobble = 0.20f + 0.035f *
                    kotlin.math.sin(now * 1.4f + lobe * 2.1f)

                val lx = px + kotlin.math.cos(angle) * radius * wobble
                val ly = py + kotlin.math.sin(angle) * radius * wobble
                val lobeRadius = radius * 0.62f

                bioTouchBloomPaint.shader = android.graphics.RadialGradient(
                    lx,
                    ly,
                    lobeRadius,
                    intArrayOf(
                        AndroidColor.argb(27, 35, 220, 255),
                        AndroidColor.argb(12, 25, 190, 255),
                        AndroidColor.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawCircle(lx, ly, lobeRadius, bioTouchBloomPaint)
            }
        }

        bioTouchBloomPaint.shader = null
    }

    private fun drawBioluminescentWaveEdge(
        canvas: Canvas,
        edge: FloatArray,
        density: Float
    ) {
        if (!bioluminescentNightEnabled) return
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH
        // No permanent neon outline: only recently excited crest cells emit light.
        for (x in 2 until gridW - 2 step 2) {
            val y = (edge[x] + 2f).toInt().coerceIn(1, gridH - 10)
            val idx = y * gridW + x
            val excitation = max(
                max(bioImpact[idx], bioImpact[idx + 3 * gridW]),
                bioImpact[idx + 7 * gridW]
            ).coerceIn(0f, 1f)
            if (excitation < 0.035f) continue
            val flicker = 0.58f + 0.42f * sin(x * 2.17f + SystemClock.uptimeMillis() * 0.012f)
            val a = (excitation * flicker).coerceIn(0f, 1f)
            val px = x * scaleX
            val py = (edge[x] + 3f) * scaleY
            val radius = (0.7f + excitation * 2.5f) * density
            bioPaint.color = AndroidColor.argb((a * 76f).toInt(), 28, 214, 255)
            canvas.drawCircle(px, py, radius * 3.6f, bioPaint)
            bioPaint.color = AndroidColor.argb((a * 210f).toInt(), 104, 246, 255)
            canvas.drawCircle(px, py, radius, bioPaint)
        }
    }

    /**
     * First event: a quiet, shallow shoreline wash. It advances and retreats gently
     * but deliberately does not create a visible foam crest.
     */
    private fun drawGentleNearshoreWaves(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float
    ) {
        val motion = shorelineWaveMotion.coerceIn(0f, 1f)
        if (motion < 0.015f || width <= 0 || height <= 0) return

        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH
        val period = 8.8f
        val visibleDuration = 6.1f
        val cycle = kotlin.math.floor(elapsed / period).toInt()
        val age = elapsed - cycle * period
        if (age < 0f || age > visibleDuration) return

        val progress = (age / visibleDuration).coerceIn(0f, 1f)
        val eased = progress * progress * (3f - 2f * progress)
        nearshoreWavePath.reset()
        nearshoreWaveHighlightPath.reset()
        var first = true
        for (x in 3 until gridW - 3 step 2) {
            val nx = x.toFloat() / (gridW - 1)
            val localProgress = (eased +
                0.018f * sin(nx * 6.283185f + elapsed * 0.17f) +
                0.009f * sin(nx * 15.7f - elapsed * 0.10f)).coerceIn(0f, 1f)
            val startY = -gridH * 0.085f
            val targetY = edge[x] - gridH * 0.025f
            val ripple = sin(nx * 17f + elapsed * 0.72f) * 0.58f +
                sin(nx * 31f - elapsed * 0.48f) * 0.24f
            val crestY = (startY + (targetY - startY) * localProgress + ripple) * scaleY
            val px = x * scaleX
            if (first) {
                nearshoreWavePath.moveTo(px, crestY + 0.75f * density)
                nearshoreWaveHighlightPath.moveTo(px, crestY - 0.55f * density)
                first = false
            } else {
                nearshoreWavePath.lineTo(px, crestY + 0.75f * density)
                nearshoreWaveHighlightPath.lineTo(px, crestY - 0.55f * density)
            }
        }
        if (first) return

        nearshoreWaveWashPaint.color = if (bioluminescentNightEnabled) {
            AndroidColor.rgb(56, 190, 180)
        } else {
            AndroidColor.rgb(100, 190, 190)
        }
        nearshoreWaveWashPaint.alpha = (9f + 16f * motion).toInt().coerceIn(0, 26)
        nearshoreWaveWashPaint.strokeWidth = (1.2f + 1.0f * motion) * density
        canvas.drawPath(nearshoreWavePath, nearshoreWaveWashPaint)

        nearshoreWaveHighlightPaint.color = if (bioluminescentNightEnabled) {
            AndroidColor.rgb(132, 235, 228)
        } else {
            AndroidColor.WHITE
        }
        nearshoreWaveHighlightPaint.alpha = (4f + 8f * motion).toInt().coerceIn(0, 12)
        nearshoreWaveHighlightPaint.strokeWidth = 0.48f * density
        canvas.drawPath(nearshoreWaveHighlightPath, nearshoreWaveHighlightPaint)
        nearshoreWaveWashPaint.alpha = 255
        nearshoreWaveHighlightPaint.alpha = 255
    }

    /**
     * Second event: independently scheduled offshore breakers. Event spacing,
     * approach speed, break location, strength and foam run-out are deterministic
     * random values per event, so they vary naturally without frame-to-frame flicker.
     * Foam is drawn as a moving, fragmented sheet that glides landward after impact.
     */
    private fun drawSecondaryBreakingWaves(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float
    ) {
        val motion = shorelineWaveMotion.coerceIn(0f, 1f)
        if (motion < 0.015f || width <= 0 || height <= 0) return

        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH
        val slotLength = 13.2f
        val currentSlot = kotlin.math.floor(elapsed / slotLength).toInt()
        val firstSlot = max(0, currentSlot - 1)
        val lastSlot = currentSlot + 1
        val foamColor = if (bioluminescentNightEnabled) {
            AndroidColor.rgb(190, 255, 248)
        } else {
            AndroidColor.WHITE
        }

        for (slot in firstSlot..lastSlot) {
            val contactBucket = ((slot % breakerFoamContactY.size) + breakerFoamContactY.size) % breakerFoamContactY.size
            if (breakerFoamContactSlot[contactBucket] != slot) {
                breakerFoamContactY[contactBucket].fill(Float.NaN)
                breakerFoamBaseEdge[contactBucket].fill(Float.NaN)
                breakerFoamContactSlot[contactBucket] = slot
            }
            val chance = breakerHash(slot, 101)
            if (chance < 0.20f) continue // occasional quiet gaps between breakers

            val jitter = (breakerHash(slot, 211) - 0.5f) * 5.6f
            val start = if (slot == 0) {
                2.0f + breakerHash(slot, 307) * 3.0f
            } else {
                slot * slotLength + 2.0f + jitter
            }
            val duration = 4.5f + breakerHash(slot, 401) * 1.9f
            val age = elapsed - start
            if (age < 0f || age > duration + 2.8f) continue

            val speed = (1f / duration).coerceIn(0.155f, 0.225f)
            val strength = (0.42f + breakerHash(slot, 503) * 0.58f) * motion
            val breakProgress = 0.60f + breakerHash(slot, 601) * 0.19f
            val breakOffset = 0.052f + breakerHash(slot, 701) * 0.075f
            // Keep the foam concentrated at the break. Only a small fringe of
            // bubbles receives forward momentum after the short post-impact pause.
            val foamRunout = (6.5f + breakerHash(slot, 809) * 9.5f) *
                (0.60f + strength * 0.35f)
            val foamLife = 2.05f + breakerHash(slot, 907) * 1.25f
            val progress = (age / duration).coerceIn(0f, 1f)
            val breakAge = age - duration * breakProgress

            // The incoming crest travels from beyond the visible water into a
            // randomized offshore break zone, never all the way to the sand edge.
            if (progress <= breakProgress + 0.035f) {
                val approach = (progress / breakProgress).coerceIn(0f, 1f)
                val eased = approach * approach * (3f - 2f * approach)
                nearshoreWavePath.reset()
                nearshoreWaveHighlightPath.reset()
                var first = true
                for (x in 3 until gridW - 3 step 2) {
                    val nx = x.toFloat() / (gridW - 1)
                    val localBreakOffset = breakOffset +
                        0.009f * sin(nx * 13f + slot * 0.71f) +
                        (breakerHash(x / 7, slot + 1201) - 0.5f) * 0.012f
                    val startY = -gridH * 0.075f
                    val breakY = edge[x] - gridH * localBreakOffset
                    val ripple = sin(nx * 18f + elapsed * (0.72f + speed)) * 0.72f +
                        sin(nx * 33f - elapsed * 0.51f) * 0.28f
                    val y = (startY + (breakY - startY) * eased + ripple) * scaleY
                    val px = x * scaleX
                    if (first) {
                        nearshoreWavePath.moveTo(px, y + 0.9f * density)
                        nearshoreWaveHighlightPath.moveTo(px, y - 0.8f * density)
                        first = false
                    } else {
                        nearshoreWavePath.lineTo(px, y + 0.9f * density)
                        nearshoreWaveHighlightPath.lineTo(px, y - 0.8f * density)
                    }
                }
                if (!first) {
                    nearshoreWaveWashPaint.color = if (bioluminescentNightEnabled) {
                        AndroidColor.rgb(67, 181, 190)
                    } else AndroidColor.rgb(84, 194, 178)
                    nearshoreWaveWashPaint.alpha = (if (bioluminescentNightEnabled) {
                        12f + strength * 25f
                    } else {
                        // Day crest must be readable before the foam appears.
                        23f + strength * 27f
                    }).toInt().coerceIn(0, if (bioluminescentNightEnabled) 38 else 50)
                    nearshoreWaveWashPaint.strokeWidth = (if (bioluminescentNightEnabled) {
                        1.5f + strength * 1.6f
                    } else {
                        2.0f + strength * 1.7f
                    }) * density
                    canvas.drawPath(nearshoreWavePath, nearshoreWaveWashPaint)
                    nearshoreWaveHighlightPaint.color = if (bioluminescentNightEnabled) {
                        AndroidColor.rgb(145, 239, 230)
                    } else AndroidColor.rgb(224, 255, 248)
                    nearshoreWaveHighlightPaint.alpha = (if (bioluminescentNightEnabled) {
                        8f + strength * 17f
                    } else {
                        18f + strength * 23f
                    }).toInt().coerceIn(0, if (bioluminescentNightEnabled) 25 else 42)
                    nearshoreWaveHighlightPaint.strokeWidth = (if (bioluminescentNightEnabled) {
                        0.65f
                    } else {
                        0.92f
                    }) * density
                    canvas.drawPath(nearshoreWaveHighlightPath, nearshoreWaveHighlightPaint)
                }
            }

            // Let the breaker read as a compact crest first. After a very slight
            // impact pause, only a small fringe of bubbles rolls forward from it.
            val foamAge = breakAge - 0.14f
            if (foamAge >= 0f && foamAge <= foamLife) {
                val t = (foamAge / foamLife).coerceIn(0f, 1f)
                val travel = 1f - exp(-foamAge * (0.92f + speed * 1.7f))
                val fade = (1f - t * t) * strength
                nearshoreWaveFoamPaint.color = foamColor
                nearshoreWaveFoamPaint.strokeWidth = (1.35f + strength * 1.55f) * density
                foamFillPaint.color = foamColor

                for (x in 5 until gridW - 5 step 4) {
                    val nx = x.toFloat() / (gridW - 1)
                    val along = breakerHash(x / 5, slot + 1709)
                    if (along < 0.16f) continue
                    val localOffset = breakOffset +
                        0.009f * sin(nx * 13f + slot * 0.71f) +
                        (breakerHash(x / 7, slot + 1201) - 0.5f) * 0.012f
                    // Capture the event's shoreline reference once. The foam keeps
                    // its world position if the beach later retracts beneath it.
                    if (!breakerFoamBaseEdge[contactBucket][x].isFinite()) {
                        breakerFoamBaseEdge[contactBucket][x] = edge[x]
                    }
                    val eventEdge = breakerFoamBaseEdge[contactBucket][x]
                    val breakY = eventEdge - gridH * localOffset
                    val localRunout = foamRunout * (0.24f + along * 0.42f) * travel
                    val patchNoise = breakerHash(x / 3, slot + 1901)
                    val movingPatchY = breakY + localRunout +
                        (patchNoise - 0.5f) * (1.1f + 2.0f * travel)
                    // Screen Y increases toward sand. Latch the patch on first contact
                    // with the exposed beach; do not let the changing edge keep advecting it.
                    val latchedY = breakerFoamContactY[contactBucket][x]
                    val patchY = if (latchedY.isFinite()) {
                        latchedY
                    } else if (movingPatchY >= edge[x] - 0.35f) {
                        val contactY = max(movingPatchY, edge[x] + 0.25f)
                        breakerFoamContactY[contactBucket][x] = contactY
                        contactY
                    } else {
                        movingPatchY
                    }
                    val px = x * scaleX
                    val py = patchY * scaleY
                    val alpha = (fade * (58f + patchNoise * 92f)).toInt().coerceIn(0, 145)
                    if (alpha < 5) continue

                    // Concentrate the night-time living glow around the actual offshore
                    // break and its foam, not the old shoreline wash/retreat line.
                    if (bioluminescentNightEnabled && x % 8 == 5) {
                        exciteBioAt(x.toFloat(), (breakY + 1.5f).coerceIn(1f, gridH - 2f),
                            (0.42f + strength * 0.18f).coerceIn(0.42f, 0.62f), 3.1f, bioImpact)
                        exciteBioAt(x.toFloat(), patchY.coerceIn(1f, gridH - 2f),
                            0.34f, 2.6f, bioImpact)
                    }

                    nearshoreWaveFoamPaint.alpha = alpha
                    val dashLength = (3.0f + patchNoise * 6.0f) * scaleX
                    val sideDrift = (breakerHash(x, slot + 2203) - 0.5f) * 1.6f * density
                    canvas.drawLine(px, py, px + dashLength, py + sideDrift, nearshoreWaveFoamPaint)

                    foamFillPaint.alpha = (alpha * 0.82f).toInt().coerceIn(0, 118)
                    val radius = (0.62f + patchNoise * 1.0f) * density
                    canvas.drawCircle(px + dashLength * 0.42f, py - radius * 0.4f, radius, foamFillPaint)
                    if (patchNoise > 0.48f) {
                        val trailing = (breakerHash(x / 5, slot + 2609) - 0.5f) * 2.4f * density
                        canvas.drawCircle(px - radius + trailing, py + radius * 0.85f, radius * 0.72f, foamFillPaint)
                    }
                }
                nearshoreWaveFoamPaint.alpha = 255
                foamFillPaint.alpha = 255
                foamFillPaint.color = AndroidColor.WHITE
            }
        }
        nearshoreWaveWashPaint.alpha = 255
        nearshoreWaveHighlightPaint.alpha = 255
    }

    private fun drawShorelineFoam(
        canvas: Canvas,
        edge: FloatArray,
        elapsed: Float,
        density: Float
    ) {
        val scaleX = width.toFloat() / (gridW - 1)
        val scaleY = height.toFloat() / gridH

        foamFillPaint.color = if (bioluminescentNightEnabled) {
            AndroidColor.rgb(145, 255, 239)
        } else {
            AndroidColor.WHITE
        }

        for (particle in shorelineFoam) {
            // Deposited foam remains at its original impact location.
            // Do not clip it against the newly moving shoreline edge.
            val x = particle.x.toInt().coerceIn(0, gridW - 1)

            val fadeProgress = if (particle.stranded) {
                (particle.strandedAge / 1.8f).coerceIn(0f, 1f)
            } else {
                ((particle.age - (particle.lifetime - 1.25f)) / 1.25f)
                    .coerceIn(0f, 1f)
            }
            val easedFade = fadeProgress * fadeProgress * (3f - 2f * fadeProgress)
            val life = 1f - easedFade
            val alpha = ((if (particle.stranded) 148f else 190f) * life)
                .toInt().coerceIn(0, 190)

            if (alpha < 3) continue

            val px = particle.x * scaleX
            val py = particle.y * scaleY
            val radius = particle.radius * density

            foamFillPaint.alpha = alpha
            if (bioluminescentNightEnabled) {
                val foamFlicker = 0.68f + 0.32f * abs(sin(particle.seed * 0.0017f + particle.age * 8.0f))
                bioPaint.color = AndroidColor.argb((alpha * 0.34f * foamFlicker).toInt(), 12, 188, 255)
                canvas.drawCircle(px, py, radius * 3.25f, bioPaint)
                bioPaint.color = AndroidColor.argb((alpha * 0.76f * foamFlicker).toInt(), 94, 239, 255)
                canvas.drawCircle(px, py, radius * 1.18f, bioPaint)
            }
            canvas.drawCircle(px, py, radius, foamFillPaint)

            val variation = ((particle.seed ushr 8) and 255) / 255f

            if (variation > 0.24f) {
                canvas.drawCircle(
                    px + radius * (0.8f + variation),
                    py - radius * 0.35f,
                    radius * 0.48f,
                    foamFillPaint
                )
            }

            if (variation > 0.68f) {
                canvas.drawCircle(
                    px - radius * 0.72f,
                    py + radius * 0.45f,
                    radius * 0.32f,
                    foamFillPaint
                )
            }
        }

        foamFillPaint.alpha = 255
        foamFillPaint.color = AndroidColor.WHITE
    }

    private fun updateShorelineSimulation(dt: Float) {
        val step = dt.coerceIn(0.04f, 0.22f)
        val count = gridW * gridH

        waterDepthDelta.fill(0f)
        sedimentDelta.fill(0f)
        v5TerrainDelta.fill(0f)

        // 1. Advancing and retreating wave boundary.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val advancing = shorelineStepAdvance[x]
            val retreating = shorelineStepRetreat[x]

            val source = (advancing * 0.085f).coerceIn(0f, 0.055f)

            if (source > 0f) {
                val center = edge.toInt().coerceIn(2, gridH - 3)

                for (offset in -7..2) {
                    val y = center + offset
                    if (y !in 1 until gridH - 1) continue

                    val i = y * gridW + x
                    val weight = when {
                        offset < -4 -> 0.35f
                        offset < 0 -> 1f
                        else -> 0.55f
                    }

                    waterDepth[i] =
                        (waterDepth[i] + source * weight).coerceAtMost(0.42f)

                    waterFlowY[i] =
                        (waterFlowY[i] + source * 2.8f).coerceIn(-1.2f, 1.2f)
                }
            }

            if (retreating > 0.015f) {
                val from = edge.toInt().coerceIn(1, gridH - 2)
                val to = (from + 12).coerceAtMost(gridH - 2)

                for (y in from..to) {
                    val i = y * gridW + x
                    val exposure = ((y - edge) / 12f).coerceIn(0f, 1f)
                    val drain = (retreating * 0.10f + step * 0.32f) *
                        (0.25f + exposure * 0.75f)

                    waterDepth[i] = (waterDepth[i] - drain).coerceAtLeast(0f)
                }
            }
        }

        // 2. Momentum from the actual free-surface gradient.
        // Free surface = terrain elevation + water depth.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = (edge.toInt() - 52).coerceAtLeast(1)
            val y1 = (edge.toInt() + 22).coerceAtMost(gridH - 2)

            for (y in y0..y1) {
                val i = y * gridW + x
                val depth = waterDepth[i]

                if (depth < 0.0003f) {
                    waterFlowX[i] *= 0.82f
                    waterFlowY[i] *= 0.82f
                    continue
                }

                val surfaceLeft = heights[i - 1] * 0.58f + waterDepth[i - 1]
                val surfaceRight = heights[i + 1] * 0.58f + waterDepth[i + 1]
                val surfaceUp = heights[i - gridW] * 0.58f + waterDepth[i - gridW]
                val surfaceDown = heights[i + gridW] * 0.58f + waterDepth[i + gridW]

                val slopeX = (surfaceRight - surfaceLeft) * 0.5f
                val slopeY = (surfaceDown - surfaceUp) * 0.5f

                val wetFactor = (depth / 0.035f).coerceIn(0f, 1f)
                val gravity = 8.5f

                waterFlowX[i] =
                    (waterFlowX[i] - slopeX * gravity * step).coerceIn(-1.2f, 1.2f)

                waterFlowY[i] =
                    (waterFlowY[i] - slopeY * gravity * step).coerceIn(-1.2f, 1.2f)

                val drag = kotlin.math.exp(
                    -step * (1.0f + 1.7f / (depth * 35f + 0.3f))
                )

                waterFlowX[i] *= drag
                waterFlowY[i] *= drag

                val boundaryImpulse =
                    shorelineStepAdvance[x] * 0.16f - shorelineStepRetreat[x] * 0.10f
                if (abs(boundaryImpulse) > 0.0001f) {
                    waterFlowY[i] = (waterFlowY[i] + boundaryImpulse * wetFactor)
                        .coerceIn(-1.2f, 1.2f)
                }
            }
        }

        // 3. Conservative water and sediment face fluxes.
        // Each pair is processed once, with signed flux determining the donor.
        for (x in 1 until gridW - 2) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = (edge.toInt() - 52).coerceAtLeast(1)
            val y1 = (edge.toInt() + 20).coerceAtMost(gridH - 2)

            for (y in y0..y1) {
                val i = y * gridW + x
                if (waterDepth[i] < 0.0005f) continue

                val right = i + 1
                val down = i + gridW

                // Horizontal face.
                run {
                    val neighbor = right
                    val faceVelocity =
                        (waterFlowX[i] + waterFlowX[neighbor]) * 0.5f

                    val surfaceI = heights[i] * 0.58f + waterDepth[i]
                    val surfaceN = heights[neighbor] * 0.58f + waterDepth[neighbor]

                    val signedFlux =
                        faceVelocity *
                        (waterDepth[i] + waterDepth[neighbor]) *
                        0.5f * step * 0.34f +
                        (surfaceI - surfaceN) * step * 0.035f

                    val donor = if (signedFlux >= 0f) i else neighbor
                    val receiver = if (signedFlux >= 0f) neighbor else i

                    val transfer = min(
                        kotlin.math.abs(signedFlux),
                        waterDepth[donor] * 0.12f
                    )

                    if (transfer > 0.000001f) {
                        waterDepthDelta[donor] -= transfer
                        waterDepthDelta[receiver] += transfer

                        val concentration =
                            suspendedSediment[donor] /
                            max(0.001f, waterDepth[donor])

                        val carried = min(
                            suspendedSediment[donor] * 0.12f,
                            concentration * transfer
                        )
sedimentDelta[donor] -= carried
                        sedimentDelta[receiver] += carried
                    }
                }

                // Vertical face.
                run {
                    val neighbor = down
                    val faceVelocity =
                        (waterFlowY[i] + waterFlowY[neighbor]) * 0.5f

                    val surfaceI = heights[i] * 0.58f + waterDepth[i]
                    val surfaceN = heights[neighbor] * 0.58f + waterDepth[neighbor]

                    val signedFlux =
                        faceVelocity *
                        (waterDepth[i] + waterDepth[neighbor]) *
                        0.5f * step * 0.34f +
                        (surfaceI - surfaceN) * step * 0.035f

                    val donor = if (signedFlux >= 0f) i else neighbor
                    val receiver = if (signedFlux >= 0f) neighbor else i

                    val transfer = min(
                        kotlin.math.abs(signedFlux),
                        waterDepth[donor] * 0.12f
                    )

                    if (transfer > 0.000001f) {
                        waterDepthDelta[donor] -= transfer
                        waterDepthDelta[receiver] += transfer

                        val concentration =
                            suspendedSediment[donor] /
                            max(0.001f, waterDepth[donor])

                        val carried = min(
                            suspendedSediment[donor] * 0.12f,
                            concentration * transfer
                        )

                        sedimentDelta[donor] -= carried
                        sedimentDelta[receiver] += carried
                    }
                }
            }
        }

        // 4. Apply conservative transport.
        for (i in 0 until count) {
            waterDepth[i] =
                (waterDepth[i] + waterDepthDelta[i]).coerceIn(0f, 0.42f)

            suspendedSediment[i] =
                (suspendedSediment[i] + sedimentDelta[i]).coerceAtLeast(0f)
        }

        // 5. Erosion and deposition.
        for (x in 1 until gridW - 1) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = (edge.toInt() - 50).coerceAtLeast(1)
            val y1 = (edge.toInt() + 18).coerceAtMost(gridH - 2)

            for (y in y0..y1) {
                val i = y * gridW + x
                val depth = waterDepth[i]
                if (depth < 0.001f) continue

                val vx = waterFlowX[i]
                val vy = waterFlowY[i]
                val speed = sqrt(vx * vx + vy * vy)

                val wetness = max(
                    shorelineWet[i],
                    (depth * 5f).coerceIn(0f, 1f)
                )

                val loose = (excavation[i] * 1.8f + wetness * 0.18f)
                    .coerceIn(0f, 1f)

                val criticalSpeed = 0.075f + (1f - loose) * 0.12f
                val excessSpeed = (speed - criticalSpeed).coerceAtLeast(0f)

                if (excessSpeed > 0f) {
                    val erosion = min(
                        min(
                            excavation[i] * 0.0018f,
                            excessSpeed * depth * step * 0.012f
                        ),
                        0.0018f
                    )

                    if (erosion > 0f) {
                        heights[i] =
                            (heights[i] - erosion).coerceIn(-0.82f, 0.66f)

                        suspendedSediment[i] += erosion
                    }
                }

                val capacity = (
                    0.62f * min(depth, 0.15f) *
                    excessSpeed * excessSpeed
                ).coerceAtLeast(0f)

                val sediment = suspendedSediment[i]

                if (sediment > capacity) {
                    val excess = sediment - capacity
                    val deposit = min(excess, excess * 0.75f * step)

                    if (deposit > 0f) {
                        heights[i] =
                            (heights[i] + deposit).coerceIn(-0.82f, 0.66f)

                        suspendedSediment[i] =
                            (suspendedSediment[i] - deposit).coerceAtLeast(0f)
                    }
                }
            }
        }

        // 6. Conservative wet-sand slumping.
        heights.copyInto(shorelineSmoothScratch)
        v5TerrainDelta.fill(0f)

        for (x in 1 until gridW - 2) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = (edge.toInt() - 42).coerceAtLeast(1)
            val y1 = (edge.toInt() + 28).coerceAtMost(gridH - 2)

            for (y in y0..y1) {
                val i = y * gridW + x

                for (direction in 0..1) {
                    val n = if (direction == 0) i + 1 else i + gridW

                    val wet = max(
                        max(shorelineWet[i], shorelineWet[n]),
                        max(waterDepth[i], waterDepth[n]) * 4f
                    ).coerceIn(0f, 1f)

                    val disturbed = max(excavation[i], excavation[n])
                    if (disturbed < 0.002f && wet < 0.12f) continue

                    val repose = 0.018f - wet * 0.010f
                    val difference =
                        shorelineSmoothScratch[i] - shorelineSmoothScratch[n]

                    val excess = kotlin.math.abs(difference) - repose
                    if (excess <= 0f) continue

                    val rate = 0.22f + wet * 0.34f
                    val transfer = min(
                        excess * rate * step,
                        if (wet > 0.25f) 0.0018f else 0.00065f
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

        for (i in 0 until count) {
            heights[i] =
                (shorelineSmoothScratch[i] + v5TerrainDelta[i])
                    .coerceIn(-0.82f, 0.66f)
        }

        // 7. Underwater micro-sediment redistribution.
        //
        // This pass only works where BOTH cells contain water.
        // It gently moves material from a slightly higher cell to
        // a slightly lower cell. Every transfer is equal and opposite,
        // preserving local sand mass.
        //
        // Larger terrain features and sculpted channels are protected
        // by the small-difference threshold and limited transfer rate.

        heights.copyInto(shorelineSmoothScratch)
        v5TerrainDelta.fill(0f)

        for (x in 1 until gridW - 2) {
            val edge = shorelineCurrentEdge[x]
            if (edge <= 0f) continue

            val y0 = (edge.toInt() - 50).coerceAtLeast(1)
            val y1 = (edge.toInt() + 20).coerceAtMost(gridH - 2)

            for (y in y0..y1) {
                val i = y * gridW + x

                for (direction in 0..1) {
                    val n = if (direction == 0) i + 1 else i + gridW

                    // Both cells must actually be submerged.
                    val sharedDepth = min(waterDepth[i], waterDepth[n])
                    if (sharedDepth < .0007f) continue

                    val wetFactor = (sharedDepth / .018f).coerceIn(0f, 1f)

                    val speedX = (waterFlowX[i] + waterFlowX[n]) * .5f
                    val speedY = (waterFlowY[i] + waterFlowY[n]) * .5f
                    val flowSpeed = sqrt(speedX * speedX + speedY * speedY)

                    val difference =
                        shorelineSmoothScratch[i] - shorelineSmoothScratch[n]

                    val absoluteDifference = kotlin.math.abs(difference)

                    // Only remove small-scale irregularities.
                    // Larger differences remain for the existing slumping
                    // and sediment transport systems to handle.
                    val threshold = .0025f + (1f - wetFactor) * .0012f
                    val excess = absoluteDifference - threshold

                    if (excess <= 0f) continue

                    val mobility =
                        (0.10f + wetFactor * 0.10f + flowSpeed * .015f)
                            .coerceIn(.10f, .24f)

                    val transfer = min(
                        min(
                            excess * mobility * step,
                            .00032f
                        ),
                        absoluteDifference * .20f
                    )

                    if (transfer <= 0f) continue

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

        // Apply equal-and-opposite transfers.
        for (i in 0 until count) {
            heights[i] =
                (shorelineSmoothScratch[i] + v5TerrainDelta[i])
                    .coerceIn(-0.82f, 0.66f)
        }

        needsRender = true
    }

    private fun shorelineFoamPhaseAt(x: Int, nowSeconds: Float): Float {
        val nx = x.toFloat() / (gridW - 1)

        val rawPhase = nowSeconds / 9.2f +
            nx * .025f +
            .018f * sin(
                nx * (Math.PI.toFloat() * 2f * 1.4f) +
                    nowSeconds * .13f
            )

        return ((rawPhase % 1f) + 1f) % 1f
    }

    // Foam is advected by the same shallow-water velocity field
    // that drives the existing water and sediment transport. No launch-to-target path.
    private fun updateShorelineFoam(dt: Float, allowSpawn: Boolean) {
        val step = dt.coerceIn(0.04f, 0.22f)
        val elapsedSeconds =
            (SystemClock.uptimeMillis() - shorelineStartMs) * 0.001f

        // The first shoreline wash is deliberately foam-free in both day and night.
        // All visible breaker foam is generated by drawSecondaryBreakingWaves().
        // Keep the legacy particle advection below intact for compatibility.

        val iterator = shorelineFoam.iterator()
        while (iterator.hasNext()) {
            val particle = iterator.next()
            particle.age += step
            if (particle.age >= particle.lifetime) {
                iterator.remove()
                continue
            }

            val gx = particle.x.toInt().coerceIn(1, gridW - 2)
            val gy = particle.y.toInt().coerceIn(1, gridH - 2)
            val index = gy * gridW + gx
            val depth = waterDepth[index]
            val wet = max(shorelineWet[index], (depth * 5f).coerceIn(0f, 1f))
            val flowX = waterFlowX[index]
            val flowY = waterFlowY[index]
            val flowSpeed = sqrt(flowX * flowX + flowY * flowY)

            if (particle.stranded) {
                // A later returning wave may pick stranded foam back up.
                if (depth > 0.0012f && flowSpeed > 0.055f) {
                    particle.stranded = false
                    particle.strandedAge = 0f
                    particle.age = 0f
                    particle.vx = flowX * 9f
                    particle.vy = flowY * 11f
                } else {
                    particle.strandedAge += step
                    particle.vx *= kotlin.math.exp(-step * 3.0f)
                    particle.vy *= kotlin.math.exp(-step * 3.0f)
                    if (particle.strandedAge >= 1.8f) {
                        iterator.remove()
                        continue
                    }
                }
            } else if (depth < 0.0012f && flowSpeed < 0.035f && wet < 0.999f) {
                // Foam that reaches exposed, low-energy sand strands in place briefly.
                particle.stranded = true
                particle.strandedAge = 0f
                particle.vx = 0f
                particle.vy = 0f
            } else {
                // Relax toward the local water velocity instead of following a synthetic arc.
                val response = (step * 2.6f).coerceIn(0.08f, 0.52f)
                val targetVx = flowX * 11f
                val targetVy = flowY * 13f
                particle.vx += (targetVx - particle.vx) * response
                particle.vy += (targetVy - particle.vy) * response
                val flutter = kotlin.math.sin(particle.age * 2.7f + particle.seed * 0.001f)
                particle.vx += flutter * 0.10f * step
                particle.vx *= kotlin.math.exp(-step * 0.16f)
                particle.vy *= kotlin.math.exp(-step * 0.12f)
            }

            particle.x = (particle.x + particle.vx * step)
                .coerceIn(1f, (gridW - 2).toFloat())
            particle.y = (particle.y + particle.vy * step)
                .coerceIn(1f, (gridH - 2).toFloat())

            // Night wake is deposited at the advected foam position, not at
            // a synthetic launch path. The existing short-lived impact field
            // handles its fade, so glow remains subtle and localized.
            if (bioluminescentNightEnabled && !particle.stranded && flowSpeed > 0.015f) {
                val wakeEnergy = (0.055f + flowSpeed * 0.22f).coerceIn(0.055f, 0.30f)
                val wx = particle.x.toInt().coerceIn(1, gridW - 2)
                val wy = particle.y.toInt().coerceIn(1, gridH - 2)
                for (ddy in -1..1) {
                    for (ddx in -1..1) {
                        val weight = when {
                            ddx == 0 && ddy == 0 -> 1.0f
                            ddx == 0 || ddy == 0 -> 0.42f
                            else -> 0.20f
                        }
                        val ix = wx + ddx
                        val iy = wy + ddy
                        if (ix in 1 until gridW - 1 && iy in 1 until gridH - 1) {
                            val wi = iy * gridW + ix
                            bioImpact[wi] = max(bioImpact[wi], wakeEnergy * weight)
                        }
                    }
                }
            }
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
                if (
                    bioluminescentNightEnabled &&
                    y < (gridH * 0.135f).toInt()
                ) {
                    val skyProgress =
                        y.toFloat() / (gridH * 0.135f)

                    val noise = texture[i] * 8f

                    val r = (3f + noise).toInt().coerceIn(1, 9)
                    val g = (7f + skyProgress * 7f + noise).toInt()
                        .coerceIn(4, 18)
                    val b = (17f + skyProgress * 13f + noise).toInt()
                        .coerceIn(12, 34)

                    pixels[i] = AndroidColor.rgb(r, g, b)
                    continue
                }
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
                    1 -> { // darker tan mineral grains
                        r -= 18f; g -= 15f; b -= 10f
                    }
                    2 -> { // pale quartz grains: scattered, restrained highlights
                        r += 22f; g += 23f; b += 25f
                    }
                    3 -> { // sparse black mineral flecks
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
                // Day retains natural wet-sand darkening.
                // Night uses one consistent base sand exposure.
                val wetShade = shoreDamp * 0.18f
                r *= 1f - wetShade
                g *= 1f - wetShade * 0.90f
                b *= 1f - wetShade * 0.78f

                // Perspective-scaled natural sand ripples: finer and lower contrast
                // near the distant wash, broader and more legible in the foreground.
                // This is analytic shading only; it does not alter the sculptable height field.
                val perspective = ((y.toFloat() / (gridH - 1) - 0.34f) / 0.66f)
                    .coerceIn(0f, 1f)
                val rippleFrequency = 0.052f + perspective * 0.052f
                val sandRidgePhase = x * rippleFrequency +
                    y * (0.010f + (1f - perspective) * 0.018f) + texture[i] * 1.45f
                val duneRidge = sin(sandRidgePhase)
                val rippleVisibility = exposedAmount * (0.35f + perspective * 0.65f)
                val reliefShade = duneRidge * rippleVisibility * (1.8f + perspective * 4.4f)
                // A faint broad foreground falloff gives the surface a camera-like depth cue.
                val foregroundContrast = 0.94f + perspective * 0.06f
                val sandMidR = 190f
                val sandMidG = 151f
                val sandMidB = 101f
                r = sandMidR + (r - sandMidR) * foregroundContrast + reliefShade
                g = sandMidG + (g - sandMidG) * foregroundContrast + reliefShade * 0.91f
                b = sandMidB + (b - sandMidB) * foregroundContrast + reliefShade * 0.72f

                if (bioluminescentNightEnabled) {
                    val trailGlow = bioTrail[i].coerceIn(0f, 1f)

                    val wetGlow = trailGlow

                    val nightFactor = 0.145f

                    r *= nightFactor
                    g *= nightFactor
                    b *= nightFactor
                    // Soft directional moonlight coming from above the viewing perspective.
                    // Broad illumination, not a visible spotlight or artificial beam.
                    val moonX = x.toFloat() / (gridW - 1)
                    val moonY = y.toFloat() / (gridH - 1)

                    // A broad upper-left illumination gradient.
                    val moonDirection = (
                        0.88f +
                            (1f - moonX) * 0.18f +
                            (1f - moonY) * 0.12f
                    ).coerceIn(0.88f, 1.18f)



                    val moonlight = 2.2f * moonDirection
                    r += moonlight * 0.78f
                    g += moonlight * 0.88f
                    b += moonlight * 1.08f

                    r += wetGlow * 4f
                    g += wetGlow * 43f
                    b += wetGlow * 82f

                    if (shoreDamp > 0.15f && texture[i] > 0.035f) {
                        g += 2.0f
                        b += 5.0f
                    }
                }

                // Blend the bottom of the night sky into the first sand rows.
                // This removes the hard horizontal bitmap seam without moving the horizon.
                if (bioluminescentNightEnabled) {
                    val horizonStart = (gridH * 0.135f).toInt()
                    val blendRows = 7

                    if (y in horizonStart until horizonStart + blendRows) {
                        val blend = (
                            (y - horizonStart + 1).toFloat() / blendRows
                        ).coerceIn(0f, 1f)

                        val skyProgress = 1f
                        val skyNoise = texture[i] * 8f

                        val skyR = (3f + skyNoise).coerceIn(1f, 9f)
                        val skyG = (7f + skyProgress * 7f + skyNoise).coerceIn(4f, 18f)
                        val skyB = (17f + skyProgress * 13f + skyNoise).coerceIn(12f, 34f)

                        val skyWeight = 1f - blend

                        r = skyR * skyWeight + r * blend
                        g = skyG * skyWeight + g * blend
                        b = skyB * skyWeight + b * blend
                    }
                }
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
                if (bioluminescentNightEnabled) {
                    bioTouchPoints[id] = Point(p.x, p.y)
                }
                exciteBioTouch(id, p.x, p.y, 0.92f)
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
                        if (bioluminescentNightEnabled) {
                            bioTouchPoints[id] = Point(current.x, current.y)
                        }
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
                        val movementStrength = (0.54f + distance * 0.035f).coerceIn(0.54f, 1f)
                        if (bioluminescentNightEnabled) {
                            bioTouchPoints[id] = Point(x, y)
                        }
                        exciteBioTouch(id, x, y, movementStrength)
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
                bioTouchPoints.remove(liftedId)
                lastBioTouchExcitation.remove(liftedId)
                // Clear every excitation cell owned by the lifted pointer so stale
                // ownership does not suppress other fingers' glows in that area.
                for (i in bioTouchPointer.indices) {
                    if (bioTouchPointer[i] == liftedId) {
                        bioTouchPointer[i] = -1
                    }
                }
                // Keep the other pointers' last positions intact so all remaining
                // fingers continue their own paths without a jump or lost capture.
                resetPinchBaseline(event, ignoreIndex = event.actionIndex)
                if (lastByPointer.isEmpty()) stopSandSound() else updateSandSound(.2f)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastByPointer.clear()
                bioTouchPoints.clear()
                lastBioTouchExcitation.clear()
                bioTouchPointer.fill(-1)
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