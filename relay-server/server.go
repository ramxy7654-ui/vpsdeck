package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	proto "vpsdeck/shared-proto"
)

const maxSignalPayload = 16 * 1024 // 16 KiB max relay signaling frame

// Server is the ultra-lightweight VPSDeck Rendezvous & E2EE Relay Server.
type Server struct {
	cfg      Config
	logger   *slog.Logger
	limiter  *RateLimiter
	registry *Registry

	ln        net.Listener
	healthSrv *http.Server
	wg        sync.WaitGroup

	activeTunnels atomic.Int64
	bytesRelayed  atomic.Uint64
	totalTunnels  atomic.Uint64
	startedAt     time.Time
}

func NewServer(cfg Config, logger *slog.Logger) (*Server, error) {
	if logger == nil {
		logger = slog.Default()
	}
	limiter, err := newRateLimiter(cfg)
	if err != nil {
		return nil, fmt.Errorf("init rate limiter: %w", err)
	}
	return &Server{
		cfg:       cfg,
		logger:    logger,
		limiter:   limiter,
		registry:  newRegistry(cfg.MaxHosts, cfg.MaxPending),
		startedAt: time.Now(),
	}, nil
}

// Start binds the listener (and optional /healthz server) and begins serving until ctx is canceled.
func (s *Server) Start(ctx context.Context) error {
	ln, err := s.listen()
	if err != nil {
		return err
	}
	s.ln = ln
	s.logger.Info("relay server listening",
		"addr", ln.Addr().String(),
		"protocol", "v"+proto.FormatVersion(proto.ProtocolVersion),
		"tls", s.cfg.TLSCertFile != "",
		"max_hosts", s.cfg.MaxHosts,
		"max_tunnels", s.cfg.MaxTunnels,
	)

	if s.cfg.HealthListenAddr != "" {
		s.startHealthServer()
	}

	cleanupDone := make(chan struct{})
	go func() {
		defer close(cleanupDone)
		ticker := time.NewTicker(2 * time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				s.limiter.Cleanup()
			}
		}
	}()

	go func() {
		<-ctx.Done()
		s.Shutdown()
	}()

	for {
		conn, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) || ctx.Err() != nil {
				break
			}
			s.logger.Warn("accept error", "err", err)
			continue
		}

		ip := extractIP(conn.RemoteAddr())
		if ok, reason, retryAfter := s.limiter.AllowConnection(ip); !ok {
			code := proto.ErrCodeRateLimited
			if reason == "banned" {
				code = proto.ErrCodeBanned
			}
			_ = conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
			_ = writeRelayError(conn, code, fmt.Sprintf("connection rejected (%s); retry in %ds", reason, retryAfter), retryAfter)
			_ = conn.Close()
			s.logger.Debug("connection throttled", "ip", ip, "reason", reason, "retry_s", retryAfter)
			continue
		}

		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			s.handleConn(conn, ip)
		}()
	}

	<-cleanupDone
	s.wg.Wait()
	return nil
}

// Addr returns the bound listener address (useful for tests binding :0).
func (s *Server) Addr() string {
	if s.ln == nil {
		return ""
	}
	return s.ln.Addr().String()
}

// Shutdown gracefully closes listeners and active host control sessions.
func (s *Server) Shutdown() {
	if s.ln != nil {
		_ = s.ln.Close()
	}
	s.registry.CloseAllHosts()
	if s.healthSrv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = s.healthSrv.Shutdown(ctx)
	}
}

func (s *Server) listen() (net.Listener, error) {
	if s.cfg.TLSCertFile == "" {
		return net.Listen("tcp", s.cfg.ListenAddr)
	}
	cert, err := tls.LoadX509KeyPair(s.cfg.TLSCertFile, s.cfg.TLSKeyFile)
	if err != nil {
		return nil, fmt.Errorf("load TLS key pair: %w", err)
	}
	tlsCfg := &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS13,
	}
	return tls.Listen("tcp", s.cfg.ListenAddr, tlsCfg)
}

func (s *Server) startHealthServer() {
	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) {
		hosts, pending, _ := s.registry.Counts()
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status":         "ok",
			"protocol":       proto.FormatVersion(proto.ProtocolVersion),
			"uptime_sec":     int64(time.Since(s.startedAt).Seconds()),
			"hosts_online":   hosts,
			"pending_pairs":  pending,
			"active_tunnels": s.activeTunnels.Load(),
			"total_tunnels":  s.totalTunnels.Load(),
			"bytes_relayed":  s.bytesRelayed.Load(),
			"banned_ips":     s.limiter.BannedCount(),
		})
	})
	s.healthSrv = &http.Server{
		Addr:              s.cfg.HealthListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 3 * time.Second,
	}
	go func() {
		s.logger.Info("health endpoint listening", "addr", s.cfg.HealthListenAddr)
		if err := s.healthSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			s.logger.Warn("health server stopped", "err", err)
		}
	}()
}

func (s *Server) handleConn(conn net.Conn, ip string) {
	defer func() {
		// Safety close; hijacked connections are explicitly handled inside handlers.
		_ = conn.Close()
	}()

	_ = conn.SetDeadline(time.Now().Add(s.cfg.SignalTimeout))
	frame, err := proto.ReadFrame(conn, maxSignalPayload)
	if err != nil {
		return
	}
	if frame.Channel != proto.ChannelControl {
		_ = writeRelayError(conn, proto.ErrCodeBadRequest, "expected control channel signaling frame", 0)
		return
	}

	switch frame.Type {
	case proto.MsgRelayRegister:
		s.handleHostRegister(conn, ip, frame)
	case proto.MsgRelayConnect:
		s.handleControllerConnect(conn, ip, frame)
	case proto.MsgRelayAccept:
		s.handleHostAccept(conn, ip, frame)
	default:
		_ = writeRelayError(conn, proto.ErrCodeBadRequest, "unexpected initial message type", 0)
	}
}

func (s *Server) verifySecret(ip, role, deviceID string, ts int64, nonce, proof string) (bool, string, int) {
	ok, code := proto.VerifyRelayAuthProof(s.cfg.SecretKey, role, deviceID, ts, nonce, proof, time.Now())
	if !ok {
		if code == proto.ErrCodeUnauthorized {
			if banned, retry := s.limiter.RecordFailure(ip); banned {
				return false, proto.ErrCodeBanned, retry
			}
		}
		return false, code, 0
	}
	if !s.limiter.CheckAndRememberNonce(role+":"+deviceID+":"+nonce, proto.RelayAuthMaxClockSkew*2) {
		return false, proto.ErrCodeReplayDetected, 0
	}
	return true, "", 0
}

func (s *Server) handleHostRegister(conn net.Conn, ip string, frame proto.Frame) {
	var req proto.RelayRegister
	if err := frame.DecodeJSON(&req); err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegisterAck, proto.FlagError, proto.RelayRegisterAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeBadRequest,
			ErrorMessage:    "invalid register payload",
		})
		return
	}

	if err := proto.CheckVersionCompatibility(proto.ProtocolVersion, req.ProtocolVersion, "host agent"); err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegisterAck, proto.FlagError, proto.RelayRegisterAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeVersionMismatch,
			ErrorMessage:    err.Error(),
		})
		return
	}

	normID, err := proto.NormalizeDeviceID(req.DeviceID)
	if err != nil {
		s.limiter.RecordFailure(ip)
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegisterAck, proto.FlagError, proto.RelayRegisterAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeInvalidDeviceID,
			ErrorMessage:    err.Error(),
		})
		return
	}

	if ok, code, retry := s.verifySecret(ip, "register", normID, req.Timestamp, req.AuthNonce, req.AuthProof); !ok {
		msg := "invalid relay secret key"
		if code == proto.ErrCodeBanned {
			msg = fmt.Sprintf("IP temporarily banned for %ds", retry)
		} else if code == proto.ErrCodeClockSkew {
			msg = "system clock skew exceeds 5 minutes"
		} else if code == proto.ErrCodeReplayDetected {
			msg = "replayed auth nonce rejected"
		}
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegisterAck, proto.FlagError, proto.RelayRegisterAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       code,
			ErrorMessage:    msg,
		})
		s.logger.Warn("host register rejected", "ip", ip, "id", normID, "code", code)
		return
	}

	formattedID, _ := proto.FormatDeviceID(normID)
	hs := &hostSession{
		deviceID:    normID,
		formattedID: formattedID,
		hostname:    req.Hostname,
		osName:      req.OS,
		directAddrs: req.DirectAddrs,
		hasDesktop:  req.HasDesktop,
		conn:        conn,
		connectedAt: time.Now(),
		done:        make(chan struct{}),
	}

	replaced, ok := s.registry.RegisterHost(hs)
	if !ok {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegisterAck, proto.FlagError, proto.RelayRegisterAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeServerFull,
			ErrorMessage:    "relay host capacity reached",
		})
		return
	}

	s.limiter.RecordSuccess(ip)
	if err := hs.sendJSON(proto.MsgRelayRegisterAck, proto.RelayRegisterAck{
		OK:              true,
		ProtocolVersion: proto.ProtocolVersion,
		DeviceID:        formattedID,
		HeartbeatSec:    s.cfg.HeartbeatSec,
	}); err != nil {
		s.registry.UnregisterHost(hs)
		return
	}

	s.logger.Info("host registered",
		"id", formattedID,
		"host", req.Hostname,
		"os", req.OS,
		"ip", ip,
		"replaced", replaced,
	)

	defer func() {
		close(hs.done)
		s.registry.UnregisterHost(hs)
		s.logger.Info("host disconnected", "id", formattedID, "ip", ip)
	}()

	// Control loop: read keepalive pings and brute-force PIN reports.
	readTimeout := time.Duration(s.cfg.HeartbeatSec*3) * time.Second
	for {
		_ = conn.SetReadDeadline(time.Now().Add(readTimeout))
		f, rerr := proto.ReadFrame(conn, maxSignalPayload)
		if rerr != nil {
			return
		}
		if f.Channel != proto.ChannelControl {
			continue
		}
		switch f.Type {
		case proto.MsgRelayPing:
			hs.writeMu.Lock()
			_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
			werr := proto.WriteFrame(conn, proto.Frame{
				Channel: proto.ChannelControl,
				Type:    proto.MsgRelayPong,
				Payload: f.Payload,
			})
			hs.writeMu.Unlock()
			if werr != nil {
				return
			}
		case proto.MsgRelayAuthReport:
			var report proto.RelayAuthReport
			if derr := f.DecodeJSON(&report); derr != nil {
				continue
			}
			ctrlIP, valid := s.registry.ConsumeAuthReportIP(report.SessionID, hs.deviceID)
			if !valid {
				continue
			}
			if report.Success {
				s.limiter.RecordSuccess(ctrlIP)
			} else {
				banned, retry := s.limiter.RecordFailure(ctrlIP)
				s.logger.Warn("host reported failed PIN auth",
					"host_id", formattedID,
					"controller_ip", ctrlIP,
					"banned", banned,
					"retry_s", retry,
				)
			}
		}
	}
}

func (s *Server) handleControllerConnect(conn net.Conn, ip string, frame proto.Frame) {
	var req proto.RelayConnect
	if err := frame.DecodeJSON(&req); err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeBadRequest,
			ErrorMessage:    "invalid connect payload",
		})
		return
	}

	if err := proto.CheckVersionCompatibility(proto.ProtocolVersion, req.ProtocolVersion, "controller"); err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeVersionMismatch,
			ErrorMessage:    err.Error(),
		})
		return
	}

	normID, err := proto.NormalizeDeviceID(req.TargetDeviceID)
	if err != nil {
		s.limiter.RecordFailure(ip)
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeInvalidDeviceID,
			ErrorMessage:    err.Error(),
		})
		return
	}

	if ok, code, retry := s.verifySecret(ip, "connect", normID, req.Timestamp, req.AuthNonce, req.AuthProof); !ok {
		msg := "invalid relay secret key"
		if code == proto.ErrCodeBanned {
			msg = fmt.Sprintf("IP temporarily banned for %ds", retry)
		} else if code == proto.ErrCodeClockSkew {
			msg = "system clock skew exceeds 5 minutes"
		} else if code == proto.ErrCodeReplayDetected {
			msg = "replayed auth nonce rejected"
		}
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       code,
			ErrorMessage:    msg,
		})
		s.logger.Warn("controller connect rejected", "ip", ip, "target_id", normID, "code", code)
		return
	}

	if int(s.activeTunnels.Load()) >= s.cfg.MaxTunnels {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeServerFull,
			ErrorMessage:    "relay tunnel capacity reached",
		})
		return
	}

	host, online := s.registry.GetHost(normID)
	if !online {
		banned, retry := s.limiter.RecordFailure(ip)
		code := proto.ErrCodeHostOffline
		msg := "target device is offline or not registered"
		if banned {
			code = proto.ErrCodeBanned
			msg = fmt.Sprintf("too many failed lookups; IP banned for %ds", retry)
		}
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       code,
			ErrorMessage:    msg,
		})
		return
	}

	sid, err := proto.NewSessionID()
	if err != nil {
		return
	}

	pair := &pendingPair{
		sessionID:    sid,
		deviceID:     normID,
		controllerIP: ip,
		ctrlConn:     conn,
		readyCh:      make(chan net.Conn, 1),
		createdAt:    time.Now(),
	}
	if !s.registry.AddPending(pair) {
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagError, proto.RelayConnectAck{
			OK:              false,
			ProtocolVersion: proto.ProtocolVersion,
			ErrorCode:       proto.ErrCodeServerFull,
			ErrorMessage:    "relay pairing queue full",
		})
		return
	}
	defer s.registry.RemovePending(sid)

	_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if err := proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnectAck, proto.FlagNone, proto.RelayConnectAck{
		OK:              true,
		ProtocolVersion: proto.ProtocolVersion,
		SessionID:       sid,
		DirectAddrs:     host.directAddrs,
	}); err != nil {
		return
	}

	if err := host.sendJSON(proto.MsgRelayIncoming, proto.RelayIncoming{
		SessionID:       sid,
		ProtocolVersion: req.ProtocolVersion,
		PeerIP:          ip,
	}); err != nil {
		_ = writeRelayError(conn, proto.ErrCodeHostOffline, "failed to notify host agent", 0)
		return
	}

	timer := time.NewTimer(s.cfg.PairTimeout)
	defer timer.Stop()

	var hostTunnelConn net.Conn
	select {
	case hostTunnelConn = <-pair.readyCh:
	case <-timer.C:
		_ = writeRelayError(conn, proto.ErrCodePairTimeout, "timed out waiting for host agent to accept tunnel", 0)
		return
	case <-host.done:
		_ = writeRelayError(conn, proto.ErrCodeHostOffline, "host agent disconnected while pairing", 0)
		return
	}
	defer hostTunnelConn.Close()

	// Clear signaling deadlines before starting the long-lived raw E2EE byte splice.
	_ = conn.SetDeadline(time.Time{})
	_ = hostTunnelConn.SetDeadline(time.Time{})

	readyPayload := proto.RelayTunnelReady{SessionID: sid, OK: true}
	if err := proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayTunnelReady, proto.FlagNone, readyPayload); err != nil {
		return
	}
	if err := proto.WriteJSONFrame(hostTunnelConn, proto.ChannelControl, proto.MsgRelayTunnelReady, proto.FlagNone, readyPayload); err != nil {
		return
	}

	s.registry.TrackActiveTunnel(sid, normID, ip)
	s.activeTunnels.Add(1)
	s.totalTunnels.Add(1)
	defer func() {
		s.activeTunnels.Add(-1)
		s.registry.UntrackActiveTunnel(sid)
	}()

	s.logger.Debug("E2EE tunnel spliced", "sid", sid[:8], "host_id", host.formattedID, "controller_ip", ip)
	relayed := spliceConns(conn, hostTunnelConn)
	s.bytesRelayed.Add(relayed)
	s.logger.Debug("E2EE tunnel closed", "sid", sid[:8], "bytes", relayed)
}

func (s *Server) handleHostAccept(conn net.Conn, ip string, frame proto.Frame) {
	var req proto.RelayAccept
	if err := frame.DecodeJSON(&req); err != nil {
		_ = writeRelayError(conn, proto.ErrCodeBadRequest, "invalid accept payload", 0)
		return
	}
	if err := proto.CheckVersionCompatibility(proto.ProtocolVersion, req.ProtocolVersion, "host agent"); err != nil {
		_ = writeRelayError(conn, proto.ErrCodeVersionMismatch, err.Error(), 0)
		return
	}
	normID, err := proto.NormalizeDeviceID(req.DeviceID)
	if err != nil {
		_ = writeRelayError(conn, proto.ErrCodeInvalidDeviceID, err.Error(), 0)
		return
	}
	if ok, code, retry := s.verifySecret(ip, "accept", normID, req.Timestamp, req.AuthNonce, req.AuthProof); !ok {
		_ = writeRelayError(conn, code, "accept auth failed", retry)
		return
	}

	pair, ok := s.registry.TakePending(req.SessionID, normID)
	if !ok {
		_ = writeRelayError(conn, proto.ErrCodeInvalidSession, "pending session not found or expired", 0)
		return
	}

	// Ownership of conn transfers to handleControllerConnect until tunnel completes.
	done := make(chan struct{})
	wrapped := &notifyCloseConn{Conn: conn, once: sync.Once{}, done: done}
	select {
	case pair.readyCh <- wrapped:
		// Wait until splice finishes so deferred conn.Close() in handleConn doesn't prematurely tear down the tunnel.
		<-done
	default:
		_ = writeRelayError(conn, proto.ErrCodeInvalidSession, "pairing already closed", 0)
	}
}

type notifyCloseConn struct {
	net.Conn
	once sync.Once
	done chan struct{}
}

func (c *notifyCloseConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(func() { close(c.done) })
	return err
}

// spliceConns blindly relays encrypted bytes in both directions using pooled 32 KiB buffers.
func spliceConns(a, b net.Conn) uint64 {
	var total atomic.Uint64
	var wg sync.WaitGroup
	wg.Add(2)

	pipe := func(dst, src net.Conn) {
		defer wg.Done()
		bufPtr := proto.AcquireBuffer32K()
		defer proto.ReleaseBuffer32K(bufPtr)
		n, _ := io.CopyBuffer(dst, src, *bufPtr)
		if n > 0 {
			total.Add(uint64(n))
		}
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
	}

	go pipe(a, b)
	go pipe(b, a)
	wg.Wait()
	return total.Load()
}

func writeRelayError(w io.Writer, code, msg string, retryAfter int) error {
	return proto.WriteJSONFrame(w, proto.ChannelControl, proto.MsgRelayError, proto.FlagError, proto.RelayError{
		ProtocolVersion: proto.ProtocolVersion,
		Code:            code,
		Message:         msg,
		RetryAfterSec:   retryAfter,
	})
}
