#!/usr/bin/env bash
set -euo pipefail

# VPSDeck Host Agent — macOS launchd LaunchDaemon installer (root PTY & auto-start)
# Usage:
#   sudo ./install-macos.sh --bin ./vpsdeck-agent-darwin-arm64 --relay relay.example.com:8443 --secret YOUR_SECRET [--password YOUR_PIN] [--direct :9443] [--tls]

BIN_SRC=""
RELAY=""
SECRET=""
PASSWORD=""
DIRECT=":9443"
USE_TLS="false"
INSTALL_PATH="/usr/local/bin/vpsdeck-agent"
LABEL="com.vpsdeck.agent"
PLIST_PATH="/Library/LaunchDaemons/${LABEL}.plist"
CFG_PATH="/Library/Application Support/VPSDeck/agent.json"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bin) BIN_SRC="$2"; shift 2 ;;
    --relay) RELAY="$2"; shift 2 ;;
    --secret) SECRET="$2"; shift 2 ;;
    --password) PASSWORD="$2"; shift 2 ;;
    --direct) DIRECT="$2"; shift 2 ;;
    --tls) USE_TLS="true"; shift ;;
    --uninstall)
      launchctl bootout system "$PLIST_PATH" 2>/dev/null || launchctl unload "$PLIST_PATH" 2>/dev/null || true
      rm -f "$PLIST_PATH" "$INSTALL_PATH"
      echo "Uninstalled ${LABEL}. Config preserved at ${CFG_PATH}."
      exit 0
      ;;
    *) echo "Unknown arg: $1" >&2; exit 1 ;;
  esac
done

if [[ $EUID -ne 0 ]]; then
  echo "Run as root (sudo)." >&2
  exit 1
fi
if [[ -z "$BIN_SRC" || ! -f "$BIN_SRC" ]]; then
  echo "Provide valid binary path with --bin <path>" >&2
  exit 1
fi

install -m 0755 "$BIN_SRC" "$INSTALL_PATH"
mkdir -p "/Library/Application Support/VPSDeck"
chmod 0700 "/Library/Application Support/VPSDeck"

ARGS=(-config "$CFG_PATH" -direct-listen "$DIRECT")
if [[ -n "$RELAY" ]]; then ARGS+=(-relay "$RELAY"); fi
if [[ -n "$SECRET" ]]; then ARGS+=(-relay-secret "$SECRET"); fi
if [[ "$USE_TLS" == "true" ]]; then ARGS+=(-relay-tls); fi
if [[ -n "$PASSWORD" ]]; then ARGS+=(-set-password "$PASSWORD"); fi

"$INSTALL_PATH" "${ARGS[@]}" -print-uri >/dev/null || true

cat >"$PLIST_PATH" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>${LABEL}</string>
  <key>ProgramArguments</key>
  <array>
    <string>${INSTALL_PATH}</string>
    <string>-config</string>
    <string>${CFG_PATH}</string>
  </array>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <true/>
  <key>StandardOutPath</key>
  <string>/var/log/vpsdeck-agent.log</string>
  <key>StandardErrorPath</key>
  <string>/var/log/vpsdeck-agent.err</string>
</dict>
</plist>
EOF

chmod 0644 "$PLIST_PATH"
launchctl bootstrap system "$PLIST_PATH" 2>/dev/null || launchctl load -w "$PLIST_PATH"
echo "Installed and started ${LABEL}."
echo "Pair URI: $(${INSTALL_PATH} -config "${CFG_PATH}" -print-uri)"
