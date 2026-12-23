#!/usr/bin/env bash
set -euo pipefail

echo "[meow-vd-mcp] Detecting environment..."
IS_TERMUX=0
if [ -n "${PREFIX:-}" ] && [[ "${PREFIX}" == *"com.termux"* ]]; then
  IS_TERMUX=1
fi

if [ "$IS_TERMUX" -eq 1 ]; then
  echo "[meow-vd-mcp] Termux detected."
  pkg update -y
  pkg install -y python python-pillow cloudflared git
  python3 -m pip install --upgrade pip
  python3 -m pip install -r requirements.txt
else
  echo "[meow-vd-mcp] Standard Linux / Droidspaces container detected."
  python3 -m pip install --upgrade pip
  python3 -m pip install -r requirements.txt
  if ! command -v cloudflared >/dev/null 2>&1; then
    ARCH="$(uname -m)"
    case "$ARCH" in
      aarch64|arm64) CF_ARCH="arm64" ;;
      x86_64|amd64)  CF_ARCH="amd64" ;;
      *) echo "[warn] Unsupported arch for auto cloudflared download: $ARCH"; CF_ARCH="" ;;
    esac
    if [ -n "$CF_ARCH" ]; then
      echo "[meow-vd-mcp] Installing cloudflared (${CF_ARCH}) to ~/.local/bin/cloudflared..."
      mkdir -p "$HOME/.local/bin"
      curl -fsSL "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-${CF_ARCH}" \
        -o "$HOME/.local/bin/cloudflared"
      chmod +x "$HOME/.local/bin/cloudflared"
      echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$HOME/.bashrc" || true
    fi
  fi
fi

echo ""
echo "[meow-vd-mcp] Installation complete!"
echo "Run: python3 -m server.cli --workspace ./workspace --tunnel quick"
