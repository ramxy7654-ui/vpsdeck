package com.vpsdeck.controller

import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.IdentityCodec
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.ProtocolConstants
import com.vpsdeck.controller.core.proto.SecureChannel
import com.vpsdeck.controller.core.proto.VersionMismatchException
import com.vpsdeck.controller.core.proto.X25519
import com.vpsdeck.controller.core.security.BackupCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProtocolCryptoTest {

    @Test
    fun x25519MatchesRfc7748Vector() {
        // RFC 7748 Section 5.2 test vector 1
        val scalar = IdentityCodec.hexToBytes("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
        val uCoord = IdentityCodec.hexToBytes("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
        val expected = "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"
        val got = IdentityCodec.bytesToHex(X25519.scalarMult(scalar, uCoord))
        assertEquals(expected, got)
    }

    @Test
    fun x25519KeyAgreementSymmetric() {
        val aPriv = X25519.generatePrivateKey()
        val aPub = X25519.publicKeyFromPrivate(aPriv)
        val bPriv = X25519.generatePrivateKey()
        val bPub = X25519.publicKeyFromPrivate(bPriv)
        assertArrayEquals(X25519.sharedSecret(aPriv, bPub), X25519.sharedSecret(bPriv, aPub))
    }

    @Test
    fun frameRoundtripAndVersionCheck() {
        val out = ByteArrayOutputStream()
        val payload = """{"path":"/root"}""".toByteArray(Charsets.UTF_8)
        Frame.write(out, Frame(ChannelId.FILE_OPS.id, MsgType.FILE_LIST_REQ, ProtocolConstants.FLAG_COMPRESSED, payload))
        val parsed = Frame.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(ChannelId.FILE_OPS.id, parsed.channel)
        assertEquals(MsgType.FILE_LIST_REQ, parsed.type)
        assertArrayEquals(payload, parsed.payload)

        var threw = false
        try {
            ProtocolConstants.checkVersionCompatibility(ProtocolConstants.PROTOCOL_VERSION, (2L shl 16), "host")
        } catch (_: VersionMismatchException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun deviceIdAndQrUriCodec() {
        assertEquals("482-910-337", IdentityCodec.formatDeviceId("482910337"))
        val uri = "vpsdeck://pair?id=482-910-337&relay=relay.example.com%3A8443&direct=192.168.1.10%3A9443&code=654321"
        val info = IdentityCodec.parsePairingUri(uri)
        assertEquals("482-910-337", info.deviceId)
        assertEquals("relay.example.com:8443", info.relay)
        assertEquals("192.168.1.10:9443", info.direct)
        assertEquals("654321", info.code)
    }

    @Test
    fun backupEncryptDecryptRoundtrip() {
        val original = """[{"label":"VPS-1","deviceId":"482-910-337"}]"""
        val enc = BackupCrypto.encryptBackup(original, "SuperMaster#1")
        val dec = BackupCrypto.decryptBackup(enc, "SuperMaster#1")
        assertEquals(original, dec)
    }

    @Test
    fun hkdfProducesDeterministicOutput() {
        val ikm = ByteArray(32) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = "vpsdeck-test".toByteArray()
        val k1 = SecureChannel.hkdfSha256(ikm, salt, info, 32)
        val k2 = SecureChannel.hkdfSha256(ikm, salt, info, 32)
        assertArrayEquals(k1, k2)
        assertEquals(32, k1.size)
    }
}
