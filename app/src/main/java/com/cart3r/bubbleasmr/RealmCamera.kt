package com.cart3r.bubbleasmr

import com.cart3r.bubbleasmr.luminous.Vec3
import android.opengl.Matrix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Camera rig for Luminous Realms.
 *
 * The journey system supplies a guided camera pose.
 * User steering is layered on top and never replaces the journey.
 *
 * All angles are radians. Matrices are column-major OpenGL matrices.
 */
class RealmCamera {

    data class Pose(
        val position: Vec3,
        val target: Vec3,
        val bank: Float = 0f,
        val fieldOfViewDegrees: Float = 54f
    )

    data class ViewingEnvelope(
        val minimumDistance: Float = 5.5f,
        val preferredDistance: Float = 9.0f,
        val maximumDistance: Float = 15.0f
    )

    data class Matrices(
        val view: FloatArray,
        val projection: FloatArray,
        val viewProjection: FloatArray,
        val position: Vec3,
        val target: Vec3
    )

    private var currentPosition = Vec3(0f, 1.2f, 12f)
    private var currentTarget = Vec3(0f, 0f, 0f)

    private var steeringX = 0f
    private var steeringY = 0f
    private var steeringDistance = 0f

    private var steeringTargetX = 0f
    private var steeringTargetY = 0f
    private var steeringDistanceTarget = 0f

    private var audioSway = 0f
    private var audioSwayTarget = 0f

    private var currentBank = 0f
    private var bankTarget = 0f

    private var width = 1
    private var height = 1

    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val viewProjection = FloatArray(16)

    private val envelope = ViewingEnvelope()

    private var initialized = false

    /**
     * Called when the surface size changes.
     */
    fun resize(surfaceWidth: Int, surfaceHeight: Int) {
        width = max(1, surfaceWidth)
        height = max(1, surfaceHeight)
        updateProjection()
    }

    /**
     * Set the guided journey pose.
     *
     * This should be supplied by the journey engine every frame.
     * The target is kept separate from the camera position so the
     * camera can look toward the destination without crossing it.
     */
    fun setGuidedPose(pose: Pose) {
        currentPosition = pose.position
        currentTarget = pose.target
        bankTarget = pose.bank.coerceIn(-0.22f, 0.22f)
        updateProjection(pose.fieldOfViewDegrees)
        initialized = true
    }

    /**
     * Normalized steering input, usually in the range -1..1.
     * Steering is a look/move influence, not a replacement camera path.
     */
    fun setSteering(x: Float, y: Float) {
        steeringTargetX = x.coerceIn(-1f, 1f)
        steeringTargetY = y.coerceIn(-1f, 1f)
    }

    /**
     * Optional pinch/drag distance influence.
     * Positive values move slightly closer; negative values move away.
     */
    fun setDistanceInput(value: Float) {
        steeringDistanceTarget = value.coerceIn(-1f, 1f)
    }

    /**
     * Music influence is intentionally restrained.
     * Bass can create a gentle sense of breathing, not camera shaking.
     */
    fun setAudioInfluence(bass: Float, musicalChange: Float) {
        audioSwayTarget = (
            bass.coerceIn(0f, 1f) * 0.035f +
            musicalChange.coerceIn(0f, 1f) * 0.018f
        )
    }

    /**
     * Smooth camera response.
     *
     * dt must be seconds and is clamped to avoid large jumps after
     * pauses or lifecycle transitions.
     */
    fun update(dtSeconds: Float): Matrices {
        val dt = dtSeconds.coerceIn(0f, 0.05f)

        steeringX = smooth(steeringX, steeringTargetX, 5.0f, dt)
        steeringY = smooth(steeringY, steeringTargetY, 5.0f, dt)
        steeringDistance = smooth(
            steeringDistance,
            steeringDistanceTarget,
            2.8f,
            dt
        )
        audioSway = smooth(audioSway, audioSwayTarget, 2.2f, dt)
        currentBank = smooth(currentBank, bankTarget, 2.0f, dt)

        if (!initialized) {
            currentPosition = Vec3(0f, 1.2f, 12f)
            currentTarget = Vec3(0f, 0f, 0f)
            initialized = true
        }

        val forward = normalize(sub(currentTarget, currentPosition))
        val right = normalize(cross(forward, Vec3(0f, 1f, 0f)))
        val up = normalize(cross(right, forward))

        val lateral = steeringX * 1.45f
        val vertical = -steeringY * 0.95f + audioSway

        val offset = add(
            mul(right, lateral),
            mul(up, vertical)
        )

        val distance = distance(currentPosition, currentTarget)
        val distanceAdjustment = steeringDistance * 1.3f
        val adjustedDistance = (
            distance - distanceAdjustment
        ).coerceIn(
            envelope.minimumDistance,
            envelope.maximumDistance
        )

        val basePosition = sub(
            currentTarget,
            mul(forward, adjustedDistance)
        )

        val finalPosition = add(basePosition, offset)
        val finalTarget = add(currentTarget, mul(offset, 0.18f))

        buildView(finalPosition, finalTarget, currentBank)

        Matrix.multiplyMM(
            viewProjection,
            0,
            projection,
            0,
            view,
            0
        )

        return Matrices(
            view = view.copyOf(),
            projection = projection.copyOf(),
            viewProjection = viewProjection.copyOf(),
            position = finalPosition,
            target = finalTarget
        )
    }

    /**
     * Reset only user influence. The guided journey continues.
     */
    fun releaseSteering() {
        steeringTargetX = 0f
        steeringTargetY = 0f
        steeringDistanceTarget = 0f
    }

    fun reset() {
        steeringX = 0f
        steeringY = 0f
        steeringDistance = 0f
        steeringTargetX = 0f
        steeringTargetY = 0f
        steeringDistanceTarget = 0f
        audioSway = 0f
        audioSwayTarget = 0f
        currentBank = 0f
        bankTarget = 0f
    }

    private fun buildView(
        cameraPosition: Vec3,
        target: Vec3,
        bank: Float
    ) {
        val direction = normalize(sub(target, cameraPosition))
        var up = Vec3(0f, 1f, 0f)

        if (abs(dot(direction, up)) > 0.97f) {
            up = Vec3(0f, 0f, 1f)
        }

        Matrix.setLookAtM(
            view,
            0,
            cameraPosition.x,
            cameraPosition.y,
            cameraPosition.z,
            target.x,
            target.y,
            target.z,
            up.x,
            up.y,
            up.z
        )

        if (abs(bank) > 0.0001f) {
            val roll = FloatArray(16)
            Matrix.setRotateM(
                roll,
                0,
                bank * (180f / PI.toFloat()),
                0f,
                0f,
                1f
            )
            Matrix.multiplyMM(view, 0, roll, 0, view, 0)
        }
    }

    private fun updateProjection(fovDegrees: Float = 54f) {
        val aspect = width.toFloat() / height.toFloat()
        Matrix.perspectiveM(
            projection,
            0,
            fovDegrees.coerceIn(42f, 64f),
            aspect.coerceIn(0.35f, 3.5f),
            0.08f,
            180f
        )
    }

    private fun smooth(
        current: Float,
        target: Float,
        speed: Float,
        dt: Float
    ): Float {
        val amount = (1f - kotlin.math.exp(-speed * dt)).coerceIn(0f, 1f)
        return current + (target - current) * amount
    }

    private fun add(a: Vec3, b: Vec3) =
        Vec3(a.x + b.x, a.y + b.y, a.z + b.z)

    private fun sub(a: Vec3, b: Vec3) =
        Vec3(a.x - b.x, a.y - b.y, a.z - b.z)

    private fun mul(a: Vec3, value: Float) =
        Vec3(a.x * value, a.y * value, a.z * value)

    private fun dot(a: Vec3, b: Vec3) =
        a.x * b.x + a.y * b.y + a.z * b.z

    private fun cross(a: Vec3, b: Vec3) = Vec3(
        a.y * b.z - a.z * b.y,
        a.z * b.x - a.x * b.z,
        a.x * b.y - a.y * b.x
    )

    private fun length(v: Vec3) =
        sqrt(dot(v, v))

    private fun distance(a: Vec3, b: Vec3) =
        length(sub(a, b))

    private fun normalize(v: Vec3): Vec3 {
        val len = length(v)
        return if (len < 0.00001f) {
            Vec3(0f, 0f, -1f)
        } else {
            mul(v, 1f / len)
        }
    }
}
