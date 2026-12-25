package com.vpsdeck.controller.ui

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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ShowChart
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.core.session.SessionState
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

enum class SessionTab(val label: String, val icon: ImageVector) {
    TERMINAL("Terminal", Icons.Outlined.Terminal),
    DESKTOP("Desktop", Icons.Outlined.DesktopWindows),
    FILES("Files", Icons.Outlined.Folder),
    EDITOR("Editor", Icons.Outlined.Code),
    IMPORT("Import", Icons.Outlined.SwapVert),
    MONITOR("Monitor", Icons.AutoMirrored.Outlined.ShowChart)
}

@Composable
fun SessionScreen(
    allSessions: List<HostSession>,
    activeSession: HostSession,
    onSelectSession: (String) -> Unit,
    onDisconnect: (String) -> Unit,
    onBackToHosts: () -> Unit
) {
    val status by activeSession.status.collectAsState()
    var currentTab by remember { mutableStateOf(SessionTab.TERMINAL) }

    val statusColor = when (status.state) {
        SessionState.CONNECTED -> VpsColors.Emerald
        SessionState.CONNECTING, SessionState.RECONNECTING -> VpsColors.Amber
        SessionState.ERROR -> VpsColors.Rose
        SessionState.DISCONNECTED -> VpsColors.TextMuted
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpsColors.Background)
    ) {
        // Session header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackToHosts, modifier = Modifier.size(34.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = VpsColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(status.label, color = VpsColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "${status.deviceId} • ${status.transport.ifBlank { status.state.name }}",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = VpsColors.TextSecondary
                )
            }
            if (status.isRoot) {
                Text(
                    text = "ROOT",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = VpsColors.Emerald,
                    modifier = Modifier
                        .border(1.dp, VpsColors.Emerald.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
                Spacer(Modifier.width(4.dp))
            }
            IconButton(onClick = { onDisconnect(activeSession.sessionKey) }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "Disconnect", tint = VpsColors.Rose, modifier = Modifier.size(18.dp))
            }
        }

        // Multi-device session switcher strip (only shown when > 1 session active)
        if (allSessions.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                allSessions.forEach { s ->
                    val selected = s.sessionKey == activeSession.sessionKey
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (selected) VpsColors.SurfaceElevated else VpsColors.Surface)
                            .border(1.dp, if (selected) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
                            .clickable { onSelectSession(s.sessionKey) }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = s.params.label,
                            fontSize = 11.sp,
                            color = if (selected) VpsColors.Emerald else VpsColors.TextSecondary
                        )
                    }
                }
            }
        }

        // Connection error notice
        status.errorMessage?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(err, color = VpsColors.Rose, fontSize = 11.sp, fontFamily = JetBrainsMonoFamily)
            }
        }

        // Compact live telemetry mini-bar
        val miniSnap by activeSession.telemetryClient.latest.collectAsState()
        miniSnap?.let { t ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .padding(horizontal = 12.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "CPU ${String.format("%.0f%%", t.cpuUsedPct)}",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = if (t.cpuUsedPct > 85) VpsColors.Rose else VpsColors.Emerald
                )
                Text(
                    "RAM ${com.vpsdeck.controller.core.files.formatByteSize(t.memUsedBytes)}/${com.vpsdeck.controller.core.files.formatByteSize(t.memTotalBytes)}",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = VpsColors.Cyan
                )
                if (t.hasGpu && t.gpus.isNotEmpty()) {
                    Text(
                        "GPU ${String.format("%.0f%%", t.gpus.first().utilPct)}",
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 9.sp,
                        color = VpsColors.Amber
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Active tab body
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (currentTab) {
                SessionTab.TERMINAL -> TerminalTab(activeSession)
                SessionTab.DESKTOP -> DesktopTab(activeSession)
                SessionTab.FILES -> FilesTab(
                    session = activeSession,
                    onOpenInEditor = { path ->
                        activeSession.pendingOpenEditorPath.value = path
                        currentTab = SessionTab.EDITOR
                    }
                )
                SessionTab.EDITOR -> EditorTab(activeSession)
                SessionTab.IMPORT -> ImportTab(activeSession)
                SessionTab.MONITOR -> MonitorTab(activeSession)
            }
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Dense 6-tab bottom bar (Material Outlined vector icons, zero emojis)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .background(VpsColors.Surface),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SessionTab.entries.forEach { tab ->
                val selected = tab == currentTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { currentTab = tab }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = if (selected) VpsColors.Emerald else VpsColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        fontSize = 9.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) VpsColors.Emerald else VpsColors.TextMuted
                    )
                }
            }
        }
    }
}
