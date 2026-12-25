package com.vpsdeck.controller.core.proto

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

object ProtocolConstants {
    val MAGIC = byteArrayOf('V'.code.toByte(), 'D'.code.toByte())
    val E2EE_HELLO_MAGIC = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'E'.code.toByte(), '2'.code.toByte())

    const val VERSION_MAJOR: Int = 1
    const val VERSION_MINOR: Int = 0
    const val PROTOCOL_VERSION: Long = ((VERSION_MAJOR.toLong() shl 16) or VERSION_MINOR.toLong()) and 0xFFFFFFFFL
    const val MIN_COMPATIBLE_MAJOR: Int = 1

    const val FRAME_HEADER_SIZE = 10
    const val MAX_FRAME_PAYLOAD = 16 * 1024 * 1024
    const val DEFAULT_CHUNK_SIZE = 32 * 1024
    const val MAX_CHUNK_SIZE = 64 * 1024
    const val MAX_E2EE_RECORD_SIZE = 32 * 1024
    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val TERMINAL_MAX_SCROLLBACK = 3000

    const val FLAG_NONE: Int = 0
    const val FLAG_COMPRESSED: Int = 1 shl 0
    const val FLAG_ENCRYPTED: Int = 1 shl 1
    const val FLAG_LAST_CHUNK: Int = 1 shl 2
    const val FLAG_ERROR: Int = 1 shl 3

    fun versionMajor(v: Long): Int = ((v shr 16) and 0xFFFFL).toInt()
    fun versionMinor(v: Long): Int = (v and 0xFFFFL).toInt()
    fun formatVersion(v: Long): String = "${versionMajor(v)}.${versionMinor(v)}"

    fun checkVersionCompatibility(local: Long, remote: Long, peerRole: String) {
        val localMajor = versionMajor(local)
        val remoteMajor = versionMajor(remote)
        if (remoteMajor < MIN_COMPATIBLE_MAJOR || remoteMajor != localMajor) {
            throw VersionMismatchException(local, remote, peerRole)
        }
    }
}

class VersionMismatchException(
    val localVersion: Long,
    val remoteVersion: Long,
    val peerRole: String
) : IOException(
    "Protocol version mismatch with $peerRole: local v${ProtocolConstants.formatVersion(localVersion)}, " +
        "remote v${ProtocolConstants.formatVersion(remoteVersion)} (update app and host agent)"
)

enum class ChannelId(val id: Int) {
    CONTROL(1),
    PTY(2),
    FILE_OPS(3),
    DESKTOP(4),
    TELEMETRY(5);

    companion object {
        fun fromByte(b: Int): ChannelId = entries.firstOrNull { it.id == b }
            ?: throw IOException("Unknown channel ID: $b")
    }
}

object MsgType {
    // Relay signaling
    const val RELAY_REGISTER = 0x01
    const val RELAY_REGISTER_ACK = 0x02
    const val RELAY_CONNECT = 0x03
    const val RELAY_CONNECT_ACK = 0x04
    const val RELAY_INCOMING = 0x05
    const val RELAY_ACCEPT = 0x06
    const val RELAY_TUNNEL_READY = 0x07
    const val RELAY_PING = 0x08
    const val RELAY_PONG = 0x09
    const val RELAY_ERROR = 0x0A
    const val RELAY_AUTH_REPORT = 0x0B

    // Control
    const val CTRL_AUTH_REQ = 0x20
    const val CTRL_AUTH_RESP = 0x21
    const val CTRL_HEARTBEAT = 0x22
    const val CTRL_RESUME_REQ = 0x23
    const val CTRL_RESUME_RESP = 0x24
    const val CTRL_CLIPBOARD = 0x25
    const val CTRL_ERROR = 0x2F

    // PTY
    const val PTY_OPEN = 0x30
    const val PTY_DATA = 0x31
    const val PTY_RESIZE = 0x32
    const val PTY_SIGNAL = 0x33
    const val PTY_CLOSE = 0x34

    // File Ops
    const val FILE_LIST_REQ = 0x40
    const val FILE_LIST_RESP = 0x41
    const val FILE_STAT_REQ = 0x42
    const val FILE_STAT_RESP = 0x43
    const val FILE_MKDIR_REQ = 0x44
    const val FILE_RENAME_REQ = 0x45
    const val FILE_COPY_MOVE_REQ = 0x46
    const val FILE_CHMOD_REQ = 0x47
    const val FILE_DELETE_REQ = 0x48
    const val FILE_DELETE_RESP = 0x49
    const val FILE_READ_REQ = 0x4A
    const val FILE_READ_RESP = 0x4B
    const val FILE_WRITE_REQ = 0x4C
    const val FILE_WRITE_RESP = 0x4D
    const val FILE_TRANSFER_START = 0x4E
    const val FILE_TRANSFER_ACK = 0x4F
    const val FILE_TRANSFER_CHUNK = 0x50
    const val FILE_TRANSFER_DONE = 0x51
    const val FILE_TRANSFER_ABORT = 0x52
    const val FILE_OP_RESULT = 0x5F

    // Desktop
    const val DESKTOP_START = 0x60
    const val DESKTOP_STOP = 0x61
    const val DESKTOP_STATUS = 0x62
    const val DESKTOP_FRAME = 0x63
    const val DESKTOP_MOUSE = 0x64
    const val DESKTOP_KEY = 0x65

    // Telemetry
    const val TELEMETRY_SUBSCRIBE = 0x70
    const val TELEMETRY_SNAPSHOT = 0x71
}

class Frame(
    val channel: Int,
    val type: Int,
    val flags: Int = ProtocolConstants.FLAG_NONE,
    val payload: ByteArray = ByteArray(0)
) {
    fun decodeJson(): JSONObject = JSONObject(String(payload, Charsets.UTF_8))

    companion object {
        fun json(channel: ChannelId, type: Int, obj: JSONObject, flags: Int = ProtocolConstants.FLAG_NONE): Frame =
            Frame(channel.id, type, flags, obj.toString().toByteArray(Charsets.UTF_8))

        fun write(out: OutputStream, frame: Frame) {
            if (frame.payload.size > ProtocolConstants.MAX_FRAME_PAYLOAD) {
                throw IOException("Frame too large: ${frame.payload.size}")
            }
            val hdr = ByteBuffer.allocate(ProtocolConstants.FRAME_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            hdr.put(ProtocolConstants.MAGIC[0])
            hdr.put(ProtocolConstants.MAGIC[1])
            hdr.put(frame.channel.toByte())
            hdr.put(frame.type.toByte())
            hdr.putShort(frame.flags.toShort())
            hdr.putInt(frame.payload.size)
            out.write(hdr.array())
            if (frame.payload.isNotEmpty()) {
                out.write(frame.payload)
            }
            out.flush()
        }

        fun read(input: InputStream, maxPayload: Int = ProtocolConstants.MAX_FRAME_PAYLOAD): Frame {
            val dis = DataInputStream(input)
            val hdrBytes = ByteArray(ProtocolConstants.FRAME_HEADER_SIZE)
            dis.readFully(hdrBytes)
            if (hdrBytes[0] != ProtocolConstants.MAGIC[0] || hdrBytes[1] != ProtocolConstants.MAGIC[1]) {
                throw IOException("Invalid VPSDeck frame magic bytes")
            }
            val buf = ByteBuffer.wrap(hdrBytes).order(ByteOrder.BIG_ENDIAN)
            val ch = buf.get(2).toInt() and 0xFF
            val type = buf.get(3).toInt() and 0xFF
            val flags = buf.getShort(4).toInt() and 0xFFFF
            val length = buf.getInt(6)
            if (length < 0 || length > maxPayload) {
                throw IOException("Invalid frame length: $length")
            }
            val payload = ByteArray(length)
            if (length > 0) {
                dis.readFully(payload)
            }
            return Frame(ch, type, flags, payload)
        }
    }
}
