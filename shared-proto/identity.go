package proto

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"math/big"
	"net/url"
	"strings"
)

const (
	// DeviceIDDigits is the canonical length of a VPSDeck device identifier.
	DeviceIDDigits = 9
)

var (
	ErrInvalidDeviceID = errors.New("invalid device ID: expected 9 digits (e.g. 482-910-337)")
	ErrInvalidURI      = errors.New("invalid pairing URI")
)

// NormalizeDeviceID strips dashes and whitespace, validating that the result is exactly 9 ASCII digits.
func NormalizeDeviceID(raw string) (string, error) {
	var b strings.Builder
	b.Grow(DeviceIDDigits)
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		if c == '-' || c == ' ' || c == '\t' {
			continue
		}
		if c < '0' || c > '9' {
			return "", ErrInvalidDeviceID
		}
		b.WriteByte(c)
	}
	norm := b.String()
	if len(norm) != DeviceIDDigits {
		return "", ErrInvalidDeviceID
	}
	return norm, nil
}

// FormatDeviceID renders a 9-digit device ID as "XXX-XXX-XXX".
func FormatDeviceID(raw string) (string, error) {
	norm, err := NormalizeDeviceID(raw)
	if err != nil {
		return "", err
	}
	return norm[0:3] + "-" + norm[3:6] + "-" + norm[6:9], nil
}

// GenerateDeviceID generates a cryptographically random 9-digit Device ID formatted as "XXX-XXX-XXX".
// The first digit is constrained to 1-9 to avoid leading-zero confusion.
func GenerateDeviceID() (string, error) {
	const min = 100_000_000
	const span = 900_000_000
	n, err := rand.Int(rand.Reader, big.NewInt(span))
	if err != nil {
		return "", fmt.Errorf("generate device ID: %w", err)
	}
	raw := fmt.Sprintf("%09d", min+n.Int64())
	return raw[0:3] + "-" + raw[3:6] + "-" + raw[6:9], nil
}

// GenerateAccessCode generates a cryptographically random numeric PIN of the given length (default 6).
func GenerateAccessCode(length int) (string, error) {
	if length < 6 {
		length = 6
	}
	buf := make([]byte, length)
	for i := range buf {
		n, err := rand.Int(rand.Reader, big.NewInt(10))
		if err != nil {
			return "", fmt.Errorf("generate access code: %w", err)
		}
		buf[i] = byte('0' + n.Int64())
	}
	return string(buf), nil
}

// GenerateSalt creates a random 16-byte salt encoded as lowercase hex.
func GenerateSalt() (string, error) {
	var salt [16]byte
	if _, err := rand.Read(salt[:]); err != nil {
		return "", fmt.Errorf("generate salt: %w", err)
	}
	return hex.EncodeToString(salt[:]), nil
}

// HashAccessCode derives a deterministic SHA-256 digest of salt and access code.
// Both Host and Controller use this digest together with the E2EE transcript authKey
// to prove knowledge of the access code without transmitting it in plaintext.
func HashAccessCode(saltHex, code string) ([]byte, error) {
	salt, err := hex.DecodeString(saltHex)
	if err != nil || len(salt) < 8 {
		return nil, errors.New("invalid access code salt")
	}
	h := sha256.New()
	h.Write([]byte("vpsdeck-access-code-v1:"))
	h.Write(salt)
	h.Write([]byte{':'})
	h.Write([]byte(code))
	return h.Sum(nil), nil
}

// ConstantTimeEqual compares two byte slices without leaking timing information.
func ConstantTimeEqual(a, b []byte) bool {
	return subtle.ConstantTimeCompare(a, b) == 1
}

// PairingInfo represents the payload encoded inside a Host QR code URI.
type PairingInfo struct {
	DeviceID string
	Relay    string
	Direct   string
	Code     string
	HostKey  string // Optional base64url/hex pinned host identity fingerprint
}

// BuildPairingURI encodes PairingInfo as a compact "vpsdeck://pair?..." URI.
func BuildPairingURI(info PairingInfo) (string, error) {
	formattedID, err := FormatDeviceID(info.DeviceID)
	if err != nil {
		return "", err
	}
	q := url.Values{}
	q.Set("id", formattedID)
	if info.Relay != "" {
		q.Set("relay", info.Relay)
	}
	if info.Direct != "" {
		q.Set("direct", info.Direct)
	}
	if info.Code != "" {
		q.Set("code", info.Code)
	}
	if info.HostKey != "" {
		q.Set("fp", info.HostKey)
	}
	u := url.URL{
		Scheme:   "vpsdeck",
		Host:     "pair",
		RawQuery: q.Encode(),
	}
	return u.String(), nil
}

// ParsePairingURI decodes a "vpsdeck://pair?..." URI scanned from a Host QR code.
func ParsePairingURI(raw string) (PairingInfo, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Scheme != "vpsdeck" || u.Host != "pair" {
		return PairingInfo{}, ErrInvalidURI
	}
	q := u.Query()
	id, err := FormatDeviceID(q.Get("id"))
	if err != nil {
		return PairingInfo{}, fmt.Errorf("%w: %v", ErrInvalidURI, err)
	}
	return PairingInfo{
		DeviceID: id,
		Relay:    q.Get("relay"),
		Direct:   q.Get("direct"),
		Code:     q.Get("code"),
		HostKey:  q.Get("fp"),
	}, nil
}
