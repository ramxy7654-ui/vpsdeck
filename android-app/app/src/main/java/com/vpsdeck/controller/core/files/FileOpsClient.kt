package com.vpsdeck.controller.core.files

import android.util.Base64
import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.ProtocolConstants
import com.vpsdeck.controller.core.proto.YamuxSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class RemoteFileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val isSymlink: Boolean = false,
    val linkTarget: String = "",
    val size: Long = 0L,
    val mode: String = "",
    val modeOctal: Int = 0,
    val modTimeSec: Long = 0L,
    val owner: String = "",
    val group: String = ""
)

data class RemoteFileList(
    val path: String,
    val parent: String,
    val roots: List<String>,
    val entries: List<RemoteFileEntry>
)

data class RemoteFileContent(
    val path: String,
    val content: ByteArray,
    val size: Long,
    val modeOctal: Int,
    val modTimeSec: Long,
    val isBinary: Boolean,
    val sha256: String
)

data class DeleteBatchResult(
    val deleted: List<String>,
    val failed: Map<String, String>
)

data class FileSaveResult(
    val ok: Boolean,
    val path: String,
    val modTimeSec: Long,
    val size: Long,
    val error: String = ""
)

/**
 * Typed client for Channel 3 (FILE_OPS) matching Go host-agent/files.go wire JSON.
 * Go []byte fields encode/decode as standard Base64.
 */
class FileOpsClient(private val muxProvider: () -> YamuxSession?) {

    private fun openStream() = (muxProvider() ?: throw IOException("Sesi belum terhubung"))
        .openChannel(ChannelId.FILE_OPS)

    suspend fun list(path: String = "", showHidden: Boolean = false, query: String = ""): RemoteFileList =
        withContext(Dispatchers.IO) {
            openStream().use { st ->
                val req = JSONObject().apply {
                    put("path", path)
                    put("show_hidden", showHidden)
                    if (query.isNotBlank()) put("query", query)
                }
                Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_LIST_REQ, req))
                val resp = Frame.read(st.inputStream, ProtocolConstants.MAX_FRAME_PAYLOAD)
                val obj = resp.decodeJson()
                if (resp.type == MsgType.FILE_OP_RESULT && !obj.optBoolean("ok", false)) {
                    throw IOException(obj.optString("err", "Gagal membaca direktori"))
                }
                val roots = mutableListOf<String>()
                obj.optJSONArray("roots")?.let { arr ->
                    for (i in 0 until arr.length()) roots.add(arr.getString(i))
                }
                val entries = mutableListOf<RemoteFileEntry>()
                obj.optJSONArray("entries")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        entries.add(
                            RemoteFileEntry(
                                name = e.optString("name"),
                                path = e.optString("path"),
                                isDir = e.optBoolean("is_dir", false),
                                isSymlink = e.optBoolean("is_symlink", false),
                                linkTarget = e.optString("link_target"),
                                size = e.optLong("size", 0L),
                                mode = e.optString("mode"),
                                modeOctal = e.optInt("mode_octal", 0),
                                modTimeSec = e.optLong("mtime", 0L),
                                owner = e.optString("owner"),
                                group = e.optString("group")
                            )
                        )
                    }
                }
                RemoteFileList(
                    path = obj.optString("path", path.ifBlank { "/" }),
                    parent = obj.optString("parent", ""),
                    roots = if (roots.isEmpty()) listOf("/") else roots,
                    entries = entries
                )
            }
        }

    suspend fun mkdir(path: String, modeOctal: Int = 0b111_101_101) = withContext(Dispatchers.IO) {
        simpleOp(MsgType.FILE_MKDIR_REQ, JSONObject().apply {
            put("path", path)
            put("mode", modeOctal)
        })
    }

    suspend fun rename(oldPath: String, newPath: String) = withContext(Dispatchers.IO) {
        simpleOp(MsgType.FILE_RENAME_REQ, JSONObject().apply {
            put("old_path", oldPath)
            put("new_path", newPath)
        })
    }

    suspend fun copyMove(srcPaths: List<String>, destDir: String, move: Boolean, overwrite: Boolean = true) =
        withContext(Dispatchers.IO) {
            simpleOp(MsgType.FILE_COPY_MOVE_REQ, JSONObject().apply {
                put("src_paths", JSONArray(srcPaths))
                put("dest_dir", destDir)
                put("move", move)
                put("overwrite", overwrite)
            })
        }

    suspend fun chmod(path: String, modeOctal: Int, recursive: Boolean = false) = withContext(Dispatchers.IO) {
        simpleOp(MsgType.FILE_CHMOD_REQ, JSONObject().apply {
            put("path", path)
            put("mode_octal", modeOctal)
            put("recursive", recursive)
        })
    }

    suspend fun deleteBatch(paths: List<String>, recursive: Boolean = true): DeleteBatchResult =
        withContext(Dispatchers.IO) {
            openStream().use { st ->
                val req = JSONObject().apply {
                    put("paths", JSONArray(paths))
                    put("recursive", recursive)
                }
                Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_DELETE_REQ, req))
                val resp = Frame.read(st.inputStream, 1024 * 1024)
                val obj = resp.decodeJson()
                if (resp.type == MsgType.FILE_OP_RESULT && !obj.optBoolean("ok", false)) {
                    throw IOException(obj.optString("err", "Gagal menghapus item"))
                }
                val deleted = mutableListOf<String>()
                obj.optJSONArray("deleted")?.let { arr ->
                    for (i in 0 until arr.length()) deleted.add(arr.getString(i))
                }
                val failed = mutableMapOf<String, String>()
                obj.optJSONObject("failed")?.let { fobj ->
                    val keys = fobj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        failed[k] = fobj.optString(k)
                    }
                }
                DeleteBatchResult(deleted, failed)
            }
        }

    suspend fun readFile(path: String, maxBytes: Long = 10L * 1024L * 1024L): RemoteFileContent =
        withContext(Dispatchers.IO) {
            openStream().use { st ->
                val req = JSONObject().apply {
                    put("path", path)
                    put("max_bytes", maxBytes)
                }
                Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_READ_REQ, req))
                val resp = Frame.read(st.inputStream, ProtocolConstants.MAX_FRAME_PAYLOAD)
                val obj = resp.decodeJson()
                if (resp.type == MsgType.FILE_OP_RESULT && !obj.optBoolean("ok", false)) {
                    throw IOException(obj.optString("err", "Gagal membuka file"))
                }
                val b64 = obj.optString("content", "")
                val bytes = if (b64.isEmpty()) ByteArray(0) else Base64.decode(b64, Base64.DEFAULT)
                RemoteFileContent(
                    path = obj.optString("path", path),
                    content = bytes,
                    size = obj.optLong("size", bytes.size.toLong()),
                    modeOctal = obj.optInt("mode_octal", 420),
                    modTimeSec = obj.optLong("mtime", 0L),
                    isBinary = obj.optBoolean("is_binary", false),
                    sha256 = obj.optString("sha256", "")
                )
            }
        }

    suspend fun writeFileAtomic(
        path: String,
        content: ByteArray,
        modeOctal: Int = 0,
        expectedMtimeSec: Long = 0L
    ): FileSaveResult = withContext(Dispatchers.IO) {
        openStream().use { st ->
            val req = JSONObject().apply {
                put("path", path)
                put("content", Base64.encodeToString(content, Base64.NO_WRAP))
                if (modeOctal != 0) put("mode_octal", modeOctal)
                put("atomic", true)
                if (expectedMtimeSec > 0L) put("expected_mtime", expectedMtimeSec)
            }
            Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, MsgType.FILE_WRITE_REQ, req))
            val resp = Frame.read(st.inputStream, 64 * 1024)
            val obj = resp.decodeJson()
            val ok = obj.optBoolean("ok", false)
            if (!ok) {
                throw IOException(obj.optString("err", "Gagal menyimpan file"))
            }
            FileSaveResult(
                ok = true,
                path = obj.optString("path", path),
                modTimeSec = obj.optLong("mtime", 0L),
                size = obj.optLong("size", content.size.toLong())
            )
        }
    }

    private fun simpleOp(type: Int, req: JSONObject) {
        openStream().use { st ->
            Frame.write(st.outputStream, Frame.json(ChannelId.FILE_OPS, type, req))
            val resp = Frame.read(st.inputStream, 64 * 1024)
            val obj = resp.decodeJson()
            if (!obj.optBoolean("ok", false)) {
                throw IOException(obj.optString("err", "Operasi file gagal"))
            }
        }
    }
}

fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.2f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

fun joinRemotePath(dir: String, name: String): String {
    val sep = if (dir.contains('\\') && !dir.startsWith("/")) "\\" else "/"
    return if (dir.endsWith("/") || dir.endsWith("\\")) dir + name else dir + sep + name
}
