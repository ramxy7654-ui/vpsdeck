package main

import (
	"context"
	"io"
	"log/slog"
	"net"
	"testing"
	"time"

	proto "vpsdeck/shared-proto"
)

func startTestRelay(t *testing.T, secret string, maxFails int) (*Server, context.CancelFunc) {
	t.Helper()
	cfg := Config{
		ListenAddr:     "127.0.0.1:0",
		SecretKey:      secret,
		MaxHosts:       16,
		MaxPending:     16,
		MaxTunnels:     32,
		ConnRatePerMin: 200,
		MaxAuthFails:   maxFails,
		FailWindow:     2 * time.Minute,
		BanDuration:    30 * time.Second,
		MaxBanDuration: 2 * time.Minute,
		PairTimeout:    5 * time.Second,
		SignalTimeout:  5 * time.Second,
		HeartbeatSec:   5,
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	srv, err := NewServer(cfg, logger)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = srv.Start(ctx)
	}()

	deadline := time.Now().Add(3 * time.Second)
	for srv.Addr() == "" && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if srv.Addr() == "" {
		cancel()
		t.Fatal("relay server did not bind listener")
	}
	t.Cleanup(func() {
		cancel()
		<-done
	})
	return srv, cancel
}

func registerTestHost(t *testing.T, addr, secret, deviceID string) net.Conn {
	t.Helper()
	conn, err := net.DialTimeout("tcp", addr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial relay host: %v", err)
	}
	normID, err := proto.NormalizeDeviceID(deviceID)
	if err != nil {
		t.Fatal(err)
	}
	ts := time.Now().Unix()
	nonce, _ := proto.NewAuthNonce()
	proof := proto.ComputeRelayAuthProof(secret, "register", normID, ts, nonce)

	if err := proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayRegister, proto.FlagNone, proto.RelayRegister{
		ProtocolVersion: proto.ProtocolVersion,
		DeviceID:        deviceID,
		Timestamp:       ts,
		AuthNonce:       nonce,
		AuthProof:       proof,
		Hostname:        "test-vps",
		OS:              "linux/amd64",
	}); err != nil {
		t.Fatalf("send register: %v", err)
	}

	f, err := proto.ReadFrame(conn, maxSignalPayload)
	if err != nil {
		t.Fatalf("read register ack: %v", err)
	}
	var ack proto.RelayRegisterAck
	if err := f.DecodeJSON(&ack); err != nil {
		t.Fatalf("decode register ack: %v", err)
	}
	if !ack.OK {
		t.Fatalf("expected register OK, got code=%s err=%s", ack.ErrorCode, ack.ErrorMessage)
	}
	return conn
}

func TestEndToEndRelayE2EEFiveChannels(t *testing.T) {
	const secret = "test-relay-secret-key-123456"
	const deviceID = "482-910-337"
	normID := "482910337"

	srv, _ := startTestRelay(t, secret, 5)
	hostCtrl := registerTestHost(t, srv.Addr(), secret, deviceID)
	defer hostCtrl.Close()

	// Host accepts incoming tunnel in background.
	hostDone := make(chan error, 1)
	go func() {
		f, err := proto.ReadFrame(hostCtrl, maxSignalPayload)
		if err != nil {
			hostDone <- err
			return
		}
		var inc proto.RelayIncoming
		if err := f.DecodeJSON(&inc); err != nil {
			hostDone <- err
			return
		}
		tunnelConn, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
		if err != nil {
			hostDone <- err
			return
		}
		defer tunnelConn.Close()

		ts := time.Now().Unix()
		nonce, _ := proto.NewAuthNonce()
		proof := proto.ComputeRelayAuthProof(secret, "accept", normID, ts, nonce)
		if err := proto.WriteJSONFrame(tunnelConn, proto.ChannelControl, proto.MsgRelayAccept, proto.FlagNone, proto.RelayAccept{
			ProtocolVersion: proto.ProtocolVersion,
			DeviceID:        deviceID,
			SessionID:       inc.SessionID,
			Timestamp:       ts,
			AuthNonce:       nonce,
			AuthProof:       proof,
		}); err != nil {
			hostDone <- err
			return
		}

		rf, err := proto.ReadFrame(tunnelConn, maxSignalPayload)
		if err != nil {
			hostDone <- err
			return
		}
		if rf.Type != proto.MsgRelayTunnelReady {
			hostDone <- io.ErrUnexpectedEOF
			return
		}

		// End-to-End Encrypted handshake directly through the blind relay splice.
		sec, err := proto.HandshakeServer(tunnelConn, proto.ProtocolVersion)
		if err != nil {
			hostDone <- err
			return
		}
		defer sec.Conn.Close()

		mux, err := proto.NewServerMux(sec.Conn, nil)
		if err != nil {
			hostDone <- err
			return
		}
		defer mux.Close()

		ch, st, err := mux.AcceptChannel()
		if err != nil {
			hostDone <- err
			return
		}
		defer st.Close()

		buf := make([]byte, 64)
		n, err := st.Read(buf)
		if err != nil && err != io.EOF {
			hostDone <- err
			return
		}
		_, err = st.Write([]byte("echo:" + ch.String() + ":" + string(buf[:n])))
		hostDone <- err
	}()

	// Controller connects by Device ID.
	ctrlConn, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial relay controller: %v", err)
	}
	defer ctrlConn.Close()

	ts := time.Now().Unix()
	nonce, _ := proto.NewAuthNonce()
	proof := proto.ComputeRelayAuthProof(secret, "connect", normID, ts, nonce)
	if err := proto.WriteJSONFrame(ctrlConn, proto.ChannelControl, proto.MsgRelayConnect, proto.FlagNone, proto.RelayConnect{
		ProtocolVersion: proto.ProtocolVersion,
		TargetDeviceID:  deviceID,
		Timestamp:       ts,
		AuthNonce:       nonce,
		AuthProof:       proof,
	}); err != nil {
		t.Fatalf("send connect: %v", err)
	}

	ackFrame, err := proto.ReadFrame(ctrlConn, maxSignalPayload)
	if err != nil {
		t.Fatalf("read connect ack: %v", err)
	}
	var ack proto.RelayConnectAck
	if err := ackFrame.DecodeJSON(&ack); err != nil || !ack.OK {
		t.Fatalf("connect failed: ok=%v code=%s err=%s", ack.OK, ack.ErrorCode, ack.ErrorMessage)
	}

	readyFrame, err := proto.ReadFrame(ctrlConn, maxSignalPayload)
	if err != nil || readyFrame.Type != proto.MsgRelayTunnelReady {
		t.Fatalf("expected TunnelReady, got type=%d err=%v", readyFrame.Type, err)
	}

	sec, err := proto.HandshakeClient(ctrlConn, proto.ProtocolVersion)
	if err != nil {
		t.Fatalf("E2EE client handshake: %v", err)
	}
	defer sec.Conn.Close()

	mux, err := proto.NewClientMux(sec.Conn, nil)
	if err != nil {
		t.Fatalf("NewClientMux: %v", err)
	}
	defer mux.Close()

	st, err := mux.OpenChannel(proto.ChannelPTY)
	if err != nil {
		t.Fatalf("OpenChannel PTY: %v", err)
	}
	if _, err := st.Write([]byte("uname -a")); err != nil {
		t.Fatalf("write PTY: %v", err)
	}
	reply := make([]byte, 64)
	n, err := st.Read(reply)
	if err != nil && err != io.EOF {
		t.Fatalf("read PTY reply: %v", err)
	}
	_ = st.Close()

	if got, want := string(reply[:n]), "echo:pty:uname -a"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
	if herr := <-hostDone; herr != nil {
		t.Fatalf("host goroutine error: %v", herr)
	}
	_ = mux.Close()
	_ = sec.Conn.Close()
	_ = ctrlConn.Close()

	deadline := time.Now().Add(2 * time.Second)
	for srv.bytesRelayed.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if srv.bytesRelayed.Load() == 0 {
		t.Fatal("expected relayed byte counter > 0")
	}
}

func TestHostAuthReportBansControllerIP(t *testing.T) {
	const secret = "test-relay-secret-pin-ban-123"
	const deviceID = "777-888-999"
	normID := "777888999"

	srv, _ := startTestRelay(t, secret, 2)
	hostCtrl := registerTestHost(t, srv.Addr(), secret, deviceID)
	defer hostCtrl.Close()

	connectAndFailPIN := func() {
		ctrlConn, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer ctrlConn.Close()

		ts := time.Now().Unix()
		nonce, _ := proto.NewAuthNonce()
		proof := proto.ComputeRelayAuthProof(secret, "connect", normID, ts, nonce)
		if err := proto.WriteJSONFrame(ctrlConn, proto.ChannelControl, proto.MsgRelayConnect, proto.FlagNone, proto.RelayConnect{
			ProtocolVersion: proto.ProtocolVersion,
			TargetDeviceID:  deviceID,
			Timestamp:       ts,
			AuthNonce:       nonce,
			AuthProof:       proof,
		}); err != nil {
			t.Fatal(err)
		}
		var ack proto.RelayConnectAck
		f, err := proto.ReadFrame(ctrlConn, maxSignalPayload)
		if err != nil || f.DecodeJSON(&ack) != nil || !ack.OK {
			t.Fatalf("connect ack failed: %+v err=%v", ack, err)
		}

		incFrame, err := proto.ReadFrame(hostCtrl, maxSignalPayload)
		if err != nil {
			t.Fatal(err)
		}
		var inc proto.RelayIncoming
		if err := incFrame.DecodeJSON(&inc); err != nil {
			t.Fatal(err)
		}

		hTun, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer hTun.Close()

		hts := time.Now().Unix()
		hnonce, _ := proto.NewAuthNonce()
		hproof := proto.ComputeRelayAuthProof(secret, "accept", normID, hts, hnonce)
		if err := proto.WriteJSONFrame(hTun, proto.ChannelControl, proto.MsgRelayAccept, proto.FlagNone, proto.RelayAccept{
			ProtocolVersion: proto.ProtocolVersion,
			DeviceID:        deviceID,
			SessionID:       inc.SessionID,
			Timestamp:       hts,
			AuthNonce:       hnonce,
			AuthProof:       hproof,
		}); err != nil {
			t.Fatal(err)
		}
		if _, err := proto.ReadFrame(hTun, maxSignalPayload); err != nil {
			t.Fatal(err)
		}
		if _, err := proto.ReadFrame(ctrlConn, maxSignalPayload); err != nil {
			t.Fatal(err)
		}

		// Host reports failed PIN verification inside E2EE tunnel.
		if err := proto.WriteJSONFrame(hostCtrl, proto.ChannelControl, proto.MsgRelayAuthReport, proto.FlagNone, proto.RelayAuthReport{
			SessionID: inc.SessionID,
			Success:   false,
			Reason:    "invalid_pin",
		}); err != nil {
			t.Fatal(err)
		}
		time.Sleep(30 * time.Millisecond)
	}

	connectAndFailPIN()
	connectAndFailPIN()

	// Next TCP connection from the same controller IP must be banned immediately.
	cb, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer cb.Close()
	ef, err := proto.ReadFrame(cb, maxSignalPayload)
	if err != nil {
		t.Fatalf("expected ban frame, got err=%v", err)
	}
	var re proto.RelayError
	if err := ef.DecodeJSON(&re); err != nil || re.Code != proto.ErrCodeBanned {
		t.Fatalf("expected BANNED after PIN failures, got %+v err=%v", re, err)
	}
}

func TestVersionMismatchAndBruteForceBan(t *testing.T) {
	const secret = "test-relay-secret-key-999999"
	srv, _ := startTestRelay(t, secret, 3)

	// 1. Version mismatch returns clean error without crashing.
	c1, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	badVer := (uint32(proto.ProtocolVersionMajor+5) << 16) | 0
	if err := proto.WriteJSONFrame(c1, proto.ChannelControl, proto.MsgRelayConnect, proto.FlagNone, proto.RelayConnect{
		ProtocolVersion: badVer,
		TargetDeviceID:  "482-910-337",
	}); err != nil {
		t.Fatal(err)
	}
	f, err := proto.ReadFrame(c1, maxSignalPayload)
	_ = c1.Close()
	if err != nil {
		t.Fatalf("read mismatch ack: %v", err)
	}
	var ack proto.RelayConnectAck
	if err := f.DecodeJSON(&ack); err != nil || ack.ErrorCode != proto.ErrCodeVersionMismatch {
		t.Fatalf("expected VERSION_MISMATCH, got %+v err=%v", ack, err)
	}

	// 2. Repeated wrong Relay Secret triggers auto-ban.
	for i := 0; i < 3; i++ {
		conn, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		ts := time.Now().Unix()
		nonce, _ := proto.NewAuthNonce()
		badProof := proto.ComputeRelayAuthProof("wrong-secret-key-1234", "connect", "482910337", ts, nonce)
		_ = proto.WriteJSONFrame(conn, proto.ChannelControl, proto.MsgRelayConnect, proto.FlagNone, proto.RelayConnect{
			ProtocolVersion: proto.ProtocolVersion,
			TargetDeviceID:  "482-910-337",
			Timestamp:       ts,
			AuthNonce:       nonce,
			AuthProof:       badProof,
		})
		rf, rerr := proto.ReadFrame(conn, maxSignalPayload)
		_ = conn.Close()
		if rerr != nil {
			t.Fatalf("attempt %d read failed: %v", i+1, rerr)
		}
		var a proto.RelayConnectAck
		_ = rf.DecodeJSON(&a)
		if i < 2 && a.ErrorCode != proto.ErrCodeUnauthorized {
			t.Fatalf("attempt %d expected UNAUTHORIZED, got %+v", i+1, a)
		}
		if i == 2 && a.ErrorCode != proto.ErrCodeBanned {
			t.Fatalf("attempt %d expected BANNED, got %+v", i+1, a)
		}
	}

	// Next TCP connection from banned IP must be immediately rejected with BANNED.
	cb, err := net.DialTimeout("tcp", srv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ef, err := proto.ReadFrame(cb, maxSignalPayload)
	_ = cb.Close()
	if err != nil {
		t.Fatalf("read ban frame: %v", err)
	}
	var re proto.RelayError
	if err := ef.DecodeJSON(&re); err != nil || re.Code != proto.ErrCodeBanned {
		t.Fatalf("expected immediate BANNED error, got %+v err=%v", re, err)
	}
}
