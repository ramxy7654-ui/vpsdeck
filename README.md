# VPSDeck

**VPSDeck** adalah sistem remote access, manajemen file lengkap, dan monitoring server mandiri (*self-hosted*) lintas platform yang **sangat ringan (ultra-lightweight)** baik di sisi **VPS/PC target** maupun **Android Controller (32-bit & 64-bit)**.

Seluruh komunikasi dilindungi enkripsi **End-to-End (E2EE)** dengan arsitektur 3 komponen terintegrasi tanpa memerlukan konfigurasi IP publik manual maupun *port forwarding* pada perangkat target.

---

## Download Android APK (Langsung dari Repo)

| File APK | Arsitektur | Ukuran | Rekomendasi |
| :--- | :--- | :---: | :--- |
| **[VPSDeck-universal-release.apk](releases/VPSDeck-universal-release.apk?raw=true)** | 32-bit + 64-bit | **3.5 MB** | Paling aman untuk semua HP Android |
| **[VPSDeck-armeabi-v7a-release.apk](releases/VPSDeck-armeabi-v7a-release.apk?raw=true)** | **32-bit** (`armeabi-v7a`) | **3.4 MB** | HP Android 32-bit lawas / hemat RAM |
| **[VPSDeck-arm64-v8a-release.apk](releases/VPSDeck-arm64-v8a-release.apk?raw=true)** | **64-bit** (`arm64-v8a`) | **3.4 MB** | HP Android 64-bit modern |

---

## Ringkasan Ukuran Build (Terverifikasi)

| Komponen | Target / Arsitektur | Ukuran | Keterangan |
| :--- | :--- | :---: | :--- |
| **Relay Server** | Linux `amd64` (`CGO_ENABLED=0`) | **6.2 MB** | Binary statis (`-ldflags="-s -w"`), image Docker `scratch` |
| **Host Agent** | Linux `amd64` | **6.2 MB** | Headless VPS / Desktop (`CGO_ENABLED=0`) |
| **Host Agent** | Linux `arm64` | **5.8 MB** | ARM VPS / Raspberry Pi (`CGO_ENABLED=0`) |
| **Host Agent** | Windows `amd64` | **6.0 MB** | ConPTY + Win32 GDI pure-Go (`CGO_ENABLED=0`) |
| **Host Agent** | macOS `amd64` | **6.2 MB** | launchd LaunchDaemon (`CGO_ENABLED=0`) |
| **Host Agent** | macOS `arm64` | **5.8 MB** | Apple Silicon (`CGO_ENABLED=0`) |
| **Android APK** | `armeabi-v7a` (**32-bit**) | **3.4 MB** | Release R8 minify + shrink resources (`minSdk 24`) |
| **Android APK** | `arm64-v8a` (**64-bit**) | **3.4 MB** | Release R8 minify + shrink resources |
| **Android APK** | `universal` (32 + 64-bit) | **3.5 MB** | Satu APK untuk seluruh perangkat Android |

---

## Arsitektur & Struktur Monorepo

```mermaid
flowchart LR
  A["Android Controller APK<br/>(Kotlin + Compose, 2.5 MB)"] -->|"E2EE Tunnel (X25519 + AES-256-GCM)<br/>5-Channel yamux"| R["Relay Server<br/>(Go, 6.2 MB)"]
  H["Host Agent<br/>(Linux / Windows / macOS, ~6 MB)"] -->|"Outbound Register + HMAC Secret<br/>Zero-Copy 32 KiB Splice"| R
  A -.->|"Direct IP / LAN Fallback<br/>(Bypass Relay Bandwidth)"| H
```

```text
vpsdeck/
├── shared-proto/    # Framing biner 10-byte, E2EE X25519+AES-256-GCM, 5-channel yamux, HMAC auth
├── relay-server/    # Server rendezvous & blind relay (Go stdlib + shared-proto, Dockerfile scratch)
├── host-agent/      # Agent cross-platform (PTY/ConPTY, File Suite, on-demand Desktop & Telemetry)
│   └── scripts/     # Installer systemd (Linux), Scheduled Task (Windows), launchd (macOS)
├── android-app/     # Aplikasi Android native (Kotlin, Jetpack Compose, Room, Keystore, R8)
└── DEPLOYMENT.md    # Panduan deployment Relay Server, Host Agent, & signing APK
```

---

## Fitur Lengkap

### 1. Koneksi Fleksibel & Protocol Handshake
- **Device ID 9 Digit + PIN/Access Code**: Host Agent otomatis menghasilkan Device ID unik (mis. `714-031-836`) serta One-Time PIN atau Permanent Password. Mendukung input manual atau **Scan QR Code** (`vpsdeck://pair?...`).
- **Direct IP / LAN Fallback**: Mendukung koneksi langsung melalui `IP:Port` (satu jaringan Wi-Fi/LAN atau IP publik) sehingga transfer file besar dan Remote Desktop tidak membebani bandwidth Relay Server.
- **Protocol Version Handshake**: Memvalidasi `protocol_version` (`v1.0`) saat handshake awal. Jika versi APK dan Host Agent tidak kompatibel, error ditampilkan secara jelas tanpa crash.
- **5-Channel Multiplexing (`yamux`)**: Satu tunnel E2EE membawa 5 channel terpisah — `Control`, `PTY`, `FileOps`, `Desktop`, dan `Telemetry`.

### 2. Keamanan End-to-End & Proteksi Brute-Force
- **End-to-End Encryption (E2EE)**: **X25519 Ephemeral ECDH + HKDF-SHA256 + AES-256-GCM** dengan kunci searah (C2S/S2C), nonce monotonik, dan AAD. Relay Server hanya meneruskan byte terenkripsi (*blind splice*) tanpa bisa membaca isi sesi.
- **Pure-Kotlin RFC 7748 X25519 di Android**: Tidak bergantung pada native crypto API 33+, sehingga aman dan berjalan mulus pada HP Android **32-bit API 24+**.
- **Access Code Proof Tanpa Plaintext**: PIN/password diverifikasi memakai HMAC-SHA256 yang terikat pada transcript handshake E2EE.
- **Relay Secret Key HMAC & Anti Brute-Force**: Relay Server memverifikasi secret key menggunakan HMAC-SHA256 + validasi *clock skew* (±5 menit) + cache nonce anti-replay. Percobaan salah ID, secret key, atau PIN (yang dilaporkan Host melalui `MsgRelayAuthReport`) memicu **rate-limiting & auto-ban IP sementara** dengan *exponential backoff*.
- **Android Biometric / PIN App Lock**: Kunci sidik jari (*BiometricPrompt*) + fallback PIN 6 digit untuk melindungi akses root.
- **Room + Android Keystore**: Kredensial host tersimpan terenkripsi dengan kunci hardware-backed `AndroidKeyStore` (AES-256-GCM).
- **Backup & Restore Terenkripsi (`.vpsdeck.enc`)**: Export/import daftar host menggunakan Master Password (**AES-256-GCM + PBKDF2WithHmacSHA256**, 210.000 iterasi).

### 3. Akses Root / Administrator Penuh (Tab Terminal)
- **Linux & macOS**: Terminal interaktif penuh (PTY/VT100/ANSI) via `creack/pty`, mendukung `root` daemon (`systemd`/`launchd`) dan opsi `--auto-sudo` (`sudo -i`).
- **Windows**: PowerShell / CMD via **ConPTY** pure-Go (`kernel32.dll`) dengan fallback pipe otomatis.
- **Android (`termux/termux-app`)**: Menggunakan modul `terminal-emulator` dan `terminal-view` dengan batas scrollback ring-buffer **3.000 baris**, plus toolbar tombol ekstra (`ESC`, `TAB`, `CTRL`, `ALT`, Panah, `|`, `/`, `~`, `-`, `^C`).
- **Session Persistence Buffer**: Host Agent menyimpan buffer output PTY hingga **64 KiB selama 10 menit** sehingga perpindahan jaringan HP (Wi-Fi ↔ 4G/5G) menyambung ulang secara senyap tanpa memutus shell.

### 4. File Suite Lengkap (3 Tab Terpisah)
Akses penuh ke root `/` (Linux/macOS) dan seluruh drive `C:\..Z:\` (Windows):
- **Tab Files**: Navigasi direktori, toggle *hidden files*, pencarian, buat folder/file baru, rename, copy/move rekursif, `chmod` oktal (opsional rekursif), download ke HP, serta **hapus satuan & multi-select batch delete rekursif** dengan dialog konfirmasi keamanan.
- **Tab Editor (`Rosemoe/sora-editor`)**: Editor kode/teks bertema OLED Dark dengan **multi-file sub-tab**, line numbers, smooth scroll, undo/redo, **Find & Replace**, indikator *unsaved changes*, konfirmasi tutup tab, dan **Save atomic write** (`temp file → fsync → rename` + cek `expected_mtime`).
- **Tab Import**: Batch upload file/folder dari HP melalui Android Storage Access Framework (SAF) dan download dari Host ke HP menggunakan **chunked streaming 32 KiB** (hemat RAM VPS). Lengkap dengan opsi konflik (`overwrite` / `rename` / `skip`), **antrean real-time** (progress bar, KB/s–MB/s, Pause/Resume via `offset`, Cancel), dan riwayat transfer.

### 5. Remote Desktop On-Demand (Tab Desktop)
- **0% CPU saat Idle / Headless**: Screen capture hanya aktif ketika tab **Desktop** dibuka dan otomatis dihentikan (`MsgDesktopStop`) saat pindah tab atau keluar aplikasi.
- **Deteksi Linux VPS Headless**: Otomatis nonaktif pada VPS tanpa display (`DISPLAY`/`WAYLAND_DISPLAY`), dengan opsi menyalakan virtual display **`Xvfb`** secara on-demand (`--allow-xvfb`).
- **Backend Lintas Platform**: Linux X11/Xvfb (`xgb` + `xtest`), Windows Win32 GDI (`BitBlt` + mouse/key), macOS (`screencapture` + `osascript`).
- **Adaptive Streaming**: Resolusi default 720p (`540p`/`720p`/`1080p`), FPS adaptif (`8`/`12`/`20`), dan deteksi **dirty-rect delta** (mengirim 0 byte bila layar tidak berubah).
- **Kontrol Android**: Tap (klik kiri), long-press (klik kanan), pinch-to-zoom, pan, input teks virtual, dan sinkronisasi clipboard.

### 6. Live System Monitor On-Demand (Tab Monitor)
- Kolektor `gopsutil/v4` berjalan hanya saat dibutuhkan: mode `off`, `minibar` (interval lambat 7 detik untuk header sesi), dan `full` (1,5 detik saat tab **Monitor** aktif).
- **Grafik Live (`patrykandpatrick/vico`)**: Line chart dual-series real-time CPU (Emerald `#10B981`) & RAM (Cyan `#22D3EE`).
- **Metrik Lengkap**:
  - **CPU**: Model, core/thread, `% terpakai` vs `% tersisa`, load average (1/5/15), suhu.
  - **RAM & Swap**: Total, terpakai, **RAM tersisa (available)**, serta penggunaan Swap.
  - **Storage / Disk**: Daftar partisi/mount point lengkap dengan total, terpakai, **free space**, dan tipe filesystem.
  - **GPU (Auto-Detect satu kali)**: NVIDIA (`nvidia-smi`), AMD (`rocm-smi` CSV / Linux DRM sysfs) → menampilkan nama, `% GPU`, VRAM terpakai/total, dan suhu. Bila tidak ada GPU, menampilkan `"No Dedicated GPU"` tanpa polling berulang.
  - **Info Sistem & Network I/O**: OS, Kernel, Arch, Uptime, Upload TX/s, Download RX/s, dan total bytes.

### 7. Multi-Device & Sesi Persisten di Background
- Mendukung banyak sesi aktif bersamaan melalui **Session Switcher**.
- **`RemoteSessionService`** (Android Foreground Service `dataSync`): mempertahankan koneksi E2EE dan antrean transfer di latar belakang dengan `PARTIAL_WAKE_LOCK`, `WifiLock`, notifikasi jumlah sesi aktif + tombol **Disconnect All**, prompt **Ignore Battery Optimizations**, serta heartbeat ringan tiap 15 detik.

---

## Sistem Desain UI Android (OLED Dark Utility)

Terinspirasi dari utilitas teknis seperti Termius, Tailscale, dan ServerBox — **tanpa** tema ungu default, gradien berlebihan, atau emoji sebagai ikon:
- **Palet Warna**: Background `#0B0E14`, Surface `#131820`, Elevated `#19202B`, Hairline Border `#232A35`, Primary Emerald `#10B981`, Secondary Cyan `#22D3EE`, Warning Amber `#F59E0B`, Danger Rose `#EF4444`.
- **Tipografi**: Sans-serif (Inter style) untuk label UI & Monospace (JetBrains Mono style) untuk Device ID, IP, path, angka metrik, Terminal, dan Editor.
- **Ikon**: Material Symbols Outlined vektor konsisten (nol emoji di seluruh antarmuka).

---

## Quick Start

### 1. Tes Cepat Mode LAN / Direct IP (Tanpa Relay Server)
Jalankan di PC/Laptop atau VPS (membutuhkan Go `1.25+`):
```bash
git clone https://github.com/ramxy7654-ui/vpsdeck.git
cd vpsdeck/host-agent
go run . -direct-listen :9443 -set-password "123456" -show-qr
```
Scan QR code dari aplikasi Android **VPSDeck** pada jaringan Wi-Fi yang sama.

### 2. Deployment Relay Server & Daemon Permanen
Lihat panduan lengkap Docker (`scratch`), TLS 1.3, installer `systemd` (Linux), Scheduled Task `SYSTEM` (Windows), `launchd` (macOS), serta build/signing APK di **[DEPLOYMENT.md](DEPLOYMENT.md)**.

### 3. Build Manual Android APK (32-bit & 64-bit)
```bash
cd android-app
./gradlew assembleRelease
```
Output berada di `android-app/app/build/outputs/apk/release/`:
- `app-armeabi-v7a-release.apk` (32-bit)
- `app-arm64-v8a-release.apk` (64-bit)
- `app-universal-release.apk` (Universal)

---

## Verifikasi & Pengujian Otomatis

Seluruh modul telah melewati verifikasi berikut:
- `shared-proto`: `go vet` & 6/6 unit test (`PASS`) — kompatibilitas versi, Device ID/QR URI, framing biner, E2EE X25519+AES-256-GCM, 5-channel `yamux`, HMAC relay auth.
- `relay-server`: `go vet` & 3/3 integration test (`PASS`) — E2EE 5-channel end-to-end, `MsgRelayAuthReport` auto-ban PIN, `VERSION_MISMATCH` & wrong secret auto-ban.
- `host-agent`: `go vet`, 2/2 test (`PASS`), dan cross-compile sukses ke 5 target OS/arsitektur (`CGO_ENABLED=0`).
- `android-app`: `testDebugUnitTest` (termasuk vektor uji resmi RFC 7748 X25519), `lintVitalRelease`, dan `assembleRelease` dengan R8 minify (`BUILD SUCCESSFUL`).

---

## Library Open-Source yang Digunakan
- [`hashicorp/yamux`](https://github.com/hashicorp/yamux) — Multiplexing 5 channel
- [`creack/pty`](https://github.com/creack/pty) — Unix interactive PTY
- [`jezek/xgb`](https://github.com/jezek/xgb) — Pure-Go X11/Xvfb capture & XTest
- [`shirou/gopsutil`](https://github.com/shirou/gopsutil) — Cross-platform system telemetry
- [`skip2/go-qrcode`](https://github.com/skip2/go-qrcode) — Terminal ASCII pairing QR code
- [`termux/termux-app`](https://github.com/termux/termux-app) — `terminal-emulator` & `terminal-view`
- [`Rosemoe/sora-editor`](https://github.com/Rosemoe/sora-editor) — Code & text editor
- [`patrykandpatrick/vico`](https://github.com/patrykandpatrick/vico) — Native Compose live charts
- [`journeyapps/zxing-android-embedded`](https://github.com/journeyapps/zxing-android-embedded) — Lightweight QR scanner
