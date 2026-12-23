# meow-vd-mcp

Clean-room **Apache-2.0** Android Virtual Display + Sandboxed Filesystem/Shell **MCP Server** with a native **Flutter Studio App (Android & Desktop)** and **Cloudflare Tunnel** public exposure.

Inspired by the virtual display lifecycle, UID 2000 shell-context architecture, and HyperOS / Android 14–17 compatibility lessons from [Aliothmoon/MAA-Meow](https://github.com/Aliothmoon/MAA-Meow).

## Architecture

```
Native Flutter Studio App (flutter_app/ — Android APK & Desktop)
        │  REST API + WebSocket binary JPEG frames & live HITL events
        │  (+ Android Kotlin MethodChannel for local UID 2000 daemon launch)
        ▼
MCP Clients (Claude Code / Cursor / VS Code / OpenCode / Cherry Studio)
        │  Streamable HTTP JSON-response (POST /mcp + Bearer Token)
        ▼
Cloudflare Tunnel (Quick *.trycloudflare.com or Named Tunnel, HTTP/2 + IPv4)
        │
        ▼
meow-vd-mcp (Single-Port Starlette ASGI Server, 127.0.0.1:8765)
 ├── /mcp          24-tool MCP JSON-RPC 2.0 (2026-07-28 + 2025-xx)
 ├── /ws/control   WebSocket binary JPEG screen stream + pointer/key input + live events
 ├── /api/*        Control API (Display, Approvals, FS, Shell, Audit, Tunnel, Auth)
 ├── FileSandbox   Free R/W inside Workspace; POSIX O_NOFOLLOW + HITL Queue outside Workspace
 ├── ShellRunner   normal default; shizuku/root opt-in & HITL-gated + PGID timeout kill
 └── DisplayDriver ──► TCP IPC ──► vd-daemon.dex (Android app_process, UID 2000)
                                    ├── Legacy + VDM + AUTO dual virtual display backend
                                    ├── HyperOS 4.0 / Android 15-17 guardrails
                                    ├── ImageReader RGBA_8888 (rowStride fix)
                                    ├── Multi-display touch / swipe / Unicode clipboard
                                    └── UiAutomation.getWindowsOnAllDisplays() UI tree
```

## Key Features

1. **Native Flutter Studio App (`flutter_app/`, Material 3, Android & Desktop)**
   - **Adaptive Layout**: `NavigationRail` on tablets/desktop, `NavigationBar` on phones, Dark/Light Material 3 themes.
   - **Virtual Screen Stage**: Live WebSocket binary JPEG frame viewer (`gaplessPlayback`), normalized Tap/Long-Press/Swipe gesture mapping with ripple feedback, Input Lock, FPS/Quality sliders, Rotate, Physical Screen Off, Quick Nav keys, Unicode/CJK text input, App Launcher, and Diagnostics.
   - **Global HITL Approval Center**: Persistent top banner across all tabs whenever an agent attempts a write/edit/delete outside workspace or an elevated shell command; syntax-colored Unified Diff viewer + `Approve Once` / `Approve Dir (30m)` / `Deny` + Session Grant revocation.
   - **Workspace-Aware File Explorer & Editor**: Visual `IN WORKSPACE` vs `OUTSIDE · HITL` badges, inline file viewer/editor, and safe saves/deletes.
   - **Shell Console + Live Audit + Cloudflare Tunnel & 6-Client MCP Configs**: One-tap copy for Claude Code, Cursor, VS Code, OpenCode, Cherry Studio, and cURL, plus Android Kotlin `MethodChannel` to detect `/data/local/tmp/vd-daemon.dex` and launch UID 2000 via Root/`vd-launcher`.
2. **Headless Android Virtual Display (`12` MCP tools)**
   - Dual backend (`auto`, `legacy`, `vdm`) with HyperOS 4.0 / Android 15–17 guardrails and built-in `MockDisplayDriver` fallback.
3. **Workspace-First Filesystem Sandbox + HITL (`8` MCP tools) & Safe Shell (`1` MCP tool)**
   - Read anywhere permitted by OS (excluding sensitive denylist such as `.env`, SSH keys, `/proc/*/environ`, server state dir).
   - Free atomic read/write/delete inside default workspace; outside workspace gated by human approval (including symlink-escape protection and mandatory per-delete approval).
4. **Cloudflare Tunnel Public Access (Quick & Named)**
   - Enforces `--no-autoupdate --protocol http2 --edge-ip-version 4` and `NO_PROXY=127.0.0.1,localhost,::1`.

## Quick Start

### 1. Start the MCP Server (Termux, Droidspaces Ubuntu, or Linux)

```bash
bash scripts/install.sh
python3 -m server.cli --workspace ./workspace --tunnel quick
```

### 2. Run or Build the Flutter Studio App (`flutter_app/`)

```bash
cd flutter_app
flutter pub get
flutter run                                                # Run on connected Android / Desktop
flutter build apk --release --target-platform android-arm64 # Build release Android ARM64 APK
```

> Pushing to GitHub automatically runs `.github/workflows/ci.yml` to test Python, run `flutter analyze` & `flutter test`, and build `meow-vd-studio-arm64.apk`, `vd-daemon.dex`, and `vd-launcher-arm64`.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
