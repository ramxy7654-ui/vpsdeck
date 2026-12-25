package com.vpsdeck.controller.core.proto

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin hashicorp/yamux v0 client multiplexer.
 * Interoperates directly with Go Host Agent (shared-proto/channels.go) with zero gomobile bloat.
 * Header format (12 bytes BE): [version:1][type:1][flags:2][streamID:4][length:4]
 */
class YamuxSession(
    private val rawIn: InputStream,
    private val rawOut: OutputStream,
    private val initialWindow: Int = 256 * 1024
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val nextStreamId = AtomicInteger(1) // Client uses odd stream IDs
    private val streams = ConcurrentHashMap<Int, YamuxStream>()

    private val readerThread = Thread(::readLoop, "vpsdeck-yamux-rx").apply {
        isDaemon = true
        start()
    }

    val isClosed: Boolean get() = closed.get()

    fun openChannel(channel: ChannelId): YamuxStream {
        if (closed.get()) throw IOException("Yamux session closed")
        val id = nextStreamId.getAndAdd(2)
        val stream = YamuxStream(this, id, initialWindow)
        streams[id] = stream
        sendHeader(TYPE_WINDOW_UPDATE, FLAG_SYN, id, 0)
        // Send 1-byte VPSDeck ChannelID preamble expected by Host Agent
        stream.outputStream.write(byteArrayOf(channel.id.toByte()))
        stream.outputStream.flush()
        return stream
    }

    internal fun sendData(streamId: Int, data: ByteArray, off: Int, len: Int) {
        if (closed.get()) throw IOException("Yamux session closed")
        synchronized(writeLock) {
            val hdr = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            hdr.put(0) // version
            hdr.put(TYPE_DATA.toByte())
            hdr.putShort(0)
            hdr.putInt(streamId)
            hdr.putInt(len)
            rawOut.write(hdr.array())
            rawOut.write(data, off, len)
            rawOut.flush()
        }
    }

    internal fun sendHeader(type: Int, flags: Int, streamId: Int, length: Int) {
        if (closed.get()) return
        synchronized(writeLock) {
            val hdr = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            hdr.put(0)
            hdr.put(type.toByte())
            hdr.putShort(flags.toShort())
            hdr.putInt(streamId)
            hdr.putInt(length)
            rawOut.write(hdr.array())
            rawOut.flush()
        }
    }

    fun sendPing(opaque: Int = 1) {
        sendHeader(TYPE_PING, FLAG_SYN, 0, opaque)
    }

    internal fun removeStream(id: Int) {
        streams.remove(id)
    }

    private fun readLoop() {
        val dis = DataInputStream(rawIn)
        val hdr = ByteArray(12)
        try {
            while (!closed.get()) {
                dis.readFully(hdr)
                val version = hdr[0].toInt() and 0xFF
                if (version != 0) throw IOException("Unsupported yamux version: $version")
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                val type = bb.get(1).toInt() and 0xFF
                val flags = bb.getShort(2).toInt() and 0xFFFF
                val streamId = bb.getInt(4)
                val length = bb.getInt(8)

                when (type) {
                    TYPE_DATA -> {
                        val payload = ByteArray(length)
                        if (length > 0) dis.readFully(payload)
                        val st = streams[streamId]
                        if (st != null) {
                            st.onData(payload)
                            if (flags and FLAG_FIN != 0) st.onRemoteClose()
                            if (flags and FLAG_RST != 0) st.onRemoteClose()
                        }
                    }
                    TYPE_WINDOW_UPDATE -> {
                        val st = streams[streamId]
                        if (st != null) {
                            if (flags and FLAG_FIN != 0 || flags and FLAG_RST != 0) {
                                st.onRemoteClose()
                            } else if (length > 0) {
                                st.onWindowUpdate(length)
                            }
                        }
                    }
                    TYPE_PING -> {
                        if (flags and FLAG_SYN != 0) {
                            sendHeader(TYPE_PING, FLAG_ACK, 0, length)
                        }
                    }
                    TYPE_GO_AWAY -> {
                        close()
                        return
                    }
                }
            }
        } catch (_: Exception) {
            close()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                streams.values.forEach { it.onRemoteClose() }
                streams.clear()
                rawOut.close()
            } catch (_: Exception) {
            }
            try {
                rawIn.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val TYPE_DATA = 0
        const val TYPE_WINDOW_UPDATE = 1
        const val TYPE_PING = 2
        const val TYPE_GO_AWAY = 3

        const val FLAG_SYN = 0x1
        const val FLAG_ACK = 0x2
        const val FLAG_FIN = 0x4
        const val FLAG_RST = 0x8
    }
}

class YamuxStream internal constructor(
    private val session: YamuxSession,
    val id: Int,
    private val initialWindow: Int
) : Closeable {
    private val rxQueue = LinkedBlockingQueue<ByteArray>()
    private val eof = AtomicBoolean(false)
    private val localClosed = AtomicBoolean(false)
    private var curBuf: ByteArray = ByteArray(0)
    private var curPos: Int = 0
    private var pendingWindowAck: Int = 0

    private val sendWindowLock = Object()
    private var sendWindow: Int = initialWindow

    val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            while (curPos >= curBuf.size) {
                if (eof.get() && rxQueue.isEmpty()) return -1
                val next = rxQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (next === EOF_MARKER) {
                    eof.set(true)
                    return -1
                }
                curBuf = next
                curPos = 0
            }
            val n = minOf(len, curBuf.size - curPos)
            System.arraycopy(curBuf, curPos, b, off, n)
            curPos += n
            pendingWindowAck += n
            if (pendingWindowAck >= initialWindow / 4 && !localClosed.get()) {
                val delta = pendingWindowAck
                pendingWindowAck = 0
                try {
                    session.sendHeader(YamuxSession.TYPE_WINDOW_UPDATE, 0, id, delta)
                } catch (_: Exception) {
                }
            }
            return n
        }

        override fun close() = this@YamuxStream.close()
    }

    val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            var remaining = len
            while (remaining > 0) {
                if (localClosed.get() || eof.get() || session.isClosed) {
                    throw IOException("Yamux stream closed")
                }
                var toSend = 0
                synchronized(sendWindowLock) {
                    while (sendWindow <= 0 && !eof.get() && !localClosed.get() && !session.isClosed) {
                        sendWindowLock.wait(250)
                    }
                    if (localClosed.get() || eof.get() || session.isClosed) {
                        throw IOException("Yamux stream closed")
                    }
                    toSend = minOf(remaining, minOf(sendWindow, ProtocolConstants.MAX_E2EE_RECORD_SIZE))
                    sendWindow -= toSend
                }
                session.sendData(id, b, pos, toSend)
                pos += toSend
                remaining -= toSend
            }
        }

        override fun close() = this@YamuxStream.close()
    }

    internal fun onData(data: ByteArray) {
        if (data.isNotEmpty()) rxQueue.offer(data)
    }

    internal fun onWindowUpdate(delta: Int) {
        synchronized(sendWindowLock) {
            sendWindow += delta
            sendWindowLock.notifyAll()
        }
    }

    internal fun onRemoteClose() {
        if (eof.compareAndSet(false, true)) {
            rxQueue.offer(EOF_MARKER)
            synchronized(sendWindowLock) { sendWindowLock.notifyAll() }
        }
    }

    override fun close() {
        if (localClosed.compareAndSet(false, true)) {
            try {
                session.sendHeader(YamuxSession.TYPE_WINDOW_UPDATE, YamuxSession.FLAG_FIN, id, 0)
            } catch (_: Exception) {
            }
            onRemoteClose()
            session.removeStream(id)
        }
    }

    companion object {
        private val EOF_MARKER = ByteArray(0)
    }
}
