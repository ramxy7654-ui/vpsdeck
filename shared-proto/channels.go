package proto

import (
	"fmt"
	"io"
	"net"

	"github.com/hashicorp/yamux"
)

// ChannelID identifies one of the 5 logical multiplexed channels over a single E2EE tunnel.
type ChannelID uint8

const (
	ChannelControl   ChannelID = 1 // Handshake, auth, heartbeat, session resume, clipboard
	ChannelPTY       ChannelID = 2 // Interactive PTY / ConPTY terminal stream
	ChannelFileOps   ChannelID = 3 // File browser, editor atomic R/W, batch delete, chunked transfer
	ChannelDesktop   ChannelID = 4 // On-demand remote desktop frames & input events
	ChannelTelemetry ChannelID = 5 // On-demand system monitor metrics (CPU/RAM/Disk/GPU/Net)
)

// String returns a human-readable channel name.
func (c ChannelID) String() string {
	switch c {
	case ChannelControl:
		return "control"
	case ChannelPTY:
		return "pty"
	case ChannelFileOps:
		return "file_ops"
	case ChannelDesktop:
		return "desktop"
	case ChannelTelemetry:
		return "telemetry"
	default:
		return fmt.Sprintf("unknown(%d)", c)
	}
}

// IsValid reports whether c is one of the 5 supported protocol channels.
func (c ChannelID) IsValid() bool {
	return c >= ChannelControl && c <= ChannelTelemetry
}

// DefaultMuxConfig returns a yamux configuration tuned for low RAM on headless VPS
// and resilient background operation on mobile networks.
func DefaultMuxConfig() *yamux.Config {
	cfg := yamux.DefaultConfig()
	cfg.AcceptBacklog = 32
	cfg.EnableKeepAlive = true
	cfg.KeepAliveInterval = DefaultHeartbeatInterval
	cfg.ConnectionWriteTimeout = DefaultHeartbeatTimeout
	cfg.StreamOpenTimeout = DefaultHeartbeatTimeout
	cfg.StreamCloseTimeout = DefaultHeartbeatTimeout
	cfg.MaxStreamWindowSize = 256 * 1024 // 256 KiB per stream keeps memory tight
	cfg.LogOutput = io.Discard
	return cfg
}

// MuxSession wraps a yamux session with explicit 5-channel preamble framing.
type MuxSession struct {
	session *yamux.Session
}

// NewServerMux creates the Host Agent side of a multiplexed E2EE session.
func NewServerMux(conn io.ReadWriteCloser, cfg *yamux.Config) (*MuxSession, error) {
	if cfg == nil {
		cfg = DefaultMuxConfig()
	}
	s, err := yamux.Server(conn, cfg)
	if err != nil {
		return nil, fmt.Errorf("create server mux: %w", err)
	}
	return &MuxSession{session: s}, nil
}

// NewClientMux creates the Android Controller side of a multiplexed E2EE session.
func NewClientMux(conn io.ReadWriteCloser, cfg *yamux.Config) (*MuxSession, error) {
	if cfg == nil {
		cfg = DefaultMuxConfig()
	}
	s, err := yamux.Client(conn, cfg)
	if err != nil {
		return nil, fmt.Errorf("create client mux: %w", err)
	}
	return &MuxSession{session: s}, nil
}

// OpenChannel opens a new yamux stream and writes the 1-byte ChannelID preamble.
func (m *MuxSession) OpenChannel(id ChannelID) (net.Conn, error) {
	if !id.IsValid() {
		return nil, fmt.Errorf("invalid channel id: %d", id)
	}
	stream, err := m.session.OpenStream()
	if err != nil {
		return nil, err
	}
	if _, err := stream.Write([]byte{byte(id)}); err != nil {
		_ = stream.Close()
		return nil, fmt.Errorf("write channel preamble: %w", err)
	}
	return stream, nil
}

// AcceptChannel waits for an incoming stream and reads its 1-byte ChannelID preamble.
func (m *MuxSession) AcceptChannel() (ChannelID, net.Conn, error) {
	stream, err := m.session.AcceptStream()
	if err != nil {
		return 0, nil, err
	}
	var preamble [1]byte
	if _, err := io.ReadFull(stream, preamble[:]); err != nil {
		_ = stream.Close()
		return 0, nil, fmt.Errorf("read channel preamble: %w", err)
	}
	id := ChannelID(preamble[0])
	if !id.IsValid() {
		_ = stream.Close()
		return 0, nil, fmt.Errorf("invalid incoming channel id: %d", id)
	}
	return id, stream, nil
}

// Ping measures round-trip latency across the multiplexed session.
func (m *MuxSession) Ping() error {
	_, err := m.session.Ping()
	return err
}

// NumStreams returns the number of currently active streams.
func (m *MuxSession) NumStreams() int {
	return m.session.NumStreams()
}

// IsClosed reports whether the underlying yamux session is closed.
func (m *MuxSession) IsClosed() bool {
	return m.session.IsClosed()
}

// Close closes the multiplexed session and underlying connection.
func (m *MuxSession) Close() error {
	return m.session.Close()
}
