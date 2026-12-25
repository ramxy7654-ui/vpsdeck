package proto

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"time"
)

// MsgType identifies message payloads carried inside a Frame.
type MsgType uint8

// Relay signaling messages (ChannelControl).
const (
	MsgRelayRegister    MsgType = 0x01 // Host -> Relay
	MsgRelayRegisterAck MsgType = 0x02 // Relay -> Host
	MsgRelayConnect     MsgType = 0x03 // Controller -> Relay
	MsgRelayConnectAck  MsgType = 0x04 // Relay -> Controller
	MsgRelayIncoming    MsgType = 0x05 // Relay -> Host (new tunnel request)
	MsgRelayAccept      MsgType = 0x06 // Host -> Relay (dedicated tunnel socket)
	MsgRelayTunnelReady MsgType = 0x07 // Relay -> both (raw E2EE splice begins)
	MsgRelayPing        MsgType = 0x08 // Keepalive ping
	MsgRelayPong        MsgType = 0x09 // Keepalive pong
	MsgRelayError       MsgType = 0x0A // Structured error
	MsgRelayAuthReport  MsgType = 0x0B // Host -> Relay (report failed PIN auth for brute-force ban)
)

// Multiplexed application message types.
const (
	// Control channel (0x20-0x2F)
	MsgCtrlAuthReq      MsgType = 0x20
	MsgCtrlAuthResp     MsgType = 0x21
	MsgCtrlHeartbeat    MsgType = 0x22
	MsgCtrlResumeReq    MsgType = 0x23
	MsgCtrlResumeResp   MsgType = 0x24
	MsgCtrlClipboard    MsgType = 0x25
	MsgCtrlError        MsgType = 0x2F

	// PTY channel (0x30-0x3F)
	MsgPTYOpen   MsgType = 0x30
	MsgPTYData   MsgType = 0x31
	MsgPTYResize MsgType = 0x32
	MsgPTYSignal MsgType = 0x33
	MsgPTYClose  MsgType = 0x34

	// File Ops channel (0x40-0x5F)
	MsgFileListReq       MsgType = 0x40
	MsgFileListResp      MsgType = 0x41
	MsgFileStatReq       MsgType = 0x42
	MsgFileStatResp      MsgType = 0x43
	MsgFileMkdirReq      MsgType = 0x44
	MsgFileRenameReq     MsgType = 0x45
	MsgFileCopyMoveReq   MsgType = 0x46
	MsgFileChmodReq      MsgType = 0x47
	MsgFileDeleteReq     MsgType = 0x48
	MsgFileDeleteResp    MsgType = 0x49
	MsgFileReadReq       MsgType = 0x4A
	MsgFileReadResp      MsgType = 0x4B
	MsgFileWriteReq      MsgType = 0x4C
	MsgFileWriteResp     MsgType = 0x4D
	MsgFileTransferStart MsgType = 0x4E
	MsgFileTransferAck   MsgType = 0x4F
	MsgFileTransferChunk MsgType = 0x50
	MsgFileTransferDone  MsgType = 0x51
	MsgFileTransferAbort MsgType = 0x52
	MsgFileOpResult      MsgType = 0x5F

	// Desktop channel (0x60-0x6F)
	MsgDesktopStart  MsgType = 0x60
	MsgDesktopStop   MsgType = 0x61
	MsgDesktopStatus MsgType = 0x62
	MsgDesktopFrame  MsgType = 0x63
	MsgDesktopMouse  MsgType = 0x64
	MsgDesktopKey    MsgType = 0x65

	// Telemetry channel (0x70-0x7F)
	MsgTelemetrySubscribe MsgType = 0x70
	MsgTelemetrySnapshot  MsgType = 0x71
)

// Relay error codes for programmatic client handling.
const (
	ErrCodeNone             = ""
	ErrCodeVersionMismatch  = "VERSION_MISMATCH"
	ErrCodeUnauthorized     = "UNAUTHORIZED"
	ErrCodeRateLimited      = "RATE_LIMITED"
	ErrCodeBanned           = "BANNED"
	ErrCodeHostOffline      = "HOST_OFFLINE"
	ErrCodeInvalidDeviceID  = "INVALID_DEVICE_ID"
	ErrCodeInvalidSession   = "INVALID_SESSION"
	ErrCodePairTimeout      = "PAIR_TIMEOUT"
	ErrCodeServerFull       = "SERVER_FULL"
	ErrCodeBadRequest       = "BAD_REQUEST"
	ErrCodeClockSkew        = "CLOCK_SKEW"
	ErrCodeReplayDetected   = "REPLAY_DETECTED"
)

// RelayRegister is sent by a Host Agent to register its 9-digit Device ID on the Relay Server.
type RelayRegister struct {
	ProtocolVersion uint32   `json:"v"`
	DeviceID        string   `json:"id"`
	Timestamp       int64    `json:"ts"`
	AuthNonce       string   `json:"nonce"`
	AuthProof       string   `json:"proof"`
	Hostname        string   `json:"host,omitempty"`
	OS              string   `json:"os,omitempty"`
	DirectAddrs     []string `json:"direct,omitempty"`
	HasDesktop      bool     `json:"desktop,omitempty"`
}

// RelayRegisterAck acknowledges Host registration.
type RelayRegisterAck struct {
	OK              bool   `json:"ok"`
	ProtocolVersion uint32 `json:"v"`
	DeviceID        string `json:"id,omitempty"`
	HeartbeatSec    int    `json:"hb,omitempty"`
	ErrorCode       string `json:"code,omitempty"`
	ErrorMessage    string `json:"err,omitempty"`
}

// RelayConnect is sent by a Controller to initiate a relayed E2EE tunnel to a target Device ID.
type RelayConnect struct {
	ProtocolVersion uint32 `json:"v"`
	TargetDeviceID  string `json:"id"`
	Timestamp       int64  `json:"ts"`
	AuthNonce       string `json:"nonce"`
	AuthProof       string `json:"proof"`
	PreferDirect    bool   `json:"prefer_direct,omitempty"`
}

// RelayConnectAck responds to a Controller connection attempt before tunneling starts.
type RelayConnectAck struct {
	OK              bool     `json:"ok"`
	ProtocolVersion uint32   `json:"v"`
	SessionID       string   `json:"sid,omitempty"`
	DirectAddrs     []string `json:"direct,omitempty"`
	ErrorCode       string   `json:"code,omitempty"`
	ErrorMessage    string   `json:"err,omitempty"`
}

// RelayIncoming notifies a registered Host Agent that a Controller wants a tunnel.
type RelayIncoming struct {
	SessionID       string `json:"sid"`
	ProtocolVersion uint32 `json:"v"`
	PeerIP          string `json:"peer_ip,omitempty"`
}

// RelayAccept is sent by a Host Agent on a dedicated second socket to pair with SessionID.
type RelayAccept struct {
	ProtocolVersion uint32 `json:"v"`
	DeviceID        string `json:"id"`
	SessionID       string `json:"sid"`
	Timestamp       int64  `json:"ts"`
	AuthNonce       string `json:"nonce"`
	AuthProof       string `json:"proof"`
}

// RelayTunnelReady signals both peers that zero-copy E2EE byte forwarding has started.
type RelayTunnelReady struct {
	SessionID string `json:"sid"`
	OK        bool   `json:"ok"`
}

// RelayAuthReport lets a Host Agent notify the Relay of failed E2EE Access Code/PIN attempts
// so the Relay can rate-limit and temporarily ban brute-force Controller IPs without ever seeing the PIN.
type RelayAuthReport struct {
	SessionID string `json:"sid"`
	Success   bool   `json:"ok"`
	Reason    string `json:"reason,omitempty"`
}

// RelayError carries a structured protocol/relay error message.
type RelayError struct {
	ProtocolVersion uint32 `json:"v"`
	Code            string `json:"code"`
	Message         string `json:"msg"`
	RetryAfterSec   int    `json:"retry_after,omitempty"`
}

// NewAuthNonce returns a random 16-byte nonce encoded as lowercase hex.
func NewAuthNonce() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", fmt.Errorf("generate auth nonce: %w", err)
	}
	return hex.EncodeToString(b[:]), nil
}

// NewSessionID returns a random 16-byte tunnel session identifier encoded as lowercase hex.
func NewSessionID() (string, error) {
	return NewAuthNonce()
}

// ComputeRelayAuthProof computes an HMAC-SHA256 proof binding the Relay Secret Key,
// role ("register"|"connect"|"accept"), normalized deviceID, timestamp, and random nonce.
// This ensures the Relay Secret Key is never transmitted in plaintext over the wire.
func ComputeRelayAuthProof(secret, role, deviceID string, ts int64, nonce string) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte("vpsdeck-relay-auth-v1\x00"))
	mac.Write([]byte(role))
	mac.Write([]byte{0})
	mac.Write([]byte(deviceID))
	mac.Write([]byte{0})
	var tsBuf [8]byte
	binary.BigEndian.PutUint64(tsBuf[:], uint64(ts))
	mac.Write(tsBuf[:])
	mac.Write([]byte{0})
	mac.Write([]byte(nonce))
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifyRelayAuthProof validates timestamp skew and checks the HMAC proof in constant time.
func VerifyRelayAuthProof(secret, role, deviceID string, ts int64, nonce, proofHex string, now time.Time) (bool, string) {
	if len(nonce) < 16 || len(nonce) > 128 {
		return false, ErrCodeBadRequest
	}
	reqTime := time.Unix(ts, 0)
	diff := now.Sub(reqTime)
	if diff < 0 {
		diff = -diff
	}
	if diff > RelayAuthMaxClockSkew {
		return false, ErrCodeClockSkew
	}
	got, err := hex.DecodeString(proofHex)
	if err != nil {
		return false, ErrCodeUnauthorized
	}
	expectedHex := ComputeRelayAuthProof(secret, role, deviceID, ts, nonce)
	expected, _ := hex.DecodeString(expectedHex)
	if !ConstantTimeEqual(got, expected) {
		return false, ErrCodeUnauthorized
	}
	return true, ErrCodeNone
}
