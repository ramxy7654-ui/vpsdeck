package com.vpsdeck.controller.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vpsdeck.controller.core.files.RemoteFileEntry
import com.vpsdeck.controller.core.files.formatByteSize
import com.vpsdeck.controller.core.files.joinRemotePath
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors
import kotlinx.coroutines.launch

@Composable
fun FilesTab(
    session: HostSession,
    onOpenInEditor: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentPath by remember { mutableStateOf(session.currentRemoteDir.value) }
    var parentPath by remember { mutableStateOf("") }
    var roots by remember { mutableStateOf(listOf("/")) }
    var entries by remember { mutableStateOf<List<RemoteFileEntry>>(emptyList()) }
    var showHidden by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    // Multi-select batch state
    var selectMode by remember { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Dialog states
    var showMkdirDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var chmodTarget by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var copyMovePaths by remember { mutableStateOf<List<String>?>(null) }
    var copyMoveIsMove by remember { mutableStateOf(false) }
    var confirmDeletePaths by remember { mutableStateOf<List<String>?>(null) }
    var pendingDownloadEntry by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var inputText by remember { mutableStateOf("") }
    var recursiveFlag by remember { mutableStateOf(false) }

    val downloadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val entry = pendingDownloadEntry ?: return@rememberLauncherForActivityResult
        pendingDownloadEntry = null
        if (uri != null) {
            session.transferManager.enqueueDownload(
                resolver = context.contentResolver,
                localUri = uri,
                displayName = entry.name,
                remotePath = entry.path,
                sizeBytes = entry.size
            )
            statusMsg = "Download ditambahkan ke antrean Import: ${entry.name}"
        }
    }

    fun refresh(target: String = currentPath) {
        scope.launch {
            loading = true
            statusMsg = null
            try {
                val res = session.fileOps.list(target, showHidden, searchQuery)
                currentPath = res.path
                session.currentRemoteDir.value = res.path
                parentPath = res.parent
                roots = res.roots
                entries = res.entries
            } catch (e: Exception) {
                statusMsg = e.message ?: "Gagal membaca direktori"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(session.sessionKey) {
        refresh(currentPath)
    }

    Column(modifier = Modifier.fillMaxSize().background(VpsColors.Background)) {
        // Root pills & action toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { if (parentPath.isNotEmpty()) refresh(parentPath) },
                enabled = parentPath.isNotEmpty(),
                modifier = Modifier.size(32.dp)
            ) {
                Icon(Icons.Outlined.ArrowUpward, contentDescription = "Up", tint = if (parentPath.isNotEmpty()) VpsColors.TextPrimary else VpsColors.TextMuted, modifier = Modifier.size(18.dp))
            }
            Text(
                text = currentPath.ifBlank { "/" },
                fontFamily = JetBrainsMonoFamily,
                fontSize = 11.sp,
                color = VpsColors.Emerald,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
            )
            IconButton(onClick = { showSearchBar = !showSearchBar }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Search, contentDescription = "Search", tint = if (showSearchBar) VpsColors.Emerald else VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = { showHidden = !showHidden; refresh() }, modifier = Modifier.size(30.dp)) {
                Icon(if (showHidden) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff, contentDescription = "Hidden", tint = if (showHidden) VpsColors.Cyan else VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = { inputText = ""; showNewFileDialog = true }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.AutoMirrored.Outlined.NoteAdd, contentDescription = "New File", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = { inputText = ""; showMkdirDialog = true }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.CreateNewFolder, contentDescription = "New Folder", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(
                onClick = {
                    selectMode = !selectMode
                    if (!selectMode) selectedPaths = emptySet()
                },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(if (selectMode) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank, contentDescription = "Multi-select", tint = if (selectMode) VpsColors.Emerald else VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = { refresh() }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Refresh", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
        }

        // Drive roots bar (e.g. C:\, D:\ on Windows)
        if (roots.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                roots.forEach { r ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(VpsColors.Surface)
                            .border(1.dp, if (currentPath.startsWith(r)) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
                            .clickable { refresh(r) }
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(r, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.TextPrimary)
                    }
                }
            }
        }

        // Search input
        if (showSearchBar) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Surface)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Cari nama file/folder...", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = fileFieldColors()
                )
                Spacer(Modifier.width(6.dp))
                Button(
                    onClick = { refresh() },
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    shape = RoundedCornerShape(5.dp)
                ) { Text("Cari", fontSize = 11.sp) }
            }
        }

        // Batch action bar
        if (selectMode && selectedPaths.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${selectedPaths.size} dipilih", color = VpsColors.Emerald, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    copyMovePaths = selectedPaths.toList()
                    copyMoveIsMove = false
                    inputText = currentPath
                }) { Text("Copy", color = VpsColors.Cyan, fontSize = 11.sp) }
                TextButton(onClick = {
                    copyMovePaths = selectedPaths.toList()
                    copyMoveIsMove = true
                    inputText = currentPath
                }) { Text("Move", color = VpsColors.Amber, fontSize = 11.sp) }
                TextButton(onClick = {
                    confirmDeletePaths = selectedPaths.toList()
                }) { Text("Hapus", color = VpsColors.Rose, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
            }
        }

        statusMsg?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .clickable { statusMsg = null }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(msg, color = VpsColors.Amber, fontSize = 11.sp, fontFamily = JetBrainsMonoFamily)
            }
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        if (loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = VpsColors.Emerald, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(entries, key = { it.path }) { entry ->
                    var menuOpen by remember { mutableStateOf(false) }
                    val isSelected = selectedPaths.contains(entry.path)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isSelected) VpsColors.SurfaceElevated else VpsColors.Background)
                            .clickable {
                                if (selectMode) {
                                    selectedPaths = if (isSelected) selectedPaths - entry.path else selectedPaths + entry.path
                                } else if (entry.isDir) {
                                    refresh(entry.path)
                                } else {
                                    onOpenInEditor(entry.path)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (selectMode) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = {
                                    selectedPaths = if (it) selectedPaths + entry.path else selectedPaths - entry.path
                                },
                                colors = CheckboxDefaults.colors(checkedColor = VpsColors.Emerald),
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Icon(
                            imageVector = if (entry.isDir) Icons.Outlined.Folder else Icons.Outlined.Description,
                            contentDescription = null,
                            tint = if (entry.isDir) VpsColors.Cyan else VpsColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.name + if (entry.isSymlink && entry.linkTarget.isNotEmpty()) " -> ${entry.linkTarget}" else "",
                                color = VpsColors.TextPrimary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = buildString {
                                    append(if (entry.isDir) "DIR" else formatByteSize(entry.size))
                                    append("  •  ")
                                    append(String.format("%04o", entry.modeOctal))
                                    if (entry.owner.isNotEmpty()) append("  •  ${entry.owner}")
                                },
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 10.sp,
                                color = VpsColors.TextMuted
                            )
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(30.dp)) {
                                Icon(Icons.Outlined.MoreVert, contentDescription = "Menu", tint = VpsColors.TextMuted, modifier = Modifier.size(16.dp))
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, modifier = Modifier.background(VpsColors.SurfaceElevated)) {
                                if (!entry.isDir) {
                                    DropdownMenuItem(
                                        text = { Text("Edit", color = VpsColors.TextPrimary, fontSize = 12.sp) },
                                        leadingIcon = { Icon(Icons.Outlined.Edit, null, tint = VpsColors.Emerald, modifier = Modifier.size(16.dp)) },
                                        onClick = { menuOpen = false; onOpenInEditor(entry.path) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Download ke HP", color = VpsColors.TextPrimary, fontSize = 12.sp) },
                                        leadingIcon = { Icon(Icons.Outlined.Download, null, tint = VpsColors.Cyan, modifier = Modifier.size(16.dp)) },
                                        onClick = {
                                            menuOpen = false
                                            pendingDownloadEntry = entry
                                            downloadLauncher.launch(entry.name)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Rename", color = VpsColors.TextPrimary, fontSize = 12.sp) },
                                    onClick = { menuOpen = false; inputText = entry.name; renameTarget = entry }
                                )
                                DropdownMenuItem(
                                    text = { Text("Copy / Move", color = VpsColors.TextPrimary, fontSize = 12.sp) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null, tint = VpsColors.Amber, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        copyMovePaths = listOf(entry.path)
                                        copyMoveIsMove = true
                                        inputText = currentPath
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Chmod", color = VpsColors.TextPrimary, fontSize = 12.sp) },
                                    onClick = {
                                        menuOpen = false
                                        inputText = String.format("%03o", entry.modeOctal)
                                        recursiveFlag = false
                                        chmodTarget = entry
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Hapus", color = VpsColors.Rose, fontSize = 12.sp) },
                                    leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = VpsColors.Rose, modifier = Modifier.size(16.dp)) },
                                    onClick = { menuOpen = false; confirmDeletePaths = listOf(entry.path) }
                                )
                            }
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)
                }
            }
        }
    }

    // Create Folder dialog
    if (showMkdirDialog) {
        SimpleInputDialog(
            title = "Buat Folder Baru",
            label = "Nama folder",
            value = inputText,
            onValueChange = { inputText = it },
            onDismiss = { showMkdirDialog = false },
            onConfirm = {
                val name = inputText.trim()
                showMkdirDialog = false
                if (name.isNotEmpty()) {
                    scope.launch {
                        try {
                            session.fileOps.mkdir(joinRemotePath(currentPath, name))
                            refresh()
                        } catch (e: Exception) {
                            statusMsg = e.message
                        }
                    }
                }
            }
        )
    }

    // Create File dialog
    if (showNewFileDialog) {
        SimpleInputDialog(
            title = "Buat File Baru",
            label = "Nama file",
            value = inputText,
            onValueChange = { inputText = it },
            onDismiss = { showNewFileDialog = false },
            onConfirm = {
                val name = inputText.trim()
                showNewFileDialog = false
                if (name.isNotEmpty()) {
                    val p = joinRemotePath(currentPath, name)
                    scope.launch {
                        try {
                            session.fileOps.writeFileAtomic(p, ByteArray(0))
                            refresh()
                            onOpenInEditor(p)
                        } catch (e: Exception) {
                            statusMsg = e.message
                        }
                    }
                }
            }
        )
    }

    // Rename dialog
    renameTarget?.let { target ->
        SimpleInputDialog(
            title = "Rename",
            label = "Nama baru",
            value = inputText,
            onValueChange = { inputText = it },
            onDismiss = { renameTarget = null },
            onConfirm = {
                val newName = inputText.trim()
                renameTarget = null
                if (newName.isNotEmpty() && newName != target.name) {
                    scope.launch {
                        try {
                            val dir = if (parentPath.isEmpty() && target.path.startsWith("/")) "/" else target.path.substringBeforeLast('/', currentPath)
                            session.fileOps.rename(target.path, joinRemotePath(dir, newName))
                            refresh()
                        } catch (e: Exception) {
                            statusMsg = e.message
                        }
                    }
                }
            }
        )
    }

    // Copy/Move dialog
    copyMovePaths?.let { paths ->
        AlertDialog(
            onDismissRequest = { copyMovePaths = null },
            containerColor = VpsColors.Surface,
            title = { Text(if (copyMoveIsMove) "Pindahkan (${paths.size})" else "Salin (${paths.size})", color = VpsColors.TextPrimary, fontSize = 15.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(inputText, { inputText = it }, label = { Text("Direktori tujuan") }, singleLine = true, colors = fileFieldColors())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(copyMoveIsMove, { copyMoveIsMove = it }, colors = CheckboxDefaults.colors(checkedColor = VpsColors.Emerald))
                        Text("Move (hapus sumber setelah pindah)", color = VpsColors.TextSecondary, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        val dest = inputText.trim()
                        val move = copyMoveIsMove
                        copyMovePaths = null
                        scope.launch {
                            try {
                                session.fileOps.copyMove(paths, dest, move, true)
                                selectedPaths = emptySet()
                                selectMode = false
                                refresh()
                            } catch (e: Exception) {
                                statusMsg = e.message
                            }
                        }
                    }
                ) { Text("Proses") }
            },
            dismissButton = { OutlinedButton(onClick = { copyMovePaths = null }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }

    // Chmod dialog
    chmodTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { chmodTarget = null },
            containerColor = VpsColors.Surface,
            title = { Text("Chmod: ${target.name}", color = VpsColors.TextPrimary, fontSize = 15.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(inputText, { inputText = it }, label = { Text("Mode oktal (mis. 755 atau 644)") }, singleLine = true, colors = fileFieldColors())
                    if (target.isDir) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(recursiveFlag, { recursiveFlag = it }, colors = CheckboxDefaults.colors(checkedColor = VpsColors.Emerald))
                            Text("Rekursif ke semua isi folder", color = VpsColors.TextSecondary, fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        val octal = inputText.trim().toIntOrNull(8)
                        val rec = recursiveFlag
                        chmodTarget = null
                        if (octal != null) {
                            scope.launch {
                                try {
                                    session.fileOps.chmod(target.path, octal, rec)
                                    refresh()
                                } catch (e: Exception) {
                                    statusMsg = e.message
                                }
                            }
                        } else {
                            statusMsg = "Mode oktal tidak valid"
                        }
                    }
                ) { Text("Terapkan") }
            },
            dismissButton = { OutlinedButton(onClick = { chmodTarget = null }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }

    // Security confirmation dialog for single & batch recursive delete
    confirmDeletePaths?.let { paths ->
        AlertDialog(
            onDismissRequest = { confirmDeletePaths = null },
            containerColor = VpsColors.Surface,
            title = { Text("Konfirmasi Hapus (${paths.size} item)", color = VpsColors.Rose, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "Item berikut akan dihapus permanen (termasuk isi folder secara rekursif):\n\n" +
                        paths.take(6).joinToString("\n") +
                        if (paths.size > 6) "\n...dan ${paths.size - 6} lainnya" else "",
                    color = VpsColors.TextSecondary,
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 11.sp
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Rose, contentColor = VpsColors.TextPrimary),
                    onClick = {
                        confirmDeletePaths = null
                        scope.launch {
                            try {
                                val res = session.fileOps.deleteBatch(paths, true)
                                selectedPaths = emptySet()
                                selectMode = false
                                statusMsg = if (res.failed.isEmpty()) {
                                    "Berhasil menghapus ${res.deleted.size} item"
                                } else {
                                    "Terhapus: ${res.deleted.size}, gagal: ${res.failed.size}"
                                }
                                refresh()
                            } catch (e: Exception) {
                                statusMsg = e.message
                            }
                        }
                    }
                ) { Text("Hapus Permanen") }
            },
            dismissButton = { OutlinedButton(onClick = { confirmDeletePaths = null }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }
}

@Composable
private fun SimpleInputDialog(
    title: String,
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VpsColors.Surface,
        title = { Text(title, color = VpsColors.TextPrimary, fontSize = 15.sp) },
        text = {
            OutlinedTextField(value, onValueChange, label = { Text(label) }, singleLine = true, colors = fileFieldColors())
        },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                onClick = onConfirm
            ) { Text("OK") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Batal", color = VpsColors.TextSecondary) }
        }
    )
}

@Composable
private fun fileFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = VpsColors.Emerald,
    unfocusedBorderColor = VpsColors.Border,
    focusedTextColor = VpsColors.TextPrimary,
    unfocusedTextColor = VpsColors.TextPrimary,
    focusedLabelColor = VpsColors.Emerald,
    unfocusedLabelColor = VpsColors.TextSecondary,
    cursorColor = VpsColors.Emerald
)
