package com.cart3r.bubbleasmr

import java.security.SecureRandom

/**
 * Creates one procedural universe per application process/session.
 *
 * A destination always receives the same seed during this session,
 * including when asynchronous generation is retried.
 */
object RealmSeedSequence {

    private val sessionSeed: Long = SecureRandom().nextLong()

    fun seedFor(destinationId: Int, realm: Int): Int {
        var value = sessionSeed

        value = mix64(
            value xor (destinationId.toLong() * GOLDEN_GAMMA)
        )

        value = mix64(
            value xor (realm.toLong() * REALM_SALT)
        )

        return (value xor (value ushr 32)).toInt()
    }

    /**
     * Independent deterministic sub-seeds for terrain, trees,
     * composition, palette and fine detail.
     */
    fun subSeed(
        destinationId: Int,
        realm: Int,
        channel: Int
    ): Int {
        val base = seedFor(destinationId, realm).toLong()
        val channelValue = channel.toLong() * CHANNEL_SALT
        val result = mix64(base xor channelValue)
        return (result xor (result ushr 32)).toInt()
    }

    private fun mix64(input: Long): Long {
        var z = input
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        return z xor (z ushr 31)
    }

    private const val GOLDEN_GAMMA = -7046029254386353131L
    private const val REALM_SALT = -4658895280553007687L
    private const val CHANNEL_SALT = -7723592293110705685L
    private const val MIX_A = -4658895280553007687L
    private const val MIX_B = -7723592293110705685L
}
