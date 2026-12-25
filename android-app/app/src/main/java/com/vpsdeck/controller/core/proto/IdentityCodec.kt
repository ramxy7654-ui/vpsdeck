package com.vpsdeck.controller.core.proto

import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom

data class PairingInfo(
    val deviceId: String,
    val relay: String = "",
    val direct: String = "",
    val code: String = "",
    val hostKeyFingerprint: String = ""
)

object IdentityCodec {
    private val rng = SecureRandom()

    fun normalizeDeviceId(raw: String): String {
        val sb = StringBuilder(9)
        for (c in raw) {
            if (c == '-' || c == ' ' || c == '\t') continue
            require(c in '0'..'9') { "Invalid device ID: expected 9 digits (e.g. 482-910-337)" }
            sb.append(c)
        }
        require(sb.length == 9) { "Invalid device ID: expected 9 digits (e.g. 482-910-337)" }
        return sb.toString()
    }

    fun formatDeviceId(raw: String): String {
        val n = normalizeDeviceId(raw)
        return "${n.substring(0, 3)}-${n.substring(3, 6)}-${n.substring(6, 9)}"
    }

    fun hashAccessCode(saltHex: String, code: String): ByteArray {
        val salt = hexToBytes(saltHex)
        require(salt.size >= 8) { "Invalid access code salt" }
        val md = MessageDigest.getInstance("SHA-256")
        md.update("vpsdeck-access-code-v1:".toByteArray(Charsets.UTF_8))
        md.update(salt)
        md.update(':'.code.toByte())
        md.update(code.toByteArray(Charsets.UTF_8))
        return md.digest()
    }

    fun newNonceHex(bytes: Int = 16): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return bytesToHex(b)
    }

    fun parsePairingUri(raw: String): PairingInfo {
        val trimmed = raw.trim()
        require(trimmed.startsWith("vpsdeck://pair")) { "Invalid pairing QR URI" }
        val query = trimmed.substringAfter('?', "")
        val params = mutableMapOf<String, String>()
        if (query.isNotEmpty()) {
            for (part in query.split('&')) {
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val k = URLDecoder.decode(part.substring(0, idx), "UTF-8")
                    val v = URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                    params[k] = v
                }
            }
        }
        val idRaw = params["id"] ?: throw IllegalArgumentException("Pairing URI missing device ID")
        return PairingInfo(
            deviceId = formatDeviceId(idRaw),
            relay = params["relay"].orEmpty(),
            direct = params["direct"].orEmpty(),
            code = params["code"].orEmpty(),
            hostKeyFingerprint = params["fp"].orEmpty()
        )
    }

    fun bytesToHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex length" }
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            val hi = clean[i].digitToInt(16)
            val lo = clean[i + 1].digitToInt(16)
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }
}
