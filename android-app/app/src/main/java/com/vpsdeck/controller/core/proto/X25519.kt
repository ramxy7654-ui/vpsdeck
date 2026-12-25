package com.vpsdeck.controller.core.proto

import java.math.BigInteger
import java.security.SecureRandom

/**
 * Pure-Kotlin RFC 7748 X25519 key agreement.
 * Zero external native libraries -> works identically on API 24+ 32-bit (armeabi-v7a) and 64-bit (arm64-v8a).
 */
object X25519 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24: BigInteger = BigInteger.valueOf(121665)
    private val BASE_POINT = ByteArray(32).apply { this[0] = 9 }
    private val rng = SecureRandom()

    fun generatePrivateKey(): ByteArray {
        val k = ByteArray(32)
        rng.nextBytes(k)
        return clamp(k)
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        return scalarMult(privateKey, BASE_POINT)
    }

    fun sharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == 32 && peerPublicKey.size == 32) { "X25519 keys must be 32 bytes" }
        val secret = scalarMult(privateKey, peerPublicKey)
        // Reject low-order all-zero shared secret (RFC 7748 Section 6.1)
        var acc = 0
        for (b in secret) acc = acc or b.toInt()
        if (acc == 0) throw SecurityException("Invalid low-order X25519 peer public key")
        return secret
    }

    fun scalarMult(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        val k = clamp(scalarBytes.copyOf())
        val uArr = uBytes.copyOf()
        uArr[31] = (uArr[31].toInt() and 0x7F).toByte()
        val x1 = decodeLittleEndian(uArr).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = ((k[t ushr 3].toInt() and 0xFF) ushr (t and 7)) and 1
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = add(x2, z2)
            val aa = sq(a)
            val b = sub(x2, z2)
            val bb = sq(b)
            val e = sub(aa, bb)
            val c = add(x3, z3)
            val d = sub(x3, z3)
            val da = mul(d, a)
            val cb = mul(c, b)
            x3 = sq(add(da, cb))
            z3 = mul(x1, sq(sub(da, cb)))
            x2 = mul(aa, bb)
            z2 = mul(e, add(aa, mul(A24, e)))
        }

        if (swap != 0) {
            x2 = x3
            z2 = z3
        }

        val invZ2 = z2.modPow(P.subtract(BigInteger.valueOf(2)), P)
        val result = mul(x2, invZ2)
        return encodeLittleEndian(result)
    }

    private fun clamp(k: ByteArray): ByteArray {
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
        return k
    }

    private fun add(a: BigInteger, b: BigInteger): BigInteger {
        val r = a.add(b)
        return if (r >= P) r.subtract(P) else r
    }

    private fun sub(a: BigInteger, b: BigInteger): BigInteger {
        val r = a.subtract(b)
        return if (r.signum() < 0) r.add(P) else r
    }

    private fun mul(a: BigInteger, b: BigInteger): BigInteger = a.multiply(b).mod(P)
    private fun sq(a: BigInteger): BigInteger = a.multiply(a).mod(P)

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) be[i] = bytes[bytes.size - 1 - i]
        return BigInteger(1, be)
    }

    private fun encodeLittleEndian(v: BigInteger): ByteArray {
        val be = v.mod(P).toByteArray()
        val out = ByteArray(32)
        var outIdx = 0
        for (i in be.size - 1 downTo 0) {
            if (outIdx >= 32) break
            out[outIdx++] = be[i]
        }
        return out
    }
}
