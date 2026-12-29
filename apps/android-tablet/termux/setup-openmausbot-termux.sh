#!/usr/bin/env bash
# Set up and start the OpenMausBot server harness inside Termux on an Android tablet.
# Then open the OpenMausBot Android Tablet app and tap "This tablet (Termux)".
set -euo pipefail

HOST="${OMB_HOST:-127.0.0.1}"
PORT="${OMB_PORT:-8799}"

if ! command -v pkg >/dev/null 2>&1; then
  echo "This script is intended for Termux on Android." >&2
  exit 1
fi

echo "[1/3] Installing Node.js and git in Termux..."
pkg update -y
pkg install -y nodejs-lts git

echo "[2/3] Installing OpenMausBot CLI..."
npm install -g openmausbot

echo "[3/3] Starting OpenMausBot server on http://${HOST}:${PORT} ..."
echo "Keep Termux running (use termux-wake-lock if desired) and open the OpenMausBot tablet app."
exec openmausbot serve --host "$HOST" --port "$PORT"
