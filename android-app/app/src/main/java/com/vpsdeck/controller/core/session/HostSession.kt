package com.vpsdeck.controller.core.session

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.IdentityCodec
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.ProtocolConstants
import com.vpsdeck.controller.core.proto.SecureChannel
import com.vpsdeck.controller.core.proto.YamuxSession
import com.vpsdeck.controller.core.proto.YamuxStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

data class HostConnectionParams(
    val hostDbId: Long,
    val label: String,
    val deviceId: String,
    val relayAddr: String,
    val relayTls: Boolean,
    val relaySecret: String,
    val directAddr: String,
    val preferDirect: Boolean,
    val accessCode: String
)

enum class SessionState {
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
    DISCONNECTED
}

data class SessionStatus(
    val sessionId: String,
    val hostDbId: Long,
    val label: String,
    val deviceId: String,
    val state: SessionState,
    val transport: String = "",
    val hostname: String = "",
    val osInfo: String = "",
    val isRoot: Boolean = false,
    val hasDesktop: Boolean = false,
    val isHeadless: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Owns a single E2EE + 5-channel yamux session to a remote Host Agent,
 * plus the Termux TerminalEmulator backed by a capped 3,000-line scrollback buffer.
 */
class HostSession(val params: HostConnectionParams) {
    val sessionKey: String = "host-${params.hostDbId}-${params.deviceId}"
    private val ptySessionId: String = "pty-" + UUID.randomUUID().toString().take(12)
    private val lastPtySeq = AtomicLong(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(
        SessionStatus(
            sessionId = sessionKey,
            hostDbId = params.hostDbId,
            label = params.label,
            deviceId = params.deviceId,
            state = SessionState.CONNECTING
        )
    )
    val status: StateFlow<SessionStatus> = _status

    private val _terminalInvalidate = MutableStateFlow(0L)
    val terminalInvalidate: StateFlow<Long> = _terminalInvalidate

    @Volatile
    private var secureChannel: SecureChannel? = null
    @Volatile
    var muxSession: YamuxSession? = null
        private set
    @Volatile
    private var ptyStream: YamuxStream? = null
    private val ptyWriteLock = Any()

    val fileOps = com.vpsdeck.controller.core.files.FileOpsClient { muxSession }
    val transferManager = com.vpsdeck.controller.core.files.TransferManager(scope) { muxSession }
    val desktopClient = com.vpsdeck.controller.core.desktop.DesktopClient(scope) { muxSession }
    val telemetryClient = com.vpsdeck.controller.core.monitor.TelemetryClient(scope) { muxSession }
    val currentRemoteDir = MutableStateFlow("")
    val pendingOpenEditorPath = MutableStateFlow<String?>(null)

    @Volatile
    private var controlStream: YamuxStream? = null
    private val ctrlWriteLock = Any()

    @Volatile
    private var userClosed = false
    private var heartbeatJob: Job? = null
    private var connectJob: Job? = null

    val terminalEmulator: TerminalEmulator = TerminalEmulator(
        object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                if (count > 0) sendPtyInput(data.copyOfRange(offset, offset + count))
            }

            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {
                _terminalInvalidate.value = System.nanoTime()
            }
        },
        80,
        24,
        ProtocolConstants.TERMINAL_MAX_SCROLLBACK,
        null
    )

    fun start() {
        if (connectJob?.isActive == true) return
        connectJob = scope.launch {
            runConnectionLoop()
        }
    }

    private suspend fun runConnectionLoop() {
        var backoffMs = 2000L
        while (!userClosed && scope.isActive) {
            try {
                _status.value = _status.value.copy(
                    state = if (_status.value.transport.isEmpty()) SessionState.CONNECTING else SessionState.RECONNECTING,
                    errorMessage = null
                )

                val (socket, transportName) = dialTarget()
                val hs = SecureChannel.handshakeClient(socket, ProtocolConstants.PROTOCOL_VERSION)
                secureChannel = hs.conn

                val mux = YamuxSession(hs.conn.inputStream, hs.conn.outputStream)
                muxSession = mux

                val ctrlStream = mux.openChannel(ChannelId.CONTROL)
                controlStream = ctrlStream
                val challengeFrame = Frame.read(ctrlStream.inputStream, 16 * 1024)
                val challenge = challengeFrame.decodeJson()
                val codeSalt = challenge.optString("code_salt", "")
                if (codeSalt.isEmpty()) {
                    throw IOException(challenge.optString("err", "Host did not provide auth salt"))
                }

                val codeHash = IdentityCodec.hashAccessCode(codeSalt, params.accessCode)
                val proof = SecureChannel.computeAccessCodeProof(hs.authKey, hs.transcriptHash, codeHash)
                val authReq = JSONObject().apply {
                    put("client_name", "VPSDeck-Android")
                    put("client_os", "android")
                    put("code_proof", IdentityCodec.bytesToHex(proof))
                    put("resume_id", ptySessionId)
                    put("last_pty_seq", lastPtySeq.get())
                }
                synchronized(ctrlWriteLock) {
                    Frame.write(ctrlStream.outputStream, Frame.json(ChannelId.CONTROL, MsgType.CTRL_AUTH_REQ, authReq))
                }

                val authRespFrame = Frame.read(ctrlStream.inputStream, 16 * 1024)
                val authResp = authRespFrame.decodeJson()
                if (!authResp.optBoolean("ok", false)) {
                    userClosed = true // Do not spam wrong PIN and trigger relay auto-ban
                    throw SecurityException(authResp.optString("err", "PIN / Access Code ditolak"))
                }

                _status.value = _status.value.copy(
                    state = SessionState.CONNECTED,
                    transport = transportName,
                    hostname = authResp.optString("hostname", params.label),
                    osInfo = "${authResp.optString("os")}/${authResp.optString("arch")}",
                    isRoot = authResp.optBoolean("is_root", false),
                    hasDesktop = authResp.optBoolean("has_desktop", false),
                    isHeadless = authResp.optBoolean("is_headless", false),
                    errorMessage = null
                )
                backoffMs = 2000L

                // Start slow minibar telemetry (7s interval)
                telemetryClient.setMode("minibar", 7000)

                // Start lightweight 15s heartbeat loop
                heartbeatJob?.cancel()
                heartbeatJob = scope.launch {
                    var seq = 0L
                    while (!userClosed && !mux.isClosed) {
                        delay(ProtocolConstants.HEARTBEAT_INTERVAL_MS)
                        try {
                            val hb = JSONObject().apply {
                                put("ts", System.currentTimeMillis() / 1000)
                                put("seq", ++seq)
                            }
                            synchronized(ctrlWriteLock) {
                                Frame.write(ctrlStream.outputStream, Frame.json(ChannelId.CONTROL, MsgType.CTRL_HEARTBEAT, hb))
                            }
                            mux.sendPing(seq.toInt())
                        } catch (_: Exception) {
                            break
                        }
                    }
                }

                // Open and attach PTY stream (auto-resumes missed output via lastPtySeq!)
                openAndPumpPty(mux)
            } catch (e: Exception) {
                cleanupTransport()
                val msg = e.message ?: e.javaClass.simpleName
                _status.value = _status.value.copy(
                    state = if (userClosed) SessionState.ERROR else SessionState.RECONNECTING,
                    errorMessage = msg
                )
                if (userClosed) break
                delay(backoffMs)
                backoffMs = minOf(backoffMs * 2, 30_000L)
            }
        }
    }

    private fun dialTarget(): Pair<Socket, String> {
        if (params.preferDirect && params.directAddr.isNotBlank()) {
            try {
                return dialDirect(params.directAddr) to "Direct LAN/IP"
            } catch (_: Exception) {
                if (params.relayAddr.isBlank()) throw IOException("Gagal terhubung ke Direct IP ${params.directAddr}")
            }
        }
        if (params.relayAddr.isNotBlank() && params.relaySecret.isNotBlank()) {
            return dialViaRelay() to "Relay E2EE"
        }
        if (params.directAddr.isNotBlank()) {
            return dialDirect(params.directAddr) to "Direct LAN/IP"
        }
        throw IOException("Isi alamat Relay Server atau Direct IP:Port")
    }

    private fun dialDirect(addr: String): Socket {
        val (host, port) = splitHostPort(addr, 9443)
        return Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), 8000)
        }
    }

    private fun dialViaRelay(): Socket {
        val (host, port) = splitHostPort(params.relayAddr, 8443)
        val socket = if (params.relayTls) {
            SSLSocketFactory.getDefault().createSocket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), 10_000)
            }
        } else {
            Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), 10_000)
            }
        }

        val normId = IdentityCodec.normalizeDeviceId(params.deviceId)
        val ts = System.currentTimeMillis() / 1000
        val nonce = IdentityCodec.newNonceHex(16)
        val proof = SecureChannel.computeRelayAuthProof(params.relaySecret, "connect", normId, ts, nonce)

        val req = JSONObject().apply {
            put("v", ProtocolConstants.PROTOCOL_VERSION)
            put("id", params.deviceId)
            put("ts", ts)
            put("nonce", nonce)
            put("proof", proof)
        }
        Frame.write(socket.getOutputStream(), Frame.json(ChannelId.CONTROL, MsgType.RELAY_CONNECT, req))

        val ackFrame = Frame.read(socket.getInputStream(), 16 * 1024)
        val ack = ackFrame.decodeJson()
        if (ackFrame.type == MsgType.RELAY_ERROR || !ack.optBoolean("ok", false)) {
            socket.close()
            val errMsg = ack.optString("err", ack.optString("msg", "Relay menolak koneksi"))
            throw IOException(errMsg)
        }

        val readyFrame = Frame.read(socket.getInputStream(), 16 * 1024)
        if (readyFrame.type == MsgType.RELAY_ERROR) {
            socket.close()
            val re = readyFrame.decodeJson()
            throw IOException(re.optString("msg", "Pairing relay gagal"))
        }
        if (readyFrame.type != MsgType.RELAY_TUNNEL_READY) {
            socket.close()
            throw IOException("Respon relay tidak dikenali (${readyFrame.type})")
        }
        return socket
    }

    private fun openAndPumpPty(mux: YamuxSession) {
        val stream = mux.openChannel(ChannelId.PTY)
        ptyStream = stream
        val openReq = JSONObject().apply {
            put("sid", ptySessionId)
            put("term", "xterm-256color")
            put("cols", terminalEmulator.mColumns)
            put("rows", terminalEmulator.mRows)
            put("resume_seq", lastPtySeq.get())
        }
        synchronized(ptyWriteLock) {
            Frame.write(stream.outputStream, Frame.json(ChannelId.PTY, MsgType.PTY_OPEN, openReq))
        }

        val ackFrame = Frame.read(stream.inputStream, 16 * 1024)
        if (ackFrame.type == MsgType.CTRL_ERROR) {
            throw IOException(ackFrame.decodeJson().optString("msg", "PTY open error"))
        }

        while (!userClosed && !mux.isClosed) {
            val f = Frame.read(stream.inputStream, 256 * 1024)
            if (f.type == MsgType.PTY_DATA && f.payload.size >= 8) {
                val seq = ByteBuffer.wrap(f.payload, 0, 8).order(ByteOrder.BIG_ENDIAN).getLong()
                lastPtySeq.set(seq)
                val bytesLen = f.payload.size - 8
                if (bytesLen > 0) {
                    val textBytes = f.payload.copyOfRange(8, f.payload.size)
                    terminalEmulator.append(textBytes, textBytes.size)
                    _terminalInvalidate.value = System.nanoTime()
                }
            }
        }
    }

    fun sendPtyInput(bytes: ByteArray) {
        val stream = ptyStream ?: return
        scope.launch {
            try {
                synchronized(ptyWriteLock) {
                    Frame.write(stream.outputStream, Frame(ChannelId.PTY.id, MsgType.PTY_DATA, 0, bytes))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun resizePty(cols: Int, rows: Int) {
        if (cols < 10 || rows < 4) return
        terminalEmulator.resize(cols, rows)
        val stream = ptyStream ?: return
        scope.launch {
            try {
                val req = JSONObject().apply {
                    put("cols", cols)
                    put("rows", rows)
                }
                synchronized(ptyWriteLock) {
                    Frame.write(stream.outputStream, Frame.json(ChannelId.PTY, MsgType.PTY_RESIZE, req))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun sendPtySignal(sig: String) {
        val stream = ptyStream ?: return
        scope.launch {
            try {
                val req = JSONObject().apply { put("sig", sig) }
                synchronized(ptyWriteLock) {
                    Frame.write(stream.outputStream, Frame.json(ChannelId.PTY, MsgType.PTY_SIGNAL, req))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun sendClipboard(text: String) {
        val st = controlStream ?: return
        scope.launch {
            try {
                val obj = JSONObject().apply { put("text", text) }
                synchronized(ctrlWriteLock) {
                    Frame.write(st.outputStream, Frame.json(ChannelId.CONTROL, MsgType.CTRL_CLIPBOARD, obj))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun cleanupTransport() {
        heartbeatJob?.cancel()
        desktopClient.stop()
        telemetryClient.stop()
        controlStream = null
        try { ptyStream?.close() } catch (_: Exception) {}
        ptyStream = null
        try { muxSession?.close() } catch (_: Exception) {}
        muxSession = null
        try { secureChannel?.close() } catch (_: Exception) {}
        secureChannel = null
    }

    fun disconnect() {
        userClosed = true
        val stream = ptyStream
        if (stream != null) {
            try {
                synchronized(ptyWriteLock) {
                    Frame.write(stream.outputStream, Frame(ChannelId.PTY.id, MsgType.PTY_CLOSE))
                }
            } catch (_: Exception) {
            }
        }
        cleanupTransport()
        _status.value = _status.value.copy(state = SessionState.DISCONNECTED)
        scope.cancel()
    }

    private fun splitHostPort(raw: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = raw.trim()
        val idx = trimmed.lastIndexOf(':')
        return if (idx > 0 && idx < trimmed.lastIndex) {
            val port = trimmed.substring(idx + 1).toIntOrNull() ?: defaultPort
            trimmed.substring(0, idx).removePrefix("[").removeSuffix("]") to port
        } else {
            trimmed to defaultPort
        }
    }
}
