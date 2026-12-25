package main

import (
	"bytes"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/shirou/gopsutil/v4/cpu"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/host"
	"github.com/shirou/gopsutil/v4/load"
	"github.com/shirou/gopsutil/v4/mem"
	gnet "github.com/shirou/gopsutil/v4/net"
	"github.com/shirou/gopsutil/v4/sensors"

	proto "vpsdeck/shared-proto"
)

type gpuProbeKind int

const (
	gpuNone gpuProbeKind = iota
	gpuNvidiaSMI
	gpuAMDROCM
	gpuLinuxDRM
)

// TelemetryCollector gathers CPU/RAM/Disk/GPU/Network metrics strictly on-demand.
// GPU presence is detected ONCE; hosts with no dedicated GPU perform zero GPU polling.
type TelemetryCollector struct {
	mu           sync.Mutex
	gpuChecked   bool
	gpuKind      gpuProbeKind
	amdDRMCard   string
	cpuModel     string
	physCores    int
	logCores     int
	lastNetTime  time.Time
	lastBytesTx  uint64
	lastBytesRx  uint64
}

func NewTelemetryCollector() *TelemetryCollector {
	return &TelemetryCollector{}
}

func (t *TelemetryCollector) detectStaticLocked() {
	if t.gpuChecked {
		return
	}
	t.gpuChecked = true

	if infos, err := cpu.Info(); err == nil && len(infos) > 0 {
		t.cpuModel = strings.TrimSpace(infos[0].ModelName)
	}
	if p, err := cpu.Counts(false); err == nil {
		t.physCores = p
	}
	if l, err := cpu.Counts(true); err == nil {
		t.logCores = l
	}
	if t.logCores == 0 {
		t.logCores = runtime.NumCPU()
	}

	// Probe GPU once.
	if _, err := exec.LookPath("nvidia-smi"); err == nil {
		if gpus := queryNvidiaSMI(); len(gpus) > 0 {
			t.gpuKind = gpuNvidiaSMI
			return
		}
	}
	if _, err := exec.LookPath("rocm-smi"); err == nil {
		t.gpuKind = gpuAMDROCM
		return
	}
	if runtime.GOOS == "linux" {
		matches, _ := filepath.Glob("/sys/class/drm/card*/device/gpu_busy_percent")
		if len(matches) > 0 {
			t.gpuKind = gpuLinuxDRM
			t.amdDRMCard = filepath.Dir(matches[0])
			return
		}
	}
	t.gpuKind = gpuNone
}

func (t *TelemetryCollector) Collect(includeDisks bool) proto.TelemetrySnapshot {
	t.mu.Lock()
	t.detectStaticLocked()
	gpuKind := t.gpuKind
	amdCard := t.amdDRMCard
	cpuModel := t.cpuModel
	physCores := t.physCores
	logCores := t.logCores
	t.mu.Unlock()

	now := time.Now()
	snap := proto.TelemetrySnapshot{
		TimestampMs: now.UnixMilli(),
		OS:          runtime.GOOS,
		Arch:        runtime.GOARCH,
		CPU: proto.CPUTelemetry{
			Model:        cpuModel,
			PhysicalCore: physCores,
			LogicalCore:  logCores,
		},
	}

	if hinfo, err := host.Info(); err == nil {
		snap.Hostname = hinfo.Hostname
		snap.OS = hinfo.Platform + " " + hinfo.PlatformVersion
		if strings.TrimSpace(snap.OS) == "" {
			snap.OS = hinfo.OS
		}
		snap.Kernel = hinfo.KernelVersion
		snap.UptimeSec = hinfo.Uptime
	}

	if pcts, err := cpu.Percent(0, false); err == nil && len(pcts) > 0 {
		used := clampPct(pcts[0])
		snap.CPU.UsedPercent = used
		snap.CPU.FreePercent = clampPct(100 - used)
	}
	if avg, err := load.Avg(); err == nil {
		snap.CPU.Load1 = avg.Load1
		snap.CPU.Load5 = avg.Load5
		snap.CPU.Load15 = avg.Load15
	}
	if temps, err := sensors.SensorsTemperatures(); err == nil {
		for _, tmp := range temps {
			k := strings.ToLower(tmp.SensorKey)
			if strings.Contains(k, "core") || strings.Contains(k, "package") || strings.Contains(k, "k10temp") || strings.Contains(k, "cpu") {
				if tmp.Temperature > 0 && tmp.Temperature > snap.CPU.TempC {
					snap.CPU.TempC = tmp.Temperature
				}
			}
		}
	}

	if vm, err := mem.VirtualMemory(); err == nil {
		snap.Memory.TotalBytes = vm.Total
		snap.Memory.UsedBytes = vm.Used
		snap.Memory.AvailableBytes = vm.Available
		snap.Memory.UsedPercent = clampPct(vm.UsedPercent)
	}
	if sw, err := mem.SwapMemory(); err == nil {
		snap.Memory.SwapTotalBytes = sw.Total
		snap.Memory.SwapUsedBytes = sw.Used
		snap.Memory.SwapFreeBytes = sw.Free
	}

	if includeDisks {
		if parts, err := disk.Partitions(false); err == nil {
			seen := make(map[string]bool)
			for _, p := range parts {
				if seen[p.Mountpoint] {
					continue
				}
				seen[p.Mountpoint] = true
				u, uerr := disk.Usage(p.Mountpoint)
				if uerr != nil || u.Total == 0 {
					continue
				}
				snap.Disks = append(snap.Disks, proto.DiskTelemetry{
					Mount:       p.Mountpoint,
					Device:      p.Device,
					FSType:      p.Fstype,
					TotalBytes:  u.Total,
					UsedBytes:   u.Used,
					FreeBytes:   u.Free,
					UsedPercent: clampPct(u.UsedPercent),
				})
			}
		}
	}

	// Network I/O rate calculation.
	if nio, err := gnet.IOCounters(false); err == nil && len(nio) > 0 {
		tx := nio[0].BytesSent
		rx := nio[0].BytesRecv
		snap.Network.TotalSentBytes = tx
		snap.Network.TotalRecvBytes = rx

		t.mu.Lock()
		if !t.lastNetTime.IsZero() {
			dt := now.Sub(t.lastNetTime).Seconds()
			if dt > 0.2 {
				if tx >= t.lastBytesTx {
					snap.Network.BytesSentPerSec = uint64(float64(tx-t.lastBytesTx) / dt)
				}
				if rx >= t.lastBytesRx {
					snap.Network.BytesRecvPerSec = uint64(float64(rx-t.lastBytesRx) / dt)
				}
			}
		}
		t.lastNetTime = now
		t.lastBytesTx = tx
		t.lastBytesRx = rx
		t.mu.Unlock()
	}

	// GPU polling only runs if a dedicated GPU was detected once.
	switch gpuKind {
	case gpuNvidiaSMI:
		gpus := queryNvidiaSMI()
		if len(gpus) > 0 {
			snap.HasGPU = true
			snap.GPUs = gpus
		}
	case gpuLinuxDRM:
		if g, ok := queryLinuxDRM(amdCard); ok {
			snap.HasGPU = true
			snap.GPUs = []proto.GPUTelemetry{g}
		}
	case gpuAMDROCM:
		if g, ok := queryAMDROCM(); ok {
			snap.HasGPU = true
			snap.GPUs = []proto.GPUTelemetry{g}
		}
	}

	return snap
}

func queryNvidiaSMI() []proto.GPUTelemetry {
	cmd := exec.Command("nvidia-smi",
		"--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu",
		"--format=csv,noheader,nounits",
	)
	out, err := cmd.Output()
	if err != nil {
		return nil
	}
	var gpus []proto.GPUTelemetry
	for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		if line == "" {
			continue
		}
		parts := strings.Split(line, ",")
		if len(parts) < 5 {
			continue
		}
		util, _ := strconv.ParseFloat(strings.TrimSpace(parts[1]), 64)
		usedMB, _ := strconv.ParseUint(strings.TrimSpace(parts[2]), 10, 64)
		totalMB, _ := strconv.ParseUint(strings.TrimSpace(parts[3]), 10, 64)
		tempC, _ := strconv.ParseFloat(strings.TrimSpace(parts[4]), 64)
		gpus = append(gpus, proto.GPUTelemetry{
			Name:        strings.TrimSpace(parts[0]),
			Vendor:      "NVIDIA",
			UtilPercent: clampPct(util),
			VRAMUsedMB:  usedMB,
			VRAMTotalMB: totalMB,
			TempC:       tempC,
		})
	}
	return gpus
}

func queryLinuxDRM(cardDeviceDir string) (proto.GPUTelemetry, bool) {
	utilBytes, err := os.ReadFile(filepath.Join(cardDeviceDir, "gpu_busy_percent"))
	if err != nil {
		return proto.GPUTelemetry{}, false
	}
	util, _ := strconv.ParseFloat(strings.TrimSpace(string(utilBytes)), 64)
	usedBytes, _ := readUintFile(filepath.Join(cardDeviceDir, "mem_info_vram_used"))
	totalBytes, _ := readUintFile(filepath.Join(cardDeviceDir, "mem_info_vram_total"))
	return proto.GPUTelemetry{
		Name:        "AMD GPU (DRM)",
		Vendor:      "AMD",
		UtilPercent: clampPct(util),
		VRAMUsedMB:  usedBytes / (1024 * 1024),
		VRAMTotalMB: totalBytes / (1024 * 1024),
	}, true
}

func queryAMDROCM() (proto.GPUTelemetry, bool) {
	cmd := exec.Command("rocm-smi", "--showuse", "--showmeminfo", "vram", "--showtemp", "--csv")
	out, err := cmd.Output()
	if err != nil || len(bytes.TrimSpace(out)) == 0 {
		return proto.GPUTelemetry{}, false
	}
	lines := strings.Split(strings.TrimSpace(string(out)), "\n")
	if len(lines) < 2 {
		return proto.GPUTelemetry{}, false
	}
	headers := strings.Split(lines[0], ",")
	values := strings.Split(lines[1], ",")
	g := proto.GPUTelemetry{
		Name:   "AMD ROCm GPU",
		Vendor: "AMD",
	}
	for i := 0; i < len(headers) && i < len(values); i++ {
		h := strings.ToLower(strings.TrimSpace(headers[i]))
		v := strings.TrimSpace(values[i])
		switch {
		case strings.Contains(h, "gpu use"):
			g.UtilPercent = clampPct(parseFloatClean(v))
		case strings.Contains(h, "vram total used"):
			if b, perr := strconv.ParseUint(v, 10, 64); perr == nil {
				g.VRAMUsedMB = b / (1024 * 1024)
			}
		case strings.Contains(h, "vram total memory"):
			if b, perr := strconv.ParseUint(v, 10, 64); perr == nil {
				g.VRAMTotalMB = b / (1024 * 1024)
			}
		case strings.Contains(h, "temp"):
			g.TempC = parseFloatClean(v)
		}
	}
	return g, true
}

func parseFloatClean(s string) float64 {
	s = strings.TrimSuffix(strings.TrimSpace(s), "%")
	f, _ := strconv.ParseFloat(s, 64)
	return f
}

func readUintFile(path string) (uint64, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return 0, err
	}
	return strconv.ParseUint(strings.TrimSpace(string(b)), 10, 64)
}

func clampPct(v float64) float64 {
	if v < 0 {
		return 0
	}
	if v > 100 {
		return 100
	}
	return v
}

// handleTelemetryStream sends system snapshots strictly while subscribed; mode "off" halts all polling.
func handleTelemetryStream(conn net.Conn, collector *TelemetryCollector) {
	defer conn.Close()

	mode := proto.TelemetryModeOff
	interval := 5 * time.Second
	ticker := time.NewTicker(interval)
	ticker.Stop()
	defer ticker.Stop()

	subCh := make(chan proto.TelemetrySubscribeReq, 4)
	errCh := make(chan struct{})

	go func() {
		defer close(errCh)
		for {
			f, err := proto.ReadFrame(conn, 16*1024)
			if err != nil {
				return
			}
			if f.Type == proto.MsgTelemetrySubscribe {
				var req proto.TelemetrySubscribeReq
				if f.DecodeJSON(&req) == nil {
					subCh <- req
				}
			}
		}
	}()

	for {
		select {
		case <-errCh:
			return
		case req := <-subCh:
			mode = strings.ToLower(req.Mode)
			switch mode {
			case proto.TelemetryModeOff, "":
				ticker.Stop()
			case proto.TelemetryModeMiniBar:
				ms := req.IntervalMs
				if ms < 5000 {
					ms = 5000
				}
				ticker.Reset(time.Duration(ms) * time.Millisecond)
				snap := collector.Collect(false)
				if err := proto.WriteJSONFrame(conn, proto.ChannelTelemetry, proto.MsgTelemetrySnapshot, proto.FlagNone, snap); err != nil {
					return
				}
			default: // "full"
				ms := req.IntervalMs
				if ms < 1000 {
					ms = 1500
				}
				ticker.Reset(time.Duration(ms) * time.Millisecond)
				snap := collector.Collect(true)
				if err := proto.WriteJSONFrame(conn, proto.ChannelTelemetry, proto.MsgTelemetrySnapshot, proto.FlagNone, snap); err != nil {
					return
				}
			}
		case <-ticker.C:
			if mode == proto.TelemetryModeOff || mode == "" {
				continue
			}
			includeDisks := mode == proto.TelemetryModeFull
			snap := collector.Collect(includeDisks)
			if err := proto.WriteJSONFrame(conn, proto.ChannelTelemetry, proto.MsgTelemetrySnapshot, proto.FlagNone, snap); err != nil {
				return
			}
		}
	}
}
