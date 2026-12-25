package com.vpsdeck.controller.core.files

import android.content.ContentResolver
import android.net.Uri
import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.ProtocolConstants
import com.vpsdeck.controller.core.proto.YamuxSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TransferDirection { UPLOAD, DOWNLOAD }
enum class TransferState { QUEUED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELED }

data class TransferItem(
    val id: String,
    val direction: TransferDirection,
    val displayName: String,
    val remotePath: String,
    val localUri: Uri,
    val totalBytes: Long,
    val bytesTransferred: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val conflict: String = "overwrite",
    val state: TransferState = TransferState.QUEUED,
    val errorMessage: String? = null,
    val finishedAtMs: Long = 0L
)

/**
 * Chunked 32 KiB streaming transfer queue supporting batch SAF uploads/downloads,
 * conflict handling (overwrite/rename/skip), real-time MB/s speed, pause/resume (via offset), and cancel.
 */
class TransferManager(
    private val scope: CoroutineScope,
    private val muxProvider: () -> YamuxSession?
) {
    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items

    private val jobs = ConcurrentHashMap<String, Job>()

    fun enqueueUpload(
        resolver: ContentResolver,
        localUri: Uri,
        displayName: String,
        remotePath: String,
        sizeBytes: Long,
        conflict: String = "overwrite"
    ) {
        val item = TransferItem(
            id = "up-" + UUID.randomUUID().toString().take(8),
            direction = TransferDirection.UPLOAD,
            displayName = displayName,
            remotePath = remotePath,
            localUri = localUri,
            totalBytes = sizeBytes,
            conflict = conflict,
            state = TransferState.QUEUED
        )
        addItem(item)
        startItem(resolver, item.id)
    }

    fun enqueueDownload(
        resolver: ContentResolver,
        localUri: Uri,
        displayName: String,
        remotePath: String,
        sizeBytes: Long
    ) {
        val item = TransferItem(
            id = "dl-" + UUID.randomUUID().toString().take(8),
            direction = TransferDirection.DOWNLOAD,
            displayName = displayName,
            remotePath = remotePath,
            localUri = localUri,
            totalBytes = sizeBytes,
            state = TransferState.QUEUED
        )
        addItem(item)
        startItem(resolver, item.id)
    }

    fun pause(id: String) {
        jobs.remove(id)?.cancel()
        updateItem(id) { it.copy(state = TransferState.PAUSED, speedBytesPerSec = 0L) }
    }

    fun resume(resolver: ContentResolver, id: String) {
        val cur = _items.value.firstOrNull { it.id == id } ?: return
        if (cur.state == TransferState.PAUSED || cur.state == TransferState.FAILED) {
            startItem(resolver, id)
        }
    }

    fun cancel(id: String) {
        jobs.remove(id)?.cancel()
        updateItem(id) {
            it.copy(
                state = TransferState.CANCELED,
                speedBytesPerSec = 0L,
                finishedAtMs = System.currentTimeMillis()
            )
        }
    }

    fun clearHistory() {
        _items.value = _items.value.filter {
            it.state == TransferState.QUEUED || it.state == TransferState.RUNNING || it.state == TransferState.PAUSED
        }
    }

    private fun startItem(resolver: ContentResolver, id: String) {
        val job = scope.launch(Dispatchers.IO) {
            val item = _items.value.firstOrNull { it.id == id } ?: return@launch
            updateItem(id) { it.copy(state = TransferState.RUNNING, errorMessage = null) }
            try {
                if (item.direction == TransferDirection.UPLOAD) {
                    runUpload(resolver, item)
                } else {
                    runDownload(resolver, item)
                }
            } catch (_: CancellationException) {
                // Pause/cancel updates state explicitly
            } catch (e: Exception) {
                updateItem(id) {
                    it.copy(
                        state = TransferState.FAILED,
                        speedBytesPerSec = 0L,
                        errorMessage = e.message ?: "Transfer gagal",
                        finishedAtMs = System.currentTimeMillis()
                    )
                }
            } finally {
                jobs.remove(id)
            }
        }
        jobs[id] = job
    }

    private fun runUpload(resolver: ContentResolver, item: TransferItem) {
        val mux = muxProvider() ?: throw IOException("Sesi belum terhubung")
        mux.openChannel(ChannelId.FILE_OPS).use { st ->
            val startReq = JSONObject().apply {
                put("tid", item.id)
                put("dir", "upload")
                put("path", item.remotePath)
                put("size", item.totalBytes)
                put("offset", item.bytesTransferred)
                put("conflict", item.conflict)
            }
            Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_TRANSFER_START, startReq))

            val ackFrame = Frame.read(st.inputStream, 16 * 1024)
            val ack = ackFrame.decodeJson()
            if (!ack.optBoolean("ok", false)) {
                throw IOException(ack.optString("err", "Host menolak upload"))
            }
            val resolvedPath = ack.optString("resolved_path", item.remotePath)
            val serverOffset = ack.optLong("offset", item.bytesTransferred)
            if (item.totalBytes > 0 && serverOffset >= item.totalBytes && item.conflict == "skip") {
                updateItem(item.id) {
                    it.copy(
                        remotePath = resolvedPath,
                        bytesTransferred = item.totalBytes,
                        state = TransferState.COMPLETED,
                        finishedAtMs = System.currentTimeMillis()
                    )
                }
                return
            }

            val input = resolver.openInputStream(item.localUri)
                ?: throw IOException("Tidak dapat membuka file HP")
            input.use { stream ->
                if (serverOffset > 0) {
                    var toSkip = serverOffset
                    while (toSkip > 0) {
                        val skipped = stream.skip(toSkip)
                        if (skipped <= 0) break
                        toSkip -= skipped
                    }
                }
                val buf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE)
                var sent = serverOffset
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L

                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    val chunk = if (n == buf.size) buf else buf.copyOf(n)
                    Frame.write(st.outputStream, Frame(ChannelId.FILE_OPS.id, MsgType.FILE_TRANSFER_CHUNK, 0, chunk))
                    sent += n
                    bytesSinceTick += n

                    val now = System.currentTimeMillis()
                    val dt = now - lastTickMs
                    if (dt >= 250) {
                        val bps = (bytesSinceTick * 1000L) / dt
                        updateItem(item.id) {
                            it.copy(remotePath = resolvedPath, bytesTransferred = sent, speedBytesPerSec = bps)
                        }
                        lastTickMs = now
                        bytesSinceTick = 0L
                    }
                }
                Frame.write(st.outputStream, Frame(ChannelId.FILE_OPS.id, MsgType.FILE_TRANSFER_DONE))
                val doneFrame = Frame.read(st.inputStream, 16 * 1024)
                val doneObj = doneFrame.decodeJson()
                if (!doneObj.optBoolean("ok", false)) {
                    throw IOException(doneObj.optString("err", "Upload tidak selesai"))
                }
                updateItem(item.id) {
                    it.copy(
                        remotePath = resolvedPath,
                        bytesTransferred = sent,
                        totalBytes = maxOf(it.totalBytes, sent),
                        speedBytesPerSec = 0L,
                        state = TransferState.COMPLETED,
                        finishedAtMs = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun runDownload(resolver: ContentResolver, item: TransferItem) {
        val mux = muxProvider() ?: throw IOException("Sesi belum terhubung")
        mux.openChannel(ChannelId.FILE_OPS).use { st ->
            val startReq = JSONObject().apply {
                put("tid", item.id)
                put("dir", "download")
                put("path", item.remotePath)
                put("offset", item.bytesTransferred)
            }
            Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_TRANSFER_START, startReq))

            val ackFrame = Frame.read(st.inputStream, 16 * 1024)
            val ack = ackFrame.decodeJson()
            if (!ack.optBoolean("ok", false)) {
                throw IOException(ack.optString("err", "Host menolak download"))
            }
            val totalSize = ack.optLong("size", item.totalBytes)
            val offset = ack.optLong("offset", item.bytesTransferred)
            val mode = if (offset > 0) "wa" else "wt"

            val output = resolver.openOutputStream(item.localUri, mode)
                ?: throw IOException("Tidak dapat membuat file tujuan di HP")
            output.use { out ->
                var received = offset
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L

                while (true) {
                    val cf = Frame.read(st.inputStream, ProtocolConstants.MAX_CHUNK_SIZE + 256)
                    if (cf.type == MsgType.FILE_TRANSFER_CHUNK && cf.payload.isNotEmpty()) {
                        out.write(cf.payload)
                        received += cf.payload.size
                        bytesSinceTick += cf.payload.size
                        val now = System.currentTimeMillis()
                        val dt = now - lastTickMs
                        if (dt >= 250) {
                            val bps = (bytesSinceTick * 1000L) / dt
                            updateItem(item.id) {
                                it.copy(bytesTransferred = received, totalBytes = totalSize, speedBytesPerSec = bps)
                            }
                            lastTickMs = now
                            bytesSinceTick = 0L
                        }
                    }
                    if (cf.flags and ProtocolConstants.FLAG_LAST_CHUNK != 0) break
                }
                out.flush()
                updateItem(item.id) {
                    it.copy(
                        bytesTransferred = received,
                        totalBytes = maxOf(totalSize, received),
                        speedBytesPerSec = 0L,
                        state = TransferState.COMPLETED,
                        finishedAtMs = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun addItem(item: TransferItem) {
        _items.value = listOf(item) + _items.value
    }

    private fun updateItem(id: String, transform: (TransferItem) -> TransferItem) {
        _items.value = _items.value.map { if (it.id == id) transform(it) else it }
    }
}
