package main

import (
	"net"
	"sync"
	"time"

	proto "vpsdeck/shared-proto"
)

type hostSession struct {
	deviceID    string
	formattedID string
	hostname    string
	osName      string
	directAddrs []string
	hasDesktop  bool
	conn        net.Conn
	writeMu     sync.Mutex
	connectedAt time.Time
	done        chan struct{}
}

func (h *hostSession) sendJSON(msgType proto.MsgType, v any) error {
	h.writeMu.Lock()
	defer h.writeMu.Unlock()
	_ = h.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return proto.WriteJSONFrame(h.conn, proto.ChannelControl, msgType, proto.FlagNone, v)
}

func (h *hostSession) close() {
	_ = h.conn.Close()
}

type pendingPair struct {
	sessionID    string
	deviceID     string
	controllerIP string
	ctrlConn     net.Conn
	readyCh      chan net.Conn
	createdAt    time.Time
}

type activeTunnelMeta struct {
	deviceID     string
	controllerIP string
	reported     bool
}

// Registry tracks online Host Agents, pending Controller pairing requests,
// and active tunnel ownership for brute-force PIN failure reporting.
type Registry struct {
	mu            sync.RWMutex
	maxHosts      int
	maxPending    int
	hosts         map[string]*hostSession
	pending       map[string]*pendingPair
	activeTunnels map[string]*activeTunnelMeta
}

func newRegistry(maxHosts, maxPending int) *Registry {
	return &Registry{
		maxHosts:      maxHosts,
		maxPending:    maxPending,
		hosts:         make(map[string]*hostSession),
		pending:       make(map[string]*pendingPair),
		activeTunnels: make(map[string]*activeTunnelMeta),
	}
}

// RegisterHost registers or replaces a Host Agent control session.
// Returns (replacedPrevious, ok).
func (r *Registry) RegisterHost(h *hostSession) (bool, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	prev, exists := r.hosts[h.deviceID]
	if !exists && len(r.hosts) >= r.maxHosts {
		return false, false
	}
	r.hosts[h.deviceID] = h
	if exists && prev != h {
		prev.close()
		return true, true
	}
	return false, true
}

// UnregisterHost removes h only if it is still the active session for its Device ID.
func (r *Registry) UnregisterHost(h *hostSession) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if cur, ok := r.hosts[h.deviceID]; ok && cur == h {
		delete(r.hosts, h.deviceID)
	}
}

func (r *Registry) GetHost(deviceID string) (*hostSession, bool) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	h, ok := r.hosts[deviceID]
	return h, ok
}

func (r *Registry) AddPending(p *pendingPair) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.pending) >= r.maxPending {
		return false
	}
	r.pending[p.sessionID] = p
	return true
}

func (r *Registry) TakePending(sessionID, deviceID string) (*pendingPair, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	p, ok := r.pending[sessionID]
	if !ok || p.deviceID != deviceID {
		return nil, false
	}
	delete(r.pending, sessionID)
	return p, true
}

func (r *Registry) RemovePending(sessionID string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	delete(r.pending, sessionID)
}

func (r *Registry) TrackActiveTunnel(sessionID, deviceID, controllerIP string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.activeTunnels[sessionID] = &activeTunnelMeta{
		deviceID:     deviceID,
		controllerIP: controllerIP,
	}
}

func (r *Registry) UntrackActiveTunnel(sessionID string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	delete(r.activeTunnels, sessionID)
}

// ConsumeAuthReportIP returns the Controller IP for a session owned by deviceID.
// A session can only report authentication status once (prevents abuse).
func (r *Registry) ConsumeAuthReportIP(sessionID, deviceID string) (string, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	meta, ok := r.activeTunnels[sessionID]
	if !ok || meta.deviceID != deviceID || meta.reported {
		return "", false
	}
	meta.reported = true
	return meta.controllerIP, true
}

func (r *Registry) Counts() (hosts, pending, tunnels int) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return len(r.hosts), len(r.pending), len(r.activeTunnels)
}

func (r *Registry) CloseAllHosts() {
	r.mu.Lock()
	hosts := make([]*hostSession, 0, len(r.hosts))
	for _, h := range r.hosts {
		hosts = append(hosts, h)
	}
	r.hosts = make(map[string]*hostSession)
	r.mu.Unlock()

	for _, h := range hosts {
		h.close()
	}
}
