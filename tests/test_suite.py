"""Comprehensive unit & integration test suite for meow-vd-mcp."""

from __future__ import annotations

import base64
import json
from pathlib import Path
import tempfile
import unittest

from starlette.testclient import TestClient

from server.app import AppRuntime, create_app
from server.config import ServerConfig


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

    # --- 2. MCP Protocol & 24-Tool Catalog ---
    def test_mcp_protocol_versions_and_24_tools(self) -> None:
        init_r = self._mcp("initialize", {"protocolVersion": "2025-11-25"})
        self.assertEqual(init_r.status_code, 200)
        self.assertIn("mcp-session-id", init_r.headers)
        self.assertEqual(init_r.json()["result"]["protocolVersion"], "2025-11-25")

        disc_r = self._mcp("server/discover", {}, headers={"MCP-Protocol-Version": "2026-07-28"})
        self.assertEqual(disc_r.status_code, 200)
        tools = disc_r.json()["result"]["tools"]
        self.assertEqual(len(tools), 24)

        list_r = self._mcp("tools/list")
        self.assertEqual(len(list_r.json()["result"]["tools"]), 24)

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


if __name__ == "__main__":
    unittest.main()
