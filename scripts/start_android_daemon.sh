#!/usr/bin/env bash
set -euo pipefail

# Launches vd-daemon.dex as Android shell UID 2000 (com.android.shell)
# Supports: --mode auto|adb|shizuku|root-launcher|su2000

DEX_PATH="${DEX_PATH:-/data/local/tmp/vd-daemon.dex}"
LAUNCHER_BIN="${LAUNCHER_BIN:-/data/local/tmp/vd-launcher-arm64}"
LISTEN="${LISTEN:-127.0.0.1:18765}"
MODE="${1:-auto}"

APP_PROC_CMD="CLASSPATH=${DEX_PATH} app_process / com.meowvd.daemon.Main --listen ${LISTEN}"

run_adb() {
  echo "[meow-vd] Starting via adb shell (UID 2000)..."
  adb shell "nohup sh -c '${APP_PROC_CMD}' >/data/local/tmp/meow-vd.log 2>&1 &"
}

run_shizuku() {
  echo "[meow-vd] Starting via Shizuku rish (UID 2000)..."
  rish -c "nohup sh -c '${APP_PROC_CMD}' >/data/local/tmp/meow-vd.log 2>&1 &"
}

run_root_launcher() {
  echo "[meow-vd] Starting via Root -> vd-launcher-arm64 (UID 2000 + AID_INET)..."
  su -c "chmod 755 '${LAUNCHER_BIN}' && nohup '${LAUNCHER_BIN}' /system/bin/sh -c '${APP_PROC_CMD}' >/data/local/tmp/meow-vd.log 2>&1 &"
}

run_su2000() {
  echo "[meow-vd] Starting via su 2000..."
  su 2000 -c "nohup sh -c '${APP_PROC_CMD}' >/data/local/tmp/meow-vd.log 2>&1 &"
}

case "$MODE" in
  adb) run_adb ;;
  shizuku) run_shizuku ;;
  root-launcher) run_root_launcher ;;
  su2000) run_su2000 ;;
  auto)
    if command -v rish >/dev/null 2>&1; then
      run_shizuku
    elif [ -x "$LAUNCHER_BIN" ] && command -v su >/dev/null 2>&1; then
      run_root_launcher
    elif command -v su >/dev/null 2>&1; then
      run_su2000
    elif command -v adb >/dev/null 2>&1; then
      run_adb
    else
      echo "[error] No privileged UID 2000 launcher found (rish / su / adb)." >&2
      exit 1
    fi
    ;;
  *)
    echo "Usage: $0 [auto|adb|shizuku|root-launcher|su2000]" >&2
    exit 2
    ;;
esac

echo "[meow-vd] Daemon launch command submitted. Check /data/local/tmp/meow-vd.log."
