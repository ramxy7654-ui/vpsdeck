package main

import (
	"context"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"os"
	"runtime"
	"sync"
	"time"

	proto "vpsdeck/shared-proto"
)

// Agent coordinates Relay registration, Direct IP/LAN fallback listening,
// E2EE handshakes, Access Code authentication, and the 5 multiplexed channels.
type Agent struct {
	state     *AgentState
	logger    *slog.Logger
	ptyMgr    *PTYSessionManager
	telemetry *TelemetryCollector
	directLn  net.Listener
	wg        sync.WaitGroup
}

func NewAgent(state *AgentState, logger *slog.Logger) *Agent {
	if logger == nil {
		logger = slog.Default()
	}
	return &Agent{
		state:     state,
		logger:    logger,
		ptyMgr:    NewPTYSessionManager(),
		telemetry: NewTelemetryCollector(),
	}
}

func (a *Agent) Run(ctx context.Context) error {
	cfg, _, _ := a.state.Snapshot()

	// Periodically clean up detached PTY sessions older than 10 minutes.
	a.wg.Add(1)
	go func() {
		defer a.wg.Done()
		t := time.NewTicker(30 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				a.ptyMgr.CleanupExpired()
			}
		}
	}()

	// Optional Direct IP / LAN listener (bypasses Relay bandwidth for heavy Desktop/File transfers).
	if cfg.DirectListen != "" {
		a.wg.Add(1)
		go func() {
			defer a.wg.Done()
			if err := a.runDirectListener(ctx, cfg.DirectListen); err != nil {
				a.logger.Warn("direct IP listener stopped", "addr", cfg.DirectListen, "err", err)
			}
		}()
	}

	// Optional Relay registration loop with automatic reconnect backoff.
	if cfg.RelayAddr != "" {
		if cfg.RelaySecret == "" {
			a.logger.Warn("relay_addr is set but relay_secret is empty; running in Direct IP mode only")
		} else {
			a.wg.Add(1)
			go func() {
				defer a.wg.Done()
				a.runRelayLoop(ctx)
			}()
		}
	}

	<-ctx.Done()
	if a.directLn != nil {
		_ = a.directLn.Close()
	}
	a.ptyMgr.CloseAll()
	a.wg.Wait()
	return nil
}

func (a *Agent) runDirectListener(ctx context.Context, addr string) error {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	a.directLn = ln
	a.logger.Info("direct IP/LAN listener ready", "addr", ln.Addr().String())

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()

	for {
		conn, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) || ctx.Err() != nil {
				return nil
			}
			a.logger.Warn("direct accept error", "err", err)
			continue
		}
		a.wg.Add(1)
		go func() {
			defer a.wg.Done()
			a.handleIncomingPeer(conn, "direct", nil)
		}()
	}
}

func (a *Agent) dialRelay(cfg PersistentConfig) (net.Conn, error) {
	dialer := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	if cfg.RelayTLS {
		tlsCfg := &tls.Config{
			MinVersion:         tls.VersionTLS13,
			InsecureSkipVerify: cfg.RelayTLSInsecure,
		}
		return tls.DialWithDialer(dialer, "tcp", cfg.RelayAddr, tlsCfg)
	}
	return dialer.Dial("tcp", cfg.RelayAddr)
}

func (a *Agent) runRelayLoop(ctx context.Context) {
	backoff := 2 * time.Second
	const maxBackoff = 60 * time.Second

	for {
		if ctx.Err() != nil {
			return
		}
		cfg, _, _ := a.state.Snapshot()
		err := a.runRelaySession(ctx, cfg)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			a.logger.Warn("relay connection lost; reconnecting", "err", err, "retry_in", backoff.String())
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		backoff = min(backoff*2, maxBackoff)
	}
}

func (a *Agent) runRelaySession(ctx context.Context, cfg PersistentConfig) error {
	conn, err := a.dialRelay(cfg)
	if err != nil {
		return err
	}
	defer conn.Close()

	go func() {
		<-ctx.Done()
		_ = conn.Close()
	}()

	normID, err := proto.NormalizeDeviceID(cfg.DeviceID)
	if err != nil {
		return err
	}
	ts := time.Now().Unix()
	nonce, err := proto.NewAuthNonce()
	if err != nil {
		return err
	}
	proof := proto.ComputeRelayAuthProof(cfg.RelaySecret, "register", normID, ts, nonce)
	hostname, _ := os.Hostname()
	desktopStatus := newDesktopBackend(cfg.AllowXvfb).Probe()

	if err := proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegister, proto.FlagNone, proto.RelayRegister{
		ProtocolVersion: proto.ProtocolVersion,
		DeviceID:        cfg.DeviceID,
		Timestamp:       ts,
		AuthNonce:       nonce,
		AuthProof:       proof,
		Hostname:        hostname,
		OS:              runtime.GOOS + "/" + runtime.GOARCH,
		DirectAddrs:     discoverDirectAddrs(cfg.DirectListen),
		HasDesktop:      desktopStatus.Available,
	}); err != nil {
		return err
	}

	ackFrame, err := proto.ReadFrame(conn, 16*1024)
	if err != nil {
		return err
	}
	var ack proto.RelayRegisterAck
	if err := ackFrame.DecodeJSON(&ack); err != nil {
		return fmt.Errorf("invalid relay register ack: %w", err)
	}
	if !ack.OK {
		return fmt.Errorf("relay rejected registration (%s): %s", ack.ErrorCode, ack.ErrorMessage)
	}

	hbSec := ack.HeartbeatSec
	if hbSec < 5 {
		hbSec = 15
	}
	a.logger.Info("registered on relay server",
		"relay", cfg.RelayAddr,
		"device_id", ack.DeviceID,
		"heartbeat_sec", hbSec,
	)

	var writeMu sync.Mutex
	sendAuthReport := func(sessionID string, ok bool, reason string) {
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayAuthReport, proto.FlagNone, proto.RelayAuthReport{
			SessionID: sessionID,
			Success:   ok,
			Reason:    reason,
		})
	}

	stopHB := make(chan struct{})
	defer close(stopHB)
	go func() {
		ticker := time.NewTicker(time.Duration(hbSec) * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-stopHB:
				return
			case <-ctx.Done():
				return
			case <-ticker.C:
				writeMu.Lock()
				_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
				err := proto.WriteFrame(conn, proto.Frame{
					Channel: proto.ChannelControl,
					Type:    proto.MsgRelayPing,
				})
				writeMu.Unlock()
				if err != nil {
					_ = conn.Close()
					return
				}
			}
		}
	}()

	for {
		_ = conn.SetReadDeadline(time.Now().Add(time.Duration(hbSec*3) * time.Second))
		f, rerr := proto.ReadFrame(conn, 16*1024)
		if rerr != nil {
			return rerr
		}
		if f.Channel != proto.ChannelControl {
			continue
		}
		switch f.Type {
		case proto.MsgRelayPong:
			// Alive.
		case proto.MsgRelayIncoming:
			var inc proto.RelayIncoming
			if err := f.DecodeJSON(&inc); err != nil {
				continue
			}
			a.wg.Add(1)
			go func(sessionID, peerIP string) {
				defer a.wg.Done()
				a.acceptRelayTunnel(cfg, sessionID, peerIP, sendAuthReport)
			}(inc.SessionID, inc.PeerIP)
		}
	}
}

func (a *Agent) acceptRelayTunnel(cfg PersistentConfig, sessionID, peerIP string, reportFn func(string, bool, string)) {
	tunConn, err := a.dialRelay(cfg)
	if err != nil {
		a.logger.Warn("failed to open relay tunnel socket", "err", err)
		return
	}

	normID, _ := proto.NormalizeDeviceID(cfg.DeviceID)
	ts := time.Now().Unix()
	nonce, _ := proto.NewAuthNonce()
	proof := proto.ComputeRelayAuthProof(cfg.RelaySecret, "accept", normID, ts, nonce)

	_ = tunConn.SetDeadline(time.Now().Add(10 * time.Second))
	if err := proto.WriteJSONFrame(tunConn, proto.ChannelControl, proto.MsgRelayAccept, proto.FlagNone, proto.RelayAccept{
		ProtocolVersion: proto.ProtocolVersion,
		DeviceID:        cfg.DeviceID,
		SessionID:       sessionID,
		Timestamp:       ts,
		AuthNonce:       nonce,
		AuthProof:       proof,
	}); err != nil {
		_ = tunConn.Close()
		return
	}

	rf, err := proto.ReadFrame(tunConn, 16*1024)
	if err != nil || rf.Type != proto.MsgRelayTunnelReady {
		_ = tunConn.Close()
		return
	}
	_ = tunConn.SetDeadline(time.Time{})

	a.logger.Debug("relay tunnel established", "sid", sessionID[:min(8, len(sessionID))], "peer_ip", peerIP)
	a.handleIncomingPeer(tunConn, "relay:"+peerIP, func(ok bool, reason string) {
		reportFn(sessionID, ok, reason)
	})
}

func (a *Agent) handleIncomingPeer(rawConn net.Conn, source string, authReport func(bool, string)) {
	defer rawConn.Close()

	_ = rawConn.SetDeadline(time.Now().Add(15 * time.Second))
	res, err := proto.HandshakeServer(rawConn, proto.ProtocolVersion)
	if err != nil {
		a.logger.Warn("E2EE handshake failed", "source", source, "err", err)
		return
	}
	_ = rawConn.SetDeadline(time.Time{})

	mux, err := proto.NewServerMux(res.Conn, nil)
	if err != nil {
		a.logger.Warn("mux init failed", "source", source, "err", err)
		return
	}
	defer mux.Close()

	// Step 1: First stream must be Control channel completing Access Code HMAC proof auth.
	cfg, codeHash, _ := a.state.Snapshot()
	chID, ctrlStream, err := mux.AcceptChannel()
	if err != nil || chID != proto.ChannelControl {
		if ctrlStream != nil {
			_ = ctrlStream.Close()
		}
		return
	}

	hostname, _ := os.Hostname()
	desktopStatus := newDesktopBackend(cfg.AllowXvfb).Probe()

	_ = ctrlStream.SetDeadline(time.Now().Add(20 * time.Second))
	// Send salt challenge so Controller can compute HMAC(authKey, transcript || SHA256(salt||code)).
	if err := proto.WriteJSONFrame(ctrlStream, proto.ChannelControl, proto.MsgCtrlAuthResp, proto.FlagNone, proto.AuthResponse{
		OK:            false,
		Hostname:      hostname,
		OS:            runtime.GOOS,
		Arch:          runtime.GOARCH,
		IsRoot:        isRootUser(),
		HasDesktop:    desktopStatus.Available,
		IsHeadless:    desktopStatus.Headless,
		CodeSalt:      cfg.CodeSalt,
		ServerVersion: proto.ProtocolVersion,
	}); err != nil {
		_ = ctrlStream.Close()
		return
	}

	authFrame, err := proto.ReadFrame(ctrlStream, 16*1024)
	if err != nil || authFrame.Type != proto.MsgCtrlAuthReq {
		_ = ctrlStream.Close()
		return
	}
	var authReq proto.AuthRequest
	if err := authFrame.DecodeJSON(&authReq); err != nil {
		_ = ctrlStream.Close()
		return
	}

	proofBytes, err := hex.DecodeString(authReq.CodeProof)
	if err != nil || !proto.VerifyAccessCodeProof(res.AuthKey, res.TranscriptHash, codeHash, proofBytes) {
		if authReport != nil {
			authReport(false, "invalid_access_code")
		}
		_ = proto.WriteJSONFrame(ctrlStream, proto.ChannelControl, proto.MsgCtrlAuthResp, proto.FlagError, proto.AuthResponse{
			OK:            false,
			ErrorCode:     proto.ErrCodeUnauthorized,
			ErrorMessage:  "invalid access code or PIN",
			ServerVersion: proto.ProtocolVersion,
		})
		_ = ctrlStream.Close()
		a.logger.Warn("peer rejected: invalid access code", "source", source)
		return
	}

	if authReport != nil {
		authReport(true, "")
	}
	_ = ctrlStream.SetDeadline(time.Time{})

	sessionToken := randomHex(16)
	if err := proto.WriteJSONFrame(ctrlStream, proto.ChannelControl, proto.MsgCtrlAuthResp, proto.FlagNone, proto.AuthResponse{
		OK:            true,
		SessionToken:  sessionToken,
		Hostname:      hostname,
		OS:            runtime.GOOS,
		Arch:          runtime.GOARCH,
		IsRoot:        isRootUser(),
		HasDesktop:    desktopStatus.Available,
		IsHeadless:    desktopStatus.Headless,
		ServerVersion: proto.ProtocolVersion,
	}); err != nil {
		_ = ctrlStream.Close()
		return
	}

	a.logger.Info("controller authenticated (E2EE)", "source", source, "client", authReq.ClientName)
	defer a.logger.Info("controller disconnected", "source", source)

	// Keep handling control stream messages (heartbeat & clipboard sync).
	go a.handleControlLoop(ctrlStream)

	// Dispatch remaining multiplexed channels concurrently.
	for {
		cid, stream, aerr := mux.AcceptChannel()
		if aerr != nil {
			return
		}
		switch cid {
		case proto.ChannelPTY:
			go a.handlePTYStream(stream, cfg.AutoSudo)
		case proto.ChannelFileOps:
			go handleFileOpsStream(stream)
		case proto.ChannelDesktop:
			go handleDesktopStream(stream, cfg.AllowXvfb)
		case proto.ChannelTelemetry:
			go handleTelemetryStream(stream, a.telemetry)
		case proto.ChannelControl:
			go a.handleControlLoop(stream)
		default:
			_ = stream.Close()
		}
	}
}

func (a *Agent) handleControlLoop(conn net.Conn) {
	defer conn.Close()
	for {
		f, err := proto.ReadFrame(conn, 64*1024)
		if err != nil {
			return
		}
		switch f.Type {
		case proto.MsgCtrlHeartbeat:
			_ = proto.WriteFrame(conn, proto.Frame{
				Channel: proto.ChannelControl,
				Type:    proto.MsgCtrlHeartbeat,
				Payload: f.Payload,
			})
		case proto.MsgCtrlClipboard:
			// Clipboard updates are echoed/handled cleanly on desktop hosts.
		}
	}
}

func (a *Agent) handlePTYStream(conn net.Conn, autoSudo bool) {
	defer conn.Close()

	first, err := proto.ReadFrame(conn, 16*1024)
	if err != nil || first.Type != proto.MsgPTYOpen {
		return
	}
	var req proto.PTYOpenReq
	if err := first.DecodeJSON(&req); err != nil {
		return
	}

	mp, resumed, err := a.ptyMgr.GetOrCreate(req.SessionID, req, autoSudo)
	if err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelPTY, proto.MsgCtrlError, proto.FlagError, proto.ErrorPayload{
			Code:    "PTY_ERROR",
			Message: err.Error(),
		})
		return
	}
	defer mp.Detach()

	var writeMu sync.Mutex
	sink := func(seq uint64, data []byte) error {
		payload := make([]byte, 8+len(data))
		binary.BigEndian.PutUint64(payload[0:8], seq)
		copy(payload[8:], data)
		writeMu.Lock()
		defer writeMu.Unlock()
		return proto.WriteFrame(conn, proto.Frame{
			Channel: proto.ChannelPTY,
			Type:    proto.MsgPTYData,
			Payload: payload,
		})
	}

	// Acknowledge open/resume status so Android knows if history replay succeeded.
	writeMu.Lock()
	_ = proto.WriteJSONFrame(conn, proto.ChannelPTY, proto.MsgPTYOpen, proto.FlagNone, map[string]any{
		"ok":       true,
		"sid":      mp.id,
		"resumed":  resumed,
		"last_seq": mp.history.LastSeq(),
	})
	writeMu.Unlock()

	if err := mp.Attach(req.ResumeSeq, sink); err != nil {
		return
	}

	for {
		f, rerr := proto.ReadFrame(conn, 128*1024)
		if rerr != nil {
			// Network drop: detach only (keep shell alive in 64 KiB / 10 min persistence buffer!).
			return
		}
		switch f.Type {
		case proto.MsgPTYData:
			if len(f.Payload) > 0 {
				if err := mp.WriteInput(f.Payload); err != nil {
					return
				}
			}
		case proto.MsgPTYResize:
			var rz proto.PTYResize
			if f.DecodeJSON(&rz) == nil {
				_ = mp.Resize(rz.Cols, rz.Rows)
			}
		case proto.MsgPTYSignal:
			var sig proto.PTYSignal
			if f.DecodeJSON(&sig) == nil {
				_ = mp.Signal(sig.Signal)
			}
		case proto.MsgPTYClose:
			mp.Close()
			return
		}
	}
}
