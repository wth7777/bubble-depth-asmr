package com.cart3r.bubbleasmr

import android.opengl.GLES30

class RealmTouchUniforms(
    private val program: Int
) {
    private val positionLocation =
        GLES30.glGetUniformLocation(program, "uTouchPosition[0]")

    private val dataLocation =
        GLES30.glGetUniformLocation(program, "uTouchData[0]")

    private val countLocation =
        GLES30.glGetUniformLocation(program, "uTouchCount")

    private val positionBuffer = FloatArray(8 * 4)
    private val dataBuffer = FloatArray(8 * 4)

    /**
     * Input format: eight floats per effect:
     * x, y, z, strength, radius, age, kind, held
     */
    fun upload(
        packedEffects: FloatArray,
        effectCount: Int
    ) {
        val count = effectCount.coerceIn(0, 8)
        positionBuffer.fill(0f)
        dataBuffer.fill(0f)

        for (i in 0 until count) {
            val source = i * 8
            val target = i * 4

            positionBuffer[target] = packedEffects[source]
            positionBuffer[target + 1] = packedEffects[source + 1]
            positionBuffer[target + 2] = packedEffects[source + 2]
            positionBuffer[target + 3] = packedEffects[source + 3]

            dataBuffer[target] = packedEffects[source + 4]
            dataBuffer[target + 1] = packedEffects[source + 5]
            dataBuffer[target + 2] = packedEffects[source + 6]
            dataBuffer[target + 3] = packedEffects[source + 7]
        }

        GLES30.glUniform1f(countLocation, count.toFloat())

        GLES30.glUniform4fv(
            positionLocation,
            8,
            positionBuffer,
            0
        )

        GLES30.glUniform4fv(
            dataLocation,
            8,
            dataBuffer,
            0
        )
    }
}
