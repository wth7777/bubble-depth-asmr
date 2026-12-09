package com.cart3r.bubbleasmr

import java.security.SecureRandom

/**
 * Creates a distinct procedural universe for each app session.
 *
 * A destination remains deterministic within its session:
 * requesting the same destination again produces the same seed.
 */
object RealmSeedSequence {

    private val sessionSeed: Long = SecureRandom().nextLong()

    fun seedFor(destinationId: Int, realm: Int): Int {
        var z = sessionSeed

        z = z xor (
            destinationId.toLong() *
                -7046029254386353131L
        )

        z = z xor (
            realm.toLong() *
                -4658895280553007687L
        )

        z = (z xor (z ushr 30)) *
            -4658895280553007687L

        z = (z xor (z ushr 27)) *
            -7723592293110705685L

        z = z xor (z ushr 31)

        return (z xor (z ushr 32)).toInt()
    }
}
