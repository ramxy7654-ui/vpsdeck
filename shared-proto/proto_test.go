package proto

import (
	"bytes"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestVersionCompatibility(t *testing.T) {
	if err := CheckVersionCompatibility(ProtocolVersion, ProtocolVersion, "peer"); err != nil {
		t.Fatalf("expected compatible versions, got: %v", err)
	}
	// Minor version difference within same major must stay compatible.
	newerMinor := (uint32(ProtocolVersionMajor) << 16) | 5
	if err := CheckVersionCompatibility(ProtocolVersion, newerMinor, "peer"); err != nil {
		t.Fatalf("expected minor diff compatible, got: %v", err)
	}
	// Major version mismatch must return *VersionMismatchError.
	badMajor := (uint32(ProtocolVersionMajor+1) << 16) | 0
	err := CheckVersionCompatibility(ProtocolVersion, badMajor, "host agent")
	if err == nil {
		t.Fatal("expected version mismatch error")
	}
	if _, ok := err.(*VersionMismatchError); !ok {
		t.Fatalf("expected *VersionMismatchError, got %T", err)
	}
}

func TestDeviceIDAndPairingURI(t *testing.T) {
	id, err := GenerateDeviceID()
	if err != nil {
		t.Fatalf("GenerateDeviceID: %v", err)
	}
	if len(id) != 11 || id[3] != '-' || id[7] != '-' {
		t.Fatalf("unexpected formatted ID: %q", id)
	}
	norm, err := NormalizeDeviceID("482-910-337")
	if err != nil || norm != "482910337" {
		t.Fatalf("NormalizeDeviceID failed: %q, %v", norm, err)
	}
	if _, err := NormalizeDeviceID("12345"); err == nil {
		t.Fatal("expected error for short ID")
	}

	uri, err := BuildPairingURI(PairingInfo{
		DeviceID: id,
		Relay:    "relay.example.com:8443",
		Direct:   "192.168.1.50:9443",
		Code:     "849201",
	})
	if err != nil {
		t.Fatalf("BuildPairingURI: %v", err)
	}
	parsed, err := ParsePairingURI(uri)
	if err != nil {
		t.Fatalf("ParsePairingURI: %v", err)
	}
	if parsed.DeviceID != id || parsed.Relay != "relay.example.com:8443" || parsed.Code != "849201" {
		t.Fatalf("roundtrip mismatch: %+v", parsed)
	}
}

func TestFrameCodec(t *testing.T) {
	var buf bytes.Buffer
	in := Frame{
		Channel: ChannelFileOps,
		Type:    MsgFileListReq,
		Flags:   FlagCompressed,
		Payload: []byte(`{"path":"/etc"}`),
	}
	if err := WriteFrame(&buf, in); err != nil {
		t.Fatalf("WriteFrame: %v", err)
	}
	out, err := ReadFrame(&buf, 1024)
	if err != nil {
		t.Fatalf("ReadFrame: %v", err)
	}
	if out.Channel != in.Channel || out.Type != in.Type || out.Flags != in.Flags || !bytes.Equal(out.Payload, in.Payload) {
		t.Fatalf("frame mismatch: got %+v want %+v", out, in)
	}

	// Bad magic check.
	if _, err := ReadFrame(bytes.NewReader([]byte("XX01234567")), 1024); err != ErrBadMagic {
		t.Fatalf("expected ErrBadMagic, got %v", err)
	}
}

func TestE2EEHandshakeAndFiveChannelMux(t *testing.T) {
	cConn, sConn := net.Pipe()
	defer cConn.Close()
	defer sConn.Close()

	var (
		cRes *HandshakeResult
		sRes *HandshakeResult
		cErr error
		sErr error
		wg   sync.WaitGroup
	)
	wg.Add(2)
	go func() {
		defer wg.Done()
		cRes, cErr = HandshakeClient(cConn, ProtocolVersion)
	}()
	go func() {
		defer wg.Done()
		sRes, sErr = HandshakeServer(sConn, ProtocolVersion)
	}()
	wg.Wait()
	if cErr != nil || sErr != nil {
		t.Fatalf("handshake failed: client=%v server=%v", cErr, sErr)
	}
	if cRes.TranscriptHash != sRes.TranscriptHash || cRes.AuthKey != sRes.AuthKey {
		t.Fatal("handshake transcript or auth key mismatch")
	}

	// Verify Access Code HMAC proof without transmitting code.
	salt, err := GenerateSalt()
	if err != nil {
		t.Fatal(err)
	}
	codeHash, err := HashAccessCode(salt, "482910")
	if err != nil {
		t.Fatal(err)
	}
	proof := ComputeAccessCodeProof(cRes.AuthKey, cRes.TranscriptHash, codeHash)
	if !VerifyAccessCodeProof(sRes.AuthKey, sRes.TranscriptHash, codeHash, proof) {
		t.Fatal("valid access code proof failed")
	}
	wrongHash, _ := HashAccessCode(salt, "000000")
	if VerifyAccessCodeProof(sRes.AuthKey, sRes.TranscriptHash, wrongHash, proof) {
		t.Fatal("wrong access code proof should not verify")
	}

	// Verify multi-record (>32 KiB) write and small-buffer read.
	large := bytes.Repeat([]byte("A"), 40*1024+137)
	errCh := make(chan error, 1)
	go func() {
		_, werr := cRes.Conn.Write(large)
		errCh <- werr
	}()
	got := make([]byte, 0, len(large))
	tmp := make([]byte, 513)
	for len(got) < len(large) {
		n, rerr := sRes.Conn.Read(tmp)
		if rerr != nil {
			t.Fatalf("Read partial: %v", rerr)
		}
		got = append(got, tmp[:n]...)
	}
	if werr := <-errCh; werr != nil {
		t.Fatalf("Write large: %v", werr)
	}
	if !bytes.Equal(got, large) {
		t.Fatal("large E2EE payload mismatch")
	}

	// Verify all 5 yamux channels over SecureConn.
	cMux, err := NewClientMux(cRes.Conn, nil)
	if err != nil {
		t.Fatalf("NewClientMux: %v", err)
	}
	defer cMux.Close()
	sMux, err := NewServerMux(sRes.Conn, nil)
	if err != nil {
		t.Fatalf("NewServerMux: %v", err)
	}
	defer sMux.Close()

	channels := []ChannelID{ChannelControl, ChannelPTY, ChannelFileOps, ChannelDesktop, ChannelTelemetry}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for range channels {
			ch, st, aerr := sMux.AcceptChannel()
			if aerr != nil {
				t.Errorf("AcceptChannel: %v", aerr)
				return
			}
			msg := make([]byte, 64)
			n, rerr := st.Read(msg)
			if rerr != nil && rerr != io.EOF {
				t.Errorf("stream read %s: %v", ch, rerr)
				_ = st.Close()
				return
			}
			_, _ = st.Write([]byte(ch.String() + ":" + string(msg[:n])))
			_ = st.Close()
		}
	}()

	for _, ch := range channels {
		st, oerr := cMux.OpenChannel(ch)
		if oerr != nil {
			t.Fatalf("OpenChannel %s: %v", ch, oerr)
		}
		if _, werr := st.Write([]byte("ping")); werr != nil {
			t.Fatalf("write %s: %v", ch, werr)
		}
		reply, rerr := io.ReadAll(st)
		_ = st.Close()
		if rerr != nil {
			t.Fatalf("read reply %s: %v", ch, rerr)
		}
		want := ch.String() + ":ping"
		if string(reply) != want {
			t.Fatalf("channel %s reply = %q, want %q", ch, reply, want)
		}
	}
	<-done
}

func TestE2EEVersionMismatch(t *testing.T) {
	cConn, sConn := net.Pipe()
	defer cConn.Close()
	defer sConn.Close()

	badVer := (uint32(ProtocolVersionMajor+2) << 16) | 0
	var wg sync.WaitGroup
	var cErr, sErr error
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, cErr = HandshakeClient(cConn, badVer)
	}()
	go func() {
		defer wg.Done()
		_, sErr = HandshakeServer(sConn, ProtocolVersion)
	}()
	wg.Wait()
	if cErr == nil || !strings.Contains(cErr.Error(), "mismatch") {
		t.Fatalf("expected client mismatch error, got: %v", cErr)
	}
	if sErr == nil || !strings.Contains(sErr.Error(), "mismatch") {
		t.Fatalf("expected server mismatch error, got: %v", sErr)
	}
}

func TestRelayAuthProof(t *testing.T) {
	secret := "super-secret-relay-key"
	now := time.Now()
	nonce, err := NewAuthNonce()
	if err != nil {
		t.Fatal(err)
	}
	proof := ComputeRelayAuthProof(secret, "register", "482910337", now.Unix(), nonce)
	if ok, code := VerifyRelayAuthProof(secret, "register", "482910337", now.Unix(), nonce, proof, now); !ok {
		t.Fatalf("expected valid proof, got code=%s", code)
	}
	if ok, code := VerifyRelayAuthProof("wrong-key", "register", "482910337", now.Unix(), nonce, proof, now); ok || code != ErrCodeUnauthorized {
		t.Fatalf("expected unauthorized, got ok=%v code=%s", ok, code)
	}
	if ok, code := VerifyRelayAuthProof(secret, "register", "482910337", now.Unix(), nonce, proof, now.Add(10*time.Minute)); ok || code != ErrCodeClockSkew {
		t.Fatalf("expected clock skew error, got ok=%v code=%s", ok, code)
	}
}
