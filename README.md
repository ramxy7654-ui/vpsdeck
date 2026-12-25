# VPSDeck

Ultra-lightweight self-hosted cross-platform remote access, file suite, and real-time monitor system.

## Components
- **`shared-proto/`** — Binary framing, protocol version handshake (`v1.0`), X25519 + HKDF-SHA256 + AES-256-GCM E2EE, and 5-channel `yamux` multiplexing.
- **`relay-server/`** — Go rendezvous & blind E2EE relay (`6.2 MB`, HMAC secret auth, per-IP rate limiting + temporary auto-ban, `Dockerfile` scratch).
- **`host-agent/`** — Cross-platform Go agent (`5.8–6.2 MB`, `CGO_ENABLED=0`) for Linux, Windows, and macOS (Device ID + PIN/QR, Direct IP/LAN fallback, PTY/ConPTY + 64 KiB/10m persistence buffer, File Ops + chunked 32 KiB transfers, on-demand Desktop capture & Telemetry + GPU auto-detect).
- **`android-app/`** — Kotlin + Jetpack Compose controller (`2.5 MB` R8-minified, supports **32-bit `armeabi-v7a`** & **64-bit `arm64-v8a`**): OLED Dark UI, Biometric/PIN lock, Room + Android Keystore, `.vpsdeck.enc` backup, persistent `RemoteSessionService`, `termux/termux-app` Terminal, `Rosemoe/sora-editor` Editor, SAF Batch Import/Export, on-demand Desktop, and `patrykandpatrick/vico` Monitor.

See [DEPLOYMENT.md](DEPLOYMENT.md) for deployment and testing instructions.
