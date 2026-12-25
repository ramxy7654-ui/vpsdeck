#!/usr/bin/env bash
set -euo pipefail

# VPSDeck Host Agent — Linux systemd installer (root daemon for full PTY & File Suite)
# Usage:
#   sudo ./install-linux.sh --bin ./vpsdeck-agent-linux-amd64 --relay relay.example.com:8443 --secret YOUR_SECRET [--password YOUR_PIN] [--direct :9443] [--tls] [--allow-xvfb]

BIN_SRC=""
RELAY=""
SECRET=""
PASSWORD=""
DIRECT=":9443"
USE_TLS="false"
ALLOW_XVFB="false"
INSTALL_PATH="/usr/local/bin/vpsdeck-agent"
SERVICE_NAME="vpsdeck-agent"
CFG_PATH="/etc/vpsdeck/agent.json"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bin) BIN_SRC="$2"; shift 2 ;;
    --relay) RELAY="$2"; shift 2 ;;
    --secret) SECRET="$2"; shift 2 ;;
    --password) PASSWORD="$2"; shift 2 ;;
    --direct) DIRECT="$2"; shift 2 ;;
    --tls) USE_TLS="true"; shift ;;
    --allow-xvfb) ALLOW_XVFB="true"; shift ;;
    --uninstall)
      systemctl disable --now "$SERVICE_NAME" 2>/dev/null || true
      rm -f "/etc/systemd/system/${SERVICE_NAME}.service" "$INSTALL_PATH"
      systemctl daemon-reload
      echo "Uninstalled ${SERVICE_NAME}. Config preserved at ${CFG_PATH}."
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
mkdir -p /etc/vpsdeck
chmod 0700 /etc/vpsdeck

ARGS=(-config "$CFG_PATH" -direct-listen "$DIRECT")
if [[ -n "$RELAY" ]]; then ARGS+=(-relay "$RELAY"); fi
if [[ -n "$SECRET" ]]; then ARGS+=(-relay-secret "$SECRET"); fi
if [[ "$USE_TLS" == "true" ]]; then ARGS+=(-relay-tls); fi
if [[ "$ALLOW_XVFB" == "true" ]]; then ARGS+=(-allow-xvfb); fi
if [[ -n "$PASSWORD" ]]; then ARGS+=(-set-password "$PASSWORD"); fi

# Initialize config and print Device ID + Pair URI once
"$INSTALL_PATH" "${ARGS[@]}" -print-uri >/dev/null || true

cat >/etc/systemd/system/${SERVICE_NAME}.service <<EOF
[Unit]
Description=VPSDeck Ultra-Lightweight Host Agent
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=root
ExecStart=${INSTALL_PATH} -config ${CFG_PATH}
Restart=always
RestartSec=3
MemoryHigh=64M
MemoryMax=128M
OOMScoreAdjust=-200
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now "$SERVICE_NAME"
echo "Installed and started ${SERVICE_NAME}."
echo "Check Device ID & logs: journalctl -u ${SERVICE_NAME} -n 30 --no-pager"
echo "Pair URI: $(${INSTALL_PATH} -config ${CFG_PATH} -print-uri)"
