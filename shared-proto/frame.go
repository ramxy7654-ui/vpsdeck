package proto

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
)

// Frame flags carried in the 16-bit flags header field.
const (
	FlagNone       uint16 = 0
	FlagCompressed uint16 = 1 << 0
	FlagEncrypted  uint16 = 1 << 1
	FlagLastChunk  uint16 = 1 << 2
	FlagError      uint16 = 1 << 3
)

// Frame is the canonical binary envelope used across relay signaling and multiplexed channels.
// Wire layout (10-byte big-endian header):
//   [0:2]  Magic   ("VD")
//   [2]    Channel (ChannelID)
//   [3]    Type    (MsgType)
//   [4:6]  Flags   (uint16)
//   [6:10] Length  (uint32 payload length)
//   [10:]  Payload
type Frame struct {
	Channel ChannelID
	Type    MsgType
	Flags   uint16
	Payload []byte
}

var (
	ErrBadMagic      = errors.New("invalid protocol magic bytes")
	ErrFrameTooLarge = errors.New("frame payload exceeds maximum allowed size")
)

// BufferPool32K reuses 32 KiB byte slices to minimize allocations on low-RAM hosts.
var BufferPool32K = sync.Pool{
	New: func() any {
		b := make([]byte, DefaultChunkSize)
		return &b
	},
}

// AcquireBuffer32K borrows a 32 KiB buffer from the shared pool.
func AcquireBuffer32K() *[]byte {
	return BufferPool32K.Get().(*[]byte)
}

// ReleaseBuffer32K returns a 32 KiB buffer to the shared pool.
func ReleaseBuffer32K(b *[]byte) {
	if b == nil || cap(*b) < DefaultChunkSize {
		return
	}
	*b = (*b)[:DefaultChunkSize]
	BufferPool32K.Put(b)
}

// EncodeHeader serializes a frame header into dst (must be at least FrameHeaderSize bytes).
func EncodeHeader(dst []byte, ch ChannelID, msgType MsgType, flags uint16, payloadLen uint32) {
	dst[0] = ProtocolMagic[0]
	dst[1] = ProtocolMagic[1]
	dst[2] = byte(ch)
	dst[3] = byte(msgType)
	binary.BigEndian.PutUint16(dst[4:6], flags)
	binary.BigEndian.PutUint32(dst[6:10], payloadLen)
}

// WriteFrame serializes and writes a complete binary frame to w.
func WriteFrame(w io.Writer, f Frame) error {
	if len(f.Payload) > MaxFramePayload {
		return ErrFrameTooLarge
	}
	var hdr [FrameHeaderSize]byte
	EncodeHeader(hdr[:], f.Channel, f.Type, f.Flags, uint32(len(f.Payload)))

	if _, err := w.Write(hdr[:]); err != nil {
		return err
	}
	if len(f.Payload) > 0 {
		if _, err := w.Write(f.Payload); err != nil {
			return err
		}
	}
	return nil
}

// ReadFrame reads a single binary frame from r, enforcing maxPayload (defaults to MaxFramePayload when 0).
func ReadFrame(r io.Reader, maxPayload uint32) (Frame, error) {
	if maxPayload == 0 || maxPayload > MaxFramePayload {
		maxPayload = MaxFramePayload
	}
	var hdr [FrameHeaderSize]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Frame{}, err
	}
	if hdr[0] != ProtocolMagic[0] || hdr[1] != ProtocolMagic[1] {
		return Frame{}, ErrBadMagic
	}
	payloadLen := binary.BigEndian.Uint32(hdr[6:10])
	if payloadLen > maxPayload {
		return Frame{}, fmt.Errorf("%w: %d > %d", ErrFrameTooLarge, payloadLen, maxPayload)
	}

	var payload []byte
	if payloadLen > 0 {
		payload = make([]byte, payloadLen)
		if _, err := io.ReadFull(r, payload); err != nil {
			return Frame{}, err
		}
	}
	return Frame{
		Channel: ChannelID(hdr[2]),
		Type:    MsgType(hdr[3]),
		Flags:   binary.BigEndian.Uint16(hdr[4:6]),
		Payload: payload,
	}, nil
}

// WriteJSONFrame JSON-encodes v into a binary Frame and writes it to w.
func WriteJSONFrame(w io.Writer, ch ChannelID, msgType MsgType, flags uint16, v any) error {
	data, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("marshal frame payload: %w", err)
	}
	return WriteFrame(w, Frame{
		Channel: ch,
		Type:    msgType,
		Flags:   flags,
		Payload: data,
	})
}

// DecodeJSON unmarshals a frame's JSON payload into dst.
func (f Frame) DecodeJSON(dst any) error {
	if len(f.Payload) == 0 {
		return errors.New("empty frame payload")
	}
	return json.Unmarshal(f.Payload, dst)
}
