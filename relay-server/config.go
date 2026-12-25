package main

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds runtime settings for the VPSDeck Relay Server.
type Config struct {
	ListenAddr       string
	HealthListenAddr string
	SecretKey        string
	GeneratedSecret  bool

	TLSCertFile string
	TLSKeyFile  string

	MaxHosts   int
	MaxPending int
	MaxTunnels int

	ConnRatePerMin   int
	MaxAuthFails     int
	FailWindow       time.Duration
	BanDuration      time.Duration
	MaxBanDuration   time.Duration
	TrustedCIDRs     []string

	PairTimeout     time.Duration
	SignalTimeout   time.Duration
	HeartbeatSec    int
	LogLevel        string
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func envInt(key string, fallback int) int {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return n
		}
	}
	return fallback
}

func envDuration(key string, fallback time.Duration) time.Duration {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		if d, err := time.ParseDuration(v); err == nil {
			return d
		}
	}
	return fallback
}

func parseConfig(args []string) (Config, error) {
	fs := flag.NewFlagSet("relay-server", flag.ContinueOnError)

	var cfg Config
	var trustedRaw string
	var allowAutoSecret bool

	fs.StringVar(&cfg.ListenAddr, "listen", envOr("RELAY_LISTEN", ":8443"), "TCP/TLS listen address")
	fs.StringVar(&cfg.HealthListenAddr, "health-listen", envOr("RELAY_HEALTH_LISTEN", ""), "Optional HTTP /healthz listen address (empty = disabled)")
	fs.StringVar(&cfg.SecretKey, "secret", envOr("RELAY_SECRET", ""), "Shared Relay Secret Key (required in production)")
	fs.BoolVar(&allowAutoSecret, "auto-secret", envOr("RELAY_AUTO_SECRET", "") == "true", "Auto-generate an ephemeral secret if RELAY_SECRET is unset (dev only)")

	fs.StringVar(&cfg.TLSCertFile, "tls-cert", envOr("RELAY_TLS_CERT", ""), "Optional TLS certificate PEM path")
	fs.StringVar(&cfg.TLSKeyFile, "tls-key", envOr("RELAY_TLS_KEY", ""), "Optional TLS private key PEM path")

	fs.IntVar(&cfg.MaxHosts, "max-hosts", envInt("RELAY_MAX_HOSTS", 1024), "Maximum concurrent registered hosts")
	fs.IntVar(&cfg.MaxPending, "max-pending", envInt("RELAY_MAX_PENDING", 256), "Maximum concurrent pending pairing requests")
	fs.IntVar(&cfg.MaxTunnels, "max-tunnels", envInt("RELAY_MAX_TUNNELS", 2048), "Maximum concurrent active E2EE tunnels")

	fs.IntVar(&cfg.ConnRatePerMin, "conn-rate", envInt("RELAY_CONN_RATE", 30), "Max new TCP connections per minute per IP")
	fs.IntVar(&cfg.MaxAuthFails, "max-fails", envInt("RELAY_MAX_FAILS", 5), "Failed auth/ID/PIN attempts before temporary IP ban")
	fs.DurationVar(&cfg.FailWindow, "fail-window", envDuration("RELAY_FAIL_WINDOW", 2*time.Minute), "Sliding window for counting failures")
	fs.DurationVar(&cfg.BanDuration, "ban-duration", envDuration("RELAY_BAN_DURATION", 15*time.Minute), "Initial temporary ban duration")
	fs.DurationVar(&cfg.MaxBanDuration, "max-ban-duration", envDuration("RELAY_MAX_BAN_DURATION", 2*time.Hour), "Maximum backoff ban duration for repeat offenders")
	fs.StringVar(&trustedRaw, "trusted-cidrs", envOr("RELAY_TRUSTED_CIDRS", ""), "Comma-separated CIDR list exempt from rate limiting (e.g. 127.0.0.1/32)")

	fs.DurationVar(&cfg.PairTimeout, "pair-timeout", envDuration("RELAY_PAIR_TIMEOUT", 15*time.Second), "Time to wait for Host Agent to accept an incoming tunnel")
	fs.DurationVar(&cfg.SignalTimeout, "signal-timeout", envDuration("RELAY_SIGNAL_TIMEOUT", 10*time.Second), "Deadline for initial relay signaling frame")
	fs.IntVar(&cfg.HeartbeatSec, "heartbeat-sec", envInt("RELAY_HEARTBEAT_SEC", 15), "Control connection heartbeat interval in seconds")
	fs.StringVar(&cfg.LogLevel, "log-level", envOr("RELAY_LOG_LEVEL", "info"), "Log level: debug, info, warn, error")

	if err := fs.Parse(args); err != nil {
		return Config{}, err
	}

	if trustedRaw != "" {
		for _, part := range strings.Split(trustedRaw, ",") {
			if p := strings.TrimSpace(part); p != "" {
				cfg.TrustedCIDRs = append(cfg.TrustedCIDRs, p)
			}
		}
	}

	if cfg.SecretKey == "" {
		if allowAutoSecret {
			var b [24]byte
			if _, err := rand.Read(b[:]); err != nil {
				return Config{}, fmt.Errorf("generate ephemeral secret: %w", err)
			}
			cfg.SecretKey = hex.EncodeToString(b[:])
			cfg.GeneratedSecret = true
		} else {
			return Config{}, errors.New("relay secret key is required (--secret or RELAY_SECRET); use --auto-secret for ephemeral dev keys")
		}
	} else if len(cfg.SecretKey) < 16 {
		return Config{}, errors.New("relay secret key must be at least 16 characters long")
	}

	if (cfg.TLSCertFile == "") != (cfg.TLSKeyFile == "") {
		return Config{}, errors.New("both --tls-cert and --tls-key must be provided together")
	}
	if cfg.MaxHosts < 1 || cfg.MaxPending < 1 || cfg.MaxTunnels < 1 {
		return Config{}, errors.New("max-hosts, max-pending, and max-tunnels must be >= 1")
	}
	if cfg.HeartbeatSec < 5 {
		cfg.HeartbeatSec = 5
	}
	if cfg.MaxBanDuration < cfg.BanDuration {
		cfg.MaxBanDuration = cfg.BanDuration
	}
	return cfg, nil
}
