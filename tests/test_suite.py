"""Comprehensive unit & integration test suite for meow-vd-mcp."""

from __future__ import annotations

import asyncio
import base64
import json
from pathlib import Path
import tempfile
import unittest

from server.config import ServerConfig
from server.display.driver import AndroidDaemonDriver, MockDisplayDriver
from server.mcp.protocol import MCPServer, TOOL_GROUPS, parse_tool_groups
from server.security.approval_queue import ApprovalQueue
from server.security.audit import AuditLogger
from server.security.fs_sandbox import FileSandbox
from server.security.shell_runner import ShellRunner
from server.tunnel.cloudflare import CloudflareTunnelSupervisor

try:
    from starlette.testclient import TestClient
    from server.app import AppRuntime, create_app
    HAS_STARLETTE = True
except ModuleNotFoundError:
    TestClient = None  # type: ignore[assignment]
    AppRuntime = None  # type: ignore[assignment]
    create_app = None  # type: ignore[assignment]
    HAS_STARLETTE = False

LEGACY_24_TOOLS = {
    "display_create_or_get",
    "display_set_mode",
    "display_screenshot",
    "display_ui_tree",
    "display_tap",
    "display_swipe",
    "display_send_keys",
    "display_type_text",
    "display_list_apps",
    "display_launch_app",
    "display_pin_app",
    "display_diagnostics",
    "fs_list_dir",
    "fs_stat",
    "fs_read_file",
    "fs_write_file",
    "fs_edit_file",
    "fs_mkdir",
    "fs_move",
    "fs_delete",
    "shell_exec",
    "approval_status",
    "wait_for_approval",
    "system_health",
}


@unittest.skipUnless(HAS_STARLETTE, "starlette/httpx not installed in this environment")
class MeowVdMcpTestSuite(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        root = Path(self._tmp.name)
        self.workspace = root / "workspace"
        self.outside = root / "outside"
        self.state = root / "state"
        self.workspace.mkdir()
        self.outside.mkdir()
        self.state.mkdir()

        self.cfg = ServerConfig(
            host="127.0.0.1",
            port=18999,
            workspace_dir=self.workspace,
            state_dir=self.state,
            display_driver="mock",
            allow_shizuku_shell=True,
            allow_root_shell=False,
        )
        self.runtime = AppRuntime(self.cfg)
        self.app = create_app(self.cfg, runtime=self.runtime)
        self.client = TestClient(self.app)
        self.token = self.runtime.token
        self.auth_headers = {"Authorization": f"Bearer {self.token}"}

    def tearDown(self) -> None:
        self.client.close()
        self._tmp.cleanup()

    def _mcp(self, method: str, params: dict | None = None, req_id: int = 1, headers: dict | None = None):
        hdrs = dict(self.auth_headers)
        if headers:
            hdrs.update(headers)
        body = {"jsonrpc": "2.0", "id": req_id, "method": method}
        if params is not None:
            body["params"] = params
        return self.client.post("/mcp", json=body, headers=hdrs)

    def _call_tool(self, name: str, arguments: dict | None = None):
        resp = self._mcp("tools/call", {"name": name, "arguments": arguments or {}})
        self.assertEqual(resp.status_code, 200)
        data = resp.json()
        self.assertIn("result", data, msg=str(data))
        return data["result"]

    # --- 1. Health & Auth ---
    def test_health_and_auth_enforcement(self) -> None:
        r = self.client.get("/healthz")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json()["status"], "ok")

        # Unauthenticated MCP rejected
        r_unauth = self.client.post("/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        self.assertEqual(r_unauth.status_code, 401)

        # GET /mcp returns 405 (Quick Tunnel JSON-response mode)
        r_get = self.client.get("/mcp", headers=self.auth_headers)
        self.assertEqual(r_get.status_code, 405)

    def test_web_bootstrap_cookie_and_token_rotation(self) -> None:
        code = self.runtime.create_bootstrap_code()
        r = self.client.get(f"/?bootstrap={code}", follow_redirects=False)
        self.assertEqual(r.status_code, 302)
        self.assertIn("meow_session=", r.headers.get("set-cookie", ""))

        # Reusing bootstrap code must fail to set a new cookie
        r2 = self.client.get(f"/?bootstrap={code}", follow_redirects=False)
        self.assertEqual(r2.status_code, 200)

        # Cookie unlocks /api/system/info
        st = self.client.get("/api/auth/status")
        self.assertTrue(st.json()["authenticated"])

        # Token rotation invalidates old bearer token
        old_tok = self.token
        rot = self.client.post("/api/auth/rotate")
        self.assertEqual(rot.status_code, 200)
        new_tok = rot.json()["token"]
        self.assertNotEqual(old_tok, new_tok)

        r_old = self.client.post(
            "/mcp",
            json={"jsonrpc": "2.0", "id": 1, "method": "ping"},
            headers={"Authorization": f"Bearer {old_tok}"},
        )
        self.assertEqual(r_old.status_code, 401)

        r_new = self.client.post(
            "/mcp",
            json={"jsonrpc": "2.0", "id": 1, "method": "ping"},
            headers={"Authorization": f"Bearer {new_tok}"},
        )
        self.assertEqual(r_new.status_code, 200)

    # --- 2. MCP Protocol & 28-Tool Catalog ---
    def test_mcp_protocol_versions_and_28_tools(self) -> None:
        init_r = self._mcp("initialize", {"protocolVersion": "2025-11-25"})
        self.assertEqual(init_r.status_code, 200)
        self.assertIn("mcp-session-id", init_r.headers)
        self.assertEqual(init_r.json()["result"]["protocolVersion"], "2025-11-25")

        disc_r = self._mcp("server/discover", {}, headers={"MCP-Protocol-Version": "2026-07-28"})
        self.assertEqual(disc_r.status_code, 200)
        tools = disc_r.json()["result"]["tools"]
        self.assertEqual(len(tools), 28)
        self.assertTrue(LEGACY_24_TOOLS.issubset({t["name"] for t in tools}))

        list_r = self._mcp("tools/list")
        self.assertEqual(len(list_r.json()["result"]["tools"]), 28)

        # Tool group filter via header and query param
        filt_hdr = self._mcp("tools/list", headers={"X-Meow-Tool-Groups": "display"})
        self.assertEqual(filt_hdr.status_code, 200)
        hdr_names = {t["name"] for t in filt_hdr.json()["result"]["tools"]}
        self.assertIn("display_batch_actions", hdr_names)
        self.assertNotIn("shell_exec", hdr_names)

        filt_q = self.client.post(
            "/mcp?groups=fs,system",
            json={"jsonrpc": "2.0", "id": 9, "method": "tools/list"},
            headers=self.auth_headers,
        )
        self.assertEqual(filt_q.status_code, 200)
        q_names = {t["name"] for t in filt_q.json()["result"]["tools"]}
        self.assertIn("fs_read_file", q_names)
        self.assertIn("system_health", q_names)
        self.assertNotIn("display_tap", q_names)

        blocked_call = self._mcp(
            "tools/call",
            {"name": "shell_exec", "arguments": {"command": "echo nope"}},
            headers={"X-Meow-Tool-Groups": "display"},
        )
        self.assertEqual(blocked_call.status_code, 200)
        self.assertTrue(blocked_call.json()["result"]["isError"])

    # --- 3. Virtual Display Tools ---
    def test_virtual_display_end_to_end(self) -> None:
        create_res = self._call_tool("display_create_or_get", {"width": 720, "height": 1280})
        self.assertFalse(create_res["isError"])

        shot_res = self._call_tool("display_screenshot", {"format": "jpeg", "quality": 75})
        self.assertFalse(shot_res["isError"])
        img_block = shot_res["content"][0]
        self.assertEqual(img_block["type"], "image")
        self.assertEqual(img_block["mimeType"], "image/jpeg")
        raw = base64.b64decode(img_block["data"])
        self.assertTrue(raw.startswith(b"\xff\xd8\xff"))  # Valid JPEG SOI

        meta = shot_res["structuredContent"]
        sid = meta["screenshot_id"]
        self.assertTrue(sid)

        tap_res = self._call_tool("display_tap", {"x": 360, "y": 640, "screenshot_id": sid})
        self.assertFalse(tap_res["isError"])

        swipe_res = self._call_tool(
            "display_swipe",
            {"start_x": 0.5, "start_y": 0.8, "end_x": 0.5, "end_y": 0.2, "coordinate_space": "normalized"},
        )
        self.assertFalse(swipe_res["isError"])

        text_res = self._call_tool("display_type_text", {"text": "你好世界 Hello", "submit": True})
        self.assertFalse(text_res["isError"])

        apps_res = self._call_tool("display_list_apps", {"query": "settings"})
        self.assertFalse(apps_res["isError"])
        self.assertGreaterEqual(len(apps_res["structuredContent"]["apps"]), 1)

        launch_res = self._call_tool("display_launch_app", {"package_name": "com.android.settings"})
        self.assertFalse(launch_res["isError"])

        pin_res = self._call_tool("display_pin_app", {"package_name": "com.android.settings", "pinned": True})
        self.assertFalse(pin_res["isError"])

        tree_res = self._call_tool("display_ui_tree", {})
        self.assertFalse(tree_res["isError"])

        diag_res = self._call_tool("display_diagnostics", {})
        self.assertEqual(diag_res["structuredContent"]["driver"], "mock")

    # --- 4. Filesystem Sandbox & HITL ---
    def test_fs_workspace_free_rw_and_outside_hitl(self) -> None:
        # Write inside workspace executes immediately
        w_in = self._call_tool("fs_write_file", {"path": "notes/hello.txt", "content": "line1\nline2\n"})
        self.assertFalse(w_in["isError"])
        self.assertEqual(w_in["structuredContent"]["status"], "EXECUTED")
        self.assertTrue((self.workspace / "notes" / "hello.txt").exists())

        # Edit inside workspace executes immediately
        e_in = self._call_tool(
            "fs_edit_file",
            {"path": "notes/hello.txt", "edits": [{"old_text": "line2", "new_text": "line2_edited"}]},
        )
        self.assertEqual(e_in["structuredContent"]["status"], "EXECUTED")
        self.assertIn("line2_edited", (self.workspace / "notes" / "hello.txt").read_text())

        # Read outside workspace succeeds freely
        ext_file = self.outside / "readme.txt"
        ext_file.write_text("original_outside")
        r_out = self._call_tool("fs_read_file", {"path": str(ext_file)})
        self.assertFalse(r_out["isError"])
        self.assertEqual(r_out["structuredContent"]["content"], "original_outside")

        # Write outside workspace requires HITL approval
        w_out = self._call_tool(
            "fs_write_file",
            {"path": str(ext_file), "content": "modified_outside", "reason": "Test HITL"},
        )
        self.assertFalse(w_out["isError"])
        sc = w_out["structuredContent"]
        self.assertEqual(sc["status"], "PENDING_APPROVAL")
        ap_id = sc["approval_id"]
        self.assertEqual(ext_file.read_text(), "original_outside")  # Not modified yet!

        # Approve once via REST API
        dec = self.client.post(
            f"/api/approvals/{ap_id}/decide",
            json={"decision": "approve_once"},
            headers=self.auth_headers,
        )
        self.assertEqual(dec.status_code, 200)
        self.assertIn(dec.json()["status"], ("APPROVED", "EXECUTED"))
        self.assertEqual(ext_file.read_text(), "modified_outside")

        # Symlink inside workspace pointing outside must NOT bypass HITL
        link_path = self.workspace / "escape_link.txt"
        link_path.symlink_to(ext_file)
        w_sym = self._call_tool("fs_write_file", {"path": str(link_path), "content": "sneaky"})
        self.assertEqual(w_sym["structuredContent"]["status"], "PENDING_APPROVAL")
        # Deny it
        deny_id = w_sym["structuredContent"]["approval_id"]
        self.client.post(
            f"/api/approvals/{deny_id}/decide",
            json={"decision": "deny"},
            headers=self.auth_headers,
        )
        self.assertEqual(ext_file.read_text(), "modified_outside")

        # Hard denylist (.env) blocked even for read
        secret_env = self.outside / ".env"
        secret_env.write_text("SECRET_KEY=12345")
        r_deny = self._call_tool("fs_read_file", {"path": str(secret_env)})
        self.assertTrue(r_deny["isError"])

    def test_fs_session_dir_grant_vs_delete(self) -> None:
        target1 = self.outside / "a.txt"
        w1 = self._call_tool("fs_write_file", {"path": str(target1), "content": "one"})
        ap_id = w1["structuredContent"]["approval_id"]

        # Approve with session dir grant
        dec = self.client.post(
            f"/api/approvals/{ap_id}/decide",
            json={"decision": "approve_session_dir"},
            headers=self.auth_headers,
        )
        self.assertEqual(dec.status_code, 200)
        self.assertEqual(target1.read_text(), "one")

        # Second write in same outside dir executes immediately without HITL
        target2 = self.outside / "b.txt"
        w2 = self._call_tool("fs_write_file", {"path": str(target2), "content": "two"})
        self.assertEqual(w2["structuredContent"]["status"], "EXECUTED")
        self.assertEqual(target2.read_text(), "two")

        # Delete in same outside dir STILL requires HITL
        d1 = self._call_tool("fs_delete", {"path": str(target2)})
        self.assertEqual(d1["structuredContent"]["status"], "PENDING_APPROVAL")

    # --- 5. Shell Runner ---
    def test_shell_runner_normal_timeout_and_elevated(self) -> None:
        ok = self._call_tool("shell_exec", {"command": "echo meow-ok"})
        self.assertFalse(ok["isError"])
        self.assertEqual(ok["structuredContent"]["exit_code"], 0)
        self.assertIn("meow-ok", ok["structuredContent"]["stdout"])

        # Timeout test
        to = self._call_tool("shell_exec", {"command": "sleep 5", "timeout_seconds": 1})
        self.assertTrue(to["structuredContent"]["timed_out"])

        # Root disallowed by config
        root_r = self._call_tool("shell_exec", {"command": "id", "mode": "root"})
        self.assertTrue(root_r["isError"] or root_r["structuredContent"]["status"] == "denied")

        # Shizuku allowed by config -> requires HITL
        shiz_r = self._call_tool("shell_exec", {"command": "id", "mode": "shizuku"})
        self.assertEqual(shiz_r["structuredContent"]["status"], "PENDING_APPROVAL")

    # --- 6. WebSocket Live Stream & Tunnel Preflight ---
    def test_websocket_stream_and_tunnel_preflight(self) -> None:
        with self.client.websocket_connect(f"/ws/control?token={self.token}") as ws:
            hello = json.loads(ws.receive_text())
            self.assertEqual(hello["type"], "hello")
            frame = ws.receive_bytes()
            self.assertTrue(frame.startswith(b"\xff\xd8\xff"))
            ws.send_text(json.dumps({"type": "ping"}))
            # Drain until pong (frames may interleave)
            got_pong = False
            for _ in range(5):
                msg = ws.receive()
                if "text" in msg and json.loads(msg["text"]).get("type") == "pong":
                    got_pong = True
                    break
            self.assertTrue(got_pong)

        pf = self.client.get("/api/tunnel/preflight", headers=self.auth_headers)
        self.assertEqual(pf.status_code, 200)
        self.assertIn("binary_found", pf.json())

        health = self._call_tool("system_health", {})
        self.assertEqual(health["structuredContent"]["status"], "ok")


class SkydivePhaseParityTestSuite(unittest.IsolatedAsyncioTestCase):
    """Stdlib-only tests for MCPServer + MockDisplayDriver Skydive Phase 1+2 parity."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        root = Path(self._tmp.name)
        workspace = root / "workspace"
        state = root / "state"
        workspace.mkdir()
        state.mkdir()

        self.cfg = ServerConfig(
            host="127.0.0.1",
            port=18998,
            workspace_dir=workspace,
            state_dir=state,
            display_driver="mock",
        )
        self.audit = AuditLogger(self.cfg.audit_log_file)
        self.approvals = ApprovalQueue(
            audit=self.audit,
            base_url_fn=self.cfg.effective_base_url,
            workspace_root_fn=lambda: str(self.cfg.workspace_dir.resolve()),
            default_ttl_seconds=60,
            enable_termux_notify=False,
        )
        self.fs = FileSandbox(
            workspace_root=self.cfg.workspace_dir,
            state_dir=self.cfg.state_dir,
            approvals=self.approvals,
            audit=self.audit,
        )
        self.shell = ShellRunner(
            workspace_root=self.cfg.workspace_dir,
            approvals=self.approvals,
            audit=self.audit,
        )
        self.display = MockDisplayDriver(width=720, height=1280, dpi=240)
        self.tunnel = CloudflareTunnelSupervisor(
            app_port=self.cfg.port,
            state_dir=self.cfg.state_dir,
            audit=self.audit,
        )
        self.mcp = MCPServer(
            config=self.cfg,
            display=self.display,
            fs_sandbox=self.fs,
            shell_runner=self.shell,
            approvals=self.approvals,
            audit=self.audit,
            tunnel=self.tunnel,
        )

    def tearDown(self) -> None:
        self._tmp.cleanup()

    async def _rpc(self, method: str, params: dict | None = None, filter_groups: set[str] | None = None):
        resp, _hdrs = await self.mcp.handle_message(
            {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}},
            filter_groups=filter_groups,
        )
        self.assertIsNotNone(resp)
        return resp

    async def _call(self, name: str, arguments: dict | None = None, filter_groups: set[str] | None = None):
        resp = await self._rpc("tools/call", {"name": name, "arguments": arguments or {}}, filter_groups=filter_groups)
        self.assertIn("result", resp, msg=str(resp))
        return resp["result"]

    async def test_catalog_backwards_compat_and_groups(self) -> None:
        tools = self.mcp.list_tools()
        names = {t["name"] for t in tools}
        self.assertEqual(len(tools), 28)
        self.assertTrue(LEGACY_24_TOOLS.issubset(names))
        self.assertTrue(
            {
                "display_batch_actions",
                "display_cancel",
                "display_annotate",
                "display_sensitive_status",
            }.issubset(names)
        )
        self.assertEqual(set(TOOL_GROUPS.keys()), names)

        # Tool group parsing and filtering
        self.assertIsNone(parse_tool_groups(None))
        self.assertIsNone(parse_tool_groups(" , , "))
        parsed = parse_tool_groups(" Display, INPUT ")
        self.assertEqual(parsed, {"display", "input"})

        filtered = (await self._rpc("tools/list", filter_groups=parsed))["result"]["tools"]
        fnames = {t["name"] for t in filtered}
        self.assertIn("display_batch_actions", fnames)
        self.assertIn("display_tap", fnames)
        self.assertNotIn("fs_write_file", fnames)
        self.assertNotIn("shell_exec", fnames)

        disc = (await self._rpc("server/discover", filter_groups={"display"}))["result"]["tools"]
        dnames = {t["name"] for t in disc}
        self.assertIn("display_annotate", dnames)
        self.assertNotIn("display_tap", dnames)

        blocked = await self._call("shell_exec", {"command": "echo hi"}, filter_groups={"display"})
        self.assertTrue(blocked["isError"])
        self.assertIn("tool group filter", blocked["content"][0]["text"])

    async def test_screenshot_metadata_and_changed_detection(self) -> None:
        shot1 = await self._call("display_screenshot", {"format": "jpeg", "quality": 80, "max_dimension": 640})
        self.assertFalse(shot1["isError"])
        m1 = shot1["structuredContent"]
        self.assertEqual(m1["display_width"], 720)
        self.assertEqual(m1["display_height"], 1280)
        self.assertEqual(m1["width"], m1["image_width"])
        self.assertEqual(m1["height"], m1["image_height"])
        self.assertEqual(m1["bytes"], m1["byte_size"])
        self.assertTrue(m1["changed"])
        self.assertEqual(len(m1["sha256_prefix"]), 16)

        # Second identical screenshot reports changed=False
        shot2 = await self._call("display_screenshot", {"format": "jpeg", "quality": 80, "max_dimension": 640})
        m2 = shot2["structuredContent"]
        self.assertFalse(m2["changed"])
        self.assertEqual(m2["sha256_prefix"], m1["sha256_prefix"])

        # After an input action, frame changes
        tap = await self._call("display_tap", {"x": 0.25, "y": 0.2, "normalized": True})
        self.assertFalse(tap["isError"])
        shot3 = await self._call("display_screenshot", {"format": "jpeg", "quality": 80, "max_dimension": 640})
        m3 = shot3["structuredContent"]
        self.assertTrue(m3["changed"])
        self.assertNotEqual(m3["sha256_prefix"], m1["sha256_prefix"])

    async def test_normalized_coords_and_closed_loop_actions(self) -> None:
        tap = await self._call(
            "display_tap",
            {
                "x": 0.5,
                "y": 0.5,
                "normalized": True,
                "duration_ms": 120,
                "wait_ms": 0,
                "return_screen": True,
                "return_ui_tree": True,
            },
        )
        self.assertFalse(tap["isError"])
        sc = tap["structuredContent"]
        self.assertEqual(sc["effective_coordinate_space"], "normalized")
        self.assertEqual(sc["mapped_display_x"], round(0.5 * 719))
        self.assertEqual(sc["mapped_display_y"], round(0.5 * 1279))
        self.assertEqual(sc["duration_ms"], 120)
        self.assertIn("screenshot", sc)
        self.assertTrue(sc["screenshot"]["changed"])
        self.assertIn("ui_tree", sc)
        types = [block["type"] for block in tap["content"]]
        self.assertEqual(types, ["text", "image", "text", "text"])

        # Out-of-range normalized coordinate rejected
        bad = await self._call("display_tap", {"x": 1.2, "y": 0.5, "normalized": True})
        self.assertTrue(bad["isError"])

        # Swipe with normalized=True + closed-loop
        sw = await self._call(
            "display_swipe",
            {
                "start_x": 0.5,
                "start_y": 0.8,
                "end_x": 0.5,
                "end_y": 0.2,
                "normalized": True,
                "wait_ms": 0,
                "return_screen": True,
            },
        )
        self.assertFalse(sw["isError"])
        self.assertEqual(sw["structuredContent"]["mapped_start"], [round(0.5 * 719), round(0.8 * 1279)])
        self.assertEqual(sw["structuredContent"]["mapped_end"], [round(0.5 * 719), round(0.2 * 1279)])
        self.assertIn("screenshot", sw["structuredContent"])

        # Keys, text, launch_app closed-loop
        keys = await self._call("display_send_keys", {"keys": ["HOME"], "wait_ms": 0, "return_ui_tree": True})
        self.assertFalse(keys["isError"])
        self.assertIn("ui_tree", keys["structuredContent"])

        txt = await self._call("display_type_text", {"text": "Skydive 喵", "submit": True, "wait_ms": 0, "return_screen": True})
        self.assertFalse(txt["isError"])
        self.assertTrue(txt["structuredContent"]["screenshot"]["changed"])

        launch = await self._call(
            "display_launch_app",
            {"package_name": "com.android.settings", "wait_ms": 0, "return_screen": True, "return_ui_tree": True},
        )
        self.assertFalse(launch["isError"])
        self.assertEqual(launch["structuredContent"]["ui_tree"]["package_name"], "com.android.settings")

    async def test_display_set_mode_extended_fields_and_sensitive_status(self) -> None:
        st = await self._call("display_sensitive_status", {})
        self.assertFalse(st["isError"])
        self.assertFalse(st["structuredContent"]["sensitive"])
        self.assertTrue(st["structuredContent"]["protect_sensitive"])

        mode = await self._call(
            "display_set_mode",
            {
                "width": 1080,
                "height": 2400,
                "dpi": 420,
                "rotation": 90,
                "screen_off": True,
                "keep_awake": False,
                "protect_sensitive": False,
            },
        )
        self.assertFalse(mode["isError"])
        ms = mode["structuredContent"]
        self.assertEqual(ms["width"], 2400)
        self.assertEqual(ms["height"], 1080)
        self.assertEqual(ms["dpi"], 420)
        self.assertEqual(ms["rotation"], 90)
        self.assertTrue(ms["screen_off"])
        self.assertFalse(ms["keep_awake"])
        self.assertFalse(ms["protect_sensitive"])

        st2 = await self._call("display_sensitive_status", {})
        self.assertFalse(st2["structuredContent"]["protect_sensitive"])

        # AndroidDaemonDriver fallback when daemon lacks display.sensitive_status RPC
        daemon = AndroidDaemonDriver("tcp://127.0.0.1:1")
        fallback = await daemon.sensitive_status("default")
        self.assertFalse(fallback["sensitive"])
        self.assertFalse(fallback["supported"])
        self.assertIn("error", fallback)

    async def test_batch_actions_stops_on_error_and_closed_loop(self) -> None:
        ok_res = await self._call(
            "display_batch_actions",
            {
                "actions": [
                    {"type": "launch_app", "package_name": "com.meow.notes"},
                    {"type": "wait", "ms": 10},
                    {"type": "tap", "x": 0.5, "y": 0.5, "normalized": True},
                    {"type": "swipe", "start_x": 0.2, "start_y": 0.8, "end_x": 0.2, "end_y": 0.2, "normalized": True},
                    {"type": "text", "text": "hello batch", "submit": False},
                    {"type": "keys", "keys": ["ENTER"]},
                ],
                "wait_ms": 0,
                "return_screen": True,
                "return_ui_tree": True,
            },
        )
        self.assertFalse(ok_res["isError"])
        sc = ok_res["structuredContent"]
        self.assertTrue(sc["ok"])
        self.assertFalse(sc["aborted"])
        self.assertEqual(sc["completed"], 6)
        self.assertEqual(sc["total"], 6)
        self.assertIn("screenshot", sc)
        self.assertIn("ui_tree", sc)

        # Stops on first error
        err_res = await self._call(
            "display_batch_actions",
            {
                "actions": [
                    {"type": "tap", "x": 0.5, "y": 0.5, "normalized": True},
                    {"type": "invalid_step"},
                    {"type": "keys", "keys": ["HOME"]},
                ]
            },
        )
        self.assertTrue(err_res["isError"])
        esc = err_res["structuredContent"]
        self.assertFalse(esc["ok"])
        self.assertEqual(esc["completed"], 1)
        self.assertEqual(len(esc["steps"]), 2)
        self.assertFalse(esc["steps"][1]["ok"])

        # Reject empty or >20 actions
        self.assertTrue((await self._call("display_batch_actions", {"actions": []}))["isError"])
        too_many = [{"type": "wait", "ms": 0} for _ in range(21)]
        self.assertTrue((await self._call("display_batch_actions", {"actions": too_many}))["isError"])

    async def test_display_cancel_aborts_inflight_batch(self) -> None:
        batch_task = asyncio.create_task(
            self._call(
                "display_batch_actions",
                {
                    "actions": [
                        {"type": "tap", "x": 0.5, "y": 0.5, "normalized": True},
                        {"type": "wait", "ms": 3000},
                        {"type": "keys", "keys": ["HOME"]},
                    ]
                },
            )
        )
        await asyncio.sleep(0.06)
        cancel_res = await self._call("display_cancel", {})
        self.assertFalse(cancel_res["isError"])
        self.assertTrue(cancel_res["structuredContent"]["aborted"])
        self.assertGreaterEqual(cancel_res["structuredContent"]["epoch"], 1)

        batch_res = await asyncio.wait_for(batch_task, timeout=1.0)
        self.assertFalse(batch_res["isError"])
        bsc = batch_res["structuredContent"]
        self.assertFalse(bsc["ok"])
        self.assertTrue(bsc["aborted"])
        self.assertEqual(bsc["completed"], 1)

    async def test_display_annotate_store_ttl_cap_and_clear(self) -> None:
        r_circle = await self._call(
            "display_annotate",
            {
                "action": "add",
                "id": "c1",
                "type": "circle",
                "x": 0.5,
                "y": 0.3,
                "radius": 0.08,
                "color": "#00E5FF",
                "stroke_width": 8,
                "ttl_ms": 5000,
            },
        )
        self.assertFalse(r_circle["isError"])
        self.assertEqual(r_circle["structuredContent"]["active_count"], 1)

        r_rect = await self._call(
            "display_annotate",
            {"action": "add", "id": "r1", "type": "rect", "x": 0.1, "y": 0.1, "x2": 0.4, "y2": 0.4},
        )
        self.assertFalse(r_rect["isError"])
        r_arrow = await self._call(
            "display_annotate",
            {"action": "add", "id": "a1", "type": "arrow", "x": 0.2, "y": 0.8, "x2": 0.8, "y2": 0.2},
        )
        self.assertFalse(r_arrow["isError"])
        r_text = await self._call(
            "display_annotate",
            {"action": "add", "id": "t1", "type": "text", "x": 0.5, "y": 0.7, "text": "Tap here"},
        )
        self.assertFalse(r_text["isError"])
        self.assertEqual(r_text["structuredContent"]["active_count"], 4)

        # Clear single
        clr_one = await self._call("display_annotate", {"action": "clear", "id": "c1"})
        self.assertFalse(clr_one["isError"])
        self.assertEqual(clr_one["structuredContent"]["cleared"], 1)
        self.assertEqual(clr_one["structuredContent"]["active_count"], 3)

        # Clear all
        clr_all = await self._call("display_annotate", {"action": "clear"})
        self.assertFalse(clr_all["isError"])
        self.assertEqual(clr_all["structuredContent"]["cleared"], 3)
        self.assertEqual(clr_all["structuredContent"]["active_count"], 0)

        # Validation errors
        self.assertTrue((await self._call("display_annotate", {"type": "triangle", "x": 0.5, "y": 0.5}))["isError"])
        self.assertTrue((await self._call("display_annotate", {"type": "circle", "x": 1.5, "y": 0.5}))["isError"])
        self.assertTrue((await self._call("display_annotate", {"type": "rect", "x": 0.1, "y": 0.1}))["isError"])
        self.assertTrue((await self._call("display_annotate", {"type": "text", "x": 0.1, "y": 0.1}))["isError"])
        self.assertTrue((await self._call("display_annotate", {"type": "circle", "x": 0.1, "y": 0.1, "color": "red"}))["isError"])

        # TTL expiration + 64-item cap on driver store
        for i in range(70):
            self.display.annotate(
                annotation_type="circle",
                x=0.5,
                y=0.5,
                annotation_id=f"cap_{i}",
                ttl_ms=500,
                now_ms=1000,
            )
        active = self.display.get_annotations("default", now_ms=1100)
        self.assertEqual(len(active), 64)
        self.assertEqual(active[0]["id"], "cap_6")
        self.assertEqual(len(self.display.get_annotations("default", now_ms=1600)), 0)


if __name__ == "__main__":
    unittest.main()
