package com.vpsdeck.controller.core.proto

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class E2EEHandshakeResult(
    val conn: SecureChannel,
    val remoteVersion: Long,
    val authKey: ByteArray,
    val transcriptHash: ByteArray
)

/**
 * Authenticated, forward-secret E2EE stream matching Go shared-proto/e2ee.go byte-for-byte:
 * X25519 Ephemeral ECDH + HKDF-SHA256 + AES-256-GCM directional records + monotonic nonces.
 */
class SecureChannel(
    private val socket: Socket,
    private val rawIn: InputStream,
    private val rawOut: OutputStream,
    c2sKey: ByteArray,
    s2cKey: ByteArray
) : Closeable {
    private val writeKey = SecretKeySpec(c2sKey, "AES")
    private val readKey = SecretKeySpec(s2cKey, "AES")
    private val writeLock = Any()
    private val readLock = Any()
    private var writeSeq: Long = 0
    private var readSeq: Long = 0
    private var pendingPlain: ByteArray = ByteArray(0)
    private var pendingPos: Int = 0

    val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = readBytes(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = readBytes(b, off, len)
        override fun close() = this@SecureChannel.close()
    }

    val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = writeBytes(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = writeBytes(b, off, len)
        override fun flush() {
            synchronized(writeLock) { rawOut.flush() }
        }
        override fun close() = this@SecureChannel.close()
    }

    private fun buildNonce(dir: ByteArray, seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(dir)
        buf.putLong(seq)
        return buf.array()
    }

    private fun buildAad(seq: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(seq).array()

    fun writeBytes(src: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(writeLock) {
            var pos = off
            var remaining = len
            val hdr = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            while (remaining > 0) {
                val chunkLen = minOf(remaining, ProtocolConstants.MAX_E2EE_RECORD_SIZE)
                val seq = writeSeq++
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, writeKey, GCMParameterSpec(128, buildNonce(DIR_C2S, seq)))
                cipher.updateAAD(buildAad(seq))
                val sealed = cipher.doFinal(src, pos, chunkLen)
                hdr.clear()
                hdr.putInt(sealed.size)
                rawOut.write(hdr.array())
                rawOut.write(sealed)
                pos += chunkLen
                remaining -= chunkLen
            }
            rawOut.flush()
        }
    }

    fun readBytes(dst: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        synchronized(readLock) {
            if (pendingPos < pendingPlain.size) {
                val n = minOf(len, pendingPlain.size - pendingPos)
                System.arraycopy(pendingPlain, pendingPos, dst, off, n)
                pendingPos += n
                if (pendingPos >= pendingPlain.size) {
                    pendingPlain = ByteArray(0)
                    pendingPos = 0
                }
                return n
            }

            val dis = DataInputStream(rawIn)
            val hdr = ByteArray(4)
            try {
                dis.readFully(hdr)
            } catch (_: java.io.EOFException) {
                return -1
            }
            val recLen = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN).getInt()
            if (recLen < 16 || recLen > ProtocolConstants.MAX_E2EE_RECORD_SIZE + 16) {
                throw IOException("Invalid E2EE record length: $recLen")
            }
            val sealed = ByteArray(recLen)
            dis.readFully(sealed)

            val seq = readSeq++
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, readKey, GCMParameterSpec(128, buildNonce(DIR_S2C, seq)))
            cipher.updateAAD(buildAad(seq))
            val plain = cipher.doFinal(sealed)

            val n = minOf(len, plain.size)
            System.arraycopy(plain, 0, dst, off, n)
            if (n < plain.size) {
                pendingPlain = plain
                pendingPos = n
            }
            return n
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val DIR_C2S = byteArrayOf('C'.code.toByte(), '2'.code.toByte(), 'S'.code.toByte(), 0)
        private val DIR_S2C = byteArrayOf('S'.code.toByte(), '2'.code.toByte(), 'C'.code.toByte(), 0)
        private const val HELLO_SIZE = 72
        private val rng = SecureRandom()

        fun handshakeClient(socket: Socket, localVersion: Long = ProtocolConstants.PROTOCOL_VERSION): E2EEHandshakeResult {
            val rawIn = socket.getInputStream()
            val rawOut = socket.getOutputStream()
            val dis = DataInputStream(rawIn)

            val priv = X25519.generatePrivateKey()
            val pub = X25519.publicKeyFromPrivate(priv)
            val clientRand = ByteArray(32).also { rng.nextBytes(it) }

            val clientHello = ByteBuffer.allocate(HELLO_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
                put(ProtocolConstants.E2EE_HELLO_MAGIC)
                putInt(localVersion.toInt())
                put(pub)
                put(clientRand)
            }.array()

            rawOut.write(clientHello)
            rawOut.flush()

            val status = rawIn.read()
            if (status < 0) throw IOException("Server closed connection during E2EE handshake")
            if (status != 0) {
                val errHdr = ByteArray(6)
                dis.readFully(errHdr)
                val eb = ByteBuffer.wrap(errHdr).order(ByteOrder.BIG_ENDIAN)
                val remoteVer = eb.getInt(0).toLong() and 0xFFFFFFFFL
                val msgLen = eb.getShort(4).toInt() and 0xFFFF
                val msg = if (msgLen in 1..1024) {
                    val buf = ByteArray(msgLen)
                    dis.readFully(buf)
                    String(buf, Charsets.UTF_8)
                } else ""
                ProtocolConstants.checkVersionCompatibility(localVersion, remoteVer, "host agent")
                throw IOException(msg.ifBlank { "E2EE handshake rejected by host" })
            }

            val serverHello = ByteArray(HELLO_SIZE)
            dis.readFully(serverHello)
            for (i in 0..3) {
                if (serverHello[i] != ProtocolConstants.E2EE_HELLO_MAGIC[i]) {
                    throw IOException("Invalid server E2EE hello magic")
                }
            }
            val remoteVer = ByteBuffer.wrap(serverHello).order(ByteOrder.BIG_ENDIAN).getInt(4).toLong() and 0xFFFFFFFFL
            ProtocolConstants.checkVersionCompatibility(localVersion, remoteVer, "host agent")

            val serverPub = serverHello.copyOfRange(8, 40)
            val shared = X25519.sharedSecret(priv, serverPub)

            val md = MessageDigest.getInstance("SHA-256")
            md.update("vpsdeck-e2ee-transcript-v1".toByteArray(Charsets.UTF_8))
            md.update(clientHello)
            md.update(serverHello)
            val transcript = md.digest()

            val c2s = hkdfSha256(shared, transcript, "vpsdeck-e2ee-c2s-key".toByteArray(Charsets.UTF_8), 32)
            val s2c = hkdfSha256(shared, transcript, "vpsdeck-e2ee-s2c-key".toByteArray(Charsets.UTF_8), 32)
            val authKey = hkdfSha256(shared, transcript, "vpsdeck-e2ee-auth-key".toByteArray(Charsets.UTF_8), 32)

            return E2EEHandshakeResult(
                conn = SecureChannel(socket, rawIn, rawOut, c2s, s2c),
                remoteVersion = remoteVer,
                authKey = authKey,
                transcriptHash = transcript
            )
        }

        fun computeAccessCodeProof(authKey: ByteArray, transcript: ByteArray, codeHash: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(authKey, "HmacSHA256"))
            mac.update("vpsdeck-code-proof-v1".toByteArray(Charsets.UTF_8))
            mac.update(transcript)
            mac.update(codeHash)
            return mac.doFinal()
        }

        fun computeRelayAuthProof(secret: String, role: String, normalizedDeviceId: String, tsSec: Long, nonce: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            mac.update("vpsdeck-relay-auth-v1\u0000".toByteArray(Charsets.UTF_8))
            mac.update(role.toByteArray(Charsets.UTF_8))
            mac.update(0)
            mac.update(normalizedDeviceId.toByteArray(Charsets.UTF_8))
            mac.update(0)
            mac.update(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(tsSec).array())
            mac.update(0)
            mac.update(nonce.toByteArray(Charsets.UTF_8))
            return IdentityCodec.bytesToHex(mac.doFinal())
        }

        fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outLen: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            val prk = run {
                mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
                mac.doFinal(ikm)
            }
            val result = ByteArray(outLen)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < outLen) {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(t)
                mac.update(info)
                mac.update(counter.toByte())
                t = mac.doFinal()
                val n = minOf(t.size, outLen - offset)
                System.arraycopy(t, 0, result, offset, n)
                offset += n
                counter++
            }
            return result
        }
    }
}
