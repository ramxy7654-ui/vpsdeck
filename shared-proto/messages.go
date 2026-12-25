package proto

// --- Control Channel ---

// AuthRequest is sent inside the E2EE tunnel to verify the Access Code / PIN.
type AuthRequest struct {
	ClientName string `json:"client_name,omitempty"`
	ClientOS   string `json:"client_os,omitempty"`
	CodeProof  string `json:"code_proof"` // Hex HMAC-SHA256 from ComputeAccessCodeProof
	ResumeID   string `json:"resume_id,omitempty"`
	LastPTYSeq uint64 `json:"last_pty_seq,omitempty"`
}

// AuthResponse confirms session authentication and advertises Host capabilities.
type AuthResponse struct {
	OK            bool   `json:"ok"`
	SessionToken  string `json:"session_token,omitempty"`
	Hostname      string `json:"hostname,omitempty"`
	OS            string `json:"os,omitempty"`
	Arch          string `json:"arch,omitempty"`
	IsRoot        bool   `json:"is_root,omitempty"`
	HasDesktop    bool   `json:"has_desktop,omitempty"`
	IsHeadless    bool   `json:"is_headless,omitempty"`
	CodeSalt      string `json:"code_salt,omitempty"`
	ErrorCode     string `json:"code,omitempty"`
	ErrorMessage  string `json:"err,omitempty"`
	Resumed       bool   `json:"resumed,omitempty"`
	ServerVersion uint32 `json:"server_version"`
}

// Heartbeat keeps background mobile sessions alive with minimal data usage.
type Heartbeat struct {
	Timestamp int64 `json:"ts"`
	Seq       uint64 `json:"seq"`
}

// ClipboardSync synchronizes plain-text clipboard contents bidirectionally.
type ClipboardSync struct {
	Text string `json:"text"`
}

// ErrorPayload reports a structured channel error without dropping the whole tunnel.
type ErrorPayload struct {
	Code    string `json:"code"`
	Message string `json:"msg"`
}

// --- PTY Channel ---

// PTYOpenReq spawns an interactive root/admin shell session.
type PTYOpenReq struct {
	SessionID string `json:"sid"`
	Shell     string `json:"shell,omitempty"`
	Term      string `json:"term,omitempty"`
	Cols      uint16 `json:"cols"`
	Rows      uint16 `json:"rows"`
	ResumeSeq uint64 `json:"resume_seq,omitempty"`
}

// PTYResize updates terminal window dimensions.
type PTYResize struct {
	Cols uint16 `json:"cols"`
	Rows uint16 `json:"rows"`
}

// PTYSignal sends a POSIX signal (e.g. INT, TERM, HUP, KILL) to the PTY process group.
type PTYSignal struct {
	Signal string `json:"sig"`
}

// --- File Ops Channel ---

type FileEntry struct {
	Name       string `json:"name"`
	Path       string `json:"path"`
	IsDir      bool   `json:"is_dir"`
	IsSymlink  bool   `json:"is_symlink,omitempty"`
	LinkTarget string `json:"link_target,omitempty"`
	Size       int64  `json:"size"`
	Mode       string `json:"mode"`
	ModeOctal  uint32 `json:"mode_octal"`
	ModTime    int64  `json:"mtime"`
	Owner      string `json:"owner,omitempty"`
	Group      string `json:"group,omitempty"`
}

type FileListReq struct {
	Path       string `json:"path"`
	ShowHidden bool   `json:"show_hidden"`
	Query      string `json:"query,omitempty"`
}

type FileListResp struct {
	Path    string      `json:"path"`
	Parent  string      `json:"parent,omitempty"`
	Roots   []string    `json:"roots,omitempty"`
	Entries []FileEntry `json:"entries"`
}

type FileMkdirReq struct {
	Path string `json:"path"`
	Mode uint32 `json:"mode,omitempty"`
}

type FileRenameReq struct {
	OldPath string `json:"old_path"`
	NewPath string `json:"new_path"`
}

type FileCopyMoveReq struct {
	SrcPaths  []string `json:"src_paths"`
	DestDir   string   `json:"dest_dir"`
	Move      bool     `json:"move"`
	Overwrite bool     `json:"overwrite"`
}

type FileChmodReq struct {
	Path      string `json:"path"`
	ModeOctal uint32 `json:"mode_octal"`
	Recursive bool   `json:"recursive,omitempty"`
}

type FileDeleteReq struct {
	Paths     []string `json:"paths"`
	Recursive bool     `json:"recursive"`
}

type FileDeleteResp struct {
	Deleted []string          `json:"deleted"`
	Failed  map[string]string `json:"failed,omitempty"`
}

type FileReadReq struct {
	Path     string `json:"path"`
	MaxBytes int64  `json:"max_bytes,omitempty"`
}

type FileReadResp struct {
	Path     string `json:"path"`
	Content  []byte `json:"content"`
	Size     int64  `json:"size"`
	Mode     uint32 `json:"mode_octal"`
	ModTime  int64  `json:"mtime"`
	IsBinary bool   `json:"is_binary,omitempty"`
	SHA256   string `json:"sha256,omitempty"`
}

type FileWriteReq struct {
	Path       string `json:"path"`
	Content    []byte `json:"content"`
	Mode       uint32 `json:"mode_octal,omitempty"`
	Atomic     bool   `json:"atomic"`
	ExpectedMT int64  `json:"expected_mtime,omitempty"`
}

type FileOpResult struct {
	OK      bool   `json:"ok"`
	Path    string `json:"path,omitempty"`
	ModTime int64  `json:"mtime,omitempty"`
	Size    int64  `json:"size,omitempty"`
	Error   string `json:"err,omitempty"`
}

type FileTransferStart struct {
	TransferID string `json:"tid"`
	Direction  string `json:"dir"` // "upload" | "download"
	RemotePath string `json:"path"`
	Size       int64  `json:"size"`
	Offset     int64  `json:"offset,omitempty"` // Resume offset
	Conflict   string `json:"conflict,omitempty"` // "overwrite" | "rename" | "skip"
	Mode       uint32 `json:"mode_octal,omitempty"`
}

type FileTransferAck struct {
	TransferID   string `json:"tid"`
	OK           bool   `json:"ok"`
	ResolvedPath string `json:"resolved_path,omitempty"`
	Offset       int64  `json:"offset,omitempty"`
	Size         int64  `json:"size,omitempty"`
	ChunkSize    int    `json:"chunk_size,omitempty"`
	Error        string `json:"err,omitempty"`
}

// --- Desktop Channel (On-Demand) ---

type DesktopStartReq struct {
	MaxWidth   int  `json:"max_width"`  // Default 1280 (720p)
	MaxHeight  int  `json:"max_height"` // Default 720
	TargetFPS  int  `json:"fps"`        // Adaptive cap, e.g. 15-30
	Quality    int  `json:"quality"`    // JPEG/WebP quality 1-100
	EnableXvfb bool `json:"enable_xvfb,omitempty"`
}

type DesktopStatus struct {
	Available  bool   `json:"available"`
	Headless   bool   `json:"headless"`
	XvfbActive bool   `json:"xvfb_active,omitempty"`
	Width      int    `json:"width,omitempty"`
	Height     int    `json:"height,omitempty"`
	Backend    string `json:"backend,omitempty"` // "x11", "wayland", "dxgi", "cg", "xvfb", "none"
	Message    string `json:"msg,omitempty"`
}

type DesktopFrameHeader struct {
	Seq        uint64 `json:"seq"`
	IsFull     bool   `json:"full"`
	X          int    `json:"x"`
	Y          int    `json:"y"`
	W          int    `json:"w"`
	H          int    `json:"h"`
	ScreenW    int    `json:"sw"`
	ScreenH    int    `json:"sh"`
	Codec      string `json:"codec"` // "jpeg"
	PayloadLen int    `json:"len"`
}

type MouseEvent struct {
	Action string `json:"action"` // "move" | "down" | "up" | "click" | "wheel"
	Button int    `json:"button"` // 0=left, 1=middle, 2=right
	X      int    `json:"x"`
	Y      int    `json:"y"`
	DeltaY int    `json:"dy,omitempty"`
}

type KeyEvent struct {
	Action string `json:"action"` // "down" | "up" | "tap" | "text"
	Key    string `json:"key"`
	Code   int    `json:"code,omitempty"`
	Ctrl   bool   `json:"ctrl,omitempty"`
	Alt    bool   `json:"alt,omitempty"`
	Shift  bool   `json:"shift,omitempty"`
	Meta   bool   `json:"meta,omitempty"`
}

// --- Telemetry Channel (On-Demand) ---

const (
	TelemetryModeOff     = "off"
	TelemetryModeMiniBar = "minibar" // 5-10s slow interval
	TelemetryModeFull    = "full"    // Active Monitor tab
)

type TelemetrySubscribeReq struct {
	Mode       string `json:"mode"`
	IntervalMs int    `json:"interval_ms"`
}

type CPUTelemetry struct {
	Model        string  `json:"model"`
	PhysicalCore int     `json:"cores"`
	LogicalCore  int     `json:"threads"`
	UsedPercent  float64 `json:"used_pct"`
	FreePercent  float64 `json:"free_pct"`
	Load1        float64 `json:"load1"`
	Load5        float64 `json:"load5"`
	Load15       float64 `json:"load15"`
	TempC        float64 `json:"temp_c,omitempty"`
}

type MemoryTelemetry struct {
	TotalBytes     uint64  `json:"total"`
	UsedBytes      uint64  `json:"used"`
	AvailableBytes uint64  `json:"available"`
	UsedPercent    float64 `json:"used_pct"`
	SwapTotalBytes uint64  `json:"swap_total"`
	SwapUsedBytes  uint64  `json:"swap_used"`
	SwapFreeBytes  uint64  `json:"swap_free"`
}

type DiskTelemetry struct {
	Mount       string  `json:"mount"`
	Device      string  `json:"device"`
	FSType      string  `json:"fstype"`
	TotalBytes  uint64  `json:"total"`
	UsedBytes   uint64  `json:"used"`
	FreeBytes   uint64  `json:"free"`
	UsedPercent float64 `json:"used_pct"`
}

type GPUTelemetry struct {
	Name          string  `json:"name"`
	Vendor        string  `json:"vendor"`
	UtilPercent   float64 `json:"util_pct"`
	VRAMUsedMB    uint64  `json:"vram_used_mb"`
	VRAMTotalMB   uint64  `json:"vram_total_mb"`
	TempC         float64 `json:"temp_c,omitempty"`
}

type NetTelemetry struct {
	BytesSentPerSec uint64 `json:"tx_bps"`
	BytesRecvPerSec uint64 `json:"rx_bps"`
	TotalSentBytes  uint64 `json:"tx_total"`
	TotalRecvBytes  uint64 `json:"rx_total"`
}

type TelemetrySnapshot struct {
	TimestampMs int64           `json:"ts"`
	OS          string          `json:"os"`
	Kernel      string          `json:"kernel"`
	Arch        string          `json:"arch"`
	Hostname    string          `json:"hostname"`
	UptimeSec   uint64          `json:"uptime_sec"`
	CPU         CPUTelemetry    `json:"cpu"`
	Memory      MemoryTelemetry `json:"memory"`
	Disks       []DiskTelemetry `json:"disks,omitempty"`
	GPUs        []GPUTelemetry  `json:"gpus,omitempty"`
	HasGPU      bool            `json:"has_gpu"`
	Network     NetTelemetry    `json:"net"`
}
