"""Clean-room MCP JSON-RPC 2.0 server for meow-vd-mcp.

Supports:
- Streamable HTTP JSON-response mode (Cloudflare Quick Tunnel safe — never requires SSE).
- Both 2026-07-28 (stateless `server/discover` + `Mcp-Method`/`Mcp-Name` headers)
  and 2025-11-25 / 2025-03-26 (stateful `initialize` + `Mcp-Session-Id`).
- Complete 28-tool catalog covering virtual display (including Skydive batch/cancel/annotate/sensitive_status),
  filesystem sandbox + HITL, shell execution, approval polling, and system health.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import secrets
import threading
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
    "version": "1.1.0",
    "title": "Meow Virtual Display MCP",
}

MAX_BATCH_ACTIONS = 20
MAX_WAIT_MS = 5000

TOOL_GROUPS: dict[str, str] = {
    "display_create_or_get": "display",
    "display_set_mode": "display",
    "display_screenshot": "display",
    "display_ui_tree": "display",
    "display_diagnostics": "display",
    "display_cancel": "display",
    "display_batch_actions": "display",
    "display_annotate": "display",
    "display_sensitive_status": "display",
    "display_tap": "input",
    "display_swipe": "input",
    "display_send_keys": "input",
    "display_type_text": "input",
    "display_list_apps": "app",
    "display_launch_app": "app",
    "display_pin_app": "app",
    "fs_list_dir": "fs",
    "fs_stat": "fs",
    "fs_read_file": "fs",
    "fs_write_file": "fs",
    "fs_edit_file": "fs",
    "fs_mkdir": "fs",
    "fs_move": "fs",
    "fs_delete": "fs",
    "shell_exec": "shell",
    "approval_status": "system",
    "wait_for_approval": "system",
    "system_health": "system",
}


def parse_tool_groups(raw: str | None) -> set[str] | None:
    """Parse comma-separated tool group filter (e.g. 'display,input'). Returns None if empty."""
    if not raw:
        return None
    groups = {part.strip().lower() for part in raw.split(",") if part.strip()}
    return groups or None


def _closed_loop_props() -> dict[str, Any]:
    return {
        "wait_ms": {
            "type": "integer",
            "minimum": 0,
            "maximum": MAX_WAIT_MS,
            "description": "Optional settle delay in ms (0-5000) before capturing screen/UI tree.",
        },
        "return_screen": {
            "type": "boolean",
            "description": "If true, capture and return a screenshot after the action in the same call.",
        },
        "return_ui_tree": {
            "type": "boolean",
            "description": "If true, capture and return the UI hierarchy after the action in the same call.",
        },
        "format": {
            "type": "string",
            "enum": ["jpeg", "png", "webp"],
            "description": "Optional screenshot format when return_screen is true.",
        },
        "quality": {
            "type": "integer",
            "minimum": 10,
            "maximum": 100,
            "description": "Optional screenshot quality (10-100) when return_screen is true.",
        },
        "max_dimension": {
            "type": "integer",
            "minimum": 240,
            "maximum": 2560,
            "description": "Optional screenshot max side (240-2560) when return_screen is true.",
        },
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
    """Build the 28-tool MCP catalog (24 legacy tools + 4 Skydive Phase 1+2 tools)."""
    closed_loop = _closed_loop_props()
    return [
        # --- Display & Input (16 tools) ---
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
            "Configure virtual display rotation, resize, dpi, sensitive-screen guard, or hardware screen power mode (keep_awake / screen_off).",
            {
                "display_id": {"type": "string", "default": "default"},
                "rotation": {"type": "integer", "enum": [0, 90, 180, 270]},
                "width": {"type": "integer", "minimum": 240, "maximum": 3840},
                "height": {"type": "integer", "minimum": 240, "maximum": 3840},
                "dpi": {"type": "integer", "minimum": 120, "maximum": 640},
                "screen_off": {"type": "boolean", "description": "Turn off physical panel while keeping VD alive."},
                "keep_awake": {"type": "boolean", "description": "Enable keep-alive userActivity poke."},
                "protect_sensitive": {"type": "boolean", "description": "Block screenshots and blind input on password/payment/keyguard screens."},
            },
        ),
        _tool_def(
            "display_screenshot",
            "Capture a screenshot of the virtual display. Returns an MCP image block plus coordinate and frame-change metadata "
            "(screenshot_id, image_width, image_height, display_width, display_height, rotation, changed, sha256_prefix).",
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
            "display_cancel",
            "Immediately abort any in-flight display_batch_actions sequence (Skydive-style emergency stop).",
            {},
            idempotent=True,
        ),
        _tool_def(
            "display_batch_actions",
            "Execute a sequence of 1-20 virtual display actions in a single round trip "
            "(tap, swipe, keys, text, wait, launch_app). Stops on first failure or display_cancel.",
            {
                "display_id": {"type": "string", "default": "default"},
                "actions": {
                    "type": "array",
                    "minItems": 1,
                    "maxItems": MAX_BATCH_ACTIONS,
                    "description": "Ordered list of action objects. Each requires 'type': tap|swipe|keys|text|wait|launch_app.",
                    "items": {
                        "type": "object",
                        "properties": {
                            "type": {"type": "string", "enum": ["tap", "swipe", "keys", "text", "wait", "launch_app"]},
                            "x": {"type": "number", "description": "Tap X (pixels, or 0.0-1.0 when normalized=true)."},
                            "y": {"type": "number", "description": "Tap Y (pixels, or 0.0-1.0 when normalized=true)."},
                            "start_x": {"type": "number"},
                            "start_y": {"type": "number"},
                            "end_x": {"type": "number"},
                            "end_y": {"type": "number"},
                            "normalized": {"type": "boolean", "description": "If true, treat coordinates as 0.0-1.0 fractions of display width/height."},
                            "coordinate_space": {"type": "string", "enum": ["normalized", "screenshot_px", "display_px"]},
                            "screenshot_id": {"type": "string"},
                            "duration_ms": {"type": "integer", "minimum": 10, "maximum": 5000},
                            "steps": {"type": "integer", "minimum": 2, "maximum": 120},
                            "count": {"type": "integer", "minimum": 1, "maximum": 5},
                            "keys": {"type": "array", "items": {"type": "string"}, "minItems": 1, "maxItems": 20},
                            "interval_ms": {"type": "integer", "minimum": 0, "maximum": 2000},
                            "text": {"type": "string"},
                            "submit": {"type": "boolean"},
                            "clear_first": {"type": "boolean"},
                            "ms": {"type": "integer", "minimum": 0, "maximum": MAX_WAIT_MS},
                            "package_name": {"type": "string"},
                            "activity": {"type": "string"},
                            "force_stop_first": {"type": "boolean"},
                            "exclude_from_recents": {"type": "boolean"},
                        },
                        "required": ["type"],
                    },
                },
                **closed_loop,
            },
            required=["actions"],
        ),
        _tool_def(
            "display_annotate",
            "Add or clear transparent visual annotation overlays (circle, rect, arrow, text) on the virtual display.",
            {
                "display_id": {"type": "string", "default": "default"},
                "action": {"type": "string", "enum": ["add", "clear"], "default": "add"},
                "id": {"type": "string", "description": "Optional annotation ID (used to overwrite on add or remove a single item on clear)."},
                "type": {"type": "string", "enum": ["circle", "rect", "arrow", "text"], "description": "Annotation shape type (for action=add)."},
                "x": {"type": "number", "description": "Anchor X coordinate (0.0-1.0 when normalized=true)."},
                "y": {"type": "number", "description": "Anchor Y coordinate (0.0-1.0 when normalized=true)."},
                "x2": {"type": "number", "description": "End X coordinate for rect/arrow."},
                "y2": {"type": "number", "description": "End Y coordinate for rect/arrow."},
                "radius": {"type": "number", "description": "Circle radius (fraction when normalized=true, else px)."},
                "text": {"type": "string", "description": "Callout text label (required for type=text)."},
                "color": {"type": "string", "default": "#FF4D6D", "description": "Hex color string (e.g. #FF4D6D)."},
                "stroke_width": {"type": "number", "minimum": 1, "maximum": 48, "default": 6.0},
                "normalized": {"type": "boolean", "default": True, "description": "If true, coordinates are 0.0-1.0 fractions of display width/height."},
                "ttl_ms": {"type": "integer", "minimum": 300, "maximum": 30000, "default": 4000},
                "items": {
                    "type": "array",
                    "description": "Optional batch list of annotation objects when action=add.",
                    "items": {"type": "object"},
                },
            },
        ),
        _tool_def(
            "display_sensitive_status",
            "Inspect whether the virtual display currently shows a sensitive screen (password field, payment, banking, keyguard).",
            {
                "display_id": {"type": "string", "default": "default"},
            },
            read_only=True,
            idempotent=True,
        ),
        _tool_def(
            "display_tap",
            "Tap or long-press on the virtual display. Supports normalized (0..1), screenshot_px, or display_px coordinates "
            "and optional closed-loop return_screen/return_ui_tree.",
            {
                "x": {"type": "number", "description": "X coordinate."},
                "y": {"type": "number", "description": "Y coordinate."},
                "display_id": {"type": "string", "default": "default"},
                "normalized": {"type": "boolean", "description": "If true, x/y are 0.0-1.0 fractions of display width/height."},
                "coordinate_space": {
                    "type": "string",
                    "enum": ["normalized", "screenshot_px", "display_px"],
                    "description": "Defaults to screenshot_px when screenshot_id is provided, else display_px (or normalized if 0..1 floats).",
                },
                "screenshot_id": {"type": "string", "description": "ID returned by display_screenshot."},
                "duration_ms": {"type": "integer", "minimum": 10, "maximum": 5000, "default": 50},
                "count": {"type": "integer", "minimum": 1, "maximum": 5, "default": 1},
                **closed_loop,
            },
            required=["x", "y"],
        ),
        _tool_def(
            "display_swipe",
            "Swipe or drag from (start_x, start_y) to (end_x, end_y) on the virtual display with smooth interpolation "
            "and optional closed-loop return_screen/return_ui_tree.",
            {
                "start_x": {"type": "number"},
                "start_y": {"type": "number"},
                "end_x": {"type": "number"},
                "end_y": {"type": "number"},
                "display_id": {"type": "string", "default": "default"},
                "normalized": {"type": "boolean", "description": "If true, coordinates are 0.0-1.0 fractions of display width/height."},
                "coordinate_space": {"type": "string", "enum": ["normalized", "screenshot_px", "display_px"]},
                "screenshot_id": {"type": "string"},
                "duration_ms": {"type": "integer", "minimum": 30, "maximum": 5000, "default": 300},
                "steps": {"type": "integer", "minimum": 2, "maximum": 120, "default": 15},
                **closed_loop,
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
                **closed_loop,
            },
            required=["keys"],
        ),
        _tool_def(
            "display_type_text",
            "Type ASCII or Unicode/CJK text into the focused field on the virtual display. "
            "Uses KeyCharacterMap for ASCII and safe Clipboard snapshot/paste/restore for Unicode.",
            {
                "text": {"type": "string", "minLength": 1},
                "display_id": {"type": "string", "default": "default"},
                "submit": {"type": "boolean", "default": False, "description": "Press ENTER after typing."},
                "clear_first": {"type": "boolean", "default": False, "description": "Select all and delete before typing."},
                **closed_loop,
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
                **closed_loop,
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
        self._epoch_lock = threading.Lock()
        self._action_epoch = 0
        self._last_frame_hashes: dict[str, str] = {}

    @property
    def tools(self) -> list[dict[str, Any]]:
        return self._tools

    def is_tool_allowed(self, name: str, filter_groups: set[str] | None) -> bool:
        if filter_groups is None:
            return True
        group = TOOL_GROUPS.get(name)
        return group is not None and group in filter_groups

    def list_tools(self, filter_groups: set[str] | None = None) -> list[dict[str, Any]]:
        if filter_groups is None:
            return list(self._tools)
        return [t for t in self._tools if self.is_tool_allowed(t["name"], filter_groups)]

    def _get_action_epoch(self) -> int:
        with self._epoch_lock:
            return self._action_epoch

    def _bump_action_epoch(self) -> int:
        with self._epoch_lock:
            self._action_epoch += 1
            return self._action_epoch

    def _effective_coordinate_space(self, args: dict[str, Any]) -> str | None:
        if args.get("normalized") is True:
            return "normalized"
        raw_space = args.get("coordinate_space")
        return str(raw_space) if raw_space is not None else None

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
        filter_groups: set[str] | None = None,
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
                        "tools": self.list_tools(filter_groups),
                    },
                ),
                headers,
            )

        if method == "ping":
            return self._jsonrpc_ok(req_id, {}), headers

        if method == "tools/list":
            return self._jsonrpc_ok(req_id, {"tools": self.list_tools(filter_groups)}), headers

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
            if filter_groups is not None and not self.is_tool_allowed(tool_name, filter_groups):
                err_msg = f"Tool '{tool_name}' is disabled by tool group filter"
                return (
                    self._jsonrpc_ok(
                        req_id,
                        {
                            "content": [{"type": "text", "text": err_msg}],
                            "structuredContent": {"status": "error", "code": "TOOL_GROUP_DISABLED", "message": err_msg},
                            "isError": True,
                        },
                    ),
                    headers,
                )
            result = await self.call_tool(tool_name, arguments)
            return self._jsonrpc_ok(req_id, result), headers

        return self._jsonrpc_err(req_id, -32601, f"Method not found: {method}"), headers

    async def _capture_tracked_screenshot(
        self,
        *,
        display_id: str = "default",
        fmt: str = "jpeg",
        quality: int = 80,
        max_dimension: int = 1280,
    ) -> tuple[bytes, str, dict[str, Any]]:
        clamped_quality = max(10, min(100, int(quality)))
        clamped_max_dim = max(240, min(2560, int(max_dimension)))
        raw, meta = await self.display.screenshot(
            display_id=display_id,
            fmt=fmt,
            quality=clamped_quality,
            max_dimension=clamped_max_dim,
        )
        meta_dict = meta.to_dict()
        if "sha256_prefix" not in meta_dict or "changed" not in meta_dict:
            prefix = hashlib.sha256(raw).digest()[:8].hex()
            prev = self._last_frame_hashes.get(display_id)
            self._last_frame_hashes[display_id] = prefix
            meta_dict["sha256_prefix"] = prefix
            meta_dict["changed"] = (prev is None) or (prev != prefix)
        else:
            self._last_frame_hashes[display_id] = str(meta_dict["sha256_prefix"])
        mime = meta.mime_type or f"image/{fmt}"
        return raw, mime, meta_dict

    async def _build_action_response(
        self,
        result: dict[str, Any],
        args: dict[str, Any],
        *,
        display_id: str = "default",
        default_wait_ms: int = 150,
        is_error: bool = False,
    ) -> dict[str, Any]:
        return_screen = bool(args.get("return_screen", False))
        return_ui_tree = bool(args.get("return_ui_tree", False))
        raw_wait = args.get("wait_ms")
        if raw_wait is not None:
            wait_ms = max(0, min(MAX_WAIT_MS, int(raw_wait)))
        elif return_screen or return_ui_tree:
            wait_ms = max(0, min(MAX_WAIT_MS, int(default_wait_ms)))
        else:
            wait_ms = 0
        if wait_ms > 0:
            await asyncio.sleep(wait_ms / 1000.0)

        blocks: list[dict[str, Any]] = [
            {"type": "text", "text": json.dumps(result, ensure_ascii=False, indent=2)}
        ]
        structured = dict(result)

        if return_screen:
            try:
                raw, mime, meta_dict = await self._capture_tracked_screenshot(
                    display_id=display_id,
                    fmt=str(args.get("format", "jpeg")),
                    quality=int(args.get("quality", 80)),
                    max_dimension=int(args.get("max_dimension", 1280)),
                )
                blocks.append({"type": "image", "data": base64.b64encode(raw).decode("ascii"), "mimeType": mime})
                blocks.append({"type": "text", "text": json.dumps(meta_dict, ensure_ascii=False)})
                structured["screenshot"] = meta_dict
            except Exception as exc:
                err_text = f"{type(exc).__name__}: {exc}"
                blocks.append({"type": "text", "text": json.dumps({"screen_error": err_text}, ensure_ascii=False)})
                structured["screen_error"] = err_text

        if return_ui_tree:
            try:
                tree = await self.display.ui_tree(
                    display_id=display_id,
                    max_depth=max(1, min(32, int(args.get("max_depth", 10)))),
                    include_invisible=False,
                )
                blocks.append({"type": "text", "text": json.dumps({"ui_tree": tree}, ensure_ascii=False)})
                structured["ui_tree"] = tree
            except Exception as exc:
                err_text = f"{type(exc).__name__}: {exc}"
                blocks.append({"type": "text", "text": json.dumps({"ui_tree_error": err_text}, ensure_ascii=False)})
                structured["ui_tree_error"] = err_text

        return {
            "content": blocks,
            "structuredContent": structured,
            "isError": is_error,
        }

    async def _sleep_interruptible(self, ms: int, start_epoch: int) -> bool:
        """Sleep up to `ms` milliseconds, returning True if aborted by display_cancel."""
        remaining = max(0, min(MAX_WAIT_MS, ms)) / 1000.0
        while remaining > 0.0:
            if self._get_action_epoch() != start_epoch:
                return True
            slice_s = min(0.025, remaining)
            await asyncio.sleep(slice_s)
            remaining -= slice_s
        return self._get_action_epoch() != start_epoch

    async def _execute_batch_step(
        self,
        step_type: str,
        step: dict[str, Any],
        display_id: str,
        start_epoch: int,
    ) -> tuple[bool, bool, str]:
        """Execute one batch step. Returns `(ok, aborted, detail)`."""
        try:
            step_display = str(step.get("display_id", display_id))
            if step_type == "tap":
                if "x" not in step or "y" not in step:
                    return False, False, "Missing x or y"
                res = await self.display.tap(
                    float(step["x"]),
                    float(step["y"]),
                    display_id=step_display,
                    coordinate_space=self._effective_coordinate_space(step),
                    screenshot_id=step.get("screenshot_id"),
                    duration_ms=max(10, min(5000, int(step.get("duration_ms", 50)))),
                    count=max(1, min(5, int(step.get("count", 1)))),
                )
                return True, False, f"tap({res.get('mapped_display_x')},{res.get('mapped_display_y')})"

            if step_type == "swipe":
                for key in ("start_x", "start_y", "end_x", "end_y"):
                    if key not in step:
                        return False, False, f"Missing {key}"
                res = await self.display.swipe(
                    float(step["start_x"]),
                    float(step["start_y"]),
                    float(step["end_x"]),
                    float(step["end_y"]),
                    display_id=step_display,
                    coordinate_space=self._effective_coordinate_space(step),
                    screenshot_id=step.get("screenshot_id"),
                    duration_ms=max(30, min(5000, int(step.get("duration_ms", 300)))),
                    steps=max(2, min(120, int(step.get("steps", 15)))),
                )
                return True, False, f"swipe({res.get('mapped_start')}->{res.get('mapped_end')})"

            if step_type == "keys":
                keys = step.get("keys")
                if not isinstance(keys, list) or not keys:
                    return False, False, "Missing or empty keys"
                await self.display.send_keys(
                    [str(k) for k in keys],
                    display_id=step_display,
                    interval_ms=max(0, min(2000, int(step.get("interval_ms", 40)))),
                )
                return True, False, f"keys={','.join(str(k) for k in keys)}"

            if step_type == "text":
                if "text" not in step or step["text"] is None:
                    return False, False, "Missing text"
                text = str(step["text"])
                await self.display.type_text(
                    text,
                    display_id=step_display,
                    submit=bool(step.get("submit", False)),
                    clear_first=bool(step.get("clear_first", False)),
                )
                return True, False, f"text({len(text)} chars)"

            if step_type == "wait":
                ms = max(0, min(MAX_WAIT_MS, int(step.get("ms", 250))))
                aborted = await self._sleep_interruptible(ms, start_epoch)
                if aborted:
                    return False, True, f"aborted during wait({ms}ms)"
                return True, False, f"wait({ms}ms)"

            if step_type == "launch_app":
                pkg = step.get("package_name")
                if not pkg:
                    return False, False, "Missing package_name"
                await self.display.launch_app(
                    package_name=str(pkg),
                    activity=step.get("activity"),
                    display_id=step_display,
                    force_stop_first=bool(step.get("force_stop_first", False)),
                    exclude_from_recents=bool(step.get("exclude_from_recents", True)),
                )
                return True, False, f"launch({pkg})"

            return False, False, f"Unsupported batch action type: {step_type}"
        except Exception as exc:
            return False, False, f"{type(exc).__name__}: {exc}"

    async def _run_batch_actions(self, args: dict[str, Any]) -> tuple[dict[str, Any], bool]:
        actions = args.get("actions")
        if not isinstance(actions, list) or not actions:
            raise ValueError("actions must be a non-empty array.")
        if len(actions) > MAX_BATCH_ACTIONS:
            raise ValueError(f"actions exceeds max limit of {MAX_BATCH_ACTIONS}.")
        display_id = str(args.get("display_id", "default"))
        start_epoch = self._get_action_epoch()
        step_results: list[dict[str, Any]] = []
        aborted = False
        failed = False

        for idx, step in enumerate(actions):
            if self._get_action_epoch() != start_epoch:
                aborted = True
                break
            if not isinstance(step, dict):
                step_results.append({"index": idx, "ok": False, "error": "Step must be a JSON object"})
                failed = True
                break
            step_type = str(step.get("type", ""))
            ok, step_aborted, detail = await self._execute_batch_step(step_type, step, display_id, start_epoch)
            if step_aborted:
                aborted = True
                break
            step_results.append({"index": idx, "type": step_type, "ok": ok, "detail": detail})
            if not ok:
                failed = True
                break

        summary = {
            "ok": (not failed and not aborted),
            "aborted": aborted,
            "completed": sum(1 for s in step_results if s["ok"]),
            "total": len(actions),
            "steps": step_results,
        }
        return summary, failed

    async def call_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        """Dispatch a tool call and return an MCP CallToolResult."""
        t0 = time.monotonic()
        try:
            if name == "display_screenshot":
                display_id = str(args.get("display_id", "default"))
                raw, mime, meta_dict = await self._capture_tracked_screenshot(
                    display_id=display_id,
                    fmt=str(args.get("format", "jpeg")),
                    quality=int(args.get("quality", 80)),
                    max_dimension=int(args.get("max_dimension", 1280)),
                )
                b64 = base64.b64encode(raw).decode("ascii")
                ms = int((time.monotonic() - t0) * 1000)
                self.audit.record(
                    "display_screenshot",
                    name,
                    "ok",
                    ms,
                    f"Captured {meta_dict['image_width']}x{meta_dict['image_height']} ({mime}, {len(raw)}B, changed={meta_dict.get('changed')})",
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

            if name in (
                "display_batch_actions",
                "display_tap",
                "display_swipe",
                "display_send_keys",
                "display_type_text",
                "display_launch_app",
            ):
                display_id = str(args.get("display_id", "default"))
                is_error = False
                default_wait_ms = 150
                if name == "display_batch_actions":
                    data, is_error = await self._run_batch_actions(args)
                elif name == "display_tap":
                    data = await self.display.tap(
                        float(args["x"]),
                        float(args["y"]),
                        display_id=display_id,
                        coordinate_space=self._effective_coordinate_space(args),
                        screenshot_id=args.get("screenshot_id"),
                        duration_ms=int(args.get("duration_ms", 50)),
                        count=int(args.get("count", 1)),
                    )
                elif name == "display_swipe":
                    data = await self.display.swipe(
                        float(args["start_x"]),
                        float(args["start_y"]),
                        float(args["end_x"]),
                        float(args["end_y"]),
                        display_id=display_id,
                        coordinate_space=self._effective_coordinate_space(args),
                        screenshot_id=args.get("screenshot_id"),
                        duration_ms=int(args.get("duration_ms", 300)),
                        steps=int(args.get("steps", 15)),
                    )
                elif name == "display_send_keys":
                    data = await self.display.send_keys(
                        [str(k) for k in args["keys"]],
                        display_id=display_id,
                        interval_ms=int(args.get("interval_ms", 40)),
                    )
                elif name == "display_type_text":
                    data = await self.display.type_text(
                        str(args["text"]),
                        display_id=display_id,
                        submit=bool(args.get("submit", False)),
                        clear_first=bool(args.get("clear_first", False)),
                    )
                else:  # display_launch_app
                    default_wait_ms = 450
                    data = await self.display.launch_app(
                        package_name=str(args["package_name"]),
                        activity=args.get("activity"),
                        display_id=display_id,
                        force_stop_first=bool(args.get("force_stop_first", False)),
                        exclude_from_recents=bool(args.get("exclude_from_recents", True)),
                    )
                result = await self._build_action_response(
                    data,
                    args,
                    display_id=display_id,
                    default_wait_ms=default_wait_ms,
                    is_error=is_error,
                )
                ms = int((time.monotonic() - t0) * 1000)
                status = "aborted" if data.get("aborted") else ("error" if is_error else str(data.get("status", "ok")))
                self.audit.record("mcp_tool", name, status, ms, f"{name} -> {status}", {"args_keys": sorted(args.keys())})
                return result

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
        if name == "display_cancel":
            next_epoch = self._bump_action_epoch()
            return {"ok": True, "aborted": True, "epoch": next_epoch}
        if name == "display_annotate":
            action = str(args.get("action", "add")).strip().lower()
            display_id = str(args.get("display_id", "default"))
            if action == "clear":
                return self.display.clear_annotations(display_id=display_id, annotation_id=args.get("id"))
            if action != "add":
                raise ValueError(f"Unsupported display_annotate action '{action}'. Expected 'add' or 'clear'.")
            return self.display.annotate(
                display_id=display_id,
                annotation_type=args.get("type") or args.get("shape"),
                x=float(args["x"]) if args.get("x") is not None else None,
                y=float(args["y"]) if args.get("y") is not None else None,
                x2=float(args["x2"]) if args.get("x2") is not None else None,
                y2=float(args["y2"]) if args.get("y2") is not None else None,
                radius=float(args["radius"]) if args.get("radius") is not None else None,
                text=str(args["text"]) if args.get("text") is not None else None,
                color=str(args.get("color", "#FF4D6D")),
                stroke_width=float(args.get("stroke_width", 6.0)),
                normalized=bool(args.get("normalized", True)),
                ttl_ms=int(args.get("ttl_ms", 4000)),
                annotation_id=args.get("id"),
                items=args.get("items"),
            )
        if name == "display_sensitive_status":
            return await self.display.sensitive_status(str(args.get("display_id", "default")))
        if name == "display_list_apps":
            return await self.display.list_apps(
                query=args.get("query"),
                include_system=bool(args.get("include_system", False)),
                limit=int(args.get("limit", 100)),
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
