package main

import (
	"fmt"
	"sync"
	"time"

	proto "vpsdeck/shared-proto"
)

// RingBuffer stores up to maxBytes (64 KiB default) of recent PTY output
// indexed by a monotonically increasing byte sequence number.
// Allows silent mobile network handoffs (Wi-Fi <-> 4G/5G) without dropping terminal state.
type RingBuffer struct {
	mu      sync.Mutex
	buf     []byte
	maxSize int
	baseSeq uint64 // Sequence number of buf[0]
	nextSeq uint64 // Sequence number of the next byte to be written
	updated time.Time
}

func NewRingBuffer(maxSize int) *RingBuffer {
	if maxSize <= 0 {
		maxSize = proto.SessionBufferMaxBytes
	}
	return &RingBuffer{
		buf:     make([]byte, 0, min(maxSize, 4096)),
		maxSize: maxSize,
		updated: time.Now(),
	}
}

// Write appends PTY output bytes to the ring buffer and returns the new end sequence number.
func (r *RingBuffer) Write(p []byte) uint64 {
	if len(p) == 0 {
		r.mu.Lock()
		seq := r.nextSeq
		r.mu.Unlock()
		return seq
	}
	r.mu.Lock()
	defer r.mu.Unlock()

	r.updated = time.Now()
	if len(p) >= r.maxSize {
		tail := p[len(p)-r.maxSize:]
		if cap(r.buf) < r.maxSize {
			r.buf = make([]byte, r.maxSize)
		} else {
			r.buf = r.buf[:r.maxSize]
		}
		copy(r.buf, tail)
		r.nextSeq += uint64(len(p))
		r.baseSeq = r.nextSeq - uint64(r.maxSize)
		return r.nextSeq
	}

	overflow := len(r.buf) + len(p) - r.maxSize
	if overflow > 0 {
		remaining := copy(r.buf, r.buf[overflow:])
		r.buf = r.buf[:remaining]
		r.baseSeq += uint64(overflow)
	}
	r.buf = append(r.buf, p...)
	r.nextSeq += uint64(len(p))
	return r.nextSeq
}

// ReadSince returns missed bytes starting at fromSeq (or the oldest retained bytes if truncated).
func (r *RingBuffer) ReadSince(fromSeq uint64) (data []byte, actualStart uint64, endSeq uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()

	endSeq = r.nextSeq
	if fromSeq >= r.nextSeq || len(r.buf) == 0 {
		return nil, r.nextSeq, endSeq
	}
	if fromSeq < r.baseSeq {
		fromSeq = r.baseSeq
	}
	offset := int(fromSeq - r.baseSeq)
	if offset >= len(r.buf) {
		return nil, r.nextSeq, endSeq
	}
	out := make([]byte, len(r.buf)-offset)
	copy(out, r.buf[offset:])
	return out, fromSeq, endSeq
}

func (r *RingBuffer) LastSeq() uint64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.nextSeq
}

func (r *RingBuffer) LastUpdated() time.Time {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.updated
}

// PTYSessionManager retains detached PTY sessions for up to 10 minutes (SessionBufferMaxAge)
// so mobile reconnects resume seamlessly.
type PTYSessionManager struct {
	mu       sync.Mutex
	sessions map[string]*ManagedPTY
	maxAge   time.Duration
}

// ManagedPTY wraps a platform-specific interactive PTY/ConPTY process and its 64 KiB persistence buffer.
type ManagedPTY struct {
	id         string
	shell      platformPTY
	history    *RingBuffer
	writeMu    sync.Mutex
	clientMu   sync.Mutex
	clientSink func(seq uint64, data []byte) error
	detachedAt time.Time
	closed     bool
	closeOnce  sync.Once
	done       chan struct{}
}

func NewPTYSessionManager() *PTYSessionManager {
	return &PTYSessionManager{
		sessions: make(map[string]*ManagedPTY),
		maxAge:   proto.SessionBufferMaxAge,
	}
}

func (m *PTYSessionManager) GetOrCreate(sid string, req proto.PTYOpenReq, autoSudo bool) (*ManagedPTY, bool, error) {
	m.mu.Lock()
	if existing, ok := m.sessions[sid]; ok && !existing.isClosed() {
		m.mu.Unlock()
		return existing, true, nil
	}
	m.mu.Unlock()

	if sid == "" {
		sid = "pty-" + randomHex(8)
	}
	sh, err := startPlatformPTY(req.Shell, req.Term, req.Cols, req.Rows, autoSudo)
	if err != nil {
		return nil, false, fmt.Errorf("start PTY: %w", err)
	}

	mp := &ManagedPTY{
		id:      sid,
		shell:   sh,
		history: NewRingBuffer(proto.SessionBufferMaxBytes),
		done:    make(chan struct{}),
	}

	m.mu.Lock()
	m.sessions[sid] = mp
	m.mu.Unlock()

	go mp.pumpOutput(func() {
		m.mu.Lock()
		if cur, ok := m.sessions[sid]; ok && cur == mp {
			delete(m.sessions, sid)
		}
		m.mu.Unlock()
	})
	return mp, false, nil
}

func (m *PTYSessionManager) CleanupExpired() {
	now := time.Now()
	var expired []*ManagedPTY
	m.mu.Lock()
	for id, mp := range m.sessions {
		mp.clientMu.Lock()
		detached := mp.clientSink == nil && !mp.detachedAt.IsZero() && now.Sub(mp.detachedAt) > m.maxAge
		mp.clientMu.Unlock()
		if detached || mp.isClosed() {
			expired = append(expired, mp)
			delete(m.sessions, id)
		}
	}
	m.mu.Unlock()

	for _, mp := range expired {
		mp.Close()
	}
}

func (m *PTYSessionManager) CloseAll() {
	m.mu.Lock()
	all := make([]*ManagedPTY, 0, len(m.sessions))
	for _, mp := range m.sessions {
		all = append(all, mp)
	}
	m.sessions = make(map[string]*ManagedPTY)
	m.mu.Unlock()

	for _, mp := range all {
		mp.Close()
	}
}

func (p *ManagedPTY) pumpOutput(onExit func()) {
	defer func() {
		p.Close()
		onExit()
	}()
	buf := make([]byte, 4096)
	for {
		n, err := p.shell.Read(buf)
		if n > 0 {
			chunk := buf[:n]
			seq := p.history.Write(chunk)
			p.clientMu.Lock()
			sink := p.clientSink
			p.clientMu.Unlock()
			if sink != nil {
				if serr := sink(seq, chunk); serr != nil {
					p.Detach()
				}
			}
		}
		if err != nil {
			return
		}
	}
}

func (p *ManagedPTY) Attach(resumeSeq uint64, sink func(seq uint64, data []byte) error) error {
	p.clientMu.Lock()
	p.clientSink = sink
	p.detachedAt = time.Time{}
	p.clientMu.Unlock()

	// Replay missed output from the 64 KiB persistence buffer.
	if missed, _, endSeq := p.history.ReadSince(resumeSeq); len(missed) > 0 {
		if err := sink(endSeq, missed); err != nil {
			p.Detach()
			return err
		}
	}
	return nil
}

func (p *ManagedPTY) Detach() {
	p.clientMu.Lock()
	p.clientSink = nil
	p.detachedAt = time.Now()
	p.clientMu.Unlock()
}

func (p *ManagedPTY) WriteInput(data []byte) error {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_, err := p.shell.Write(data)
	return err
}

func (p *ManagedPTY) Resize(cols, rows uint16) error {
	if cols == 0 || rows == 0 {
		return nil
	}
	return p.shell.Resize(cols, rows)
}

func (p *ManagedPTY) Signal(sig string) error {
	return p.shell.Signal(sig)
}

func (p *ManagedPTY) isClosed() bool {
	select {
	case <-p.done:
		return true
	default:
		return false
	}
}

func (p *ManagedPTY) Close() {
	p.closeOnce.Do(func() {
		p.closed = true
		close(p.done)
		_ = p.shell.Close()
	})
}
