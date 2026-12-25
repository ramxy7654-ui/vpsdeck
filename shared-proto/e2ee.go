package proto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

const (
	e2eeKeySize      = 32
	e2eeNonceSize    = 12
	e2eePubKeySize   = 32
	e2eeRandomSize   = 32
	e2eeHelloSize    = 4 + 4 + e2eePubKeySize + e2eeRandomSize // Magic(4)+Version(4)+Pub(32)+Nonce(32) = 72B
	e2eeTagSize      = 16
	e2eeStatusOK     = uint8(0)
	e2eeStatusErr    = uint8(1)
	e2eeMaxSeq       = ^uint64(0)
)

var (
	e2eeHelloMagic = [4]byte{'V', 'D', 'E', '2'}
	dirC2S         = [4]byte{'C', '2', 'S', 0}
	dirS2C         = [4]byte{'S', '2', 'C', 0}

	ErrE2EEBadHello    = errors.New("invalid E2EE handshake hello")
	ErrE2EEBadRecord   = errors.New("invalid E2EE record length")
	ErrE2EENonceExhaust = errors.New("E2EE nonce sequence exhausted")
)

// HandshakeResult contains the established E2EE connection and transcript metadata.
type HandshakeResult struct {
	Conn           *SecureConn
	RemoteVersion  uint32
	AuthKey        [e2eeKeySize]byte
	TranscriptHash [32]byte
}

// SecureConn implements an authenticated, forward-secret E2EE stream (X25519 + HKDF-SHA256 + AES-256-GCM)
// wrapping any net.Conn with directional keys and strict monotonic sequence nonces.
type SecureConn struct {
	raw net.Conn

	readMu   sync.Mutex
	readAEAD cipher.AEAD
	readDir  [4]byte
	readSeq  uint64
	readBuf  []byte
	readHdr  [4]byte

	writeMu   sync.Mutex
	writeAEAD cipher.AEAD
	writeDir  [4]byte
	writeSeq  uint64
	writeBuf  []byte
}

func newSecureConn(raw net.Conn, isClient bool, c2sKey, s2cKey []byte) (*SecureConn, error) {
	c2sBlock, err := aes.NewCipher(c2sKey)
	if err != nil {
		return nil, err
	}
	c2sAEAD, err := cipher.NewGCM(c2sBlock)
	if err != nil {
		return nil, err
	}
	s2cBlock, err := aes.NewCipher(s2cKey)
	if err != nil {
		return nil, err
	}
	s2cAEAD, err := cipher.NewGCM(s2cBlock)
	if err != nil {
		return nil, err
	}

	sc := &SecureConn{
		raw:      raw,
		writeBuf: make([]byte, 4+MaxE2EERecordSize+e2eeTagSize),
	}
	if isClient {
		sc.writeAEAD = c2sAEAD
		sc.writeDir = dirC2S
		sc.readAEAD = s2cAEAD
		sc.readDir = dirS2C
	} else {
		sc.writeAEAD = s2cAEAD
		sc.writeDir = dirS2C
		sc.readAEAD = c2sAEAD
		sc.readDir = dirC2S
	}
	return sc, nil
}

func deriveSessionKeys(shared, clientHello, serverHello []byte) (c2s, s2c, auth [e2eeKeySize]byte, transcript [32]byte, err error) {
	h := sha256.New()
	h.Write([]byte("vpsdeck-e2ee-transcript-v1"))
	h.Write(clientHello)
	h.Write(serverHello)
	sum := h.Sum(nil)
	copy(transcript[:], sum)

	k1, err := hkdf.Key(sha256.New, shared, transcript[:], "vpsdeck-e2ee-c2s-key", e2eeKeySize)
	if err != nil {
		return c2s, s2c, auth, transcript, err
	}
	k2, err := hkdf.Key(sha256.New, shared, transcript[:], "vpsdeck-e2ee-s2c-key", e2eeKeySize)
	if err != nil {
		return c2s, s2c, auth, transcript, err
	}
	ka, err := hkdf.Key(sha256.New, shared, transcript[:], "vpsdeck-e2ee-auth-key", e2eeKeySize)
	if err != nil {
		return c2s, s2c, auth, transcript, err
	}
	copy(c2s[:], k1)
	copy(s2c[:], k2)
	copy(auth[:], ka)
	return c2s, s2c, auth, transcript, nil
}

func encodeHello(dst []byte, version uint32, pubKey, random []byte) {
	copy(dst[0:4], e2eeHelloMagic[:])
	binary.BigEndian.PutUint32(dst[4:8], version)
	copy(dst[8:40], pubKey)
	copy(dst[40:72], random)
}

func parseHello(src []byte) (version uint32, pubKey, random []byte, err error) {
	if len(src) != e2eeHelloSize {
		return 0, nil, nil, ErrE2EEBadHello
	}
	if src[0] != e2eeHelloMagic[0] || src[1] != e2eeHelloMagic[1] ||
		src[2] != e2eeHelloMagic[2] || src[3] != e2eeHelloMagic[3] {
		return 0, nil, nil, ErrE2EEBadHello
	}
	version = binary.BigEndian.Uint32(src[4:8])
	return version, src[8:40], src[40:72], nil
}

// HandshakeClient initiates the E2EE X25519 handshake with protocol version verification.
func HandshakeClient(conn net.Conn, localVersion uint32) (*HandshakeResult, error) {
	curve := ecdh.X25519()
	priv, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate client ephemeral key: %w", err)
	}
	var clientRand [e2eeRandomSize]byte
	if _, err := rand.Read(clientRand[:]); err != nil {
		return nil, fmt.Errorf("generate client nonce: %w", err)
	}

	var clientHello [e2eeHelloSize]byte
	encodeHello(clientHello[:], localVersion, priv.PublicKey().Bytes(), clientRand[:])
	if _, err := conn.Write(clientHello[:]); err != nil {
		return nil, fmt.Errorf("send client hello: %w", err)
	}

	var status [1]byte
	if _, err := io.ReadFull(conn, status[:]); err != nil {
		return nil, fmt.Errorf("read server hello status: %w", err)
	}
	if status[0] != e2eeStatusOK {
		var errHdr [6]byte
		if _, err := io.ReadFull(conn, errHdr[:]); err != nil {
			return nil, ErrE2EEBadHello
		}
		remoteVer := binary.BigEndian.Uint32(errHdr[0:4])
		msgLen := int(binary.BigEndian.Uint16(errHdr[4:6]))
		var msg string
		if msgLen > 0 && msgLen <= 1024 {
			buf := make([]byte, msgLen)
			_, _ = io.ReadFull(conn, buf)
			msg = string(buf)
		}
		if err := CheckVersionCompatibility(localVersion, remoteVer, "host agent"); err != nil {
			return nil, err
		}
		if msg != "" {
			return nil, errors.New(msg)
		}
		return nil, ErrE2EEBadHello
	}

	var serverHello [e2eeHelloSize]byte
	if _, err := io.ReadFull(conn, serverHello[:]); err != nil {
		return nil, fmt.Errorf("read server hello: %w", err)
	}
	remoteVer, serverPubBytes, _, err := parseHello(serverHello[:])
	if err != nil {
		return nil, err
	}
	if err := CheckVersionCompatibility(localVersion, remoteVer, "host agent"); err != nil {
		return nil, err
	}
	serverPub, err := curve.NewPublicKey(serverPubBytes)
	if err != nil {
		return nil, fmt.Errorf("invalid server X25519 key: %w", err)
	}
	shared, err := priv.ECDH(serverPub)
	if err != nil {
		return nil, fmt.Errorf("X25519 key agreement: %w", err)
	}

	c2s, s2c, auth, transcript, err := deriveSessionKeys(shared, clientHello[:], serverHello[:])
	if err != nil {
		return nil, fmt.Errorf("derive E2EE keys: %w", err)
	}
	sc, err := newSecureConn(conn, true, c2s[:], s2c[:])
	if err != nil {
		return nil, err
	}
	return &HandshakeResult{
		Conn:           sc,
		RemoteVersion:  remoteVer,
		AuthKey:        auth,
		TranscriptHash: transcript,
	}, nil
}

// HandshakeServer accepts an E2EE X25519 handshake, enforcing protocol version compatibility.
func HandshakeServer(conn net.Conn, localVersion uint32) (*HandshakeResult, error) {
	var clientHello [e2eeHelloSize]byte
	if _, err := io.ReadFull(conn, clientHello[:]); err != nil {
		return nil, fmt.Errorf("read client hello: %w", err)
	}
	remoteVer, clientPubBytes, _, err := parseHello(clientHello[:])
	if err != nil {
		sendServerHelloErr(conn, localVersion, err.Error())
		return nil, err
	}
	if err := CheckVersionCompatibility(localVersion, remoteVer, "controller"); err != nil {
		sendServerHelloErr(conn, localVersion, err.Error())
		return nil, err
	}

	curve := ecdh.X25519()
	clientPub, err := curve.NewPublicKey(clientPubBytes)
	if err != nil {
		sendServerHelloErr(conn, localVersion, "invalid client public key")
		return nil, fmt.Errorf("invalid client X25519 key: %w", err)
	}
	priv, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate server ephemeral key: %w", err)
	}
	var serverRand [e2eeRandomSize]byte
	if _, err := rand.Read(serverRand[:]); err != nil {
		return nil, fmt.Errorf("generate server nonce: %w", err)
	}

	var serverHello [e2eeHelloSize]byte
	encodeHello(serverHello[:], localVersion, priv.PublicKey().Bytes(), serverRand[:])

	out := make([]byte, 1+e2eeHelloSize)
	out[0] = e2eeStatusOK
	copy(out[1:], serverHello[:])
	if _, err := conn.Write(out); err != nil {
		return nil, fmt.Errorf("send server hello: %w", err)
	}

	shared, err := priv.ECDH(clientPub)
	if err != nil {
		return nil, fmt.Errorf("X25519 key agreement: %w", err)
	}
	c2s, s2c, auth, transcript, err := deriveSessionKeys(shared, clientHello[:], serverHello[:])
	if err != nil {
		return nil, fmt.Errorf("derive E2EE keys: %w", err)
	}
	sc, err := newSecureConn(conn, false, c2s[:], s2c[:])
	if err != nil {
		return nil, err
	}
	return &HandshakeResult{
		Conn:           sc,
		RemoteVersion:  remoteVer,
		AuthKey:        auth,
		TranscriptHash: transcript,
	}, nil
}

func sendServerHelloErr(conn net.Conn, localVersion uint32, msg string) {
	if len(msg) > 512 {
		msg = msg[:512]
	}
	buf := make([]byte, 1+4+2+len(msg))
	buf[0] = e2eeStatusErr
	binary.BigEndian.PutUint32(buf[1:5], localVersion)
	binary.BigEndian.PutUint16(buf[5:7], uint16(len(msg)))
	copy(buf[7:], msg)
	_, _ = conn.Write(buf)
}

// ComputeAccessCodeProof creates a transcript-bound HMAC proof demonstrating knowledge
// of the access code hash without sending the code or its hash over the wire.
func ComputeAccessCodeProof(authKey [e2eeKeySize]byte, transcript [32]byte, codeHash []byte) []byte {
	mac := hmac.New(sha256.New, authKey[:])
	mac.Write([]byte("vpsdeck-code-proof-v1"))
	mac.Write(transcript[:])
	mac.Write(codeHash)
	return mac.Sum(nil)
}

// VerifyAccessCodeProof verifies a peer's access code proof in constant time.
func VerifyAccessCodeProof(authKey [e2eeKeySize]byte, transcript [32]byte, expectedCodeHash, proof []byte) bool {
	expected := ComputeAccessCodeProof(authKey, transcript, expectedCodeHash)
	return ConstantTimeEqual(expected, proof)
}

func buildNonce(dst []byte, dir [4]byte, seq uint64) {
	copy(dst[0:4], dir[:])
	binary.BigEndian.PutUint64(dst[4:12], seq)
}

// Write encrypts p in <=32 KiB AES-256-GCM chunks and writes framed records.
func (s *SecureConn) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	total := 0
	var nonce [e2eeNonceSize]byte
	for len(p) > 0 {
		if s.writeSeq == e2eeMaxSeq {
			return total, ErrE2EENonceExhaust
		}
		chunkLen := len(p)
		if chunkLen > MaxE2EERecordSize {
			chunkLen = MaxE2EERecordSize
		}
		chunk := p[:chunkLen]

		buildNonce(nonce[:], s.writeDir, s.writeSeq)
		s.writeSeq++

		var aad [8]byte
		binary.BigEndian.PutUint64(aad[:], s.writeSeq-1)

		sealed := s.writeAEAD.Seal(s.writeBuf[4:4], nonce[:], chunk, aad[:])
		recLen := uint32(len(sealed))
		binary.BigEndian.PutUint32(s.writeBuf[0:4], recLen)

		if _, err := s.raw.Write(s.writeBuf[:4+recLen]); err != nil {
			return total, err
		}
		total += chunkLen
		p = p[chunkLen:]
	}
	return total, nil
}

// Read decrypts the next AES-256-GCM record and copies plaintext into p.
func (s *SecureConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	s.readMu.Lock()
	defer s.readMu.Unlock()

	if len(s.readBuf) > 0 {
		n := copy(p, s.readBuf)
		s.readBuf = s.readBuf[n:]
		return n, nil
	}

	if _, err := io.ReadFull(s.raw, s.readHdr[:]); err != nil {
		return 0, err
	}
	recLen := binary.BigEndian.Uint32(s.readHdr[:])
	if recLen < e2eeTagSize || recLen > MaxE2EERecordSize+e2eeTagSize {
		return 0, fmt.Errorf("%w: %d", ErrE2EEBadRecord, recLen)
	}
	if s.readSeq == e2eeMaxSeq {
		return 0, ErrE2EENonceExhaust
	}

	cipherBuf := make([]byte, recLen)
	if _, err := io.ReadFull(s.raw, cipherBuf); err != nil {
		return 0, err
	}

	var nonce [e2eeNonceSize]byte
	buildNonce(nonce[:], s.readDir, s.readSeq)
	var aad [8]byte
	binary.BigEndian.PutUint64(aad[:], s.readSeq)
	s.readSeq++

	plain, err := s.readAEAD.Open(cipherBuf[:0], nonce[:], cipherBuf, aad[:])
	if err != nil {
		return 0, fmt.Errorf("E2EE decrypt failed: %w", err)
	}
	n := copy(p, plain)
	if n < len(plain) {
		s.readBuf = append(s.readBuf[:0], plain[n:]...)
	}
	return n, nil
}

func (s *SecureConn) Close() error                       { return s.raw.Close() }
func (s *SecureConn) LocalAddr() net.Addr                { return s.raw.LocalAddr() }
func (s *SecureConn) RemoteAddr() net.Addr               { return s.raw.RemoteAddr() }
func (s *SecureConn) SetDeadline(t time.Time) error      { return s.raw.SetDeadline(t) }
func (s *SecureConn) SetReadDeadline(t time.Time) error  { return s.raw.SetReadDeadline(t) }
func (s *SecureConn) SetWriteDeadline(t time.Time) error { return s.raw.SetWriteDeadline(t) }
