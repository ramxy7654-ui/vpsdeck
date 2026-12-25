package com.vpsdeck.controller.ui

import androidx.compose.animation.Crossfade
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vpsdeck.controller.R
import com.vpsdeck.controller.core.files.formatByteSize
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.core.session.SessionState
import com.vpsdeck.controller.ui.theme.InterFamily
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

enum class SessionTab(val label: String, val iconRes: Int) {
    TERMINAL("Term", R.drawable.ic_lucide_terminal),
    DESKTOP("Desk", R.drawable.ic_lucide_monitor),
    FILES("Files", R.drawable.ic_lucide_folder),
    EDITOR("Edit", R.drawable.ic_lucide_code_xml),
    IMPORT("Sync", R.drawable.ic_lucide_arrow_up_down),
    MONITOR("Stats", R.drawable.ic_lucide_activity)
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
        // Sleek compact session header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackToHosts, modifier = Modifier.size(34.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_lucide_arrow_left),
                    contentDescription = "Back",
                    tint = VpsColors.TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Spacer(Modifier.width(9.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = status.label,
                    fontFamily = InterFamily,
                    color = VpsColors.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${status.deviceId} • ${status.transport.ifBlank { status.state.name }}",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = VpsColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (status.isRoot) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(VpsColors.EmeraldSoft)
                        .border(1.dp, VpsColors.Emerald.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("ROOT", fontFamily = JetBrainsMonoFamily, fontSize = 9.sp, color = VpsColors.Emerald, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(4.dp))
            }
            IconButton(onClick = { onDisconnect(activeSession.sessionKey) }, modifier = Modifier.size(34.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_lucide_x),
                    contentDescription = "Disconnect",
                    tint = VpsColors.Rose,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Pill-style multi-device session switcher
        if (allSessions.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                allSessions.forEach { s ->
                    val selected = s.sessionKey == activeSession.sessionKey
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) VpsColors.EmeraldSoft else VpsColors.Surface)
                            .border(
                                1.dp,
                                if (selected) VpsColors.Emerald.copy(alpha = 0.5f) else VpsColors.Border,
                                RoundedCornerShape(999.dp)
                            )
                            .clickable { onSelectSession(s.sessionKey) }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = s.params.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) VpsColors.Emerald else VpsColors.TextSecondary
                        )
                    }
                }
            }
        }

        // Inline connection error strip
        status.errorMessage?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.RoseSoft)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(err, color = VpsColors.Rose, fontSize = 11.sp, fontFamily = JetBrainsMonoFamily)
            }
        }

        // Sleek telemetry mini-bar
        val miniSnap by activeSession.telemetryClient.latest.collectAsState()
        miniSnap?.let { t ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniChip("CPU ${String.format("%.0f%%", t.cpuUsedPct)}", if (t.cpuUsedPct > 85) VpsColors.Rose else VpsColors.Emerald)
                MiniChip("RAM ${formatByteSize(t.memUsedBytes)}/${formatByteSize(t.memTotalBytes)}", VpsColors.Cyan)
                if (t.hasGpu && t.gpus.isNotEmpty()) {
                    MiniChip("GPU ${String.format("%.0f%%", t.gpus.first().utilPct)}", VpsColors.Amber)
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.BorderSubtle)

        // Smooth animated tab body
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Crossfade(targetState = currentTab, label = "tabCrossfade") { tab ->
                when (tab) {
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
        }

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Modern 6-tab dock with Lucide 1.65dp icons & rounded active pill
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SessionTab.entries.forEach { tab ->
                val selected = tab == currentTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) VpsColors.EmeraldSoft else VpsColors.Surface)
                        .clickable { currentTab = tab }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(tab.iconRes),
                        contentDescription = tab.label,
                        tint = if (selected) VpsColors.Emerald else VpsColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = tab.label,
                        fontFamily = InterFamily,
                        fontSize = 9.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) VpsColors.Emerald else VpsColors.TextMuted
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniChip(text: String, color: androidx.compose.ui.graphics.Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(5.dp).clip(CircleShape).background(color))
        Text(text, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = color)
    }
}
