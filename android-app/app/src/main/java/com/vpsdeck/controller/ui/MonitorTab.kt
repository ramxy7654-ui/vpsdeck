package com.vpsdeck.controller.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.common.fill
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.vpsdeck.controller.core.files.formatByteSize
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

@Composable
fun MonitorTab(session: HostSession) {
    val snap by session.telemetryClient.latest.collectAsState()
    val cpuHist by session.telemetryClient.cpuHistory.collectAsState()
    val ramHist by session.telemetryClient.ramHistory.collectAsState()
    val modelProducer = remember { CartesianChartModelProducer() }

    DisposableEffect(session.sessionKey) {
        session.telemetryClient.setMode("full", 1500)
        onDispose {
            session.telemetryClient.setMode("minibar", 7000)
        }
    }

    LaunchedEffect(cpuHist, ramHist) {
        if (cpuHist.isNotEmpty() || ramHist.isNotEmpty()) {
            val c = if (cpuHist.isEmpty()) listOf(0.0) else cpuHist
            val r = if (ramHist.isEmpty()) listOf(0.0) else ramHist
            modelProducer.runTransaction {
                lineSeries {
                    series(c)
                    series(r)
                }
            }
        }
    }

    val data = snap
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpsColors.Background)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (data == null) {
            Box(modifier = Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) {
                Text("Menunggu telemetri Host...", color = VpsColors.TextSecondary, fontFamily = JetBrainsMonoFamily, fontSize = 12.sp)
            }
            return@Column
        }

        // 2x2 KPI summary grid (ServerBox style)
        val primaryDiskFree = data.disks.firstOrNull()?.freeBytes ?: 0L
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KpiTile("CPU", String.format("%.1f%%", data.cpuUsedPct), "${data.cpuCores}C/${data.cpuThreads}T", VpsColors.Emerald, Modifier.weight(1f))
            KpiTile("RAM FREE", formatByteSize(data.memAvailableBytes), String.format("%.0f%% used", data.memUsedPct), VpsColors.Cyan, Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KpiTile("DISK FREE", formatByteSize(primaryDiskFree), data.disks.firstOrNull()?.mount ?: "/", VpsColors.Emerald, Modifier.weight(1f))
            KpiTile("NET RX/TX", "${formatByteSize(data.netRxBps)}/s", "TX ${formatByteSize(data.netTxBps)}/s", VpsColors.Amber, Modifier.weight(1f))
        }

        // Live Vico Chart
        MonitorPanel("LIVE UTILIZATION") {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("CPU ${String.format("%.1f%%", data.cpuUsedPct)}", fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = VpsColors.Emerald)
                Text("RAM ${String.format("%.1f%%", data.memUsedPct)}", fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = VpsColors.Cyan)
            }
            Spacer(Modifier.height(8.dp))
            if (cpuHist.isNotEmpty()) {
                val cpuLine = LineCartesianLayer.rememberLine(
                    fill = remember { LineCartesianLayer.LineFill.single(fill(VpsColors.Emerald)) }
                )
                val ramLine = LineCartesianLayer.rememberLine(
                    fill = remember { LineCartesianLayer.LineFill.single(fill(VpsColors.Cyan)) }
                )
                CartesianChartHost(
                    chart = rememberCartesianChart(
                        rememberLineCartesianLayer(
                            lineProvider = LineCartesianLayer.LineProvider.series(cpuLine, ramLine)
                        ),
                        startAxis = VerticalAxis.rememberStart()
                    ),
                    modelProducer = modelProducer,
                    modifier = Modifier.fillMaxWidth().height(150.dp)
                )
            }
        }

        MonitorPanel("SYSTEM") {
            MetricRow("Host", "${data.hostname} (${data.arch})")
            MetricRow("OS", data.os)
            MetricRow("Kernel", data.kernel)
            MetricRow("Uptime", formatUptime(data.uptimeSec))
            MetricRow("Load Avg", String.format("%.2f / %.2f / %.2f", data.load1, data.load5, data.load15))
            if (data.cpuTempC > 0.0) MetricRow("CPU Temp", String.format("%.1f °C", data.cpuTempC), VpsColors.Amber)
        }

        MonitorPanel("MEMORY & SWAP") {
            UsageBar(data.memUsedPct.toFloat() / 100f, VpsColors.Cyan)
            Spacer(Modifier.height(6.dp))
            MetricRow("Used / Total", "${formatByteSize(data.memUsedBytes)} / ${formatByteSize(data.memTotalBytes)}")
            MetricRow("Available", formatByteSize(data.memAvailableBytes), VpsColors.Emerald)
            if (data.swapTotalBytes > 0L) {
                Spacer(Modifier.height(8.dp))
                UsageBar(data.swapUsedBytes.toFloat() / data.swapTotalBytes.toFloat(), VpsColors.Amber)
                Spacer(Modifier.height(4.dp))
                MetricRow("Swap", "${formatByteSize(data.swapUsedBytes)} / ${formatByteSize(data.swapTotalBytes)}")
            }
        }

        MonitorPanel("GPU") {
            if (!data.hasGpu || data.gpus.isEmpty()) {
                Text("No Dedicated GPU (polling disabled)", fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = VpsColors.TextMuted)
            } else {
                data.gpus.forEachIndexed { idx, g ->
                    if (idx > 0) Spacer(Modifier.height(8.dp))
                    Text("${g.name} (${g.vendor})", fontSize = 12.sp, color = VpsColors.TextPrimary, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(5.dp))
                    UsageBar(g.utilPct.toFloat() / 100f, VpsColors.Emerald)
                    Spacer(Modifier.height(4.dp))
                    MetricRow("Utilization", String.format("%.1f%%", g.utilPct), VpsColors.Emerald)
                    if (g.vramTotalMb > 0L) MetricRow("VRAM", "${g.vramUsedMb} / ${g.vramTotalMb} MB")
                    if (g.tempC > 0.0) MetricRow("Temp", String.format("%.1f °C", g.tempC), VpsColors.Amber)
                }
            }
        }

        if (data.disks.isNotEmpty()) {
            MonitorPanel("STORAGE") {
                data.disks.forEachIndexed { idx, d ->
                    if (idx > 0) Spacer(Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(d.mount, fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = VpsColors.TextPrimary, modifier = Modifier.weight(1f))
                        Text("${String.format("%.0f%%", d.usedPct)} • ${formatByteSize(d.freeBytes)} free", fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.Emerald)
                    }
                    Spacer(Modifier.height(4.dp))
                    val barColor = if (d.usedPct > 85) VpsColors.Rose else if (d.usedPct > 70) VpsColors.Amber else VpsColors.Cyan
                    UsageBar(d.usedPct.toFloat() / 100f, barColor)
                    Spacer(Modifier.height(3.dp))
                    Text("${formatByteSize(d.usedBytes)} / ${formatByteSize(d.totalBytes)} • ${d.fsType}", fontFamily = JetBrainsMonoFamily, fontSize = 9.5.sp, color = VpsColors.TextMuted)
                }
            }
        }
    }
}

@Composable
private fun KpiTile(label: String, value: String, sub: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(VpsColors.Surface)
            .border(1.dp, VpsColors.Border, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, fontFamily = JetBrainsMonoFamily, fontSize = 9.5.sp, color = VpsColors.TextMuted, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text(value, fontFamily = JetBrainsMonoFamily, fontSize = 15.sp, color = accent, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Text(sub, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.TextSecondary)
    }
}

@Composable
private fun MonitorPanel(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(VpsColors.Surface)
            .border(1.dp, VpsColors.Border, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Text(title, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = VpsColors.TextMuted)
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun MetricRow(label: String, value: String, valueColor: Color = VpsColors.TextPrimary) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 11.5.sp, color = VpsColors.TextSecondary)
        Text(value, fontFamily = JetBrainsMonoFamily, fontSize = 11.5.sp, color = valueColor)
    }
}

@Composable
private fun UsageBar(fraction: Float, color: Color) {
    LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        color = color,
        trackColor = VpsColors.SurfaceElevated,
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
    )
}

private fun formatUptime(sec: Long): String {
    val d = sec / 86400
    val h = (sec % 86400) / 3600
    val m = (sec % 3600) / 60
    return if (d > 0) "${d}d ${h}h ${m}m" else "${h}h ${m}m"
}
