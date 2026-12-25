package com.vpsdeck.controller.core.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted portable backup format (.vpsdeck.enc):
 *   [Magic: 4B "VDBK"][Version: 1B = 1][Iterations: 4B BE][Salt: 16B][IV: 12B][AES-256-GCM Ciphertext+Tag]
 * Uses PBKDF2WithHmacSHA256 (210,000 iterations) built into Android API 24+ (32-bit & 64-bit).
 */
object BackupCrypto {
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private const val FORMAT_VERSION: Byte = 1
    private const val ITERATIONS = 210_000
    private const val SALT_LEN = 16
    private const val IV_LEN = 12

    fun encryptBackup(jsonPayload: String, masterPassword: String): ByteArray {
        require(masterPassword.length >= 6) { "Master password minimal 6 karakter" }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val key = deriveKey(masterPassword, salt, ITERATIONS)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(jsonPayload.toByteArray(Charsets.UTF_8))

        val out = ByteBuffer.allocate(4 + 1 + 4 + SALT_LEN + IV_LEN + sealed.size).order(ByteOrder.BIG_ENDIAN)
        out.put(MAGIC)
        out.put(FORMAT_VERSION)
        out.putInt(ITERATIONS)
        out.put(salt)
        out.put(iv)
        out.put(sealed)
        return out.array()
    }

    fun decryptBackup(blob: ByteArray, masterPassword: String): String {
        val headerSize = 4 + 1 + 4 + SALT_LEN + IV_LEN
        require(blob.size > headerSize + 16) { "File backup .vpsdeck.enc tidak valid atau rusak" }
        for (i in 0..3) {
            require(blob[i] == MAGIC[i]) { "Header file backup tidak dikenali" }
        }
        val ver = blob[4]
        require(ver == FORMAT_VERSION) { "Versi backup tidak didukung: $ver" }
        val bb = ByteBuffer.wrap(blob).order(ByteOrder.BIG_ENDIAN)
        val iterations = bb.getInt(5)
        require(iterations in 10_000..2_000_000) { "Parameter KDF backup tidak valid" }

        val salt = blob.copyOfRange(9, 9 + SALT_LEN)
        val iv = blob.copyOfRange(9 + SALT_LEN, 9 + SALT_LEN + IV_LEN)
        val sealed = blob.copyOfRange(headerSize, blob.size)
        val key = deriveKey(masterPassword, salt, iterations)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(sealed)
        return String(plain, Charsets.UTF_8)
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}
