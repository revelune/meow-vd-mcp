"""Cloudflare Tunnel (cloudflared) supervisor for Quick Tunnel & Named Tunnel on Android/Linux.

Implements:
- Binary auto-detection ($PATH, $PREFIX/bin, ~/.local/bin)
- Android / Termux / FlClash pre-flight checks (/etc/resolv.conf, HTTP_PROXY/NO_PROXY)
- Mode A: Quick Tunnel (--protocol http2 --edge-ip-version 4 --metrics 127.0.0.1:<port>)
  polling /quicktunnel with stderr regex fallback (excluding api.trycloudflare.com)
- Mode B: Named Tunnel (0600 --token-file, /ready health monitor, exponential backoff)
"""

from __future__ import annotations

import asyncio
import json
import os
import random
import re
import secrets
import shutil
import signal
import socket
import time
import urllib.request
from collections import deque
from pathlib import Path
from typing import Any, Awaitable, Callable

from server.security.audit import AuditLogger, redact_secrets


_QUICK_URL_RE = re.compile(r"https://(?!api\.)[a-z0-9-]+\.trycloudflare\.com")


def _find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


class CloudflareTunnelSupervisor:
    """Manages the `cloudflared` child process lifecycle and public URL discovery."""

    def __init__(
        self,
        app_port: int,
        state_dir: Path,
        audit: AuditLogger,
        on_url_change: Callable[[str], None] | None = None,
        on_status_change: Callable[[dict[str, Any]], Awaitable[None]] | None = None,
    ) -> None:
        self.app_port = app_port
        self.state_dir = state_dir
        self.audit = audit
        self._on_url_change = on_url_change
        self._on_status_change = on_status_change

        self.state = "IDLE"  # IDLE | PREFLIGHT | STARTING | DISCOVERING | CONNECTING | READY | DEGRADED | BACKOFF | STOPPING | STOPPED | ERROR
        self.mode = "quick"  # "quick" | "named"
        self.public_url = ""
        self.last_error = ""
        self.metrics_port: int | None = None
        self.ready_connections = 0
        self.warnings: list[str] = []
        self._logs: deque[str] = deque(maxlen=120)
        self._proc: asyncio.subprocess.Process | None = None
        self._monitor_task: asyncio.Task[None] | None = None
        self._lock = asyncio.Lock()
        self._stop_requested = False
        self._named_token = ""
        self._named_hostname = ""
        self._dns_fallback = False

    def detect_binary(self) -> str | None:
        candidates = [
            shutil.which("cloudflared"),
            os.path.join(os.environ.get("PREFIX", ""), "bin", "cloudflared") if os.environ.get("PREFIX") else None,
            str(Path.home() / ".local" / "bin" / "cloudflared"),
        ]
        for c in candidates:
            if c and os.path.isfile(c) and os.access(c, os.X_OK):
                return c
        return None

    def preflight_checks(self) -> dict[str, Any]:
        binary = self.detect_binary()
        warnings: list[str] = []
        is_termux = bool(os.environ.get("TERMUX_VERSION") or "com.termux" in os.environ.get("PREFIX", ""))
        resolv_exists = os.path.exists("/etc/resolv.conf")
        if not resolv_exists:
            warnings.append(
                "/etc/resolv.conf not found (common on non-root Android/Termux). "
                "Enable --dns-resolver-addrs 1.1.1.1:53 or run inside Droidspaces Linux container."
            )
        proxy_vars = [k for k in ("HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy") if os.environ.get(k)]
        if proxy_vars:
            warnings.append(
                f"Proxy env detected ({', '.join(proxy_vars)}). "
                "Supervisor automatically sets NO_PROXY=127.0.0.1,localhost,::1 and --protocol http2."
            )
        if not binary:
            hint = "pkg install -y cloudflared" if is_termux else "Run scripts/install.sh to install cloudflared"
            warnings.append(f"cloudflared binary not found. Install hint: {hint}")
        self.warnings = warnings
        return {
            "binary_path": binary,
            "binary_found": binary is not None,
            "is_termux": is_termux,
            "resolv_conf_present": resolv_exists,
            "proxy_vars_detected": proxy_vars,
            "warnings": warnings,
        }

    def status(self) -> dict[str, Any]:
        pf = self.preflight_checks()
        return {
            "state": self.state,
            "mode": self.mode,
            "public_url": self.public_url,
            "last_error": self.last_error,
            "metrics_port": self.metrics_port,
            "ready_connections": self.ready_connections,
            "sse_supported": self.mode == "named",
            "quick_tunnel_notice": (
                "Quick Tunnel uses JSON-mode MCP + WebSocket (trycloudflare.com buffers SSE and caps at 200 in-flight requests)."
                if self.mode == "quick"
                else ""
            ),
            "preflight": pf,
            "logs": list(self._logs)[-40:],
        }

    async def _emit_status(self) -> None:
        if self._on_url_change:
            self._on_url_change(self.public_url)
        if self._on_status_change:
            try:
                await self._on_status_change(self.status())
            except Exception:
                pass

    def _build_env(self) -> dict[str, str]:
        env = dict(os.environ)
        existing_no_proxy = env.get("NO_PROXY") or env.get("no_proxy") or ""
        parts = [x.strip() for x in existing_no_proxy.split(",") if x.strip()]
        for must in ("127.0.0.1", "localhost", "::1"):
            if must not in parts:
                parts.append(must)
        joined = ",".join(parts)
        env["NO_PROXY"] = joined
        env["no_proxy"] = joined
        env["NO_AUTOUPDATE"] = "true"
        return env

    def _write_token_file(self, token: str) -> Path:
        clean = token.strip()
        if len(clean) < 16:
            raise ValueError("Cloudflare Named Tunnel token appears invalid (too short)")
        tpath = self.state_dir / f".cf_tunnel_{secrets.token_hex(4)}.token"
        fd = os.open(str(tpath), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            os.write(fd, clean.encode("utf-8"))
        finally:
            os.close(fd)
        return tpath

    async def start(
        self,
        *,
        mode: str = "quick",
        token: str = "",
        hostname: str = "",
        dns_fallback: bool = False,
    ) -> dict[str, Any]:
        async with self._lock:
            await self._stop_internal()
            self.mode = "named" if mode == "named" else "quick"
            self._named_token = token.strip()
            self._named_hostname = hostname.strip()
            self._dns_fallback = dns_fallback
            self._stop_requested = False
            self.last_error = ""
            self.public_url = ""
            self.ready_connections = 0
            self.state = "PREFLIGHT"
            pf = self.preflight_checks()
            if not pf["binary_found"]:
                self.state = "ERROR"
                self.last_error = "cloudflared binary not found in PATH, $PREFIX/bin, or ~/.local/bin"
                await self._emit_status()
                return self.status()
            if self.mode == "named" and not self._named_token:
                self.state = "ERROR"
                self.last_error = "Named Tunnel requires a Cloudflare Tunnel token"
                await self._emit_status()
                return self.status()

            self._monitor_task = asyncio.create_task(self._run_loop(pf["binary_path"]))
            # Wait briefly to capture immediate startup state or errors
            await asyncio.sleep(0.25)
            await self._emit_status()
            return self.status()

    async def stop(self) -> dict[str, Any]:
        async with self._lock:
            await self._stop_internal()
            await self._emit_status()
            return self.status()

    async def _stop_internal(self) -> None:
        self._stop_requested = True
        if self._monitor_task:
            self._monitor_task.cancel()
            try:
                await self._monitor_task
            except (asyncio.CancelledError, Exception):
                pass
            self._monitor_task = None
        await self._kill_proc()
        self.public_url = ""
        self.ready_connections = 0
        self.metrics_port = None
        self.state = "STOPPED"

    async def _kill_proc(self) -> None:
        proc = self._proc
        self._proc = None
        if proc and proc.returncode is None:
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                await asyncio.wait_for(proc.wait(), timeout=4.0)
            except asyncio.TimeoutError:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass

    async def _run_loop(self, binary: str) -> None:
        attempt = 0
        token_file: Path | None = None
        try:
            while not self._stop_requested:
                self.state = "STARTING"
                self.metrics_port = _find_free_port()
                cmd = [
                    binary,
                    "tunnel",
                    "--no-autoupdate",
                    "--protocol",
                    "http2",
                    "--edge-ip-version",
                    "4",
                    "--metrics",
                    f"127.0.0.1:{self.metrics_port}",
                ]
                if self._dns_fallback or not os.path.exists("/etc/resolv.conf"):
                    cmd.extend(["--dns-resolver-addrs", "1.1.1.1:53", "--dns-resolver-addrs", "1.0.0.1:53"])

                if self.mode == "quick":
                    cmd.extend(["--url", f"http://127.0.0.1:{self.app_port}"])
                else:
                    token_file = self._write_token_file(self._named_token)
                    cmd.extend(["run", "--token-file", str(token_file)])

                await self._emit_status()
                self._proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                    env=self._build_env(),
                    start_new_session=True,
                )
                self.state = "DISCOVERING" if self.mode == "quick" else "CONNECTING"
                await self._emit_status()

                reader_task = asyncio.create_task(self._drain_stderr(self._proc.stderr))
                ready_since: float | None = None
                degraded_since: float | None = None
                discover_deadline = time.monotonic() + 35.0

                while not self._stop_requested and self._proc.returncode is None:
                    await asyncio.sleep(0.5)
                    if self.mode == "quick" and not self.public_url:
                        host = await asyncio.to_thread(self._fetch_quicktunnel_hostname, self.metrics_port)
                        if host:
                            self.public_url = f"https://{host}"
                            self.state = "READY"
                            ready_since = time.monotonic()
                            attempt = 0
                            self.audit.record("tunnel", "cloudflared", "OK", 0, f"Quick Tunnel live: {self.public_url}")
                            await self._emit_status()
                        elif time.monotonic() > discover_deadline:
                            self.last_error = "Timed out waiting for trycloudflare.com URL"
                            break
                    elif self.mode == "named":
                        ok, conns = await asyncio.to_thread(self._fetch_ready_status, self.metrics_port)
                        self.ready_connections = conns
                        if ok and conns >= 1:
                            if self.state != "READY":
                                self.state = "READY"
                                ready_since = time.monotonic()
                                degraded_since = None
                                if self._named_hostname:
                                    h = self._named_hostname
                                    self.public_url = h if h.startswith("https://") else f"https://{h}"
                                self.audit.record("tunnel", "cloudflared", "OK", 0, f"Named Tunnel READY ({conns} conns)")
                                await self._emit_status()
                            elif ready_since and (time.monotonic() - ready_since) > 120:
                                attempt = 0
                        else:
                            if self.state == "READY":
                                self.state = "DEGRADED"
                                degraded_since = time.monotonic()
                                await self._emit_status()
                            elif degraded_since and (time.monotonic() - degraded_since) > 30:
                                self.last_error = "Named Tunnel stayed DEGRADED >30s; restarting"
                                break

                reader_task.cancel()
                await self._kill_proc()
                if self._stop_requested:
                    break
                attempt += 1
                delay = min(60.0, float(2 ** min(attempt, 6))) * random.uniform(0.8, 1.2)
                self.state = "BACKOFF"
                await self._emit_status()
                await asyncio.sleep(delay)
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            self.state = "ERROR"
            self.last_error = str(exc)
            await self._emit_status()
        finally:
            if token_file and token_file.exists():
                try:
                    token_file.unlink()
                except OSError:
                    pass

    async def _drain_stderr(self, stream: asyncio.StreamReader | None) -> None:
        if stream is None:
            return
        try:
            while True:
                line = await stream.readline()
                if not line:
                    break
                text = redact_secrets(line.decode("utf-8", errors="replace").rstrip())
                if text:
                    self._logs.append(text)
                    if self.mode == "quick" and not self.public_url:
                        m = _QUICK_URL_RE.search(text)
                        if m:
                            self.public_url = m.group(0)
                            self.state = "READY"
                            await self._emit_status()
        except asyncio.CancelledError:
            pass

    @staticmethod
    def _fetch_quicktunnel_hostname(metrics_port: int) -> str:
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(f"http://127.0.0.1:{metrics_port}/quicktunnel", timeout=1.5) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                return str(data.get("hostname") or "").strip()
        except Exception:
            return ""

    @staticmethod
    def _fetch_ready_status(metrics_port: int) -> tuple[bool, int]:
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(f"http://127.0.0.1:{metrics_port}/ready", timeout=1.5) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                return resp.status == 200, int(data.get("readyConnections") or 0)
        except Exception:
            return False, 0
