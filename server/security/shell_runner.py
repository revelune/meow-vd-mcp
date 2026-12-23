"""Controlled shell execution engine with env allowlisting, PGID kill, and privilege gates."""

from __future__ import annotations

import asyncio
import os
import re
import shutil
import signal
import time
from pathlib import Path
from typing import Any

from server.security.approval_queue import ApprovalQueue
from server.security.audit import AuditLogger


_SAFE_ENV_KEYS = ("HOME", "TMPDIR", "PREFIX", "LANG", "LC_ALL", "LD_LIBRARY_PATH", "USER", "LOGNAME")
_DEFAULT_PATH = "/data/data/com.termux/files/usr/bin:/usr/local/bin:/usr/bin:/bin:/system/bin:/system/xbin"

_CATASTROPHIC_RE = re.compile(
    r"(rm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+/(?:\s|$)|dd\s+.*of=/dev/block|mkfs\.|fastboot\s+flash|:\(\)\{:\|:&\};:)",
    re.IGNORECASE,
)


def _truncate_head_tail(data: bytes, max_bytes: int) -> tuple[str, bool]:
    if len(data) <= max_bytes:
        return data.decode("utf-8", errors="replace"), False
    half = max(256, max_bytes // 2)
    omitted = len(data) - (half * 2)
    head = data[:half].decode("utf-8", errors="replace")
    tail = data[-half:].decode("utf-8", errors="replace")
    return f"{head}\n... [TRUNCATED {omitted} BYTES] ...\n{tail}", True


class ShellRunner:
    """Runs shell commands safely with process-group cleanup and optional Shizuku/Root gates."""

    def __init__(
        self,
        workspace_root: Path,
        approvals: ApprovalQueue,
        audit: AuditLogger,
        *,
        allow_shizuku: bool = False,
        allow_root: bool = False,
    ) -> None:
        self.workspace_root = workspace_root
        self.approvals = approvals
        self.audit = audit
        self.allow_shizuku = allow_shizuku
        self.allow_root = allow_root

    def _build_clean_env(self, extra_env: dict[str, str] | None = None) -> dict[str, str]:
        env: dict[str, str] = {
            "PATH": os.environ.get("PATH") or _DEFAULT_PATH,
            "TERM": "dumb",
            "LANG": "C.UTF-8",
            "LC_ALL": "C.UTF-8",
            "NO_PROXY": "127.0.0.1,localhost,::1",
        }
        for k in _SAFE_ENV_KEYS:
            if k in os.environ:
                env[k] = os.environ[k]
        if extra_env:
            for k, v in extra_env.items():
                if k.upper() in ("LD_PRELOAD", "MEOW_VD_TOKEN", "TUNNEL_TOKEN"):
                    continue
                env[str(k)] = str(v)
        return env

    def _wrap_command(self, command: str, mode: str) -> list[str]:
        if mode == "normal":
            shell_bin = "/bin/sh" if os.path.exists("/bin/sh") else "/system/bin/sh"
            return [shell_bin, "-c", command]
        if mode == "shizuku":
            rish = shutil.which("rish")
            if rish:
                return [rish, "-c", command]
            raise RuntimeError("Shizuku `rish` binary not found in PATH")
        if mode == "root":
            su = shutil.which("su")
            if su:
                return [su, "-c", command]
            raise RuntimeError("`su` binary not found in PATH")
        raise ValueError(f"Unsupported shell mode: {mode}")

    async def execute(
        self,
        command: str,
        *,
        mode: str = "normal",
        cwd: str | None = None,
        env: dict[str, str] | None = None,
        timeout_seconds: int = 30,
        max_output_bytes: int = 32768,
        stdin_text: str | None = None,
        kill_process_group_on_timeout: bool = True,
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        if not command or not command.strip():
            raise ValueError("Command cannot be empty")
        if _CATASTROPHIC_RE.search(command):
            raise PermissionError("Blocked catastrophic shell command pattern")

        mode = mode.lower().strip()
        if mode == "shizuku" and not self.allow_shizuku:
            raise PermissionError("Shizuku shell mode is disabled (set MEOW_VD_ALLOW_SHIZUKU_SHELL=1 to enable)")
        if mode == "root" and not self.allow_root:
            raise PermissionError("Root shell mode is disabled (set MEOW_VD_ALLOW_ROOT_SHELL=1 to enable)")

        work_dir = Path(cwd).expanduser().resolve() if cwd else self.workspace_root
        if not work_dir.exists() or not work_dir.is_dir():
            raise FileNotFoundError(f"Working directory does not exist: {work_dir}")

        timeout_seconds = max(1, min(int(timeout_seconds), 300))
        max_output_bytes = max(1024, min(int(max_output_bytes), 262144))

        async def _run_now() -> dict[str, Any]:
            argv = self._wrap_command(command, mode)
            clean_env = self._build_clean_env(env)
            t0 = time.monotonic()
            proc = await asyncio.create_subprocess_exec(
                *argv,
                stdin=asyncio.subprocess.PIPE if stdin_text is not None else asyncio.subprocess.DEVNULL,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                cwd=str(work_dir),
                env=clean_env,
                start_new_session=True,
            )
            pgid = proc.pid
            timed_out = False
            killed_pg = False
            try:
                stdout_raw, stderr_raw = await asyncio.wait_for(
                    proc.communicate(stdin_text.encode("utf-8") if stdin_text is not None else None),
                    timeout=timeout_seconds,
                )
            except asyncio.TimeoutError:
                timed_out = True
                if kill_process_group_on_timeout:
                    killed_pg = True
                    try:
                        os.killpg(pgid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                    try:
                        await asyncio.wait_for(proc.wait(), timeout=3.0)
                    except asyncio.TimeoutError:
                        try:
                            os.killpg(pgid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                else:
                    proc.kill()
                try:
                    stdout_raw, stderr_raw = await asyncio.wait_for(proc.communicate(), timeout=2.0)
                except asyncio.TimeoutError:
                    stdout_raw, stderr_raw = b"", b""

            duration_ms = int((time.monotonic() - t0) * 1000)
            stdout_str, stdout_trunc = _truncate_head_tail(stdout_raw, max_output_bytes)
            stderr_str, stderr_trunc = _truncate_head_tail(stderr_raw, max_output_bytes)
            rc = proc.returncode
            sig_name = None
            if rc is not None and rc < 0:
                try:
                    sig_name = signal.Signals(-rc).name
                except ValueError:
                    sig_name = f"SIG{-rc}"

            self.audit.record(
                "shell",
                "shell_exec",
                "OK" if rc == 0 and not timed_out else "ERROR",
                duration_ms,
                f"[{mode}] {command[:120]} (rc={rc})",
                {"cwd": str(work_dir), "exit_code": rc, "timed_out": timed_out},
            )
            return {
                "status": "EXECUTED",
                "executed_mode": mode,
                "exit_code": rc,
                "signal": sig_name,
                "timed_out": timed_out,
                "killed_process_group": killed_pg,
                "stdout": stdout_str,
                "stderr": stderr_str,
                "stdout_truncated": stdout_trunc,
                "stderr_truncated": stderr_trunc,
                "duration_ms": duration_ms,
                "cwd_used": str(work_dir),
                "pid": proc.pid,
                "pgid": pgid,
            }

        # Elevated modes always require per-call approve_once HITL
        if mode in ("shizuku", "root"):
            item = await self.approvals.enqueue(
                action="shell_exec",
                target=f"[{mode}] {command}",
                executor=_run_now,
                scope_dir=None,
                risk_level="critical" if mode == "root" else "high",
                diff_preview=f"mode: {mode}\ncwd: {work_dir}\ncommand:\n$ {command}",
                reason=reason,
                metadata={"mode": mode, "cwd": str(work_dir)},
            )
            if wait_seconds > 0:
                item = await self.approvals.wait_for(item.approval_id, min(wait_seconds, 25)) or item
            if item.status == "EXECUTED" and item.execution_result is not None:
                return item.execution_result
            if item.status in ("DENIED", "EXPIRED", "FAILED"):
                return {
                    "status": item.status,
                    "approval_id": item.approval_id,
                    "reviewer_note": item.reviewer_note or item.error_message,
                }
            return item.to_public_dict(self.approvals._base_url_fn(), str(self.workspace_root))

        return await _run_now()
