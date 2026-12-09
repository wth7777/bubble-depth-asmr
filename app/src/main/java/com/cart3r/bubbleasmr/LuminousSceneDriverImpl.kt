package com.cart3r.bubbleasmr

import android.opengl.Matrix
import android.util.Log
import com.cart3r.bubbleasmr.luminous.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * CPU-side scene director.
 *
 * Does not create a GLSurfaceView or own an EGL context.
 * All world mesh data must be prepared before it is submitted here.
 */
class LuminousSceneDriverImpl(
    private val worldSource: LuminousWorldSource,
    private val onError: (String) -> Unit
) : LuminousSceneDriver {

    data class MeshPacket(
        val key: String,
        val positions: FloatArray,
        val colors: FloatArray,
        val indices: IntArray,
        val modelMatrix: FloatArray,
        val glow: Float = 1f,
        val colorShift: Float = 0f
    )

    private val lock = Any()

    private var width = 1
    private var height = 1

    private var phase = JourneyPhase.DISCOVERY
    private var phaseTime = 0f
    private var elapsed = 0f
    private var destinationId = 0

    private var bassInput = 0f
    private var midsInput = 0f
    private var highsInput = 0f

    private var bass = 0f
    private var mids = 0f
    private var highs = 0f

    private var previousBassForBeat = 0f
    private var audioBeat = 0f

    private var steeringX = 0f
    private var steeringY = 0f
    private var steeringTargetX = 0f
    private var steeringTargetY = 0f

    private val touchResponse = RealmTouchResponse()
    private var touchResponseFrame = RealmTouchResponse.Frame(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 10f, 0f, 0f, 0f, false
    )

    private val worldResponse = RealmWorldResponse()

    private val realmAtmosphereProfile = RealmAtmosphereProfile()

    private val transitionEnvelope = RealmTransitionEnvelope()

    private val touchInteraction = RealmTouchInteraction()

    private val livingDetail = RealmLivingDetail()

    private val compositionDirector = RealmCompositionDirector()

    private val touchData = FloatArray(32)
    private val touchLife = FloatArray(8)

    private var realm = 0
    private var travel = 0f
    private var glow = 0.75f
    private var colorShift = 0f

    private var cameraX = 0f
    private var cameraY = 4f
    private var cameraZ = 14f
    private var matrixCheckLogged = false

    private var targetX = 0f
    private var targetY = 2f
    private var targetZ = 0f

    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val viewProjection = FloatArray(16)
    private val model = FloatArray(16)

    private val cameraPosition = FloatArray(3)

    private var currentMeshes: List<MeshPacket> = emptyList()
    private var incomingMeshes: List<MeshPacket> = emptyList()
    private var transitionProgress = 0f
    private var transitionActive = false
    private var loadedDestination = -1

    private val atmosphereTouches = FloatArray(32)
    private val retryAfterNanos = HashMap<Int, Long>()

    private val branchBuffer = FloatArray(96 * 12)
    private val formBuffer = FloatArray(48 * 8)
    private var uploadedGrowthRevision = -1L

    private val preparedWorlds = LinkedHashMap<Int, List<MeshPacket>>()
    private val requestedWorlds = HashSet<Int>()
    private var nextWorldRequestedFor = -1

    private var growthEngine: com.cart3r.bubbleasmr.RealmGrowthEngine? = null

    init {
        requestWorld(0)
    }

    override fun onGlContextCreated() {
        // Mesh GPU resources belong to LuminousMeshPass.
        // CPU world data remains valid across EGL context recreation.
    }

    override fun onGlContextReleased() {
        // The mesh pass releases its own GL objects.
    }

    override fun onSurfaceChanged(width: Int, height: Int) {
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)

        Matrix.perspectiveM(
            projection,
            0,
            54f,
            this.width.toFloat() / this.height.toFloat(),
            0.1f,
            180f
        )
    }

    /** Audio input is expected to be normalized to 0..1. Existing internal and external audio capture should call this. */
    fun setAudioLevels(bass: Float, mids: Float, highs: Float) {
        synchronized(lock) {
            bassInput = bass.coerceIn(0f, 1f)
            midsInput = mids.coerceIn(0f, 1f)
            highsInput = highs.coerceIn(0f, 1f)
        }
    }

    /** Steering is independent of the guided journey. Inputs are bounded offsets, not absolute world coordinates. */
    fun setSteering(x: Float, y: Float) {
        synchronized(lock) {
            steeringTargetX = x.coerceIn(-1f, 1f)
            steeringTargetY = y.coerceIn(-1f, 1f)
        }
    }

    fun releaseSteering() {
        synchronized(lock) {
            steeringTargetX = 0f
            steeringTargetY = 0f
        }
    }

    /** Forward normalized touch down from the host view to the interaction controller. */
    fun setTouchInteractionPointerDown(x: Float, y: Float) {
        touchInteraction.pointerDown(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
    }

    /** Forward normalized touch move from the host view to the interaction controller. */
    fun setTouchInteractionPointerMove(x: Float, y: Float) {
        touchInteraction.pointerMove(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
    }

    /** Forward touch release from the host view to the interaction controller. */
    fun setTouchInteractionPointerUp() {
        touchInteraction.pointerUp()
    }

    /** Touch coordinates are normalized to 0..1. A released touch remains visible and fades naturally. */
    fun setTouch(slot: Int, x: Float, y: Float, strength: Float, lifetimeSeconds: Float = 5f) {
        if (slot !in 0..7) return

        synchronized(lock) {
            val offset = slot * 4
            touchData[offset] = x.coerceIn(0f, 1f)
            touchData[offset + 1] = y.coerceIn(0f, 1f)
            touchData[offset + 2] = strength.coerceIn(0f, 1f)
            touchData[offset + 3] = 1f
            touchLife[slot] = lifetimeSeconds.coerceIn(0.2f, 18f)
        }
    }

    private fun requestWorld(id: Int) {
        val selectedRealm = realmFor(id)
        val now = System.nanoTime()

        val shouldRequest = synchronized(lock) {
            if (requestedWorlds.contains(id) || preparedWorlds.containsKey(id)) {
                false
            } else {
                val retryAt = retryAfterNanos[id] ?: 0L
                if (now < retryAt) false else {
                    requestedWorlds.add(id)
                    true
                }
            }
        }

        if (!shouldRequest) return

        worldSource.prepareDestination(
            destinationId = id,
            realm = selectedRealm,
            composition = compositionDirector.snapshot(),
            onReady = { packets ->
                synchronized(lock) {
                    requestedWorlds.remove(id)
                    preparedWorlds[id] = packets.toList()
                    retryAfterNanos.remove(id)

                    // Keep only the current and immediately upcoming worlds.
                    while (preparedWorlds.size > 2) {
                        val oldest = preparedWorlds.keys.first()
                        if (oldest == destinationId) break
                        preparedWorlds.remove(oldest)
                    }

                    if (id == destinationId) {
                        beginWorldTransition(packets)
                    }
                }
            },
            onError = { error ->
                synchronized(lock) {
                    requestedWorlds.remove(id)
                }
                retryAfterNanos[id] = System.nanoTime() + 3_000_000_000L
            }
        )
    }

    /** A world can be submitted by a preparation worker. The supplied arrays must not be mutated after submission. */
    fun submitWorld(id: Int, packets: List<MeshPacket>) {
        synchronized(lock) {
            if (id == destinationId) {
                currentMeshes = packets.toList()
                loadedDestination = id
            }
        }
    }

    /** Starts a crossfade transition to the next world's meshes. */
    private fun beginWorldTransition(packets: List<MeshPacket>) {
        synchronized(lock) {
            incomingMeshes = packets
            transitionProgress = 0f
            transitionActive = true
        }
    }

    /** Advances the crossfade transition each frame. */
    private fun updateWorldTransition(dt: Float) {
        synchronized(lock) {
            if (!transitionActive) return

            transitionProgress = (
                transitionProgress + dt / 4.5f
            ).coerceIn(0f, 1f)

            transitionEnvelope.update(transitionProgress, dt)

            if (transitionProgress >= 1f) {
                currentMeshes = incomingMeshes
                incomingMeshes = emptyList()
                transitionActive = false
            }
        }
    }

    override fun update(deltaSeconds: Float): LuminousSceneDriver.Frame {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        elapsed += dt
        phaseTime += dt

        updateAudio(dt)
        touchResponseFrame = touchResponse.update(dt, realm)
        worldResponse.setRealm(realm)
        worldResponse.setAudio(bass, mids, highs)
        worldResponse.setTouch(
            touchResponseFrame.touchX,
            touchResponseFrame.touchY,
            touchResponseFrame.touchStrength
        )
        worldResponse.update(dt)
        realmAtmosphereProfile.setRealm(realm)
        realmAtmosphereProfile.setAudio(bass, mids, highs)
        realmAtmosphereProfile.update(dt)
        touchInteraction.setRealm(realm)
        touchInteraction.update(dt)
        livingDetail.setRealm(realm)
        livingDetail.setAudioLevels(bass, mids, highs)
        val livingDetailFrame = livingDetail.update(dt)
        val audioEnergy = (bass * 0.4f + mids * 0.4f + highs * 0.2f).coerceIn(0f, 1f)
        val compositionFrame = compositionDirector.update(dt, transitionEnvelope.smoothProgress, audioEnergy)
        updateJourney(dt)
        updateCamera(dt)
        updateWorldTransition(dt)

        Matrix.setLookAtM(view, 0, cameraX, cameraY, cameraZ, targetX, targetY, targetZ, 0f, 1f, 0f)

        Matrix.multiplyMM(viewProjection, 0, projection, 0, view, 0)

        cameraPosition[0] = cameraX
        cameraPosition[1] = cameraY
        cameraPosition[2] = cameraZ

        synchronized(lock) {
            System.arraycopy(touchData, 0, atmosphereTouches, 0, touchData.size)
        }

        val atmosphere = LuminousAtmospherePass.Frame(
            time = elapsed,
            travel = travel,
            cameraX = cameraX * 0.025f,
            cameraY = cameraY * 0.025f,
            bass = bass,
            mids = mids,
            highs = highs,
            glow = glow,
            colorShift = colorShift,
            realm = realm,
            touches = atmosphereTouches,
            fogNear = realmAtmosphereProfile.fogNear,
            fogFar = realmAtmosphereProfile.fogFar,
            horizonGlow = realmAtmosphereProfile.horizonGlow,
            aerialPerspective = realmAtmosphereProfile.aerialPerspective,
            foregroundContrast = realmAtmosphereProfile.foregroundContrast,
            distantContrast = realmAtmosphereProfile.distantContrast,
            lightDirectionX = realmAtmosphereProfile.lightDirectionX,
            lightDirectionY = realmAtmosphereProfile.lightDirectionY,
            lightDirectionZ = realmAtmosphereProfile.lightDirectionZ,
            atmosphereRed = realmAtmosphereProfile.atmosphereRed,
            atmosphereGreen = realmAtmosphereProfile.atmosphereGreen,
            atmosphereBlue = realmAtmosphereProfile.atmosphereBlue,
            lightIntensity = realmAtmosphereProfile.lightIntensity,
            atmosphereDrift = realmAtmosphereProfile.atmosphereDrift
        )

        return LuminousSceneDriver.Frame(
            atmosphere = atmosphere,
            viewProjection = viewProjection.copyOf(),
            cameraPosition = cameraPosition.copyOf(),
            transitionMix = transitionProgress.coerceIn(0f, 1f),
            destinationId = destinationId
        )
    }

    override fun drawMeshes(
        meshPass: LuminousMeshPass,
        frame: LuminousSceneDriver.Frame,
        elapsedSeconds: Float
    ) {
        val outgoing: List<MeshPacket>
        val incoming: List<MeshPacket>
        synchronized(lock) {
            outgoing = currentMeshes
            incoming = incomingMeshes
        }

        val packedEffects = FloatArray(32)
        var effectCount = 0
        if (touchResponseFrame.active) {
            val target = 0
            packedEffects[target] = touchResponseFrame.touchX
            packedEffects[target + 1] = touchResponseFrame.touchY
            packedEffects[target + 2] = 0f
            packedEffects[target + 3] = touchResponseFrame.touchStrength
            packedEffects[target + 4] = 0.6f
            packedEffects[target + 5] = touchResponseFrame.touchAge
            packedEffects[target + 6] = 0f
            packedEffects[target + 7] = 1f
            effectCount = 1
        }

        // Consolidate touch values: prefer interaction controller when active,
        // otherwise fall back to the existing touch response frame.
        val consolidatedTouchX = if (touchInteraction.isActive) touchInteraction.positionX else touchResponseFrame.touchX
        val consolidatedTouchY = if (touchInteraction.isActive) touchInteraction.positionY else touchResponseFrame.touchY
        val consolidatedTouchStrength = if (touchInteraction.isActive) touchInteraction.effectStrength else touchResponseFrame.touchStrength
        val consolidatedTouchAge = if (touchInteraction.isActive) touchInteraction.holdInfluence * 10f else touchResponseFrame.touchAge

        val outgoingAlpha = transitionEnvelope.outgoingWeight
        val incomingAlpha = transitionEnvelope.incomingWeight

        for (packet in outgoing) {
            Matrix.setIdentityM(model, 0)
            System.arraycopy(packet.modelMatrix, 0, model, 0, 16)

            if (!matrixCheckLogged) {
                Log.i(
                    "LuminousRealms",
                    "MATRIX_CHECK vp=${frame.viewProjection.contentToString()} model=${packet.modelMatrix.contentToString()}"
                )
                matrixCheckLogged = true
            }

            meshPass.draw(
                cacheKey = "${frame.destinationId}:${packet.key}",
                positions = packet.positions,
                colors = packet.colors,
                indices = packet.indices,
                viewProjection = frame.viewProjection,
                model = model,
                glow = packet.glow * glow,
                colorShift = packet.colorShift + colorShift,
                opacity = outgoingAlpha,
                elapsedSeconds = elapsedSeconds,
                realmId = realm,
                audioBass = bass,
                audioMids = mids,
                audioHighs = highs,
                audioBeat = audioBeat,
                touchX = consolidatedTouchX,
                touchY = consolidatedTouchY,
                touchStrength = consolidatedTouchStrength,
                touchAge = consolidatedTouchAge,
                touchMode = touchResponseFrame.steeringX.coerceIn(0f, 2f),
                worldMotion = worldResponse.worldMotion,
                worldPulse = worldResponse.worldPulse,
                ambientGlow = worldResponse.ambientGlow,
                touchAfterglow = worldResponse.touchAfterglow,
                worldTouchPositionX = worldResponse.touchPositionX,
                worldTouchPositionY = worldResponse.touchPositionY,
                fogNear = realmAtmosphereProfile.fogNear,
                fogFar = realmAtmosphereProfile.fogFar,
                packedEffects = packedEffects,
                effectCount = effectCount
            )
        }

        for (packet in incoming) {
            Matrix.setIdentityM(model, 0)
            System.arraycopy(packet.modelMatrix, 0, model, 0, 16)

            meshPass.draw(
                cacheKey = "${frame.destinationId}:incoming:${packet.key}",
                positions = packet.positions,
                colors = packet.colors,
                indices = packet.indices,
                viewProjection = frame.viewProjection,
                model = model,
                glow = packet.glow * glow,
                colorShift = packet.colorShift + colorShift,
                opacity = incomingAlpha,
                elapsedSeconds = elapsedSeconds,
                realmId = realm,
                audioBass = bass,
                audioMids = mids,
                audioHighs = highs,
                audioBeat = audioBeat,
                touchX = consolidatedTouchX,
                touchY = consolidatedTouchY,
                touchStrength = consolidatedTouchStrength,
                touchAge = consolidatedTouchAge,
                touchMode = touchResponseFrame.steeringX.coerceIn(0f, 2f),
                worldMotion = worldResponse.worldMotion,
                worldPulse = worldResponse.worldPulse,
                ambientGlow = worldResponse.ambientGlow,
                touchAfterglow = worldResponse.touchAfterglow,
                worldTouchPositionX = worldResponse.touchPositionX,
                worldTouchPositionY = worldResponse.touchPositionY,
                fogNear = realmAtmosphereProfile.fogNear,
                fogFar = realmAtmosphereProfile.fogFar,
                packedEffects = packedEffects,
                effectCount = effectCount
            )
        }
    }

    private fun updateAudio(dt: Float) {
        val input = synchronized(lock) { floatArrayOf(bassInput, midsInput, highsInput) }

        val smoothing = 1f - kotlin.math.exp(-dt * 5.5f)

        bass += (input[0] - bass) * smoothing
        mids += (input[1] - mids) * smoothing
        highs += (input[2] - highs) * smoothing

        // Musical movement is broad and gentle, never a flash.
        travel += dt * (0.012f + bass * 0.035f)
        glow = (0.68f + bass * 0.22f + highs * 0.12f).coerceIn(0.55f, 1.1f)

        colorShift += (mids * 0.12f + highs * 0.08f - colorShift) * smoothing * 0.35f

        val bassRise = (bass - previousBassForBeat).coerceAtLeast(0f)
        val beatTarget = ((bassRise - 0.035f) * 8f).coerceIn(0f, 1f)

        audioBeat = maxOf(
            beatTarget,
            audioBeat * kotlin.math.exp(-dt * 3.8f)
        )

        previousBassForBeat = bass
    }

    private fun updateJourney(dt: Float) {
        val profile = RealmJourneyTiming.profile(phase)
        val duration = profile.duration

        if (phase == JourneyPhase.ORBIT && phaseTime >= 1f) {
            val nextId = destinationId + 1

            if (nextWorldRequestedFor != destinationId) {
                nextWorldRequestedFor = destinationId
                requestWorld(nextId)
            }
        }

        if (phaseTime < duration) return

        phaseTime = 0f

        phase = when (phase) {
            JourneyPhase.DISCOVERY -> JourneyPhase.APPROACH
            JourneyPhase.APPROACH -> JourneyPhase.ARRIVAL
            JourneyPhase.ARRIVAL -> JourneyPhase.ORBIT
            JourneyPhase.ORBIT -> JourneyPhase.REVEAL
            JourneyPhase.REVEAL -> JourneyPhase.DEPARTURE
            JourneyPhase.DEPARTURE -> {
                val nextId = destinationId + 1

                val nextIsReady = synchronized(lock) {
                    preparedWorlds.containsKey(nextId)
                }

                if (!nextIsReady) {
                    phaseTime = duration
                    requestWorld(nextId)
                    JourneyPhase.DEPARTURE
                } else {
                    destinationId = nextId

                    beginWorldTransition(preparedWorlds[destinationId] ?: emptyList())

                    nextWorldRequestedFor = -1
                    realm = realmFor(destinationId)

                    compositionDirector.selectDestination(destinationId, realm)

                    JourneyPhase.DISCOVERY
                }
            }
        }

        if (phase == JourneyPhase.DISCOVERY) realm = realmFor(destinationId)
    }

    private fun updateCamera(dt: Float) {
        val profile = RealmJourneyTiming.profile(phase)
        val centerZ = -30f - destinationId * 44f
        val startZ = if (destinationId == 0) 14f else centerZ + 44f + 12f
        val viewingDistance = 11f

        val steerX = touchResponseFrame.steeringX * 2.2f + touchInteraction.steeringX * 1.5f
        val steerY = touchResponseFrame.steeringY * 1.3f + touchInteraction.steeringY * 1.0f

        when (phase) {
            JourneyPhase.DISCOVERY -> {
                val t = RealmJourneyTiming.smoothStep(RealmJourneyTiming.phaseProgress(phaseTime, phase))
                cameraX = steerX
                cameraY = 4f + steerY
                cameraZ = lerp(startZ, centerZ, t)
                targetX = steerX * 0.25f
                targetY = 2.4f
                targetZ = centerZ
            }

            JourneyPhase.APPROACH -> {
                val t = RealmJourneyTiming.smoothStep(RealmJourneyTiming.phaseProgress(phaseTime, phase))
                val approachZ = centerZ + viewingDistance
                cameraX = lerp(0f, steerX, 0.6f)
                cameraY = 4f + steerY
                cameraZ = lerp(startZ, approachZ, t)

                targetX = steerX * 0.25f
                targetY = lerp(2.4f, 2f + mids * 0.3f, t)
                targetZ = centerZ
            }

            JourneyPhase.ARRIVAL -> {
                val t = RealmJourneyTiming.smootherStep(RealmJourneyTiming.phaseProgress(phaseTime, phase))
                cameraX = steerX * 0.7f
                cameraY = 4f + steerY * 0.6f
                cameraZ = centerZ + viewingDistance + RealmJourneyTiming.cosineEase(t) * 0.35f

                targetX = 0f
                targetY = 2f
                targetZ = centerZ
            }

            JourneyPhase.ORBIT -> {
                val angle = phaseTime / profile.duration * PI.toFloat() * 0.8f
                val radius = 11f + sin(angle) * 1.1f

                cameraX = cos(angle) * radius + steerX
                cameraY = 4f + sin(angle * 0.7f) * 1.2f + steerY
                cameraZ = centerZ + sin(angle) * radius

                targetX = 0f
                targetY = 2.2f
                targetZ = centerZ
            }

            JourneyPhase.REVEAL -> {
                val t = RealmJourneyTiming.smoothStep(RealmJourneyTiming.phaseProgress(phaseTime, phase))
                cameraX = lerp(0f, 2f + steerX, t)
                cameraY = 4.5f + steerY
                cameraZ = centerZ + viewingDistance + 1.5f

                targetX = lerp(0f, -1f, t)
                targetY = 2.3f + mids * 0.25f
                targetZ = centerZ
            }

            JourneyPhase.DEPARTURE -> {
                val t = RealmJourneyTiming.cosineEase(RealmJourneyTiming.phaseProgress(phaseTime, phase))
                val centerZ = -30f - destinationId * 44f

                // Arc around the formation instead of flying through it.
                val lateralArc = RealmJourneyTiming.cosineEase(t) * 20f

                cameraX = lateralArc + steeringX * 1.5f
                cameraY = lerp(4.5f, 4f, t) + steerY
                cameraZ = lerp(centerZ + 12.5f, centerZ - 32f, t)

                targetX = lerp(0f, 0f, t)
                targetY = 2.4f
                targetZ = lerp(centerZ, centerZ - 44f, t)
            }
        }

        // Keep the camera outside the formation's viewing envelope.
        val dx = cameraX - targetX
        val dy = cameraY - targetY
        val dz = cameraZ - targetZ
        val distance = sqrt(dx * dx + dy * dy + dz * dz)

        if (distance < 7.5f) {
            val scale = 7.5f / distance.coerceAtLeast(0.001f)
            cameraX = targetX + dx * scale
            cameraY = targetY + dy * scale
            cameraZ = targetZ + dz * scale
        }

        // Apply transition arc and lift during destination crossfade.
        // Both return to zero at the beginning and end of the transition.
        if (transitionEnvelope.isTransitioning) {
            cameraX += transitionEnvelope.cameraArc
            cameraY += transitionEnvelope.cameraLift
        }
    }

    private fun realmFor(id: Int): Int {
        // Rare special sculpture encounters; never the default realm.
        if (id > 0 && id % 13 == 9) return 3

        return when (id % 3) {
            0 -> 0 // Fractal landscape
            1 -> 1 // Fractal forest
            else -> 2 // Living geometry
        }
    }

    private fun smooth(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}

/** Supplies already-built CPU mesh packets. Implement this using the existing RealmWorldGenerator and RealmStructureBuilder. Do not perform world generation on the GL rendering thread. */
interface LuminousWorldSource {

    /** Build CPU-side world data away from the GL thread. The callback supplies immutable mesh packets. It must never make OpenGL calls. */
    fun prepareDestination(
        destinationId: Int,
        realm: Int,
        composition: RealmCompositionDirector.Composition?,
        onReady: (List<LuminousSceneDriverImpl.MeshPacket>) -> Unit,
        onError: (String) -> Unit
    )
}