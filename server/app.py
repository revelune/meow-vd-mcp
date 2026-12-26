"""Unified single-port Starlette ASGI application for meow-vd-mcp.

Exposes:
- `/mcp`          MCP Streamable HTTP (JSON-response mode, Quick Tunnel safe)
- `/sse`          Optional legacy SSE transport (enabled via --enable-legacy-sse)
- `/api/*`        Control Panel REST API (Display, Approvals, FS, Shell, Audit, Tunnel, Auth)
- `/ws/control`   Bidirectional WebSocket (binary JPEG frames + pointer input + live events)
- `/healthz`      Lightweight health endpoint
- `/` & `/static` Zero-CDN Studio Web Control Panel
"""

from __future__ import annotations

import asyncio
import hmac
import json
import secrets
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import FileResponse, JSONResponse, RedirectResponse, Response
from starlette.routing import Mount, Route, WebSocketRoute
from starlette.staticfiles import StaticFiles
from starlette.websockets import WebSocket, WebSocketDisconnect

from server.config import ServerConfig
from server.display.driver import AndroidDaemonDriver, DisplayDriver, MockDisplayDriver, probe_daemon_reachable
from server.mcp.protocol import MCPServer, SERVER_INFO, parse_tool_groups
from server.security.approval_queue import ApprovalQueue
from server.security.audit import AuditLogger
from server.security.fs_sandbox import FileSandbox, SandboxSecurityError
from server.security.shell_runner import ShellRunner
from server.tunnel.cloudflare import CloudflareTunnelSupervisor

WEB_DIR = Path(__file__).resolve().parent / "web"
SESSION_COOKIE = "meow_session"


class AppRuntime:
    """Holds live service singletons for a server instance."""

    def __init__(self, config: ServerConfig) -> None:
        self.config = config
        self.config.ensure_dirs()
        self.token = self.config.load_or_create_token()

        # One-time bootstrap codes for frictionless local / QR Web UI login
        self._bootstrap_codes: dict[str, float] = {}
        # Active Web UI cookie sessions: session_token -> created_ts
        self._ui_sessions: dict[str, float] = {}
        # Active WebSocket clients
        self._ws_clients: set[WebSocket] = set()
        self._ws_lock = asyncio.Lock()

        self.audit = AuditLogger(self.config.audit_log_file)
        self.approvals = ApprovalQueue(
            audit=self.audit,
            base_url_fn=self.config.effective_base_url,
            workspace_root_fn=lambda: str(self.config.workspace_dir.resolve()),
            default_ttl_seconds=self.config.approval_ttl_seconds,
            enable_termux_notify=self.config.enable_termux_notify,
        )
        self.fs = FileSandbox(
            workspace_root=self.config.workspace_dir,
            state_dir=self.config.state_dir,
            approvals=self.approvals,
            audit=self.audit,
        )
        self.shell = ShellRunner(
            workspace_root=self.config.workspace_dir,
            approvals=self.approvals,
            audit=self.audit,
            allow_shizuku=self.config.allow_shizuku_shell,
            allow_root=self.config.allow_root_shell,
        )
        self.display: DisplayDriver = self._init_display_driver()
        self.tunnel = CloudflareTunnelSupervisor(
            app_port=self.config.port,
            state_dir=self.config.state_dir,
            audit=self.audit,
            on_url_change=self._on_tunnel_url_change,
            on_status_change=self._on_tunnel_status_change,
        )
        self.mcp = MCPServer(
            config=self.config,
            display=self.display,
            fs_sandbox=self.fs,
            shell_runner=self.shell,
            approvals=self.approvals,
            audit=self.audit,
            tunnel=self.tunnel,
        )

        # Subscribe WebSocket broadcasters
        self.approvals.subscribe(self._on_approval_event)
        self.audit.subscribe(self._on_audit_event)

    def _init_display_driver(self) -> DisplayDriver:
        mode = self.config.display_driver.lower()
        if mode == "mock":
            return MockDisplayDriver(
                width=self.config.display_width,
                height=self.config.display_height,
                dpi=self.config.display_dpi,
            )
        if mode == "android":
            return AndroidDaemonDriver(listen_uri=self.config.daemon_listen)
        # auto: probe daemon; fallback to mock so server is always usable out-of-the-box
        if probe_daemon_reachable(self.config.daemon_listen):
            return AndroidDaemonDriver(listen_uri=self.config.daemon_listen)
        return MockDisplayDriver(
            width=self.config.display_width,
            height=self.config.display_height,
            dpi=self.config.display_dpi,
        )

    def create_bootstrap_code(self, ttl_seconds: int = 3600) -> str:
        code = secrets.token_urlsafe(24)
        self._bootstrap_codes[code] = time.time() + ttl_seconds
        return code

    def consume_bootstrap_code(self, code: str) -> bool:
        now = time.time()
        # Prune expired
        for k in [k for k, exp in self._bootstrap_codes.items() if exp < now]:
            self._bootstrap_codes.pop(k, None)
        exp = self._bootstrap_codes.pop(code, None)
        return exp is not None and exp >= now

    def issue_ui_session(self) -> str:
        sid = secrets.token_urlsafe(32)
        self._ui_sessions[sid] = time.time()
        return sid

    def validate_ui_session(self, sid: str | None) -> bool:
        if not sid:
            return False
        created = self._ui_sessions.get(sid)
        if created is None:
            return False
        # 24h session lifetime
        if time.time() - created > 86400:
            self._ui_sessions.pop(sid, None)
            return False
        return True

    def verify_bearer(self, candidate: str | None) -> bool:
        if not candidate:
            return False
        return hmac.compare_digest(candidate.encode("utf-8"), self.token.encode("utf-8"))

    def rotate_token(self) -> str:
        self.token = self.config.rotate_token()
        self._ui_sessions.clear()
        self._bootstrap_codes.clear()
        return self.token

    def _on_tunnel_url_change(self, url: str) -> None:
        self.config.public_base_url = url

    async def _on_tunnel_status_change(self, status: dict[str, Any]) -> None:
        await self.broadcast_ws({"type": "tunnel_status", "data": status})

    async def _on_approval_event(self, event_type: str, item: dict[str, Any]) -> None:
        await self.broadcast_ws(
            {
                "type": "approval_event",
                "event": event_type,
                "item": item,
                "pending_count": self.approvals.pending_count(),
            }
        )

    async def _on_audit_event(self, entry: dict[str, Any]) -> None:
        await self.broadcast_ws({"type": "audit_event", "entry": entry})

    async def broadcast_ws(self, message: dict[str, Any]) -> None:
        if not self._ws_clients:
            return
        payload = json.dumps(message, ensure_ascii=False)
        stale: list[WebSocket] = []
        async with self._ws_lock:
            clients = list(self._ws_clients)
        for ws in clients:
            try:
                await ws.send_text(payload)
            except Exception:
                stale.append(ws)
        if stale:
            async with self._ws_lock:
                for ws in stale:
                    self._ws_clients.discard(ws)

    async def shutdown(self) -> None:
        await self.tunnel.stop()
        await self.display.close()


def _extract_bearer(request: Request) -> str | None:
    auth = request.headers.get("authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return None


def _is_secure_request(request: Request) -> bool:
    if request.url.scheme == "https":
        return True
    proto = request.headers.get("x-forwarded-proto", "")
    return proto.lower().startswith("https")


def _check_origin(request: Request, runtime: AppRuntime) -> bool:
    """DNS-rebinding protection for browser requests."""
    origin = request.headers.get("origin")
    if not origin:
        return True
    parsed = urlparse(origin)
    host = (parsed.hostname or "").lower()
    if host in ("127.0.0.1", "localhost", "::1"):
        return True
    if runtime.config.public_base_url:
        pub_host = (urlparse(runtime.config.public_base_url).hostname or "").lower()
        if pub_host and host == pub_host:
            return True
    req_host = (request.headers.get("host") or "").split(":")[0].lower()
    if req_host and host == req_host:
        return True
    for allowed in runtime.config.allowed_origins:
        if origin == allowed or host == allowed.lower():
            return True
    return False


def create_app(config: ServerConfig | None = None, runtime: AppRuntime | None = None) -> Starlette:
    """Create the Starlette ASGI application."""
    rt = runtime or AppRuntime(config or ServerConfig.from_env())

    def _is_authed_api(request: Request) -> bool:
        if rt.verify_bearer(_extract_bearer(request)):
            return True
        if rt.validate_ui_session(request.cookies.get(SESSION_COOKIE)):
            return True
        return False

    def _is_authed_mcp(request: Request) -> bool:
        return rt.verify_bearer(_extract_bearer(request))

    def _unauthorized() -> JSONResponse:
        return JSONResponse({"error": "unauthorized", "message": "Valid Bearer token or session required."}, status_code=401)

    # --- Health & UI Index ---
    async def healthz(request: Request) -> JSONResponse:
        return JSONResponse({"status": "ok", "server": SERVER_INFO})

    async def ui_index(request: Request) -> Response:
        bootstrap = request.query_params.get("bootstrap")
        if bootstrap and rt.consume_bootstrap_code(bootstrap):
            sid = rt.issue_ui_session()
            resp = RedirectResponse(url="/", status_code=302)
            resp.set_cookie(
                SESSION_COOKIE,
                sid,
                httponly=True,
                samesite="strict",
                secure=_is_secure_request(request),
                max_age=86400,
                path="/",
            )
            return resp
        index_file = WEB_DIR / "index.html"
        if not index_file.exists():
            return JSONResponse({"error": "Web UI not built"}, status_code=404)
        return FileResponse(index_file, media_type="text/html; charset=utf-8")

    # --- Auth Endpoints ---
    async def api_auth_status(request: Request) -> JSONResponse:
        authed = _is_authed_api(request)
        return JSONResponse({"authenticated": authed})

    async def api_auth_login(request: Request) -> JSONResponse:
        if not _check_origin(request, rt):
            return JSONResponse({"error": "forbidden_origin"}, status_code=403)
        try:
            body = await request.json()
        except Exception:
            return JSONResponse({"error": "invalid_json"}, status_code=400)
        token = str(body.get("token", "")).strip()
        if not rt.verify_bearer(token):
            return JSONResponse({"error": "invalid_token", "message": "Invalid access token."}, status_code=401)
        sid = rt.issue_ui_session()
        resp = JSONResponse({"status": "ok", "authenticated": True})
        resp.set_cookie(
            SESSION_COOKIE,
            sid,
            httponly=True,
            samesite="strict",
            secure=_is_secure_request(request),
            max_age=86400,
            path="/",
        )
        return resp

    async def api_auth_logout(request: Request) -> JSONResponse:
        sid = request.cookies.get(SESSION_COOKIE)
        if sid:
            rt._ui_sessions.pop(sid, None)
        resp = JSONResponse({"status": "ok", "authenticated": False})
        resp.delete_cookie(SESSION_COOKIE, path="/")
        return resp

    async def api_auth_rotate(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        new_token = rt.rotate_token()
        new_sid = rt.issue_ui_session()
        rt.audit.record("auth", "rotate_token", "ok", 0, "Rotated API bearer token")
        resp = JSONResponse({"status": "ok", "token": new_token})
        resp.set_cookie(
            SESSION_COOKIE,
            new_sid,
            httponly=True,
            samesite="strict",
            secure=_is_secure_request(request),
            max_age=86400,
            path="/",
        )
        return resp

    # --- MCP Streamable HTTP Endpoint ---
    async def mcp_endpoint(request: Request) -> Response:
        if not _check_origin(request, rt):
            return JSONResponse({"error": "forbidden_origin"}, status_code=403)
        if not _is_authed_mcp(request):
            return JSONResponse(
                {"jsonrpc": "2.0", "id": None, "error": {"code": -32001, "message": "Unauthorized: Bearer token required"}},
                status_code=401,
                headers={"WWW-Authenticate": 'Bearer realm="meow-vd-mcp"'},
            )

        if request.method == "DELETE":
            sid = request.headers.get("mcp-session-id")
            if sid:
                rt.mcp.delete_session(sid)
            return Response(status_code=204)

        if request.method == "GET":
            # Streamable HTTP JSON-response mode does not keep long-lived GET SSE streams
            # open by default (Cloudflare Quick Tunnel buffers SSE). Return 405 cleanly per spec.
            return JSONResponse(
                {
                    "error": "sse_disabled",
                    "message": "This server uses Streamable HTTP JSON-response mode (POST /mcp) for Cloudflare Tunnel compatibility.",
                },
                status_code=405,
                headers={"Allow": "POST, DELETE"},
            )

        # POST /mcp
        try:
            body = await request.json()
        except Exception:
            return JSONResponse(
                {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}},
                status_code=400,
            )

        sid = request.headers.get("mcp-session-id")
        proto_hdr = request.headers.get("mcp-protocol-version")
        filter_groups = parse_tool_groups(
            request.headers.get("x-meow-tool-groups") or request.query_params.get("groups")
        )

        # Support batch JSON-RPC arrays
        if isinstance(body, list):
            responses: list[dict[str, Any]] = []
            merged_headers: dict[str, str] = {}
            for item in body:
                resp_obj, hdrs = await rt.mcp.handle_message(
                    item,
                    session_id=sid,
                    protocol_header=proto_hdr,
                    filter_groups=filter_groups,
                )
                merged_headers.update(hdrs)
                if resp_obj is not None:
                    responses.append(resp_obj)
            if not responses:
                return Response(status_code=202, headers=merged_headers)
            return JSONResponse(responses, headers=merged_headers)

        resp_obj, hdrs = await rt.mcp.handle_message(
            body,
            session_id=sid,
            protocol_header=proto_hdr,
            filter_groups=filter_groups,
        )
        if resp_obj is None:
            return Response(status_code=202, headers=hdrs)
        return JSONResponse(resp_obj, headers=hdrs)

    # --- System Info ---
    async def api_system_info(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        diag = await rt.display.diagnostics()
        include_token = request.query_params.get("reveal_token") == "1"
        token_masked = f"{rt.token[:6]}...{rt.token[-4:]}" if len(rt.token) > 12 else "***"
        return JSONResponse(
            {
                "server": SERVER_INFO,
                "workspace_dir": str(rt.config.workspace_dir.resolve()),
                "state_dir": str(rt.config.state_dir.resolve()),
                "local_base_url": rt.config.local_base_url(),
                "effective_base_url": rt.config.effective_base_url(),
                "mcp_endpoint": f"{rt.config.effective_base_url()}/mcp",
                "token_masked": token_masked,
                "token": rt.token if include_token else None,
                "allow_shizuku_shell": rt.config.allow_shizuku_shell,
                "allow_root_shell": rt.config.allow_root_shell,
                "pending_approvals": rt.approvals.pending_count(),
                "display": diag,
                "tunnel": rt.tunnel.status(),
                "tool_count": len(rt.mcp.tools),
            }
        )

    # --- Display Control API ---
    async def api_display_diagnostics(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        return JSONResponse(await rt.display.diagnostics())

    async def api_display_create(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(await rt.display.create_or_get(**body))

    async def api_display_mode(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(await rt.display.set_mode(**body))

    async def api_display_screenshot(request: Request) -> Response:
        if not _is_authed_api(request):
            return _unauthorized()
        fmt = request.query_params.get("format", "jpeg")
        quality = int(request.query_params.get("quality", "75"))
        max_dim = int(request.query_params.get("max_dimension", "960"))
        raw, meta = await rt.display.screenshot(fmt=fmt, quality=quality, max_dimension=max_dim)
        return Response(
            content=raw,
            media_type=meta.mime_type or "image/jpeg",
            headers={
                "X-Screenshot-Id": meta.screenshot_id,
                "X-Image-Width": str(meta.image_width),
                "X-Image-Height": str(meta.image_height),
                "X-Display-Width": str(meta.display_width),
                "X-Display-Height": str(meta.display_height),
                "X-Display-Rotation": str(meta.rotation),
                "Cache-Control": "no-store",
            },
        )

    async def api_display_ui_tree(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        return JSONResponse(await rt.display.ui_tree())

    async def api_display_tap(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(
            await rt.display.tap(
                float(body["x"]),
                float(body["y"]),
                coordinate_space=body.get("coordinate_space", "normalized"),
                duration_ms=int(body.get("duration_ms", 50)),
            )
        )

    async def api_display_swipe(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(
            await rt.display.swipe(
                float(body["start_x"]),
                float(body["start_y"]),
                float(body["end_x"]),
                float(body["end_y"]),
                coordinate_space=body.get("coordinate_space", "normalized"),
                duration_ms=int(body.get("duration_ms", 260)),
            )
        )

    async def api_display_keys(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(await rt.display.send_keys([str(k) for k in body.get("keys", [])]))

    async def api_display_text(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(
            await rt.display.type_text(
                str(body.get("text", "")),
                submit=bool(body.get("submit", False)),
            )
        )

    async def api_display_apps(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        q = request.query_params.get("query")
        inc = request.query_params.get("include_system") == "1"
        return JSONResponse(await rt.display.list_apps(query=q, include_system=inc))

    async def api_display_launch(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(await rt.display.launch_app(package_name=str(body["package_name"])))

    async def api_display_pin(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        return JSONResponse(await rt.display.pin_app(str(body["package_name"]), bool(body.get("pinned", True))))

    # --- Approvals API ---
    async def api_approvals_list(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        status_filter = request.query_params.get("status")
        return JSONResponse(
            {
                "items": rt.approvals.list_items(status_filter=status_filter),
                "pending_count": rt.approvals.pending_count(),
                "session_grants": rt.approvals.list_session_grants(),
            }
        )

    async def api_approvals_decide(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        approval_id = request.path_params["approval_id"]
        body = await request.json()
        decision = str(body.get("decision", ""))
        note = body.get("reviewer_note")
        ttl = int(body.get("session_ttl_seconds", 1800))
        res = await rt.approvals.decide(
            approval_id,
            decision,
            decided_by="web_ui",
            reviewer_note=note,
            session_ttl_seconds=ttl,
        )
        code = 200 if res.get("status") != "not_found" else 404
        return JSONResponse(res, status_code=code)

    async def api_approvals_revoke_grants(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        directory = request.query_params.get("directory")
        count = rt.approvals.revoke_session_grant(directory)
        return JSONResponse({"status": "ok", "revoked": count, "session_grants": rt.approvals.list_session_grants()})

    # --- Filesystem API (for Web UI File Explorer) ---
    async def api_fs_list(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        path = request.query_params.get("path", ".")
        inc_hidden = request.query_params.get("include_hidden") == "1"
        try:
            data = rt.fs.list_dir(path, include_hidden=inc_hidden, limit=300)
            return JSONResponse(data)
        except SandboxSecurityError as exc:
            return JSONResponse({"error": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}, status_code=403)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    async def api_fs_read(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        path = request.query_params.get("path", "")
        try:
            data = rt.fs.read_file(path, max_bytes=131072)
            return JSONResponse(data)
        except SandboxSecurityError as exc:
            return JSONResponse({"error": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}, status_code=403)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    async def api_fs_write(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        try:
            data = await rt.fs.write_file(
                str(body["path"]),
                str(body.get("content", "")),
                reason=body.get("reason", "Web UI editor save"),
            )
            return JSONResponse(data)
        except SandboxSecurityError as exc:
            return JSONResponse({"error": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}, status_code=403)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    async def api_fs_mkdir(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        try:
            return JSONResponse(await rt.fs.mkdir(str(body["path"]), reason="Web UI mkdir"))
        except SandboxSecurityError as exc:
            return JSONResponse({"error": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}, status_code=403)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    async def api_fs_delete(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        try:
            return JSONResponse(
                await rt.fs.delete_path(
                    str(body["path"]),
                    recursive=bool(body.get("recursive", False)),
                    reason="Web UI delete",
                )
            )
        except SandboxSecurityError as exc:
            return JSONResponse({"error": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}, status_code=403)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    # --- Shell & Audit API ---
    async def api_shell_exec(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        try:
            res = await rt.shell.execute(
                str(body["command"]),
                mode=str(body.get("mode", "normal")),
                cwd=body.get("cwd"),
                timeout_seconds=int(body.get("timeout_seconds", 30)),
                reason=body.get("reason", "Web UI Shell Console"),
            )
            return JSONResponse(res)
        except Exception as exc:
            return JSONResponse({"error": type(exc).__name__, "message": str(exc)}, status_code=400)

    async def api_audit_list(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        limit = int(request.query_params.get("limit", "100"))
        status_f = request.query_params.get("status")
        tool_f = request.query_params.get("tool")
        return JSONResponse({"entries": rt.audit.recent(limit=limit, status_filter=status_f, tool_filter=tool_f)})

    # --- Cloudflare Tunnel API ---
    async def api_tunnel_status(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        return JSONResponse(rt.tunnel.status())

    async def api_tunnel_preflight(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        return JSONResponse(rt.tunnel.preflight_checks())

    async def api_tunnel_start(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        body = await request.json()
        res = await rt.tunnel.start(
            mode=str(body.get("mode", "quick")),
            token=str(body.get("token", "")),
            hostname=str(body.get("hostname", "")),
            dns_fallback=bool(body.get("dns_fallback", False)),
        )
        return JSONResponse(res)

    async def api_tunnel_stop(request: Request) -> JSONResponse:
        if not _is_authed_api(request):
            return _unauthorized()
        return JSONResponse(await rt.tunnel.stop())

    # --- WebSocket Live Screen & Control ---
    async def ws_control(websocket: WebSocket) -> None:
        # Authenticate via cookie or ?token=
        cookie_sid = websocket.cookies.get(SESSION_COOKIE)
        query_tok = websocket.query_params.get("token")
        if not (rt.validate_ui_session(cookie_sid) or rt.verify_bearer(query_tok)):
            await websocket.close(code=4401)
            return

        await websocket.accept()
        async with rt._ws_lock:
            rt._ws_clients.add(websocket)

        stream_cfg = {"enabled": True, "fps": 6, "quality": 70, "max_dimension": 800}

        async def _frame_sender() -> None:
            while True:
                if stream_cfg["enabled"]:
                    try:
                        raw, _meta = await rt.display.screenshot(
                            fmt="jpeg",
                            quality=int(stream_cfg["quality"]),
                            max_dimension=int(stream_cfg["max_dimension"]),
                        )
                        await websocket.send_bytes(raw)
                    except Exception:
                        break
                    await asyncio.sleep(max(0.08, 1.0 / max(1, int(stream_cfg["fps"]))))
                else:
                    await asyncio.sleep(0.25)

        async def _heartbeat() -> None:
            while True:
                await asyncio.sleep(25)
                try:
                    await websocket.send_text(json.dumps({"type": "heartbeat", "ts": time.time()}))
                except Exception:
                    break

        frame_task = asyncio.create_task(_frame_sender())
        hb_task = asyncio.create_task(_heartbeat())

        try:
            # Send initial snapshot
            await websocket.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "pending_count": rt.approvals.pending_count(),
                        "tunnel": rt.tunnel.status(),
                    }
                )
            )
            while True:
                msg_text = await websocket.receive_text()
                try:
                    msg = json.loads(msg_text)
                except Exception:
                    continue
                mtype = msg.get("type")
                if mtype == "ping":
                    await websocket.send_text(json.dumps({"type": "pong", "ts": time.time()}))
                elif mtype == "stream_config":
                    if "enabled" in msg:
                        stream_cfg["enabled"] = bool(msg["enabled"])
                    if "fps" in msg:
                        stream_cfg["fps"] = max(1, min(15, int(msg["fps"])))
                    if "quality" in msg:
                        stream_cfg["quality"] = max(20, min(95, int(msg["quality"])))
                    if "max_dimension" in msg:
                        stream_cfg["max_dimension"] = max(320, min(1280, int(msg["max_dimension"])))
                elif mtype == "tap":
                    await rt.display.tap(
                        float(msg["x"]),
                        float(msg["y"]),
                        coordinate_space=str(msg.get("coordinate_space", "normalized")),
                        duration_ms=int(msg.get("duration_ms", 50)),
                    )
                elif mtype == "swipe":
                    await rt.display.swipe(
                        float(msg["start_x"]),
                        float(msg["start_y"]),
                        float(msg["end_x"]),
                        float(msg["end_y"]),
                        coordinate_space=str(msg.get("coordinate_space", "normalized")),
                        duration_ms=int(msg.get("duration_ms", 260)),
                    )
                elif mtype == "keys":
                    await rt.display.send_keys([str(k) for k in msg.get("keys", [])])
                elif mtype == "text":
                    await rt.display.type_text(str(msg.get("text", "")), submit=bool(msg.get("submit", False)))
        except WebSocketDisconnect:
            pass
        finally:
            frame_task.cancel()
            hb_task.cancel()
            async with rt._ws_lock:
                rt._ws_clients.discard(websocket)

    @asynccontextmanager
    async def lifespan(_app: Starlette):
        yield
        await rt.shutdown()

    routes = [
        Route("/healthz", healthz, methods=["GET"]),
        Route("/", ui_index, methods=["GET"]),
        Route("/mcp", mcp_endpoint, methods=["POST", "GET", "DELETE"]),
        # Auth
        Route("/api/auth/status", api_auth_status, methods=["GET"]),
        Route("/api/auth/login", api_auth_login, methods=["POST"]),
        Route("/api/auth/logout", api_auth_logout, methods=["POST"]),
        Route("/api/auth/rotate", api_auth_rotate, methods=["POST"]),
        # System
        Route("/api/system/info", api_system_info, methods=["GET"]),
        # Display
        Route("/api/display/diagnostics", api_display_diagnostics, methods=["GET"]),
        Route("/api/display/create", api_display_create, methods=["POST"]),
        Route("/api/display/mode", api_display_mode, methods=["POST"]),
        Route("/api/display/screenshot", api_display_screenshot, methods=["GET"]),
        Route("/api/display/ui_tree", api_display_ui_tree, methods=["GET"]),
        Route("/api/display/tap", api_display_tap, methods=["POST"]),
        Route("/api/display/swipe", api_display_swipe, methods=["POST"]),
        Route("/api/display/keys", api_display_keys, methods=["POST"]),
        Route("/api/display/text", api_display_text, methods=["POST"]),
        Route("/api/display/apps", api_display_apps, methods=["GET"]),
        Route("/api/display/launch", api_display_launch, methods=["POST"]),
        Route("/api/display/pin", api_display_pin, methods=["POST"]),
        # Approvals
        Route("/api/approvals", api_approvals_list, methods=["GET"]),
        Route("/api/approvals/{approval_id}/decide", api_approvals_decide, methods=["POST"]),
        Route("/api/approvals/grants", api_approvals_revoke_grants, methods=["DELETE"]),
        # FS
        Route("/api/fs/list", api_fs_list, methods=["GET"]),
        Route("/api/fs/read", api_fs_read, methods=["GET"]),
        Route("/api/fs/write", api_fs_write, methods=["POST"]),
        Route("/api/fs/mkdir", api_fs_mkdir, methods=["POST"]),
        Route("/api/fs/delete", api_fs_delete, methods=["POST"]),
        # Shell & Audit
        Route("/api/shell/exec", api_shell_exec, methods=["POST"]),
        Route("/api/audit", api_audit_list, methods=["GET"]),
        # Tunnel
        Route("/api/tunnel/status", api_tunnel_status, methods=["GET"]),
        Route("/api/tunnel/preflight", api_tunnel_preflight, methods=["GET"]),
        Route("/api/tunnel/start", api_tunnel_start, methods=["POST"]),
        Route("/api/tunnel/stop", api_tunnel_stop, methods=["POST"]),
        # WebSocket
        WebSocketRoute("/ws/control", ws_control),
    ]

    if WEB_DIR.exists():
        routes.append(Mount("/static", app=StaticFiles(directory=str(WEB_DIR)), name="static"))

    app = Starlette(routes=routes, lifespan=lifespan)
    app.state.runtime = rt
    return app
