package com.vpsdeck.controller.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import com.vpsdeck.controller.core.files.TransferDirection
import com.vpsdeck.controller.core.files.TransferItem
import com.vpsdeck.controller.core.files.TransferState
import com.vpsdeck.controller.core.files.formatByteSize
import com.vpsdeck.controller.core.files.joinRemotePath
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

@Composable
fun ImportTab(session: HostSession) {
    val context = LocalContext.current
    val items by session.transferManager.items.collectAsState()
    val currentDir by session.currentRemoteDir.collectAsState()
    var destDir by remember(currentDir) { mutableStateOf(currentDir.ifBlank { "/tmp" }) }
    var conflictMode by remember { mutableStateOf("overwrite") }
    var showDownloadDialog by remember { mutableStateOf(false) }
    var downloadRemotePath by remember { mutableStateOf("") }

    val multiFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { uri ->
            val (name, size) = queryDisplayNameAndSize(context, uri)
            session.transferManager.enqueueUpload(
                resolver = context.contentResolver,
                localUri = uri,
                displayName = name,
                remotePath = joinRemotePath(destDir, name),
                sizeBytes = size,
                conflict = conflictMode
            )
        }
    }

    val folderTreeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: return@rememberLauncherForActivityResult
            fun walk(doc: DocumentFile, relPath: String) {
                if (doc.isDirectory) {
                    val dirName = doc.name ?: "folder"
                    val nextRel = if (relPath.isEmpty()) dirName else "$relPath/$dirName"
                    doc.listFiles().forEach { child -> walk(child, nextRel) }
                } else {
                    val fName = doc.name ?: "file"
                    val target = joinRemotePath(joinRemotePath(destDir, relPath), fName)
                    session.transferManager.enqueueUpload(
                        resolver = context.contentResolver,
                        localUri = doc.uri,
                        displayName = if (relPath.isEmpty()) fName else "$relPath/$fName",
                        remotePath = target,
                        sizeBytes = doc.length(),
                        conflict = conflictMode
                    )
                }
            }
            walk(rootDoc, "")
        }
    }

    val downloadSaveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val remote = downloadRemotePath.trim()
        if (uri != null && remote.isNotEmpty()) {
            val name = remote.substringAfterLast('/').substringAfterLast('\\')
            session.transferManager.enqueueDownload(
                resolver = context.contentResolver,
                localUri = uri,
                displayName = name,
                remotePath = remote,
                sizeBytes = 0L
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(VpsColors.Background)) {
        // Upload controls panel
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = destDir,
                onValueChange = { destDir = it },
                label = { Text("Direktori Tujuan di Host") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = VpsColors.Emerald,
                    unfocusedBorderColor = VpsColors.Border,
                    focusedTextColor = VpsColors.TextPrimary,
                    unfocusedTextColor = VpsColors.TextPrimary,
                    focusedLabelColor = VpsColors.Emerald,
                    unfocusedLabelColor = VpsColors.TextSecondary,
                    cursorColor = VpsColors.Emerald
                )
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Konflik:", fontSize = 11.sp, color = VpsColors.TextSecondary)
                listOf("overwrite", "rename", "skip").forEach { mode ->
                    val selected = conflictMode == mode
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (selected) VpsColors.EmeraldDim else VpsColors.SurfaceElevated)
                            .border(1.dp, if (selected) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
                            .clickable { conflictMode = mode }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(mode.uppercase(), fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = if (selected) VpsColors.Emerald else VpsColors.TextSecondary)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { multiFileLauncher.launch(arrayOf("*/*")) },
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.UploadFile, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Upload File", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { folderTreeLauncher.launch(null) },
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.CreateNewFolder, null, tint = VpsColors.Cyan, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Folder", fontSize = 11.sp, color = VpsColors.TextPrimary)
                }
                OutlinedButton(
                    onClick = {
                        downloadRemotePath = destDir
                        showDownloadDialog = true
                    },
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Icon(Icons.Outlined.Download, null, tint = VpsColors.Amber, modifier = Modifier.size(16.dp))
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Queue header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Background)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "ANTREAN & RIWAYAT (${items.size})",
                fontFamily = JetBrainsMonoFamily,
                fontSize = 10.sp,
                color = VpsColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            if (items.any { it.state == TransferState.COMPLETED || it.state == TransferState.CANCELED || it.state == TransferState.FAILED }) {
                Icon(
                    Icons.Outlined.DeleteSweep,
                    contentDescription = "Clear history",
                    tint = VpsColors.TextMuted,
                    modifier = Modifier
                        .size(18.dp)
                        .clickable { session.transferManager.clearHistory() }
                )
            }
        }
        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Belum ada transfer aktif atau riwayat", color = VpsColors.TextMuted, fontSize = 12.sp)
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(items, key = { it.id }) { item ->
                    TransferRow(
                        item = item,
                        onPause = { session.transferManager.pause(item.id) },
                        onResume = { session.transferManager.resume(context.contentResolver, item.id) },
                        onCancel = { session.transferManager.cancel(item.id) }
                    )
                    HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)
                }
            }
        }
    }

    if (showDownloadDialog) {
        AlertDialog(
            onDismissRequest = { showDownloadDialog = false },
            containerColor = VpsColors.Surface,
            title = { Text("Export / Download dari Host", color = VpsColors.TextPrimary, fontSize = 15.sp) },
            text = {
                OutlinedTextField(
                    downloadRemotePath,
                    { downloadRemotePath = it },
                    label = { Text("Path file di Host") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = VpsColors.Emerald,
                        unfocusedBorderColor = VpsColors.Border,
                        focusedTextColor = VpsColors.TextPrimary,
                        unfocusedTextColor = VpsColors.TextPrimary
                    )
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        showDownloadDialog = false
                        val name = downloadRemotePath.substringAfterLast('/').substringAfterLast('\\').ifBlank { "download.bin" }
                        downloadSaveLauncher.launch(name)
                    }
                ) { Text("Simpan ke HP") }
            },
            dismissButton = { OutlinedButton(onClick = { showDownloadDialog = false }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }
}

@Composable
private fun TransferRow(
    item: TransferItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    val progress = if (item.totalBytes > 0L) (item.bytesTransferred.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    val stateColor = when (item.state) {
        TransferState.COMPLETED -> VpsColors.Emerald
        TransferState.RUNNING, TransferState.QUEUED -> VpsColors.Cyan
        TransferState.PAUSED -> VpsColors.Amber
        TransferState.FAILED, TransferState.CANCELED -> VpsColors.Rose
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(VpsColors.Background)
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (item.direction == TransferDirection.UPLOAD) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                contentDescription = null,
                tint = stateColor,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(item.displayName, color = VpsColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${formatByteSize(item.bytesTransferred)} / ${if (item.totalBytes > 0) formatByteSize(item.totalBytes) else "?"}" +
                        if (item.state == TransferState.RUNNING && item.speedBytesPerSec > 0) " • ${formatByteSize(item.speedBytesPerSec)}/s" else " • ${item.state.name}",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = VpsColors.TextSecondary
                )
            }
            if (item.state == TransferState.RUNNING) {
                IconButton(onClick = onPause, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Outlined.Pause, contentDescription = "Pause", tint = VpsColors.Amber, modifier = Modifier.size(16.dp))
                }
            } else if (item.state == TransferState.PAUSED || item.state == TransferState.FAILED) {
                IconButton(onClick = onResume, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = "Resume", tint = VpsColors.Emerald, modifier = Modifier.size(16.dp))
                }
            }
            if (item.state == TransferState.RUNNING || item.state == TransferState.PAUSED || item.state == TransferState.QUEUED) {
                IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Cancel", tint = VpsColors.Rose, modifier = Modifier.size(16.dp))
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        LinearProgressIndicator(
            progress = { if (item.state == TransferState.COMPLETED) 1f else progress },
            color = stateColor,
            trackColor = VpsColors.SurfaceElevated,
            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp))
        )
        item.errorMessage?.let { err ->
            Spacer(Modifier.height(3.dp))
            Text(err, color = VpsColors.Rose, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp)
        }
    }
}

private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
    var name = "upload.bin"
    var size = 0L
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
        if (c.moveToFirst()) {
            if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
            if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
        }
    }
    return name to size
}
