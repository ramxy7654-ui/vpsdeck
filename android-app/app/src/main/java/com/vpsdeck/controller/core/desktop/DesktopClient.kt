package com.vpsdeck.controller.core.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.YamuxSession
import com.vpsdeck.controller.core.proto.YamuxStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class DesktopStatusInfo(
    val available: Boolean = false,
    val headless: Boolean = false,
    val xvfbActive: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val backend: String = "none",
    val message: String = "Menunggu status display Host..."
)

data class DesktopFrameState(
    val bitmap: Bitmap? = null,
    val frameSeq: Long = 0L,
    val screenW: Int = 0,
    val screenH: Int = 0
)

/**
 * On-demand Remote Desktop client (Channel 4).
 * Capture starts strictly when start() is called and shuts down completely on stop() (0% Host CPU).
 */
class DesktopClient(
    private val scope: CoroutineScope,
    private val muxProvider: () -> YamuxSession?
) {
    private val _status = MutableStateFlow(DesktopStatusInfo())
    val status: StateFlow<DesktopStatusInfo> = _status

    private val _frameState = MutableStateFlow(DesktopFrameState())
    val frameState: StateFlow<DesktopFrameState> = _frameState

    @Volatile
    private var stream: YamuxStream? = null
    private var readerJob: Job? = null
    private val writeLock = Any()
    private var framebuffer: Bitmap? = null
    private var fbCanvas: Canvas? = null

    fun start(maxWidth: Int = 1280, maxHeight: Int = 720, fps: Int = 12, quality: Int = 62, enableXvfb: Boolean = false) {
        stop()
        val mux = muxProvider() ?: run {
            _status.value = DesktopStatusInfo(message = "Sesi belum terhubung")
            return
        }
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val st = mux.openChannel(ChannelId.DESKTOP)
                stream = st

                // Initial probe status frame from Host
                val initial = Frame.read(st.inputStream, 32 * 1024)
                if (initial.type == MsgType.DESKTOP_STATUS) {
                    parseStatus(initial.decodeJson())
                }

                // Request adaptive on-demand capture
                val startReq = JSONObject().apply {
                    put("max_width", maxWidth)
                    put("max_height", maxHeight)
                    put("fps", fps)
                    put("quality", quality)
                    put("enable_xvfb", enableXvfb)
                }
                synchronized(writeLock) {
                    Frame.write(st.outputStream, Frame.json(ChannelId.DESKTOP, MsgType.DESKTOP_START, startReq))
                }

                while (isActive && stream === st) {
                    val f = Frame.read(st.inputStream, 4 * 1024 * 1024)
                    when (f.type) {
                        MsgType.DESKTOP_STATUS -> parseStatus(f.decodeJson())
                        MsgType.DESKTOP_FRAME -> applyFramePacket(f.payload)
                    }
                }
            } catch (e: Exception) {
                if (stream != null) {
                    _status.value = _status.value.copy(available = false, message = e.message ?: "Stream desktop terputus")
                }
            }
        }
    }

    fun stop() {
        readerJob?.cancel()
        readerJob = null
        val st = stream
        stream = null
        if (st != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    synchronized(writeLock) {
                        Frame.write(st.outputStream, Frame(ChannelId.DESKTOP.id, MsgType.DESKTOP_STOP))
                    }
                } catch (_: Exception) {
                }
                try { st.close() } catch (_: Exception) {}
            }
        }
    }

    fun sendMouse(action: String, button: Int, x: Int, y: Int, deltaY: Int = 0) {
        val st = stream ?: return
        scope.launch(Dispatchers.IO) {
            try {
                val ev = JSONObject().apply {
                    put("action", action)
                    put("button", button)
                    put("x", x)
                    put("y", y)
                    if (deltaY != 0) put("dy", deltaY)
                }
                synchronized(writeLock) {
                    Frame.write(st.outputStream, Frame.json(ChannelId.DESKTOP, MsgType.DESKTOP_MOUSE, ev))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun sendKey(action: String, key: String, code: Int = 0, ctrl: Boolean = false) {
        val st = stream ?: return
        scope.launch(Dispatchers.IO) {
            try {
                val ev = JSONObject().apply {
                    put("action", action)
                    put("key", key)
                    if (code != 0) put("code", code)
                    if (ctrl) put("ctrl", true)
                }
                synchronized(writeLock) {
                    Frame.write(st.outputStream, Frame.json(ChannelId.DESKTOP, MsgType.DESKTOP_KEY, ev))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun parseStatus(obj: JSONObject) {
        _status.value = DesktopStatusInfo(
            available = obj.optBoolean("available", false),
            headless = obj.optBoolean("headless", false),
            xvfbActive = obj.optBoolean("xvfb_active", false),
            width = obj.optInt("width", 0),
            height = obj.optInt("height", 0),
            backend = obj.optString("backend", "none"),
            message = obj.optString("msg", "")
        )
    }

    private fun applyFramePacket(payload: ByteArray) {
        if (payload.size < 4) return
        val hdrLen = ByteBuffer.wrap(payload, 0, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
        if (2 + hdrLen > payload.size) return
        val hdrJson = String(payload, 2, hdrLen, Charsets.UTF_8)
        val hdr = JSONObject(hdrJson)
        val imgOff = 2 + hdrLen
        val imgLen = payload.size - imgOff
        if (imgLen <= 0) return

        val sw = hdr.optInt("sw", 0)
        val sh = hdr.optInt("sh", 0)
        if (sw <= 0 || sh <= 0) return
        val x = hdr.optInt("x", 0)
        val y = hdr.optInt("y", 0)
        val seq = hdr.optLong("seq", 0L)

        val patch = BitmapFactory.decodeByteArray(payload, imgOff, imgLen) ?: return
        var fb = framebuffer
        if (fb == null || fb.width != sw || fb.height != sh || fb.isRecycled) {
            fb?.recycle()
            fb = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            framebuffer = fb
            fbCanvas = Canvas(fb)
        }
        fbCanvas?.drawBitmap(patch, x.toFloat(), y.toFloat(), null)
        patch.recycle()

        _frameState.value = DesktopFrameState(
            bitmap = fb,
            frameSeq = seq,
            screenW = sw,
            screenH = sh
        )
    }
}
