package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"

	proto "vpsdeck/shared-proto"
)

// PersistentConfig holds Host Agent identity and runtime settings persisted to disk (mode 0600).
type PersistentConfig struct {
	DeviceID         string `json:"device_id"`
	CodeSalt         string `json:"code_salt"`
	CodeHashHex      string `json:"code_hash"`
	PermanentCode    bool   `json:"permanent_code"`
	RelayAddr        string `json:"relay_addr"`
	RelaySecret      string `json:"relay_secret"`
	RelayTLS         bool   `json:"relay_tls"`
	RelayTLSInsecure bool   `json:"relay_tls_insecure,omitempty"`
	DirectListen     string `json:"direct_listen"`
	AutoSudo         bool   `json:"auto_sudo"`
	AllowXvfb        bool   `json:"allow_xvfb"`
	LogLevel         string `json:"log_level"`
}

// AgentState manages persistent config and active runtime pairing code (never stored plaintext for permanent password after hashing).
type AgentState struct {
	mu           sync.RWMutex
	path         string
	cfg          PersistentConfig
	runtimeCode  string // Displayed at startup when generated (one-time or newly generated permanent)
	codeHash     []byte
}

func defaultConfigPath() string {
	switch runtime.GOOS {
	case "windows":
		if pd := os.Getenv("ProgramData"); pd != "" {
			return filepath.Join(pd, "VPSDeck", "agent.json")
		}
		if home, err := os.UserConfigDir(); err == nil {
			return filepath.Join(home, "VPSDeck", "agent.json")
		}
	case "darwin":
		if os.Geteuid() == 0 {
			return "/Library/Application Support/VPSDeck/agent.json"
		}
	default:
		if os.Geteuid() == 0 {
			return "/etc/vpsdeck/agent.json"
		}
	}
	if dir, err := os.UserConfigDir(); err == nil {
		return filepath.Join(dir, "vpsdeck", "agent.json")
	}
	return "agent.json"
}

func loadOrInitAgentState(cfgPath string) (*AgentState, bool, error) {
	if cfgPath == "" {
		cfgPath = defaultConfigPath()
	}
	st := &AgentState{path: cfgPath}
	isNew := false

	data, err := os.ReadFile(cfgPath)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return nil, false, fmt.Errorf("read config %s: %w", cfgPath, err)
		}
		isNew = true
		id, err := proto.GenerateDeviceID()
		if err != nil {
			return nil, false, err
		}
		st.cfg = PersistentConfig{
			DeviceID:     id,
			DirectListen: ":9443",
			AutoSudo:     false,
			LogLevel:     "info",
		}
		if err := st.RotateAccessCode(false); err != nil {
			return nil, false, err
		}
		return st, isNew, st.Save()
	}

	if err := json.Unmarshal(data, &st.cfg); err != nil {
		return nil, false, fmt.Errorf("parse config %s: %w", cfgPath, err)
	}
	if _, err := proto.NormalizeDeviceID(st.cfg.DeviceID); err != nil {
		id, gerr := proto.GenerateDeviceID()
		if gerr != nil {
			return nil, false, gerr
		}
		st.cfg.DeviceID = id
		isNew = true
	}

	if !st.cfg.PermanentCode || st.cfg.CodeHashHex == "" || st.cfg.CodeSalt == "" {
		if err := st.RotateAccessCode(false); err != nil {
			return nil, false, err
		}
		isNew = true
	} else {
		hashBytes, err := hex.DecodeString(st.cfg.CodeHashHex)
		if err != nil || len(hashBytes) != 32 {
			return nil, false, errors.New("corrupt code_hash in config; run with --reset-code")
		}
		st.codeHash = hashBytes
	}

	if isNew {
		_ = st.Save()
	}
	return st, isNew, nil
}

// RotateAccessCode generates a new 6-digit random access code.
func (s *AgentState) RotateAccessCode(permanent bool) error {
	code, err := proto.GenerateAccessCode(6)
	if err != nil {
		return err
	}
	return s.SetAccessCode(code, permanent)
}

// SetAccessCode sets a custom or generated PIN/password, hashing it with a fresh random salt.
func (s *AgentState) SetAccessCode(code string, permanent bool) error {
	code = strings.TrimSpace(code)
	if len(code) < 6 {
		return errors.New("access code / password must be at least 6 characters")
	}
	salt, err := proto.GenerateSalt()
	if err != nil {
		return err
	}
	hash, err := proto.HashAccessCode(salt, code)
	if err != nil {
		return err
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	s.cfg.CodeSalt = salt
	s.cfg.CodeHashHex = hex.EncodeToString(hash)
	s.cfg.PermanentCode = permanent
	s.codeHash = hash
	s.runtimeCode = code
	return nil
}

// Save writes the configuration atomically with restrictive 0600 permissions.
func (s *AgentState) Save() error {
	s.mu.RLock()
	cfgCopy := s.cfg
	path := s.path
	s.mu.RUnlock()

	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return fmt.Errorf("create config dir: %w", err)
	}
	raw, err := json.MarshalIndent(cfgCopy, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp." + randomHex(4)
	if err := os.WriteFile(tmp, raw, 0600); err != nil {
		return fmt.Errorf("write temp config: %w", err)
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return fmt.Errorf("commit config: %w", err)
	}
	return nil
}

func (s *AgentState) Snapshot() (PersistentConfig, []byte, string) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	hashCopy := make([]byte, len(s.codeHash))
	copy(hashCopy, s.codeHash)
	return s.cfg, hashCopy, s.runtimeCode
}

func (s *AgentState) UpdateConfig(fn func(*PersistentConfig)) {
	s.mu.Lock()
	fn(&s.cfg)
	s.mu.Unlock()
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// discoverDirectAddrs returns non-loopback local IP:port candidates for Direct IP/LAN fallback.
func discoverDirectAddrs(listenAddr string) []string {
	if listenAddr == "" {
		return nil
	}
	_, port, err := net.SplitHostPort(listenAddr)
	if err != nil || port == "" {
		return nil
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var addrs []string
	seen := make(map[string]bool)
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		ifAddrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range ifAddrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() {
				continue
			}
			if ip4 := ip.To4(); ip4 != nil {
				candidate := net.JoinHostPort(ip4.String(), port)
				if !seen[candidate] {
					seen[candidate] = true
					addrs = append(addrs, candidate)
				}
			}
		}
	}
	return addrs
}
