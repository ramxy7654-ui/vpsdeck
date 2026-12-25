package com.vpsdeck.controller.core.monitor

import com.vpsdeck.controller.core.proto.ChannelId
import com.vpsdeck.controller.core.proto.Frame
import com.vpsdeck.controller.core.proto.MsgType
import com.vpsdeck.controller.core.proto.YamuxSession
import com.vpsdeck.controller.core.proto.YamuxStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class DiskInfo(
    val mount: String,
    val device: String,
    val fsType: String,
    val totalBytes: Long,
    val usedBytes: Long,
    val freeBytes: Long,
    val usedPct: Double
)

data class GpuInfo(
    val name: String,
    val vendor: String,
    val utilPct: Double,
    val vramUsedMb: Long,
    val vramTotalMb: Long,
    val tempC: Double
)

data class TelemetryData(
    val os: String = "",
    val kernel: String = "",
    val arch: String = "",
    val hostname: String = "",
    val uptimeSec: Long = 0L,
    val cpuModel: String = "",
    val cpuCores: Int = 0,
    val cpuThreads: Int = 0,
    val cpuUsedPct: Double = 0.0,
    val cpuFreePct: Double = 100.0,
    val load1: Double = 0.0,
    val load5: Double = 0.0,
    val load15: Double = 0.0,
    val cpuTempC: Double = 0.0,
    val memTotalBytes: Long = 0L,
    val memUsedBytes: Long = 0L,
    val memAvailableBytes: Long = 0L,
    val memUsedPct: Double = 0.0,
    val swapTotalBytes: Long = 0L,
    val swapUsedBytes: Long = 0L,
    val swapFreeBytes: Long = 0L,
    val disks: List<DiskInfo> = emptyList(),
    val gpus: List<GpuInfo> = emptyList(),
    val hasGpu: Boolean = false,
    val netTxBps: Long = 0L,
    val netRxBps: Long = 0L,
    val netTxTotal: Long = 0L,
    val netRxTotal: Long = 0L
)

/**
 * On-demand Telemetry client (Channel 5).
 * Switches cleanly between "off" (0% CPU), "minibar" (7s slow interval), and "full" (1.5s active Monitor tab).
 */
class TelemetryClient(
    private val scope: CoroutineScope,
    private val muxProvider: () -> YamuxSession?
) {
    private val _latest = MutableStateFlow<TelemetryData?>(null)
    val latest: StateFlow<TelemetryData?> = _latest

    private val _cpuHistory = MutableStateFlow<List<Double>>(emptyList())
    val cpuHistory: StateFlow<List<Double>> = _cpuHistory

    private val _ramHistory = MutableStateFlow<List<Double>>(emptyList())
    val ramHistory: StateFlow<List<Double>> = _ramHistory

    @Volatile
    private var stream: YamuxStream? = null
    private var readerJob: Job? = null
    private val writeLock = Any()

    fun setMode(mode: String, intervalMs: Int = if (mode == "minibar") 7000 else 1500) {
        if (mode == "off") {
            stop()
            return
        }
        val mux = muxProvider() ?: return
        val existing = stream
        if (existing != null && readerJob?.isActive == true) {
            scope.launch(Dispatchers.IO) {
                sendSubscribe(existing, mode, intervalMs)
            }
            return
        }
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val st = mux.openChannel(ChannelId.TELEMETRY)
                stream = st
                sendSubscribe(st, mode, intervalMs)
                while (isActive && stream === st) {
                    val f = Frame.read(st.inputStream, 256 * 1024)
                    if (f.type == MsgType.TELEMETRY_SNAPSHOT) {
                        val snap = parseSnapshot(f.decodeJson())
                        _latest.value = snap
                        _cpuHistory.value = (_cpuHistory.value + snap.cpuUsedPct).takeLast(30)
                        _ramHistory.value = (_ramHistory.value + snap.memUsedPct).takeLast(30)
                    }
                }
            } catch (_: Exception) {
                stream = null
            }
        }
    }

    fun stop() {
        val st = stream
        stream = null
        readerJob?.cancel()
        readerJob = null
        if (st != null) {
            scope.launch(Dispatchers.IO) {
                sendSubscribe(st, "off", 0)
                try { st.close() } catch (_: Exception) {}
            }
        }
    }

    private fun sendSubscribe(st: YamuxStream, mode: String, intervalMs: Int) {
        try {
            val req = JSONObject().apply {
                put("mode", mode)
                put("interval_ms", intervalMs)
            }
            synchronized(writeLock) {
                Frame.write(st.outputStream, Frame.json(ChannelId.TELEMETRY, MsgType.TELEMETRY_SUBSCRIBE, req))
            }
        } catch (_: Exception) {
        }
    }

    private fun parseSnapshot(obj: JSONObject): TelemetryData {
        val cpu = obj.optJSONObject("cpu") ?: JSONObject()
        val mem = obj.optJSONObject("memory") ?: JSONObject()
        val net = obj.optJSONObject("net") ?: JSONObject()

        val disks = mutableListOf<DiskInfo>()
        obj.optJSONArray("disks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                disks.add(
                    DiskInfo(
                        mount = d.optString("mount"),
                        device = d.optString("device"),
                        fsType = d.optString("fstype"),
                        totalBytes = d.optLong("total"),
                        usedBytes = d.optLong("used"),
                        freeBytes = d.optLong("free"),
                        usedPct = d.optDouble("used_pct")
                    )
                )
            }
        }

        val gpus = mutableListOf<GpuInfo>()
        obj.optJSONArray("gpus")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.getJSONObject(i)
                gpus.add(
                    GpuInfo(
                        name = g.optString("name"),
                        vendor = g.optString("vendor"),
                        utilPct = g.optDouble("util_pct"),
                        vramUsedMb = g.optLong("vram_used_mb"),
                        vramTotalMb = g.optLong("vram_total_mb"),
                        tempC = g.optDouble("temp_c")
                    )
                )
            }
        }

        return TelemetryData(
            os = obj.optString("os"),
            kernel = obj.optString("kernel"),
            arch = obj.optString("arch"),
            hostname = obj.optString("hostname"),
            uptimeSec = obj.optLong("uptime_sec"),
            cpuModel = cpu.optString("model"),
            cpuCores = cpu.optInt("cores"),
            cpuThreads = cpu.optInt("threads"),
            cpuUsedPct = cpu.optDouble("used_pct"),
            cpuFreePct = cpu.optDouble("free_pct"),
            load1 = cpu.optDouble("load1"),
            load5 = cpu.optDouble("load5"),
            load15 = cpu.optDouble("load15"),
            cpuTempC = cpu.optDouble("temp_c"),
            memTotalBytes = mem.optLong("total"),
            memUsedBytes = mem.optLong("used"),
            memAvailableBytes = mem.optLong("available"),
            memUsedPct = mem.optDouble("used_pct"),
            swapTotalBytes = mem.optLong("swap_total"),
            swapUsedBytes = mem.optLong("swap_used"),
            swapFreeBytes = mem.optLong("swap_free"),
            disks = disks,
            gpus = gpus,
            hasGpu = obj.optBoolean("has_gpu", gpus.isNotEmpty()),
            netTxBps = net.optLong("tx_bps"),
            netRxBps = net.optLong("rx_bps"),
            netTxTotal = net.optLong("tx_total"),
            netRxTotal = net.optLong("rx_total")
        )
    }
}
