"""Clean-room MCP JSON-RPC 2.0 server for meow-vd-mcp.

Supports:
- Streamable HTTP JSON-response mode (Cloudflare Quick Tunnel safe — never requires SSE).
- Both 2026-07-28 (stateless `server/discover` + `Mcp-Method`/`Mcp-Name` headers)
  and 2025-11-25 / 2025-03-26 (stateful `initialize` + `Mcp-Session-Id`).
- Complete 24-tool catalog covering virtual display, filesystem sandbox + HITL,
  shell execution, approval polling, and system health.
"""

from __future__ import annotations

import base64
import json
import secrets
import time
from typing import Any

from server.config import ServerConfig
from server.display.driver import DisplayDriver
from server.security.approval_queue import ApprovalQueue
from server.security.audit import AuditLogger
from server.security.fs_sandbox import FileSandbox, SandboxSecurityError
from server.security.shell_runner import ShellRunner
from server.tunnel.cloudflare import CloudflareTunnelSupervisor

SUPPORTED_PROTOCOL_VERSIONS = [
    "2026-07-28",
    "2025-11-25",
    "2025-06-18",
    "2025-03-26",
]

SERVER_INFO = {
    "name": "meow-vd-mcp",
    "version": "1.0.0",
    "title": "Meow Virtual Display MCP",
}


def _tool_def(
    name: str,
    description: str,
    properties: dict[str, Any],
    required: list[str] | None = None,
    *,
    read_only: bool = False,
    destructive: bool = False,
    idempotent: bool = False,
    open_world: bool = False,
) -> dict[str, Any]:
    return {
        "name": name,
        "description": description,
        "inputSchema": {
            "type": "object",
            "properties": properties,
            "required": required or [],
            "additionalProperties": False,
        },
        "annotations": {
            "readOnlyHint": read_only,
            "destructiveHint": destructive,
            "idempotentHint": idempotent,
            "openWorldHint": open_world,
        },
    }


def build_tool_catalog() -> list[dict[str, Any]]:
    """Build the 24-tool MCP catalog."""
    return [
        # --- Display (12 tools) ---
        _tool_def(
            "display_create_or_get",
            "Create or retrieve an Android headless virtual display for agent operation. "
            "Supports auto (Legacy->VDM fallback), legacy, or vdm backends.",
            {
                "display_id": {"type": "string", "default": "default", "description": "Logical display ID."},
                "width": {"type": "integer", "minimum": 240, "maximum": 3840, "default": 720},
                "height": {"type": "integer", "minimum": 240, "maximum": 3840, "default": 1280},
                "dpi": {"type": "integer", "minimum": 120, "maximum": 640, "default": 240},
                "backend": {"type": "string", "enum": ["auto", "legacy", "vdm"], "default": "auto"},
                "recreate": {"type": "boolean", "default": False, "description": "Force recreate the virtual display."},
            },
            idempotent=True,
        ),
        _tool_def(
            "display_set_mode",
            "Configure virtual display rotation, resize, or hardware screen power mode (keep_awake / screen_off).",
            {
                "display_id": {"type": "string", "default": "default"},
                "rotation": {"type": "integer", "enum": [0, 90, 180, 270]},
                "width": {"type": "integer", "minimum": 240, "maximum": 3840},
                "height": {"type": "integer", "minimum": 240, "maximum": 3840},
                "dpi": {"type": "integer", "minimum": 120, "maximum": 640},
                "screen_off": {"type": "boolean", "description": "Turn off physical panel while keeping VD alive."},
                "keep_awake": {"type": "boolean", "description": "Enable keep-alive userActivity poke."},
            },
        ),
        _tool_def(
            "display_screenshot",
            "Capture a screenshot of the virtual display. Returns an MCP image block plus coordinate metadata "
            "(screenshot_id, image_width, image_height, display_width, display_height, rotation) for accurate tapping.",
            {
                "display_id": {"type": "string", "default": "default"},
                "format": {"type": "string", "enum": ["jpeg", "png", "webp"], "default": "jpeg"},
                "quality": {"type": "integer", "minimum": 10, "maximum": 100, "default": 80},
                "max_dimension": {"type": "integer", "minimum": 240, "maximum": 2560, "default": 1280},
            },
            read_only=True,
        ),
        _tool_def(
            "display_ui_tree",
            "Dump the accessibility UI hierarchy of the virtual display (multi-display aware via UiAutomation).",
            {
                "display_id": {"type": "string", "default": "default"},
                "max_depth": {"type": "integer", "minimum": 1, "maximum": 32, "default": 12},
                "include_invisible": {"type": "boolean", "default": False},
            },
            read_only=True,
        ),
        _tool_def(
            "display_tap",
            "Tap or long-press on the virtual display. Supports normalized (0..1), screenshot_px, or display_px coordinates.",
            {
                "x": {"type": "number", "description": "X coordinate."},
                "y": {"type": "number", "description": "Y coordinate."},
                "display_id": {"type": "string", "default": "default"},
                "coordinate_space": {
                    "type": "string",
                    "enum": ["normalized", "screenshot_px", "display_px"],
                    "description": "Defaults to screenshot_px when screenshot_id is provided, else display_px (or normalized if 0..1 floats).",
                },
                "screenshot_id": {"type": "string", "description": "ID returned by display_screenshot."},
                "duration_ms": {"type": "integer", "minimum": 10, "maximum": 5000, "default": 50},
                "count": {"type": "integer", "minimum": 1, "maximum": 5, "default": 1},
            },
            required=["x", "y"],
        ),
        _tool_def(
            "display_swipe",
            "Swipe or drag from (start_x, start_y) to (end_x, end_y) on the virtual display with smooth interpolation.",
            {
                "start_x": {"type": "number"},
                "start_y": {"type": "number"},
                "end_x": {"type": "number"},
                "end_y": {"type": "number"},
                "display_id": {"type": "string", "default": "default"},
                "coordinate_space": {"type": "string", "enum": ["normalized", "screenshot_px", "display_px"]},
                "screenshot_id": {"type": "string"},
                "duration_ms": {"type": "integer", "minimum": 30, "maximum": 5000, "default": 300},
                "steps": {"type": "integer", "minimum": 2, "maximum": 120, "default": 15},
            },
            required=["start_x", "start_y", "end_x", "end_y"],
        ),
        _tool_def(
            "display_send_keys",
            "Send Android key events (e.g., HOME, BACK, ENTER, RECENTS, VOLUME_UP, or numeric keycodes) to the virtual display.",
            {
                "keys": {"type": "array", "items": {"type": "string"}, "minItems": 1, "maxItems": 20},
                "display_id": {"type": "string", "default": "default"},
                "interval_ms": {"type": "integer", "minimum": 0, "maximum": 2000, "default": 40},
            },
            required=["keys"],
        ),
        _tool_def(
            "display_type_text",
            "Type ASCII or Unicode/CJK text into the focused field on the virtual display. "
            "Uses KeyCharacterMap for ASCII and safe Clipboard snapshot/paste/restore for Unicode.",
            {
                "text": {"type": "string", "minItems": 1},
                "display_id": {"type": "string", "default": "default"},
                "submit": {"type": "boolean", "default": False, "description": "Press ENTER after typing."},
                "clear_first": {"type": "boolean", "default": False, "description": "Select all and delete before typing."},
            },
            required=["text"],
        ),
        _tool_def(
            "display_list_apps",
            "List installed Android packages available to launch on the virtual display.",
            {
                "query": {"type": "string", "description": "Optional substring filter on package or label."},
                "include_system": {"type": "boolean", "default": False},
                "limit": {"type": "integer", "minimum": 1, "maximum": 500, "default": 100},
            },
            read_only=True,
        ),
        _tool_def(
            "display_launch_app",
            "Launch an Android app directly on the virtual display in fullscreen mode (prevents HyperOS freeform shrink).",
            {
                "package_name": {"type": "string", "description": "Android package name, e.g. com.android.settings."},
                "activity": {"type": "string", "description": "Optional explicit activity class name."},
                "display_id": {"type": "string", "default": "default"},
                "force_stop_first": {"type": "boolean", "default": False},
                "exclude_from_recents": {"type": "boolean", "default": True},
            },
            required=["package_name"],
        ),
        _tool_def(
            "display_pin_app",
            "Pin or unpin an app to stay on the virtual display (auto-repins via 3-tier recovery if it escapes to display 0).",
            {
                "package_name": {"type": "string"},
                "pinned": {"type": "boolean", "default": True},
                "display_id": {"type": "string", "default": "default"},
            },
            required=["package_name"],
        ),
        _tool_def(
            "display_diagnostics",
            "Inspect virtual display health, backend tier, HyperOS/Android 17 guardrails, ADB input status, and frame counters.",
            {
                "display_id": {"type": "string", "default": "default"},
            },
            read_only=True,
        ),

        # --- Filesystem (8 tools) ---
        _tool_def(
            "fs_list_dir",
            "List directory entries anywhere readable by the OS (excluding sensitive denylist). Read-only.",
            {
                "path": {"type": "string", "default": ".", "description": "Absolute path or path relative to workspace."},
                "recursive": {"type": "boolean", "default": False},
                "max_depth": {"type": "integer", "minimum": 1, "maximum": 5, "default": 1},
                "include_hidden": {"type": "boolean", "default": False},
                "limit": {"type": "integer", "minimum": 1, "maximum": 1000, "default": 200},
                "offset": {"type": "integer", "minimum": 0, "default": 0},
            },
            read_only=True,
        ),
        _tool_def(
            "fs_stat",
            "Get file or directory metadata, permissions, size, and whether it is inside the default workspace.",
            {
                "path": {"type": "string"},
                "follow_symlinks": {"type": "boolean", "default": True},
            },
            required=["path"],
            read_only=True,
        ),
        _tool_def(
            "fs_read_file",
            "Read a file anywhere readable by the OS (excluding sensitive denylist). Supports UTF-8 line slices or base64 byte chunks.",
            {
                "path": {"type": "string"},
                "encoding": {"type": "string", "enum": ["utf8", "base64"], "default": "utf8"},
                "start_line": {"type": "integer", "minimum": 1},
                "end_line": {"type": "integer", "minimum": 1},
                "offset_bytes": {"type": "integer", "minimum": 0, "default": 0},
                "max_bytes": {"type": "integer", "minimum": 1, "maximum": 524288, "default": 65536},
            },
            required=["path"],
            read_only=True,
        ),
        _tool_def(
            "fs_write_file",
            "Write or overwrite a file. Executes immediately inside the default workspace; "
            "requires human approval (HITL) via the Web UI for any path outside the workspace.",
            {
                "path": {"type": "string"},
                "content": {"type": "string"},
                "encoding": {"type": "string", "enum": ["utf8", "base64"], "default": "utf8"},
                "create_parents": {"type": "boolean", "default": True},
                "mode": {"type": "string", "default": "0644"},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string", "description": "Human-readable reason shown in approval banner."},
            },
            required=["path", "content"],
            destructive=True,
        ),
        _tool_def(
            "fs_edit_file",
            "Apply exact search-and-replace edits to a text file. Executes immediately inside workspace; "
            "requires HITL approval with unified diff preview outside workspace.",
            {
                "path": {"type": "string"},
                "edits": {
                    "type": "array",
                    "minItems": 1,
                    "items": {
                        "type": "object",
                        "properties": {
                            "old_text": {"type": "string"},
                            "new_text": {"type": "string"},
                            "replace_all": {"type": "boolean", "default": False},
                        },
                        "required": ["old_text", "new_text"],
                    },
                },
                "expected_sha256": {"type": "string"},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string"},
            },
            required=["path", "edits"],
            destructive=True,
        ),
        _tool_def(
            "fs_mkdir",
            "Create a directory. Executes immediately inside workspace; requires HITL approval outside workspace.",
            {
                "path": {"type": "string"},
                "parents": {"type": "boolean", "default": True},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string"},
            },
            required=["path"],
        ),
        _tool_def(
            "fs_move",
            "Move or rename a file or directory. Executes immediately if both source and destination are inside workspace; "
            "requires HITL approval if either path is outside workspace.",
            {
                "source_path": {"type": "string"},
                "destination_path": {"type": "string"},
                "overwrite": {"type": "boolean", "default": False},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string"},
            },
            required=["source_path", "destination_path"],
            destructive=True,
        ),
        _tool_def(
            "fs_delete",
            "Delete a file or directory. Executes immediately inside workspace; requires HITL approval outside workspace.",
            {
                "path": {"type": "string"},
                "recursive": {"type": "boolean", "default": False},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string"},
            },
            required=["path"],
            destructive=True,
        ),

        # --- Shell (1 tool) ---
        _tool_def(
            "shell_exec",
            "Execute a shell command with timeout, process-group cleanup, and secret-redacted environment. "
            "'normal' runs immediately; 'shizuku' and 'root' require server opt-in flags and HITL approval.",
            {
                "command": {"type": "string", "description": "Shell command string to execute."},
                "mode": {"type": "string", "enum": ["normal", "shizuku", "root"], "default": "normal"},
                "cwd": {"type": "string", "description": "Working directory (defaults to workspace)."},
                "env": {"type": "object", "additionalProperties": {"type": "string"}},
                "timeout_seconds": {"type": "integer", "minimum": 1, "maximum": 300, "default": 30},
                "max_output_bytes": {"type": "integer", "minimum": 1024, "maximum": 524288, "default": 32768},
                "stdin_text": {"type": "string"},
                "kill_process_group_on_timeout": {"type": "boolean", "default": True},
                "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 300, "default": 0},
                "reason": {"type": "string"},
            },
            required=["command"],
            destructive=True,
            open_world=True,
        ),

        # --- Approvals & System (3 tools) ---
        _tool_def(
            "approval_status",
            "Check the status and execution result of a pending or decided HITL approval request.",
            {
                "approval_id": {"type": "string"},
            },
            required=["approval_id"],
            read_only=True,
        ),
        _tool_def(
            "wait_for_approval",
            "Wait up to timeout_seconds for a human to approve or deny a pending HITL request in the Web UI.",
            {
                "approval_id": {"type": "string"},
                "timeout_seconds": {"type": "integer", "minimum": 1, "maximum": 300, "default": 60},
            },
            required=["approval_id"],
            read_only=True,
        ),
        _tool_def(
            "system_health",
            "Return server health, workspace path, virtual display status, Cloudflare Tunnel URL/state, and pending approvals count.",
            {},
            read_only=True,
        ),
    ]


class MCPServer:
    """Protocol-agnostic MCP JSON-RPC 2.0 dispatcher."""

    def __init__(
        self,
        config: ServerConfig,
        display: DisplayDriver,
        fs_sandbox: FileSandbox,
        shell_runner: ShellRunner,
        approvals: ApprovalQueue,
        audit: AuditLogger,
        tunnel: CloudflareTunnelSupervisor,
    ) -> None:
        self.config = config
        self.display = display
        self.fs = fs_sandbox
        self.shell = shell_runner
        self.approvals = approvals
        self.audit = audit
        self.tunnel = tunnel
        self._tools = build_tool_catalog()
        self._tool_names = {t["name"] for t in self._tools}
        self._sessions: dict[str, dict[str, Any]] = {}

    @property
    def tools(self) -> list[dict[str, Any]]:
        return self._tools

    def create_session(self, protocol_version: str) -> str:
        sid = f"mcp_{secrets.token_urlsafe(18)}"
        self._sessions[sid] = {
            "protocol_version": protocol_version,
            "created_at": time.time(),
            "last_seen": time.time(),
        }
        return sid

    def validate_session(self, session_id: str | None) -> bool:
        if not session_id:
            return False
        s = self._sessions.get(session_id)
        if not s:
            return False
        s["last_seen"] = time.time()
        return True

    def delete_session(self, session_id: str) -> bool:
        return self._sessions.pop(session_id, None) is not None

    def _negotiate_version(self, requested: str | None) -> str:
        if requested in SUPPORTED_PROTOCOL_VERSIONS:
            return requested
        return SUPPORTED_PROTOCOL_VERSIONS[0]

    def _jsonrpc_ok(self, req_id: Any, result: Any) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    def _jsonrpc_err(self, req_id: Any, code: int, message: str, data: Any = None) -> dict[str, Any]:
        err: dict[str, Any] = {"code": code, "message": message}
        if data is not None:
            err["data"] = data
        return {"jsonrpc": "2.0", "id": req_id, "error": err}

    async def handle_message(
        self,
        payload: dict[str, Any],
        *,
        session_id: str | None = None,
        protocol_header: str | None = None,
    ) -> tuple[dict[str, Any] | None, dict[str, str]]:
        """Process a single JSON-RPC 2.0 request/notification.

        Returns `(response_dict_or_None, extra_http_headers)`.
        """
        if not isinstance(payload, dict) or payload.get("jsonrpc") != "2.0":
            return self._jsonrpc_err(None, -32600, "Invalid JSON-RPC 2.0 request"), {}

        method = payload.get("method")
        req_id = payload.get("id")
        params = payload.get("params") or {}
        if not isinstance(params, dict):
            return self._jsonrpc_err(req_id, -32602, "params must be an object"), {}

        headers: dict[str, str] = {}

        # Notifications (no id)
        if req_id is None:
            if method in ("notifications/initialized", "notifications/cancelled"):
                return None, headers
            return None, headers

        if method == "initialize":
            ver = self._negotiate_version(params.get("protocolVersion") or protocol_header)
            new_sid = self.create_session(ver)
            headers["Mcp-Session-Id"] = new_sid
            headers["MCP-Protocol-Version"] = ver
            return (
                self._jsonrpc_ok(
                    req_id,
                    {
                        "protocolVersion": ver,
                        "capabilities": {
                            "tools": {"listChanged": False},
                            "resources": {"listChanged": False},
                        },
                        "serverInfo": SERVER_INFO,
                        "instructions": (
                            "Use display_screenshot before tapping so you can pass screenshot_id "
                            "and accurate coordinates. Filesystem writes inside the default workspace "
                            "execute immediately; paths outside workspace trigger a human approval request."
                        ),
                    },
                ),
                headers,
            )

        if method == "server/discover":
            ver = self._negotiate_version(protocol_header or "2026-07-28")
            headers["MCP-Protocol-Version"] = ver
            return (
                self._jsonrpc_ok(
                    req_id,
                    {
                        "protocolVersion": ver,
                        "serverInfo": SERVER_INFO,
                        "capabilities": {"tools": {"listChanged": False}},
                        "tools": self._tools,
                    },
                ),
                headers,
            )

        if method == "ping":
            return self._jsonrpc_ok(req_id, {}), headers

        if method == "tools/list":
            return self._jsonrpc_ok(req_id, {"tools": self._tools}), headers

        if method == "resources/list":
            return self._jsonrpc_ok(req_id, {"resources": []}), headers

        if method == "prompts/list":
            return self._jsonrpc_ok(req_id, {"prompts": []}), headers

        if method == "tools/call":
            tool_name = params.get("name")
            arguments = params.get("arguments") or {}
            if not isinstance(tool_name, str) or tool_name not in self._tool_names:
                return self._jsonrpc_err(req_id, -32602, f"Unknown tool: {tool_name}"), headers
            if not isinstance(arguments, dict):
                return self._jsonrpc_err(req_id, -32602, "Tool arguments must be an object"), headers
            result = await self.call_tool(tool_name, arguments)
            return self._jsonrpc_ok(req_id, result), headers

        return self._jsonrpc_err(req_id, -32601, f"Method not found: {method}"), headers

    async def call_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        """Dispatch a tool call and return an MCP CallToolResult."""
        t0 = time.monotonic()
        try:
            if name == "display_screenshot":
                raw, meta = await self.display.screenshot(
                    display_id=str(args.get("display_id", "default")),
                    fmt=str(args.get("format", "jpeg")),
                    quality=int(args.get("quality", 80)),
                    max_dimension=int(args.get("max_dimension", 1280)),
                )
                mime = meta.mime_type or "image/jpeg"
                b64 = base64.b64encode(raw).decode("ascii")
                meta_dict = meta.to_dict()
                ms = int((time.monotonic() - t0) * 1000)
                self.audit.record(
                    "display_screenshot",
                    name,
                    "ok",
                    ms,
                    f"Captured {meta.image_width}x{meta.image_height} ({mime}, {len(raw)}B)",
                    meta_dict,
                )
                return {
                    "content": [
                        {"type": "image", "data": b64, "mimeType": mime},
                        {"type": "text", "text": json.dumps(meta_dict, ensure_ascii=False)},
                    ],
                    "structuredContent": meta_dict,
                    "isError": False,
                }

            data = await self._dispatch_json_tool(name, args)
            ms = int((time.monotonic() - t0) * 1000)
            status = str(data.get("status", "ok")) if isinstance(data, dict) else "ok"
            if name.startswith("display_") or name in ("approval_status", "wait_for_approval", "system_health"):
                self.audit.record(
                    "mcp_tool",
                    name,
                    status,
                    ms,
                    f"{name} -> {status}",
                    {"args_keys": sorted(args.keys())},
                )
            return {
                "content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, indent=2)}],
                "structuredContent": data if isinstance(data, dict) else {"result": data},
                "isError": False,
            }

        except SandboxSecurityError as exc:
            ms = int((time.monotonic() - t0) * 1000)
            self.audit.record("security_block", name, "denied", ms, str(exc))
            err_payload = {"status": "error", "code": getattr(exc, "code", "SANDBOX_SECURITY_ERROR"), "message": str(exc)}
            return {
                "content": [{"type": "text", "text": json.dumps(err_payload, ensure_ascii=False)}],
                "structuredContent": err_payload,
                "isError": True,
            }
        except Exception as exc:
            ms = int((time.monotonic() - t0) * 1000)
            self.audit.record("mcp_error", name, "error", ms, f"{type(exc).__name__}: {exc}")
            err_payload = {"status": "error", "code": type(exc).__name__, "message": str(exc)}
            return {
                "content": [{"type": "text", "text": json.dumps(err_payload, ensure_ascii=False)}],
                "structuredContent": err_payload,
                "isError": True,
            }

    async def _dispatch_json_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        # --- Display ---
        if name == "display_create_or_get":
            return await self.display.create_or_get(**args)
        if name == "display_set_mode":
            return await self.display.set_mode(**args)
        if name == "display_ui_tree":
            return await self.display.ui_tree(**args)
        if name == "display_tap":
            return await self.display.tap(
                float(args["x"]),
                float(args["y"]),
                display_id=str(args.get("display_id", "default")),
                coordinate_space=args.get("coordinate_space"),
                screenshot_id=args.get("screenshot_id"),
                duration_ms=int(args.get("duration_ms", 50)),
                count=int(args.get("count", 1)),
            )
        if name == "display_swipe":
            return await self.display.swipe(
                float(args["start_x"]),
                float(args["start_y"]),
                float(args["end_x"]),
                float(args["end_y"]),
                display_id=str(args.get("display_id", "default")),
                coordinate_space=args.get("coordinate_space"),
                screenshot_id=args.get("screenshot_id"),
                duration_ms=int(args.get("duration_ms", 300)),
                steps=int(args.get("steps", 15)),
            )
        if name == "display_send_keys":
            return await self.display.send_keys(
                [str(k) for k in args["keys"]],
                display_id=str(args.get("display_id", "default")),
                interval_ms=int(args.get("interval_ms", 40)),
            )
        if name == "display_type_text":
            return await self.display.type_text(
                str(args["text"]),
                display_id=str(args.get("display_id", "default")),
                submit=bool(args.get("submit", False)),
                clear_first=bool(args.get("clear_first", False)),
            )
        if name == "display_list_apps":
            return await self.display.list_apps(
                query=args.get("query"),
                include_system=bool(args.get("include_system", False)),
                limit=int(args.get("limit", 100)),
            )
        if name == "display_launch_app":
            return await self.display.launch_app(
                package_name=str(args["package_name"]),
                activity=args.get("activity"),
                display_id=str(args.get("display_id", "default")),
                force_stop_first=bool(args.get("force_stop_first", False)),
                exclude_from_recents=bool(args.get("exclude_from_recents", True)),
            )
        if name == "display_pin_app":
            return await self.display.pin_app(
                str(args["package_name"]),
                bool(args.get("pinned", True)),
                display_id=str(args.get("display_id", "default")),
            )
        if name == "display_diagnostics":
            return await self.display.diagnostics(str(args.get("display_id", "default")))

        # --- Filesystem ---
        if name == "fs_list_dir":
            return self.fs.list_dir(
                str(args.get("path", ".")),
                recursive=bool(args.get("recursive", False)),
                max_depth=int(args.get("max_depth", 1)),
                include_hidden=bool(args.get("include_hidden", False)),
                limit=int(args.get("limit", 200)),
                offset=int(args.get("offset", 0)),
            )
        if name == "fs_stat":
            return self.fs.stat_path(
                str(args["path"]),
                follow_symlinks=bool(args.get("follow_symlinks", True)),
            )
        if name == "fs_read_file":
            return self.fs.read_file(
                str(args["path"]),
                encoding=str(args.get("encoding", "utf8")),
                start_line=args.get("start_line"),
                end_line=args.get("end_line"),
                offset_bytes=int(args.get("offset_bytes", 0)),
                max_bytes=int(args.get("max_bytes", 65536)),
            )
        if name == "fs_write_file":
            return await self.fs.write_file(
                str(args["path"]),
                str(args["content"]),
                encoding=str(args.get("encoding", "utf8")),
                create_parents=bool(args.get("create_parents", True)),
                mode=str(args.get("mode", "0644")),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )
        if name == "fs_edit_file":
            return await self.fs.edit_file(
                str(args["path"]),
                list(args["edits"]),
                expected_sha256=args.get("expected_sha256"),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )
        if name == "fs_mkdir":
            return await self.fs.mkdir(
                str(args["path"]),
                parents=bool(args.get("parents", True)),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )
        if name == "fs_move":
            return await self.fs.move_path(
                str(args["source_path"]),
                str(args["destination_path"]),
                overwrite=bool(args.get("overwrite", False)),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )
        if name == "fs_delete":
            return await self.fs.delete_path(
                str(args["path"]),
                recursive=bool(args.get("recursive", False)),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )

        # --- Shell ---
        if name == "shell_exec":
            return await self.shell.execute(
                str(args["command"]),
                mode=str(args.get("mode", "normal")),
                cwd=args.get("cwd"),
                env=args.get("env"),
                timeout_seconds=int(args.get("timeout_seconds", 30)),
                max_output_bytes=int(args.get("max_output_bytes", 32768)),
                stdin_text=args.get("stdin_text"),
                kill_process_group_on_timeout=bool(args.get("kill_process_group_on_timeout", True)),
                wait_seconds=int(args.get("wait_seconds", 0)),
                reason=args.get("reason"),
            )

        # --- Approvals & System ---
        if name == "approval_status":
            item = self.approvals.get(str(args["approval_id"]))
            if not item:
                return {"status": "not_found", "approval_id": args["approval_id"]}
            return item
        if name == "wait_for_approval":
            item = await self.approvals.wait_for(
                str(args["approval_id"]),
                int(args.get("timeout_seconds", 60)),
            )
            if not item:
                return {"status": "not_found", "approval_id": args["approval_id"]}
            return item.to_public_dict()
        if name == "system_health":
            diag = await self.display.diagnostics()
            return {
                "status": "ok",
                "server": SERVER_INFO,
                "workspace_dir": str(self.config.workspace_dir.resolve()),
                "local_base_url": self.config.local_base_url(),
                "effective_base_url": self.config.effective_base_url(),
                "pending_approvals": self.approvals.pending_count(),
                "allow_shizuku_shell": self.config.allow_shizuku_shell,
                "allow_root_shell": self.config.allow_root_shell,
                "display": diag,
                "tunnel": self.tunnel.status(),
            }

        raise ValueError(f"Unhandled tool: {name}")
