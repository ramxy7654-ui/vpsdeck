package com.vpsdeck.controller.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.vpsdeck.controller.VpsDeckApp
import com.vpsdeck.controller.core.proto.IdentityCodec
import com.vpsdeck.controller.core.security.BackupCrypto
import com.vpsdeck.controller.core.security.KeystoreCrypto
import com.vpsdeck.controller.core.session.HostConnectionParams
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.core.session.SessionState
import com.vpsdeck.controller.data.db.HostEntity
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun HostsScreen(
    activeSessions: List<HostSession>,
    onConnectHost: (HostConnectionParams) -> Unit,
    onOpenSession: (String) -> Unit
) {
    val context = LocalContext.current
    val dao = remember { VpsDeckApp.instance.database.hostDao() }
    val hosts by dao.observeAll().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var showAddDialog by remember { mutableStateOf(false) }
    var editingHost by remember { mutableStateOf<HostEntity?>(null) }
    var prefillQr by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var backupPassword by remember { mutableStateOf("") }

    val pm = remember { context.getSystemService(Context.POWER_SERVICE) as PowerManager }
    val needsBatteryExempt = remember {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        prefillQr = raw
        editingHost = null
        showAddDialog = true
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null || backupPassword.length < 6) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val list = withContext(Dispatchers.IO) { dao.getAll() }
                val arr = JSONArray()
                list.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("label", h.label)
                        put("deviceId", h.deviceId)
                        put("relayAddr", h.relayAddr)
                        put("relayTls", h.relayTls)
                        put("directAddr", h.directAddr)
                        put("preferDirect", h.preferDirect)
                        put("accessCode", KeystoreCrypto.decrypt(h.encryptedAccessCode))
                        put("relaySecret", KeystoreCrypto.decrypt(h.encryptedRelaySecret))
                    })
                }
                val blob = withContext(Dispatchers.Default) {
                    BackupCrypto.encryptBackup(arr.toString(), backupPassword)
                }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(blob) }
                }
                statusBanner = "Backup terenkripsi disimpan (${list.size} host)"
            } catch (e: Exception) {
                statusBanner = "Export gagal: ${e.message}"
            } finally {
                backupPassword = ""
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || backupPassword.length < 6) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val blob = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                }
                val json = withContext(Dispatchers.Default) {
                    BackupCrypto.decryptBackup(blob, backupPassword)
                }
                val arr = JSONArray(json)
                withContext(Dispatchers.IO) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        dao.upsert(
                            HostEntity(
                                label = o.optString("label", "Host"),
                                deviceId = o.optString("deviceId"),
                                relayAddr = o.optString("relayAddr"),
                                relayTls = o.optBoolean("relayTls", false),
                                directAddr = o.optString("directAddr"),
                                preferDirect = o.optBoolean("preferDirect", false),
                                encryptedAccessCode = KeystoreCrypto.encrypt(o.optString("accessCode")),
                                encryptedRelaySecret = KeystoreCrypto.encrypt(o.optString("relaySecret"))
                            )
                        )
                    }
                }
                statusBanner = "Import berhasil: ${arr.length()} host dipulihkan"
            } catch (e: Exception) {
                statusBanner = "Import gagal: password salah atau file rusak"
            } finally {
                backupPassword = ""
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpsColors.Background)
    ) {
        // Dense top utility header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.Terminal, contentDescription = null, tint = VpsColors.Emerald, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("VPSDeck", color = VpsColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("${hosts.size} hosts • ${activeSessions.size} active", fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.TextSecondary)
            }
            IconButton(onClick = { showImportDialog = true }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Upload, contentDescription = "Import Backup", tint = VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { showExportDialog = true }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Download, contentDescription = "Export Backup", tint = VpsColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = {
                    val opts = ScanOptions().apply {
                        setPrompt("Scan QR code dari Host Agent")
                        setBeepEnabled(false)
                        setOrientationLocked(true)
                    }
                    qrLauncher.launch(opts)
                },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = "Scan QR", tint = VpsColors.Cyan, modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = {
                    prefillQr = null
                    editingHost = null
                    showAddDialog = true
                },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.Outlined.Add, contentDescription = "Add Host", tint = VpsColors.Emerald, modifier = Modifier.size(20.dp))
            }
        }
        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Optional status toast bar
        statusBanner?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .clickable { statusBanner = null }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(msg, color = VpsColors.Emerald, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text("TUTUP", color = VpsColors.TextMuted, fontSize = 10.sp)
            }
            HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)
        }

        // Battery Optimization exemption prompt
        if (needsBatteryExempt) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Surface)
                    .clickable {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.BatteryAlert, contentDescription = null, tint = VpsColors.Amber, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    "Izinkan tanpa optimasi baterai agar sesi tetap menempel di background",
                    color = VpsColors.Amber,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
            }
            HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)
        }

        if (hosts.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Icon(Icons.Outlined.Dns, contentDescription = null, tint = VpsColors.TextMuted, modifier = Modifier.size(36.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("Belum ada perangkat", color = VpsColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text("Tambahkan Device ID + PIN atau scan QR code Host Agent", color = VpsColors.TextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = { showAddDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text("Tambah Host", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(hosts, key = { it.id }) { host ->
                    val active = activeSessions.firstOrNull { it.params.hostDbId == host.id }
                    val st = active?.status?.collectAsState()?.value
                    val dotColor = when (st?.state) {
                        SessionState.CONNECTED -> VpsColors.Emerald
                        SessionState.CONNECTING, SessionState.RECONNECTING -> VpsColors.Amber
                        SessionState.ERROR -> VpsColors.Rose
                        else -> VpsColors.TextMuted
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (active != null) {
                                    onOpenSession(active.sessionKey)
                                } else {
                                    onConnectHost(
                                        HostConnectionParams(
                                            hostDbId = host.id,
                                            label = host.label,
                                            deviceId = host.deviceId,
                                            relayAddr = host.relayAddr,
                                            relayTls = host.relayTls,
                                            relaySecret = KeystoreCrypto.decrypt(host.encryptedRelaySecret),
                                            directAddr = host.directAddr,
                                            preferDirect = host.preferDirect,
                                            accessCode = KeystoreCrypto.decrypt(host.encryptedAccessCode)
                                        )
                                    )
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(host.label, color = VpsColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = buildString {
                                    append(host.deviceId)
                                    if (host.directAddr.isNotBlank()) append("  •  ${host.directAddr}")
                                    else if (host.relayAddr.isNotBlank()) append("  •  ${host.relayAddr}")
                                },
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.sp,
                                color = VpsColors.TextSecondary
                            )
                        }
                        if (active != null) {
                            Text(
                                text = if (st?.state == SessionState.CONNECTED) "LIVE" else "SYNC",
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 10.sp,
                                color = dotColor,
                                modifier = Modifier
                                    .border(1.dp, dotColor.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        IconButton(
                            onClick = { scope.launch(Dispatchers.IO) { dao.delete(host) } },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = VpsColors.TextMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)
                }
            }
        }
    }

    if (showAddDialog) {
        AddHostDialog(
            initial = editingHost,
            qrRaw = prefillQr,
            onDismiss = {
                showAddDialog = false
                prefillQr = null
            },
            onSave = { entity ->
                scope.launch {
                    withContext(Dispatchers.IO) { dao.upsert(entity) }
                    showAddDialog = false
                    prefillQr = null
                }
            }
        )
    }

    if (showExportDialog || showImportDialog) {
        val isExport = showExportDialog
        AlertDialog(
            onDismissRequest = {
                showExportDialog = false
                showImportDialog = false
                backupPassword = ""
            },
            containerColor = VpsColors.Surface,
            title = {
                Text(
                    if (isExport) "Export Backup (.vpsdeck.enc)" else "Import Backup (.vpsdeck.enc)",
                    color = VpsColors.TextPrimary,
                    fontSize = 15.sp
                )
            },
            text = {
                OutlinedTextField(
                    value = backupPassword,
                    onValueChange = { backupPassword = it },
                    label = { Text("Master Password (min 6 karakter)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = darkFieldColors()
                )
            },
            confirmButton = {
                Button(
                    enabled = backupPassword.length >= 6,
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        showExportDialog = false
                        showImportDialog = false
                        if (isExport) exportLauncher.launch("hosts.vpsdeck.enc")
                        else importLauncher.launch(arrayOf("*/*"))
                    }
                ) {
                    Text(if (isExport) "Pilih Lokasi" else "Pilih File")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showExportDialog = false
                    showImportDialog = false
                    backupPassword = ""
                }) { Text("Batal", color = VpsColors.TextSecondary) }
            }
        )
    }
}

@Composable
private fun AddHostDialog(
    initial: HostEntity?,
    qrRaw: String?,
    onDismiss: () -> Unit,
    onSave: (HostEntity) -> Unit
) {
    val parsed = remember(qrRaw) {
        try { qrRaw?.let { IdentityCodec.parsePairingUri(it) } } catch (_: Exception) { null }
    }
    var label by remember { mutableStateOf(initial?.label ?: parsed?.deviceId?.let { "Host $it" } ?: "") }
    var deviceId by remember { mutableStateOf(initial?.deviceId ?: parsed?.deviceId ?: "") }
    var accessCode by remember { mutableStateOf(initial?.let { KeystoreCrypto.decrypt(it.encryptedAccessCode) } ?: parsed?.code ?: "") }
    var relayAddr by remember { mutableStateOf(initial?.relayAddr ?: parsed?.relay ?: "") }
    var relaySecret by remember { mutableStateOf(initial?.let { KeystoreCrypto.decrypt(it.encryptedRelaySecret) } ?: "") }
    var directAddr by remember { mutableStateOf(initial?.directAddr ?: parsed?.direct ?: "") }
    var preferDirect by remember { mutableStateOf(initial?.preferDirect ?: (parsed?.direct?.isNotBlank() == true && parsed.relay.isBlank())) }
    var relayTls by remember { mutableStateOf(initial?.relayTls ?: false) }
    var errText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VpsColors.Surface,
        title = { Text("Tambah / Pairing Host", color = VpsColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(label, { label = it }, label = { Text("Label (mis. VPS Singapore)") }, singleLine = true, colors = darkFieldColors())
                OutlinedTextField(deviceId, { deviceId = it }, label = { Text("Device ID (9 digit, mis. 482-910-337)") }, singleLine = true, colors = darkFieldColors())
                OutlinedTextField(accessCode, { accessCode = it }, label = { Text("PIN / Access Code") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, colors = darkFieldColors())
                OutlinedTextField(relayAddr, { relayAddr = it }, label = { Text("Relay Server (host:8443)") }, singleLine = true, colors = darkFieldColors())
                OutlinedTextField(relaySecret, { relaySecret = it }, label = { Text("Relay Secret Key") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, colors = darkFieldColors())
                OutlinedTextField(directAddr, { directAddr = it }, label = { Text("Direct IP/LAN Fallback (ip:9443)") }, singleLine = true, colors = darkFieldColors())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(preferDirect, { preferDirect = it }, colors = CheckboxDefaults.colors(checkedColor = VpsColors.Emerald))
                    Text("Utamakan Direct IP/LAN", color = VpsColors.TextSecondary, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(relayTls, { relayTls = it }, colors = CheckboxDefaults.colors(checkedColor = VpsColors.Emerald))
                    Text("Gunakan TLS 1.3 ke Relay", color = VpsColors.TextSecondary, fontSize = 12.sp)
                }
                errText?.let { Text(it, color = VpsColors.Rose, fontSize = 11.sp) }
            }
        },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                onClick = {
                    try {
                        val formattedId = IdentityCodec.formatDeviceId(deviceId)
                        if (accessCode.length < 6) throw IllegalArgumentException("PIN/Password minimal 6 karakter")
                        if (relayAddr.isBlank() && directAddr.isBlank()) throw IllegalArgumentException("Isi Relay Server atau Direct IP")
                        onSave(
                            HostEntity(
                                id = initial?.id ?: 0,
                                label = label.ifBlank { formattedId },
                                deviceId = formattedId,
                                relayAddr = relayAddr.trim(),
                                relayTls = relayTls,
                                directAddr = directAddr.trim(),
                                preferDirect = preferDirect,
                                encryptedAccessCode = KeystoreCrypto.encrypt(accessCode.trim()),
                                encryptedRelaySecret = KeystoreCrypto.encrypt(relaySecret.trim())
                            )
                        )
                    } catch (e: Exception) {
                        errText = e.message
                    }
                }
            ) { Text("Simpan") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Batal", color = VpsColors.TextSecondary) }
        }
    )
}

@Composable
private fun darkFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = VpsColors.Emerald,
    unfocusedBorderColor = VpsColors.Border,
    focusedTextColor = VpsColors.TextPrimary,
    unfocusedTextColor = VpsColors.TextPrimary,
    focusedLabelColor = VpsColors.Emerald,
    unfocusedLabelColor = VpsColors.TextSecondary,
    cursorColor = VpsColors.Emerald
)
