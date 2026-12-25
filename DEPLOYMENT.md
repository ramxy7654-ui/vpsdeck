# VPSDeck — Deployment & Release Guide

Panduan lengkap menjalankan seluruh komponen VPSDeck (Relay Server, Host Agent cross-platform, dan Android Controller APK 32-bit/64-bit).

---

## 1. Relay Server (VPS Publik / Self-Hosted)

Binary statis sudah tersedia di `relay-server/relay-server` (`6.2 MB`, `CGO_ENABLED=0`).

### Opsi A — Docker (`scratch` image < 10 MB)
Jalankan dari **root monorepo**:
```bash
docker build -f relay-server/Dockerfile -t vpsdeck-relay:latest .

docker run -d --name vpsdeck-relay \
  --restart unless-stopped \
  -p 8443:8443 \
  -e RELAY_SECRET="GANTI_DENGAN_SECRET_PANJANG_MIN_16_KARAKTER" \
  -e RELAY_MAX_FAILS=5 \
  -e RELAY_BAN_DURATION=15m \
  vpsdeck-relay:latest
```

### Opsi B — Binary Langsung + TLS 1.3
```bash
./relay-server \
  --listen :8443 \
  --secret "GANTI_DENGAN_SECRET_PANJANG_MIN_16_KARAKTER" \
  --tls-cert /etc/letsencrypt/live/relay.domain.com/fullchain.pem \
  --tls-key  /etc/letsencrypt/live/relay.domain.com/privkey.pem \
  --health-listen 127.0.0.1:9090 \
  --max-fails 5 \
  --ban-duration 15m \
  --conn-rate 30
```
- Endpoint health lokal: `curl http://127.0.0.1:9090/healthz`
- Buka port firewall TCP `8443` (UFW: `sudo ufw allow 8443/tcp`).

---

## 2. Host Agent (VPS / PC Target)

Pre-built binary statis (`5.8–6.2 MB`, `CGO_ENABLED=0`) ada di `host-agent/dist/`:
- `vpsdeck-agent-linux-amd64`
- `vpsdeck-agent-linux-arm64`
- `vpsdeck-agent-windows-amd64.exe`
- `vpsdeck-agent-darwin-amd64`
- `vpsdeck-agent-darwin-arm64`

### Linux (systemd daemon root)
```bash
sudo ./host-agent/scripts/install-linux.sh \
  --bin ./host-agent/dist/vpsdeck-agent-linux-amd64 \
  --relay relay.domain.com:8443 \
  --secret "SECRET_RELAY_SAMA" \
  --password "PASSWORD_PERMANEN_MIN_6" \
  --direct :9443 \
  --tls
```
*(Tambahkan `--allow-xvfb` jika ingin Virtual Display opsional di VPS Linux headless).*
Lihat Device ID & logs:
```bash
sudo journalctl -u vpsdeck-agent -n 30 --no-pager
sudo /usr/local/bin/vpsdeck-agent -config /etc/vpsdeck/agent.json -show-qr
```

### Windows (Administrator Scheduled Task)
Jalankan PowerShell sebagai **Administrator**:
```powershell
.\host-agent\scripts\install-windows.ps1 `
  -Bin .\host-agent\dist\vpsdeck-agent-windows-amd64.exe `
  -Relay relay.domain.com:8443 `
  -Secret "SECRET_RELAY_SAMA" `
  -Password "PASSWORD_PERMANEN_MIN_6" `
  -Direct :9443 -TLS
```

### macOS (launchd LaunchDaemon)
```bash
sudo ./host-agent/scripts/install-macos.sh \
  --bin ./host-agent/dist/vpsdeck-agent-darwin-arm64 \
  --relay relay.domain.com:8443 \
  --secret "SECRET_RELAY_SAMA" \
  --password "PASSWORD_PERMANEN_MIN_6" \
  --direct :9443 \
  --tls
```

---

## 3. Android Controller APK (32-bit & 64-bit)

### Build Release APK (R8 Minify + Shrink Resources)
```bash
cd android-app
./gradlew assembleRelease
```
Output APK berada di `android-app/app/build/outputs/apk/release/`:
- **`app-armeabi-v7a-release.apk`** — untuk HP Android **32-bit** (hemat ukuran!)
- **`app-arm64-v8a-release.apk`** — untuk HP Android **64-bit** modern
- **`app-universal-release.apk`** — universal (berisi kedua ABI)

### Signing Keystore Produksi (Opsional)
Saat ini `release` memakai debug signing agar `./gradlew assembleRelease` langsung siap diuji. Untuk distribusi produksi, buat keystore sendiri:
```bash
keytool -genkey -v -keystore vpsdeck-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias vpsdeck
```
Lalu arahkan `signingConfigs.create("release")` di `android-app/app/build.gradle.kts` ke keystore tersebut.

### First-Launch Checklist di Android
1. Buat 6-digit PIN App Lock (mendukung **BiometricPrompt** sidik jari untuk buka berikutnya).
2. Izinkan **Ignore Battery Optimizations** agar `RemoteSessionService` tetap menjaga sesi E2EE & transfer di latar belakang.
3. Tambah host via **Scan QR Code** dari Host Agent (`--show-qr`), input manual **Device ID + PIN**, atau **Direct IP/LAN**.
4. Backup daftar host secara berkala via tombol Export (`.vpsdeck.enc` terenkripsi AES-256-GCM + PBKDF2).
