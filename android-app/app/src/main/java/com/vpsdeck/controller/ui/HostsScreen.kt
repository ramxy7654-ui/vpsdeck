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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.vpsdeck.controller.R
import com.vpsdeck.controller.VpsDeckApp
import com.vpsdeck.controller.core.proto.IdentityCodec
import com.vpsdeck.controller.core.security.BackupCrypto
import com.vpsdeck.controller.core.security.KeystoreCrypto
import com.vpsdeck.controller.core.session.HostConnectionParams
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.core.session.SessionState
import com.vpsdeck.controller.data.db.HostEntity
import com.vpsdeck.controller.ui.theme.InterFamily
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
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

    var showHostSheet by remember { mutableStateOf(false) }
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
        showHostSheet = true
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
            } catch (_: Exception) {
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
        // Modern utility header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(VpsColors.Surface)
                    .border(1.dp, VpsColors.Border, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_lucide_terminal),
                    contentDescription = null,
                    tint = VpsColors.Emerald,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "VPSDeck",
                    fontFamily = InterFamily,
                    color = VpsColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp
                )
                Text(
                    text = "${hosts.size} hosts • ${activeSessions.size} active",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.5.sp,
                    color = VpsColors.TextSecondary
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(VpsColors.EmeraldSoft)
                    .border(1.dp, VpsColors.Emerald.copy(alpha = 0.3f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(VpsColors.Emerald))
                Spacer(Modifier.width(5.dp))
                Text("E2EE", fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.Emerald, fontWeight = FontWeight.Medium)
            }
        }

        // Scrollable action pill strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ActionPill(
                iconRes = R.drawable.ic_lucide_plus,
                label = "Add Host",
                accent = VpsColors.Emerald,
                primary = true
            ) {
                prefillQr = null
                editingHost = null
                showHostSheet = true
            }
            ActionPill(
                iconRes = R.drawable.ic_lucide_qr_code,
                label = "Scan QR",
                accent = VpsColors.Cyan
            ) {
                val opts = ScanOptions().apply {
                    setPrompt("Scan QR code dari Host Agent")
                    setBeepEnabled(false)
                    setOrientationLocked(true)
                }
                qrLauncher.launch(opts)
            }
            ActionPill(
                iconRes = R.drawable.ic_lucide_download,
                label = "Export",
                accent = VpsColors.TextSecondary
            ) { showExportDialog = true }
            ActionPill(
                iconRes = R.drawable.ic_lucide_upload,
                label = "Import",
                accent = VpsColors.TextSecondary
            ) { showImportDialog = true }
        }

        // Status banner
        statusBanner?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(VpsColors.EmeraldSoft)
                    .border(1.dp, VpsColors.Emerald.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    .clickable { statusBanner = null }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(msg, color = VpsColors.Emerald, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
                Icon(painterResource(R.drawable.ic_lucide_x), null, tint = VpsColors.Emerald, modifier = Modifier.size(14.dp))
            }
        }

        // Battery exemption card
        if (needsBatteryExempt) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(VpsColors.AmberSoft)
                    .border(1.dp, VpsColors.Amber.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    .clickable {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_lucide_battery_warning),
                    contentDescription = null,
                    tint = VpsColors.Amber,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    "Nonaktifkan optimasi baterai agar sesi background tetap aktif",
                    color = VpsColors.Amber,
                    fontSize = 11.5.sp,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (hosts.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(VpsColors.Surface)
                        .border(1.dp, VpsColors.Border, RoundedCornerShape(16.dp))
                        .padding(horizontal = 24.dp, vertical = 32.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(VpsColors.SurfaceElevated)
                            .border(1.dp, VpsColors.Border, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_lucide_server),
                            contentDescription = null,
                            tint = VpsColors.TextSecondary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Text("Belum ada perangkat", color = VpsColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Hubungkan VPS atau PC lewat Device ID + PIN, QR Code, atau Direct IP:Port",
                        color = VpsColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(hosts, key = { it.id }) { host ->
                    val active = activeSessions.firstOrNull { it.params.hostDbId == host.id }
                    val st = active?.status?.collectAsState()?.value
                    val (statusColor, statusSoft, statusText) = when (st?.state) {
                        SessionState.CONNECTED -> Triple(VpsColors.Emerald, VpsColors.EmeraldSoft, "LIVE")
                        SessionState.CONNECTING, SessionState.RECONNECTING -> Triple(VpsColors.Amber, VpsColors.AmberSoft, "SYNC")
                        SessionState.ERROR -> Triple(VpsColors.Rose, VpsColors.RoseSoft, "ERR")
                        else -> Triple(VpsColors.TextMuted, VpsColors.SurfaceElevated, "IDLE")
                    }
                    val osTag = when {
                        st?.osInfo?.contains("win", true) == true || host.label.contains("win", true) -> "WIN"
                        st?.osInfo?.contains("darwin", true) == true || host.label.contains("mac", true) -> "MAC"
                        else -> "LNX"
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(VpsColors.Surface)
                            .border(
                                1.dp,
                                if (st?.state == SessionState.CONNECTED) VpsColors.Emerald.copy(alpha = 0.35f) else VpsColors.Border,
                                RoundedCornerShape(12.dp)
                            )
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
                            .padding(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // OS monogram tile
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(VpsColors.SurfaceElevated)
                                    .border(1.dp, VpsColors.Border, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = osTag,
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (st?.state == SessionState.CONNECTED) VpsColors.Emerald else VpsColors.TextSecondary
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = host.label,
                                        color = VpsColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(statusSoft)
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = statusText,
                                            fontFamily = JetBrainsMonoFamily,
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = statusColor
                                        )
                                    }
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = host.deviceId + "  •  " + (
                                        if (host.preferDirect && host.directAddr.isNotBlank()) host.directAddr
                                        else host.relayAddr.ifBlank { host.directAddr }
                                    ),
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 11.sp,
                                    color = VpsColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = {
                                    editingHost = host
                                    prefillQr = null
                                    showHostSheet = true
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_lucide_pencil),
                                    contentDescription = "Edit Host",
                                    tint = VpsColors.TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            IconButton(
                                onClick = { scope.launch(Dispatchers.IO) { dao.delete(host) } },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_lucide_trash),
                                    contentDescription = "Delete Host",
                                    tint = VpsColors.TextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        // Surface connection error right on the card for fast VPS troubleshooting
                        st?.errorMessage?.let { err ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = err,
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 10.5.sp,
                                color = VpsColors.Rose,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(VpsColors.RoseSoft)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }

    if (showHostSheet) {
        HostFormBottomSheet(
            initial = editingHost,
            qrRaw = prefillQr,
            onDismiss = {
                showHostSheet = false
                editingHost = null
                prefillQr = null
            },
            onSave = { entity ->
                scope.launch {
                    withContext(Dispatchers.IO) { dao.upsert(entity) }
                    showHostSheet = false
                    editingHost = null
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
            shape = RoundedCornerShape(16.dp),
            title = {
                Text(
                    if (isExport) "Export Backup (.vpsdeck.enc)" else "Import Backup (.vpsdeck.enc)",
                    color = VpsColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                OutlinedTextField(
                    value = backupPassword,
                    onValueChange = { backupPassword = it },
                    label = { Text("Master Password (min 6 karakter)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = darkFieldColors()
                )
            },
            confirmButton = {
                Button(
                    enabled = backupPassword.length >= 6,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        showExportDialog = false
                        showImportDialog = false
                        if (isExport) exportLauncher.launch("hosts.vpsdeck.enc")
                        else importLauncher.launch(arrayOf("*/*"))
                    }
                ) { Text(if (isExport) "Pilih Lokasi" else "Pilih File", fontWeight = FontWeight.SemiBold) }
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
private fun ActionPill(
    iconRes: Int,
    label: String,
    accent: Color,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (primary) VpsColors.Emerald else VpsColors.Surface)
            .border(1.dp, if (primary) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (primary) VpsColors.Background else accent,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = if (primary) VpsColors.Background else VpsColors.TextPrimary
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostFormBottomSheet(
    initial: HostEntity?,
    qrRaw: String?,
    onDismiss: () -> Unit,
    onSave: (HostEntity) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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
    var showPin by remember { mutableStateOf(false) }
    var showSecret by remember { mutableStateOf(false) }
    var errText by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = VpsColors.Surface,
        contentColor = VpsColors.TextPrimary,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = if (initial == null) "Tambah / Pairing Host" else "Edit Host",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = VpsColors.TextPrimary
            )
            Text(
                text = "Untuk VPS cloud, isi IP Publik VPS:9443 (bukan IP internal 10.x / 172.x) dan pastikan port terbuka di firewall.",
                fontSize = 11.5.sp,
                color = VpsColors.TextSecondary
            )

            SectionCaption("IDENTITY")
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text("Label (mis. VPS Singapore)") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )
            OutlinedTextField(
                value = deviceId,
                onValueChange = { deviceId = it },
                label = { Text("Device ID (9 digit, mis. 482-910-337)") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )
            OutlinedTextField(
                value = accessCode,
                onValueChange = { accessCode = it },
                label = { Text("PIN / Access Code (min 6 char)") },
                visualTransformation = if (showPin) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showPin = !showPin }) {
                        Icon(
                            painter = painterResource(if (showPin) R.drawable.ic_lucide_eye_off else R.drawable.ic_lucide_eye),
                            contentDescription = "Toggle PIN",
                            tint = VpsColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )

            SectionCaption("CONNECTION")
            OutlinedTextField(
                value = directAddr,
                onValueChange = { directAddr = it },
                label = { Text("Direct IP / LAN (ip:9443)") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )
            OutlinedTextField(
                value = relayAddr,
                onValueChange = { relayAddr = it },
                label = { Text("Relay Server (opsional, host:8443)") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )
            OutlinedTextField(
                value = relaySecret,
                onValueChange = { relaySecret = it },
                label = { Text("Relay Secret Key (min 16 char)") },
                visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showSecret = !showSecret }) {
                        Icon(
                            painter = painterResource(if (showSecret) R.drawable.ic_lucide_eye_off else R.drawable.ic_lucide_eye),
                            contentDescription = "Toggle Secret",
                            tint = VpsColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = darkFieldColors()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Utamakan Direct IP / LAN", color = VpsColors.TextPrimary, fontSize = 13.sp)
                Switch(
                    checked = preferDirect,
                    onCheckedChange = { preferDirect = it },
                    colors = SwitchDefaults.colors(checkedTrackColor = VpsColors.Emerald)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Gunakan TLS 1.3 ke Relay", color = VpsColors.TextPrimary, fontSize = 13.sp)
                Switch(
                    checked = relayTls,
                    onCheckedChange = { relayTls = it },
                    colors = SwitchDefaults.colors(checkedTrackColor = VpsColors.Emerald)
                )
            }

            errText?.let {
                Text(it, color = VpsColors.Rose, fontSize = 12.sp, fontFamily = JetBrainsMonoFamily)
            }

            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Batal", color = VpsColors.TextSecondary) }
                Button(
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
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
                ) { Text("Simpan", fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun SectionCaption(text: String) {
    Text(
        text = text,
        fontFamily = JetBrainsMonoFamily,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        color = VpsColors.TextMuted,
        modifier = Modifier.padding(top = 4.dp)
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
