package com.vpsdeck.controller.ui

import android.graphics.Color
import android.graphics.Typeface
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import kotlinx.coroutines.launch

data class EditorDoc(
    val path: String,
    val name: String,
    var content: String,
    var modeOctal: Int,
    var modTimeSec: Long,
    var dirty: Boolean = false
)

@Composable
fun EditorTab(session: HostSession) {
    val scope = rememberCoroutineScope()
    val docs = remember { mutableStateListOf<EditorDoc>() }
    var activeIndex by remember { mutableStateOf(-1) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var replaceQuery by remember { mutableStateOf("") }
    var showOpenDialog by remember { mutableStateOf(false) }
    var openPathInput by remember { mutableStateOf("/etc/hosts") }
    var closeConfirmIndex by remember { mutableStateOf<Int?>(null) }

    var editorRef by remember { mutableStateOf<CodeEditor?>(null) }
    var suppressChange by remember { mutableStateOf(false) }

    fun loadFileIntoEditor(doc: EditorDoc) {
        val ed = editorRef ?: return
        suppressChange = true
        ed.setText(doc.content)
        suppressChange = false
    }

    fun openRemoteFile(path: String) {
        val existingIdx = docs.indexOfFirst { it.path == path }
        if (existingIdx >= 0) {
            activeIndex = existingIdx
            loadFileIntoEditor(docs[existingIdx])
            return
        }
        scope.launch {
            try {
                statusMsg = "Membuka $path..."
                val fc = session.fileOps.readFile(path)
                if (fc.isBinary) {
                    statusMsg = "File biner tidak didukung di editor teks"
                    return@launch
                }
                val doc = EditorDoc(
                    path = fc.path,
                    name = fc.path.substringAfterLast('/').substringAfterLast('\\'),
                    content = String(fc.content, Charsets.UTF_8),
                    modeOctal = fc.modeOctal,
                    modTimeSec = fc.modTimeSec
                )
                docs.add(doc)
                activeIndex = docs.lastIndex
                loadFileIntoEditor(doc)
                statusMsg = null
            } catch (e: Exception) {
                statusMsg = e.message ?: "Gagal membuka file"
            }
        }
    }

    val pendingPath by session.pendingOpenEditorPath.collectAsState()
    LaunchedEffect(pendingPath) {
        val p = pendingPath ?: return@LaunchedEffect
        session.pendingOpenEditorPath.value = null
        openRemoteFile(p)
    }

    fun saveActiveFile() {
        val idx = activeIndex
        if (idx !in docs.indices) return
        val doc = docs[idx]
        val latestText = editorRef?.text?.toString() ?: doc.content
        scope.launch {
            try {
                val res = session.fileOps.writeFileAtomic(
                    path = doc.path,
                    content = latestText.toByteArray(Charsets.UTF_8),
                    modeOctal = doc.modeOctal,
                    expectedMtimeSec = doc.modTimeSec
                )
                docs[idx] = doc.copy(content = latestText, modTimeSec = res.modTimeSec, dirty = false)
                statusMsg = "Tersimpan (atomic): ${doc.name}"
            } catch (e: Exception) {
                statusMsg = "Gagal simpan: ${e.message}"
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            editorRef?.release()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(VpsColors.Background)) {
        // Editor toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { showOpenDialog = true }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = "Open", tint = VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { saveActiveFile() }, enabled = activeIndex in docs.indices, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Outlined.Save, contentDescription = "Save", tint = if (activeIndex in docs.indices) VpsColors.Emerald else VpsColors.TextMuted, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { editorRef?.undo() }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = "Undo", tint = VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { editorRef?.redo() }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.AutoMirrored.Outlined.Redo, contentDescription = "Redo", tint = VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { showFindBar = !showFindBar }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Outlined.Search, contentDescription = "Find/Replace", tint = if (showFindBar) VpsColors.Cyan else VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.weight(1f))
            if (activeIndex in docs.indices) {
                Text(
                    text = if (docs[activeIndex].dirty) "UNSAVED" else "SAVED",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = if (docs[activeIndex].dirty) VpsColors.Amber else VpsColors.Emerald,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
        }

        // Multi-file sub-tabs
        if (docs.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                docs.forEachIndexed { idx, doc ->
                    val selected = idx == activeIndex
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (selected) VpsColors.SurfaceElevated else VpsColors.Surface)
                            .border(1.dp, if (selected) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
                            .clickable {
                                if (activeIndex in docs.indices) {
                                    docs[activeIndex].content = editorRef?.text?.toString() ?: docs[activeIndex].content
                                }
                                activeIndex = idx
                                loadFileIntoEditor(doc)
                            }
                            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (doc.dirty) {
                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(VpsColors.Amber))
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(doc.name, fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = if (selected) VpsColors.TextPrimary else VpsColors.TextSecondary)
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "Close tab",
                            tint = VpsColors.TextMuted,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable {
                                    if (doc.dirty) closeConfirmIndex = idx
                                    else {
                                        docs.removeAt(idx)
                                        activeIndex = if (docs.isEmpty()) -1 else minOf(idx, docs.lastIndex)
                                        if (activeIndex in docs.indices) loadFileIntoEditor(docs[activeIndex])
                                    }
                                }
                        )
                    }
                }
            }
        }

        // Find & Replace bar
        if (showFindBar) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Surface)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    findQuery, {
                        findQuery = it
                        if (it.isNotEmpty()) {
                            editorRef?.searcher?.search(it, EditorSearcher.SearchOptions(true, false))
                        } else {
                            editorRef?.searcher?.stopSearch()
                        }
                    },
                    placeholder = { Text("Find", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = editorFieldColors()
                )
                OutlinedTextField(
                    replaceQuery, { replaceQuery = it },
                    placeholder = { Text("Replace", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = editorFieldColors()
                )
                Button(
                    onClick = { editorRef?.searcher?.gotoNext() },
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.SurfaceElevated, contentColor = VpsColors.TextPrimary),
                    shape = RoundedCornerShape(4.dp)
                ) { Text("Next", fontSize = 10.sp) }
                Button(
                    onClick = { if (findQuery.isNotEmpty()) editorRef?.searcher?.replaceAll(replaceQuery) },
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    shape = RoundedCornerShape(4.dp)
                ) { Text("All", fontSize = 10.sp) }
            }
        }

        statusMsg?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .clickable { statusMsg = null }
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text(msg, fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = VpsColors.Emerald)
            }
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        if (docs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Belum ada file terbuka", color = VpsColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text("Pilih file di tab Files atau tekan ikon folder di atas", color = VpsColors.TextSecondary, fontSize = 12.sp)
                }
            }
        } else {
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                factory = { ctx ->
                    CodeEditor(ctx).apply {
                        typefaceText = Typeface.MONOSPACE
                        typefaceLineNumber = Typeface.MONOSPACE
                        setTextSize(13f)
                        isLineNumberEnabled = true
                        isWordwrap = false
                        setEditorLanguage(EmptyLanguage())
                        colorScheme = oledSoraColorScheme()
                        subscribeEvent(ContentChangeEvent::class.java) { _, _ ->
                            if (!suppressChange && activeIndex in docs.indices) {
                                val d = docs[activeIndex]
                                if (!d.dirty) docs[activeIndex] = d.copy(dirty = true)
                            }
                        }
                        editorRef = this
                        if (activeIndex in docs.indices) {
                            suppressChange = true
                            setText(docs[activeIndex].content)
                            suppressChange = false
                        }
                    }
                }
            )
        }
    }

    if (showOpenDialog) {
        AlertDialog(
            onDismissRequest = { showOpenDialog = false },
            containerColor = VpsColors.Surface,
            title = { Text("Buka Path File", color = VpsColors.TextPrimary, fontSize = 15.sp) },
            text = { OutlinedTextField(openPathInput, { openPathInput = it }, label = { Text("Path absolut di Host") }, singleLine = true, colors = editorFieldColors()) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = { showOpenDialog = false; openRemoteFile(openPathInput.trim()) }
                ) { Text("Buka") }
            },
            dismissButton = { OutlinedButton(onClick = { showOpenDialog = false }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }

    closeConfirmIndex?.let { idx ->
        AlertDialog(
            onDismissRequest = { closeConfirmIndex = null },
            containerColor = VpsColors.Surface,
            title = { Text("Perubahan belum disimpan", color = VpsColors.Amber, fontSize = 15.sp) },
            text = { Text("Tutup tab ${docs.getOrNull(idx)?.name} tanpa menyimpan?", color = VpsColors.TextSecondary, fontSize = 12.sp) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Rose, contentColor = VpsColors.TextPrimary),
                    onClick = {
                        closeConfirmIndex = null
                        if (idx in docs.indices) {
                            docs.removeAt(idx)
                            activeIndex = if (docs.isEmpty()) -1 else minOf(idx, docs.lastIndex)
                            if (activeIndex in docs.indices) loadFileIntoEditor(docs[activeIndex])
                        }
                    }
                ) { Text("Tutup") }
            },
            dismissButton = { OutlinedButton(onClick = { closeConfirmIndex = null }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }
}

private fun oledSoraColorScheme(): EditorColorScheme = EditorColorScheme().apply {
    setColor(EditorColorScheme.WHOLE_BACKGROUND, Color.parseColor("#0B0E14"))
    setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, Color.parseColor("#0B0E14"))
    setColor(EditorColorScheme.LINE_NUMBER_PANEL, Color.parseColor("#131820"))
    setColor(EditorColorScheme.LINE_NUMBER, Color.parseColor("#5A6575"))
    setColor(EditorColorScheme.LINE_NUMBER_CURRENT, Color.parseColor("#10B981"))
    setColor(EditorColorScheme.LINE_DIVIDER, Color.parseColor("#232A35"))
    setColor(EditorColorScheme.CURRENT_LINE, Color.parseColor("#131820"))
    setColor(EditorColorScheme.TEXT_NORMAL, Color.parseColor("#E6EDF3"))
    setColor(EditorColorScheme.SELECTION_INSERT, Color.parseColor("#10B981"))
    setColor(EditorColorScheme.SELECTION_HANDLE, Color.parseColor("#10B981"))
    setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, Color.parseColor("#064E3B"))
}

@Composable
private fun editorFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = VpsColors.Emerald,
    unfocusedBorderColor = VpsColors.Border,
    focusedTextColor = VpsColors.TextPrimary,
    unfocusedTextColor = VpsColors.TextPrimary,
    focusedLabelColor = VpsColors.Emerald,
    unfocusedLabelColor = VpsColors.TextSecondary,
    cursorColor = VpsColors.Emerald
)
