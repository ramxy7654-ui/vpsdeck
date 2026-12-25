package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"strings"
	"syscall"

	qrcode "github.com/skip2/go-qrcode"

	proto "vpsdeck/shared-proto"
)

func parseLogLevel(raw string) slog.Level {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "debug":
		return slog.LevelDebug
	case "warn", "warning":
		return slog.LevelWarn
	case "error":
		return slog.LevelError
	default:
		return slog.LevelInfo
	}
}

func main() {
	var (
		cfgPath      = flag.String("config", "", "Path to agent JSON config (default: system config path)")
		relayAddr    = flag.String("relay", "", "Relay server host:port (e.g. relay.example.com:8443)")
		relaySecret  = flag.String("relay-secret", "", "Shared Relay Secret Key")
		relayTLS     = flag.Bool("relay-tls", false, "Use TLS 1.3 when connecting to Relay Server")
		directListen = flag.String("direct-listen", "", "Direct IP/LAN listen address (e.g. :9443, 'off' to disable)")
		setPassword  = flag.String("set-password", "", "Set a permanent password/PIN (min 6 chars) and save hashed")
		resetCode    = flag.Bool("reset-code", false, "Generate a fresh one-time 6-digit access code")
		autoSudo     = flag.Bool("auto-sudo", false, "Auto-elevate PTY shell with 'sudo -i' when not running as root")
		allowXvfb    = flag.Bool("allow-xvfb", false, "Allow on-demand Xvfb virtual display on headless Linux VPS")
		showQR       = flag.Bool("show-qr", false, "Print pairing ASCII QR code in terminal")
		printURI     = flag.Bool("print-uri", false, "Print pairing URI and exit")
		logLevel     = flag.String("log-level", "", "Log level: debug, info, warn, error")
	)
	flag.Parse()

	state, _, err := loadOrInitAgentState(*cfgPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "config error: %v\n", err)
		os.Exit(1)
	}

	// Apply explicit CLI overrides & persist.
	dirty := false
	if *relayAddr != "" {
		state.UpdateConfig(func(c *PersistentConfig) { c.RelayAddr = *relayAddr })
		dirty = true
	}
	if envRelay := strings.TrimSpace(os.Getenv("VPSDECK_RELAY")); envRelay != "" && *relayAddr == "" {
		state.UpdateConfig(func(c *PersistentConfig) { c.RelayAddr = envRelay })
		dirty = true
	}
	if *relaySecret != "" {
		state.UpdateConfig(func(c *PersistentConfig) { c.RelaySecret = *relaySecret })
		dirty = true
	}
	if envSec := strings.TrimSpace(os.Getenv("VPSDECK_RELAY_SECRET")); envSec != "" && *relaySecret == "" {
		state.UpdateConfig(func(c *PersistentConfig) { c.RelaySecret = envSec })
		dirty = true
	}
	if *relayTLS {
		state.UpdateConfig(func(c *PersistentConfig) { c.RelayTLS = true })
		dirty = true
	}
	if *directListen != "" {
		val := *directListen
		if strings.EqualFold(val, "off") || strings.EqualFold(val, "none") {
			val = ""
		}
		state.UpdateConfig(func(c *PersistentConfig) { c.DirectListen = val })
		dirty = true
	}
	if *autoSudo {
		state.UpdateConfig(func(c *PersistentConfig) { c.AutoSudo = true })
		dirty = true
	}
	if *allowXvfb {
		state.UpdateConfig(func(c *PersistentConfig) { c.AllowXvfb = true })
		dirty = true
	}
	if *logLevel != "" {
		state.UpdateConfig(func(c *PersistentConfig) { c.LogLevel = *logLevel })
		dirty = true
	}
	if *setPassword != "" {
		if err := state.SetAccessCode(*setPassword, true); err != nil {
			fmt.Fprintf(os.Stderr, "password error: %v\n", err)
			os.Exit(2)
		}
		dirty = true
	} else if *resetCode {
		if err := state.RotateAccessCode(false); err != nil {
			fmt.Fprintf(os.Stderr, "reset code error: %v\n", err)
			os.Exit(2)
		}
		dirty = true
	}
	if dirty {
		if err := state.Save(); err != nil {
			fmt.Fprintf(os.Stderr, "save config error: %v\n", err)
			os.Exit(1)
		}
	}

	cfg, _, runtimeCode := state.Snapshot()
	directAddrs := discoverDirectAddrs(cfg.DirectListen)
	primaryDirect := ""
	if len(directAddrs) > 0 {
		primaryDirect = directAddrs[0]
	}

	pairURI, _ := proto.BuildPairingURI(proto.PairingInfo{
		DeviceID: cfg.DeviceID,
		Relay:    cfg.RelayAddr,
		Direct:   primaryDirect,
		Code:     runtimeCode,
	})

	if *printURI {
		fmt.Println(pairURI)
		return
	}

	fmt.Println("========================================")
	fmt.Printf(" VPSDeck Host Agent (proto v%s)\n", proto.FormatVersion(proto.ProtocolVersion))
	fmt.Println("========================================")
	fmt.Printf(" Device ID : %s\n", cfg.DeviceID)
	if runtimeCode != "" {
		mode := "One-Time"
		if cfg.PermanentCode {
			mode = "Permanent"
		}
		fmt.Printf(" PIN/Code  : %s (%s)\n", runtimeCode, mode)
	} else {
		fmt.Println(" PIN/Code  : <permanent password configured>")
	}
	if cfg.RelayAddr != "" {
		fmt.Printf(" Relay     : %s (TLS=%v)\n", cfg.RelayAddr, cfg.RelayTLS)
	} else {
		fmt.Println(" Relay     : disabled (Direct IP/LAN mode)")
	}
	if cfg.DirectListen != "" {
		fmt.Printf(" Direct    : %s", cfg.DirectListen)
		if len(directAddrs) > 0 {
			fmt.Printf(" (%s)", strings.Join(directAddrs, ", "))
		}
		fmt.Println()
	}
	fmt.Printf(" Config    : %s\n", state.path)
	if pairURI != "" {
		fmt.Printf(" Pair URI  : %s\n", pairURI)
	}
	fmt.Println("========================================")

	if *showQR && pairURI != "" {
		if q, err := qrcode.New(pairURI, qrcode.Low); err == nil {
			fmt.Println(q.ToSmallString(false))
		}
	}

	logger := slog.New(slog.NewTextHandler(os.Stdout, &slog.HandlerOptions{
		Level: parseLogLevel(cfg.LogLevel),
	}))

	agent := NewAgent(state, logger)
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	if err := agent.Run(ctx); err != nil {
		logger.Error("agent exited with error", "err", err)
		os.Exit(1)
	}
	logger.Info("host agent stopped cleanly")
}
