package com.trentcowden.things.cloud

import java.math.BigInteger
import java.security.MessageDigest
import java.util.UUID

/**
 * Things identifiers: 16 bytes written in Base58 (the Bitcoin alphabet), with
 * one leading '1' per leading zero byte. Things can't read an identifier that
 * doesn't decode to exactly 16 bytes, so never invent one any other way.
 */
object Ids {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    fun encode(bytes: ByteArray): String {
        var n = BigInteger(1, bytes)
        val out = StringBuilder()
        while (n.signum() > 0) {
            val (q, r) = n.divideAndRemainder(BASE)
            out.append(ALPHABET[r.toInt()])
            n = q
        }
        repeat(bytes.takeWhile { it == 0.toByte() }.size) { out.append('1') }
        return out.reverse().toString()
    }

    /** Whether [s] is a canonical identifier of 16 bytes. */
    fun isValid(s: String): Boolean {
        if (s.isEmpty() || s.any { it !in ALPHABET }) return false
        val zeros = s.takeWhile { it == '1' }.length
        var n = BigInteger.ZERO
        for (c in s) n = n.multiply(BASE).add(BigInteger.valueOf(ALPHABET.indexOf(c).toLong()))
        return zeros + (n.bitLength() + 7) / 8 == 16
    }

    /** A new random identifier. */
    fun random(): String = encode(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })

    /**
     * The identifier for something made by phone op [opId] (a UUID). The same op always gives
     * the same identifier, so sending it twice can be recognised instead of creating a copy.
     */
    fun forOp(opId: String): String {
        val bytes = runCatching { UUID.fromString(opId) }.getOrNull()?.let { u ->
            java.nio.ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
        } ?: sha1(opId.toByteArray()).copyOf(16)
        return encode(bytes)
    }

    private val RECURRING = Regex("^([0-9A-Fa-f-]{36})(-\\d{8})$")

    /**
     * The current identifier of an object made before Things Cloud moved to Base58 ids.
     * Things derives it as Base58(SHA1(old id)[:16]) and keeps no record of the link, so
     * old history entries name the object by its old id. Current ids are returned as is.
     */
    fun fromLegacy(id: String): String {
        if (id.isEmpty() || isValid(id)) return id
        val m = RECURRING.matchEntire(id)
        val data = if (m != null) {
            sha1(m.groupValues[1].toByteArray()).copyOf(16) + m.groupValues[2].toByteArray()
        } else {
            id.toByteArray()
        }
        return encode(sha1(data).copyOf(16))
    }

    private fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
}
