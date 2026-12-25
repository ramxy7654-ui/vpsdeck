package main

import (
	"bytes"
	"encoding/hex"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	proto "vpsdeck/shared-proto"
)

func TestRingBufferWrapAndReplay(t *testing.T) {
	rb := NewRingBuffer(16)
	seq := rb.Write([]byte("0123456789"))
	if seq != 10 {
		t.Fatalf("expected seq=10, got %d", seq)
	}
	data, start, end := rb.ReadSince(4)
	if string(data) != "456789" || start != 4 || end != 10 {
		t.Fatalf("unexpected replay: %q start=%d end=%d", data, start, end)
	}
	// Overflow older bytes.
	rb.Write([]byte("ABCDEFGHIJ")) // total 20 -> retains last 16 ("456789ABCDEFGHIJ")
	data, start, end = rb.ReadSince(0)
	if string(data) != "456789ABCDEFGHIJ" || start != 4 || end != 20 {
		t.Fatalf("unexpected overflow replay: %q start=%d end=%d", data, start, end)
	}
}

func TestDirectE2EEAuthFileOpsAndTelemetry(t *testing.T) {
	tmpDir := t.TempDir()
	cfgPath := filepath.Join(tmpDir, "agent.json")
	state, _, err := loadOrInitAgentState(cfgPath)
	if err != nil {
		t.Fatalf("loadOrInitAgentState: %v", err)
	}
	if err := state.SetAccessCode("654321", true); err != nil {
		t.Fatal(err)
	}
	agent := NewAgent(state, slog.New(slog.NewTextHandler(io.Discard, nil)))

	cRaw, sRaw := net.Pipe()
	defer cRaw.Close()
	go agent.handleIncomingPeer(sRaw, "test", nil)

	// 1. E2EE handshake.
	res, err := proto.HandshakeClient(cRaw, proto.ProtocolVersion)
	if err != nil {
		t.Fatalf("HandshakeClient: %v", err)
	}
	defer res.Conn.Close()

	mux, err := proto.NewClientMux(res.Conn, nil)
	if err != nil {
		t.Fatalf("NewClientMux: %v", err)
	}
	defer mux.Close()

	// 2. Control Auth challenge/proof.
	ctrl, err := mux.OpenChannel(proto.ChannelControl)
	if err != nil {
		t.Fatal(err)
	}
	defer ctrl.Close()

	cf, err := proto.ReadFrame(ctrl, 16*1024)
	if err != nil {
		t.Fatal(err)
	}
	var chal proto.AuthResponse
	if err := cf.DecodeJSON(&chal); err != nil || chal.CodeSalt == "" {
		t.Fatalf("invalid challenge: %+v err=%v", chal, err)
	}
	codeHash, err := proto.HashAccessCode(chal.CodeSalt, "654321")
	if err != nil {
		t.Fatal(err)
	}
	proof := proto.ComputeAccessCodeProof(res.AuthKey, res.TranscriptHash, codeHash)
	if err := proto.WriteJSONFrame(ctrl, proto.ChannelControl, proto.MsgCtrlAuthReq, proto.FlagNone, proto.AuthRequest{
		ClientName: "android-test",
		CodeProof:  hex.EncodeToString(proof),
	}); err != nil {
		t.Fatal(err)
	}
	af, err := proto.ReadFrame(ctrl, 16*1024)
	if err != nil {
		t.Fatal(err)
	}
	var authResp proto.AuthResponse
	if err := af.DecodeJSON(&authResp); err != nil || !authResp.OK {
		t.Fatalf("auth failed: %+v err=%v", authResp, err)
	}

	// 3. File Ops: atomic write -> read -> list -> chunked download -> batch delete.
	testFile := filepath.Join(tmpDir, "hello.txt")
	content := bytes.Repeat([]byte("vpsdeck-stream-test\n"), 2500) // ~50 KB (> 32 KiB chunk)

	fs, err := mux.OpenChannel(proto.ChannelFileOps)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.WriteJSONFrame(fs, proto.ChannelFileOps, proto.MsgFileWriteReq, proto.FlagNone, proto.FileWriteReq{
		Path:    testFile,
		Content: content,
		Atomic:  true,
	}); err != nil {
		t.Fatal(err)
	}
	wf, err := proto.ReadFrame(fs, 64*1024)
	if err != nil {
		t.Fatal(err)
	}
	var wres proto.FileOpResult
	if err := wf.DecodeJSON(&wres); err != nil || !wres.OK {
		t.Fatalf("atomic write failed: %+v err=%v", wres, err)
	}

	if err := proto.WriteJSONFrame(fs, proto.ChannelFileOps, proto.MsgFileReadReq, proto.FlagNone, proto.FileReadReq{
		Path: testFile,
	}); err != nil {
		t.Fatal(err)
	}
	rf, err := proto.ReadFrame(fs, proto.MaxFramePayload)
	if err != nil {
		t.Fatal(err)
	}
	var rres proto.FileReadResp
	if err := rf.DecodeJSON(&rres); err != nil || !bytes.Equal(rres.Content, content) {
		t.Fatalf("read mismatch or err=%v", err)
	}
	_ = fs.Close()

	// Dedicated chunked download stream.
	dl, err := mux.OpenChannel(proto.ChannelFileOps)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.WriteJSONFrame(dl, proto.ChannelFileOps, proto.MsgFileTransferStart, proto.FlagNone, proto.FileTransferStart{
		TransferID: "dl-1",
		Direction:  "download",
		RemotePath: testFile,
	}); err != nil {
		t.Fatal(err)
	}
	ackF, err := proto.ReadFrame(dl, 16*1024)
	if err != nil {
		t.Fatal(err)
	}
	var ack proto.FileTransferAck
	if err := ackF.DecodeJSON(&ack); err != nil || !ack.OK {
		t.Fatalf("download ack failed: %+v err=%v", ack, err)
	}
	var downloaded bytes.Buffer
	for {
		chF, cerr := proto.ReadFrame(dl, proto.MaxChunkSize+256)
		if cerr != nil {
			t.Fatal(cerr)
		}
		downloaded.Write(chF.Payload)
		if chF.Flags&proto.FlagLastChunk != 0 {
			break
		}
	}
	_ = dl.Close()
	if !bytes.Equal(downloaded.Bytes(), content) {
		t.Fatalf("chunked download mismatch: got %d want %d bytes", downloaded.Len(), len(content))
	}

	// Batch delete.
	delStream, err := mux.OpenChannel(proto.ChannelFileOps)
	if err != nil {
		t.Fatal(err)
	}
	_ = proto.WriteJSONFrame(delStream, proto.ChannelFileOps, proto.MsgFileDeleteReq, proto.FlagNone, proto.FileDeleteReq{
		Paths:     []string{testFile},
		Recursive: true,
	})
	df, err := proto.ReadFrame(delStream, 16*1024)
	if err != nil {
		t.Fatal(err)
	}
	var dres proto.FileDeleteResp
	if err := df.DecodeJSON(&dres); err != nil || len(dres.Deleted) != 1 {
		t.Fatalf("delete failed: %+v err=%v", dres, err)
	}
	_ = delStream.Close()
	if _, err := os.Stat(testFile); !os.IsNotExist(err) {
		t.Fatal("expected deleted file to not exist")
	}

	// 4. On-Demand Telemetry snapshot.
	tel, err := mux.OpenChannel(proto.ChannelTelemetry)
	if err != nil {
		t.Fatal(err)
	}
	defer tel.Close()
	_ = tel.SetDeadline(time.Now().Add(5 * time.Second))
	if err := proto.WriteJSONFrame(tel, proto.ChannelTelemetry, proto.MsgTelemetrySubscribe, proto.FlagNone, proto.TelemetrySubscribeReq{
		Mode:       proto.TelemetryModeFull,
		IntervalMs: 2000,
	}); err != nil {
		t.Fatal(err)
	}
	tf, err := proto.ReadFrame(tel, 256*1024)
	if err != nil {
		t.Fatal(err)
	}
	var snap proto.TelemetrySnapshot
	if err := tf.DecodeJSON(&snap); err != nil || snap.Memory.TotalBytes == 0 {
		t.Fatalf("invalid telemetry snapshot: %+v err=%v", snap, err)
	}
	_ = proto.WriteJSONFrame(tel, proto.ChannelTelemetry, proto.MsgTelemetrySubscribe, proto.FlagNone, proto.TelemetrySubscribeReq{
		Mode: proto.TelemetryModeOff,
	})
}
