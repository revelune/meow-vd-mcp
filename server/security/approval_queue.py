"""Human-in-the-loop (HITL) async approval queue for out-of-workspace FS mutations and elevated shell."""

from __future__ import annotations

import asyncio
import os
import secrets
import shutil
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Awaitable, Callable

from server.security.audit import AuditLogger


ExecutorFn = Callable[[], Awaitable[dict[str, Any]]]


@dataclass
class ApprovalItem:
    approval_id: str
    action: str  # "fs_write" | "fs_edit" | "fs_mkdir" | "fs_move" | "fs_delete" | "shell_exec"
    target: str
    scope_dir: str | None
    risk_level: str  # "low" | "medium" | "high" | "critical"
    diff_preview: str | None
    reason: str | None
    metadata: dict[str, Any]
    created_at_ts: float
    expires_at_ts: float
    status: str = "PENDING_APPROVAL"  # PENDING_APPROVAL | APPROVED | DENIED | EXPIRED | EXECUTED | FAILED
    decision_scope: str | None = None  # "once" | "session_dir"
    decided_at_ts: float | None = None
    decided_by: str | None = None
    reviewer_note: str | None = None
    execution_result: dict[str, Any] | None = None
    error_message: str | None = None
    _event: asyncio.Event = field(default_factory=asyncio.Event, repr=False)
    _executor: ExecutorFn | None = field(default=None, repr=False)

    def is_expired(self, now: float | None = None) -> bool:
        now = time.time() if now is None else now
        return self.status == "PENDING_APPROVAL" and now >= self.expires_at_ts

    def to_public_dict(self, base_url: str, workspace_root: str) -> dict[str, Any]:
        now = time.time()
        remaining = max(0, int(self.expires_at_ts - now)) if self.status == "PENDING_APPROVAL" else 0
        return {
            "approval_id": self.approval_id,
            "status": self.status,
            "action": self.action,
            "target": self.target,
            "scope_dir": self.scope_dir,
            "risk_level": self.risk_level,
            "diff_preview": self.diff_preview,
            "reason": self.reason,
            "metadata": self.metadata,
            "approval_url": f"{base_url.rstrip('/')}/#/approvals?id={self.approval_id}",
            "workspace_root": workspace_root,
            "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.created_at_ts)),
            "expires_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.expires_at_ts)),
            "remaining_seconds": remaining,
            "decided_at": (
                time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.decided_at_ts))
                if self.decided_at_ts
                else None
            ),
            "decided_by": self.decided_by,
            "decision_scope": self.decision_scope,
            "reviewer_note": self.reviewer_note,
            "execution_result": self.execution_result,
            "error_message": self.error_message,
            "poll_after_seconds": 2,
        }


# Directories that must NEVER be granted blanket session approval
_FORBIDDEN_SESSION_DIRS = frozenset({
    "/",
    "/system",
    "/vendor",
    "/data",
    "/data/data",
    "/data/system",
    "/data/misc",
    "/sdcard",
    "/storage",
    "/storage/emulated",
    "/storage/emulated/0",
    "/etc",
    "/proc",
    "/sys",
    "/dev",
    "/root",
})


class ApprovalQueue:
    """In-memory HITL approval queue with session directory grants and real-time event fanout."""

    def __init__(
        self,
        audit: AuditLogger,
        base_url_fn: Callable[[], str],
        workspace_root_fn: Callable[[], str],
        default_ttl_seconds: int = 180,
        enable_termux_notify: bool = False,
    ) -> None:
        self._audit = audit
        self._base_url_fn = base_url_fn
        self._workspace_root_fn = workspace_root_fn
        self.default_ttl_seconds = default_ttl_seconds
        self.enable_termux_notify = enable_termux_notify
        self._items: dict[str, ApprovalItem] = {}
        self._order: list[str] = []
        # canonical_dir -> expiry timestamp (in-memory only, cleared on restart)
        self._session_dir_grants: dict[str, float] = {}
        self._listeners: list[Callable[[str, dict[str, Any]], Awaitable[None]]] = []

    def subscribe(self, cb: Callable[[str, dict[str, Any]], Awaitable[None]]) -> None:
        self._listeners.append(cb)

    def unsubscribe(self, cb: Callable[[str, dict[str, Any]], Awaitable[None]]) -> None:
        if cb in self._listeners:
            self._listeners.remove(cb)

    async def _broadcast(self, event_name: str, item: ApprovalItem) -> None:
        payload = item.to_public_dict(self._base_url_fn(), self._workspace_root_fn())
        for cb in list(self._listeners):
            try:
                await cb(event_name, payload)
            except Exception:
                pass

    def _sweep_expired(self) -> None:
        now = time.time()
        expired_dirs = [d for d, exp in self._session_dir_grants.items() if now >= exp]
        for d in expired_dirs:
            del self._session_dir_grants[d]
        for item in self._items.values():
            if item.is_expired(now):
                item.status = "EXPIRED"
                item.decided_at_ts = now
                item.decided_by = "auto_timeout"
                item._event.set()
                self._audit.record(
                    "approval",
                    item.action,
                    "EXPIRED",
                    int((now - item.created_at_ts) * 1000),
                    f"Approval {item.approval_id} expired for {item.target}",
                    {"approval_id": item.approval_id, "target": item.target},
                )

    def is_dir_session_granted(self, canonical_path: str) -> bool:
        self._sweep_expired()
        p = Path(canonical_path)
        for granted_dir, exp in self._session_dir_grants.items():
            if time.time() >= exp:
                continue
            gp = Path(granted_dir)
            if p == gp or gp in p.parents:
                return True
        return False

    def list_session_grants(self) -> list[dict[str, Any]]:
        self._sweep_expired()
        now = time.time()
        return [
            {
                "directory": d,
                "remaining_seconds": max(0, int(exp - now)),
                "expires_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(exp)),
            }
            for d, exp in self._session_dir_grants.items()
        ]

    def revoke_session_grant(self, directory: str | None = None) -> int:
        if directory is None:
            n = len(self._session_dir_grants)
            self._session_dir_grants.clear()
            return n
        if directory in self._session_dir_grants:
            del self._session_dir_grants[directory]
            return 1
        return 0

    def can_grant_session_dir(self, action: str, scope_dir: str | None) -> bool:
        if not scope_dir or action == "shell_exec":
            return False
        norm = os.path.normpath(scope_dir)
        if norm in _FORBIDDEN_SESSION_DIRS:
            return False
        # Require at least 2 path components (e.g., /tmp/foo, /home/user/dir)
        parts = [p for p in Path(norm).parts if p != "/"]
        return len(parts) >= 2

    async def enqueue(
        self,
        action: str,
        target: str,
        executor: ExecutorFn,
        *,
        scope_dir: str | None = None,
        risk_level: str = "medium",
        diff_preview: str | None = None,
        reason: str | None = None,
        metadata: dict[str, Any] | None = None,
        ttl_seconds: int | None = None,
    ) -> ApprovalItem:
        self._sweep_expired()
        now = time.time()
        ttl = ttl_seconds or self.default_ttl_seconds
        aid = f"appr_{secrets.token_hex(6)}"
        meta = dict(metadata or {})
        meta["allow_session_dir"] = self.can_grant_session_dir(action, scope_dir)
        item = ApprovalItem(
            approval_id=aid,
            action=action,
            target=target,
            scope_dir=scope_dir,
            risk_level=risk_level,
            diff_preview=diff_preview[:8192] if diff_preview else None,
            reason=reason,
            metadata=meta,
            created_at_ts=now,
            expires_at_ts=now + ttl,
            _executor=executor,
        )
        self._items[aid] = item
        self._order.append(aid)
        if len(self._order) > 500:
            old_id = self._order.pop(0)
            old = self._items.get(old_id)
            if old and old.status != "PENDING_APPROVAL":
                self._items.pop(old_id, None)

        self._audit.record(
            "approval",
            action,
            "PENDING_APPROVAL",
            0,
            f"Queued approval {aid} ({action}) -> {target}",
            {"approval_id": aid, "target": target, "risk_level": risk_level},
        )
        await self._broadcast("approval.created", item)
        if self.enable_termux_notify:
            self._send_termux_notification(item)
        return item

    def _send_termux_notification(self, item: ApprovalItem) -> None:
        if not shutil.which("termux-notification"):
            return
        try:
            url = f"{self._base_url_fn().rstrip('/')}/#/approvals?id={item.approval_id}"
            subprocess.Popen(
                [
                    "termux-notification",
                    "--id",
                    item.approval_id,
                    "--title",
                    f"MCP Approval Needed: {item.action}",
                    "--content",
                    f"{item.target} (open Web UI to approve/deny)",
                    "--action",
                    f"termux-open-url {url}",
                ],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except OSError:
            pass

    async def wait_for(self, approval_id: str, timeout_seconds: int) -> ApprovalItem | None:
        self._sweep_expired()
        item = self._items.get(approval_id)
        if not item:
            return None
        if item.status != "PENDING_APPROVAL" or timeout_seconds <= 0:
            return item
        wait_cap = min(timeout_seconds, max(0.1, item.expires_at_ts - time.time()))
        try:
            await asyncio.wait_for(item._event.wait(), timeout=wait_cap)
        except asyncio.TimeoutError:
            self._sweep_expired()
        return item

    async def decide(
        self,
        approval_id: str,
        decision: str,  # "approve_once" | "approve_session_dir" | "deny"
        *,
        decided_by: str = "web_ui",
        reviewer_note: str | None = None,
        session_ttl_seconds: int = 1800,
    ) -> dict[str, Any]:
        self._sweep_expired()
        item = self._items.get(approval_id)
        if not item:
            raise KeyError(f"Unknown approval_id: {approval_id}")
        if item.status != "PENDING_APPROVAL":
            return item.to_public_dict(self._base_url_fn(), self._workspace_root_fn())

        now = time.time()
        item.decided_at_ts = now
        item.decided_by = decided_by
        item.reviewer_note = reviewer_note

        if decision == "deny":
            item.status = "DENIED"
            item._executor = None
            item._event.set()
            self._audit.record(
                "approval",
                item.action,
                "DENIED",
                int((now - item.created_at_ts) * 1000),
                f"Denied {approval_id} ({item.action}) -> {item.target}",
                {"approval_id": approval_id, "decided_by": decided_by, "note": reviewer_note},
            )
            await self._broadcast("approval.resolved", item)
            return item.to_public_dict(self._base_url_fn(), self._workspace_root_fn())

        if decision == "approve_session_dir":
            if not self.can_grant_session_dir(item.action, item.scope_dir):
                raise ValueError(f"Session directory grant is not permitted for {item.action} / {item.scope_dir}")
            assert item.scope_dir is not None
            self._session_dir_grants[os.path.normpath(item.scope_dir)] = now + session_ttl_seconds
            item.decision_scope = "session_dir"
        elif decision == "approve_once":
            item.decision_scope = "once"
        else:
            raise ValueError(f"Unsupported decision: {decision}")

        item.status = "APPROVED"
        executor = item._executor
        item._executor = None
        if executor is not None:
            t0 = time.monotonic()
            try:
                res = await executor()
                item.execution_result = res
                item.status = "EXECUTED"
                self._audit.record(
                    "approval",
                    item.action,
                    "APPROVED",
                    int((time.monotonic() - t0) * 1000),
                    f"Approved ({item.decision_scope}) & executed {approval_id} -> {item.target}",
                    {"approval_id": approval_id, "scope": item.decision_scope},
                )
            except Exception as exc:
                item.status = "FAILED"
                item.error_message = str(exc)
                self._audit.record(
                    "approval",
                    item.action,
                    "ERROR",
                    int((time.monotonic() - t0) * 1000),
                    f"Approved {approval_id} failed execution: {exc}",
                    {"approval_id": approval_id, "error": str(exc)},
                )
        item._event.set()
        await self._broadcast("approval.resolved", item)
        return item.to_public_dict(self._base_url_fn(), self._workspace_root_fn())

    def get(self, approval_id: str) -> dict[str, Any] | None:
        self._sweep_expired()
        item = self._items.get(approval_id)
        if not item:
            return None
        return item.to_public_dict(self._base_url_fn(), self._workspace_root_fn())

    def list_items(self, status_filter: str | None = None, limit: int = 50) -> list[dict[str, Any]]:
        self._sweep_expired()
        base = self._base_url_fn()
        ws = self._workspace_root_fn()
        results: list[dict[str, Any]] = []
        for aid in reversed(self._order):
            item = self._items.get(aid)
            if not item:
                continue
            if status_filter and status_filter.upper() != "ALL" and item.status != status_filter.upper():
                continue
            results.append(item.to_public_dict(base, ws))
            if len(results) >= limit:
                break
        return results

    def pending_count(self) -> int:
        self._sweep_expired()
        return sum(1 for item in self._items.values() if item.status == "PENDING_APPROVAL")
