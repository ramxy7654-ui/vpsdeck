package proto

import (
	"fmt"
	"time"
)

// ProtocolMagic identifies VPSDeck binary streams.
var ProtocolMagic = [2]byte{'V', 'D'}

const (
	// ProtocolVersionMajor is incremented on breaking wire-protocol changes.
	ProtocolVersionMajor uint16 = 1
	// ProtocolVersionMinor is incremented on backwards-compatible additions.
	ProtocolVersionMinor uint16 = 0

	// ProtocolVersion packs major (high 16 bits) and minor (low 16 bits).
	ProtocolVersion uint32 = uint32(ProtocolVersionMajor)<<16 | uint32(ProtocolVersionMinor)

	// MinCompatibleMajor is the oldest major version accepted by this build.
	MinCompatibleMajor uint16 = 1

	// Wire & streaming limits tuned for ultra-lightweight VPS/Android memory budgets.
	FrameHeaderSize = 10
	MaxFramePayload = 16 * 1024 * 1024 // 16 MiB hard safety cap
	DefaultChunkSize = 32 * 1024       // 32 KiB streaming buffer
	MaxChunkSize     = 64 * 1024       // 64 KiB max chunk size
	MaxE2EERecordSize = 32 * 1024      // 32 KiB plaintext per AES-GCM record

	// Session persistence & keepalive defaults.
	DefaultHeartbeatInterval = 15 * time.Second
	DefaultHeartbeatTimeout  = 45 * time.Second
	SessionBufferMaxBytes    = 64 * 1024        // 64 KiB PTY replay buffer
	SessionBufferMaxAge      = 10 * time.Minute // 10-minute reconnect window
	RelayAuthMaxClockSkew    = 5 * time.Minute
)

// VersionMajor extracts the major version number from a packed version uint32.
func VersionMajor(v uint32) uint16 {
	return uint16(v >> 16)
}

// VersionMinor extracts the minor version number from a packed version uint32.
func VersionMinor(v uint32) uint16 {
	return uint16(v & 0xFFFF)
}

// FormatVersion renders a packed version uint32 as "major.minor".
func FormatVersion(v uint32) string {
	return fmt.Sprintf("%d.%d", VersionMajor(v), VersionMinor(v))
}

// VersionMismatchError is returned during handshake when peer versions are incompatible.
type VersionMismatchError struct {
	LocalVersion  uint32
	RemoteVersion uint32
	PeerRole      string
}

func (e *VersionMismatchError) Error() string {
	return fmt.Sprintf(
		"protocol version mismatch with %s: local v%s, remote v%s (update both client and host agent)",
		e.PeerRole,
		FormatVersion(e.LocalVersion),
		FormatVersion(e.RemoteVersion),
	)
}

// CheckVersionCompatibility verifies whether a remote peer's protocol version
// can interoperate with this build.
func CheckVersionCompatibility(local, remote uint32, peerRole string) error {
	remoteMajor := VersionMajor(remote)
	localMajor := VersionMajor(local)
	if remoteMajor < MinCompatibleMajor || remoteMajor != localMajor {
		return &VersionMismatchError{
			LocalVersion:  local,
			RemoteVersion: remote,
			PeerRole:      peerRole,
		}
	}
	return nil
}
