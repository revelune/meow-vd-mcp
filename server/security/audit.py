"""Append-only hash-chained JSONL audit log with in-memory ring buffer for live UI streaming."""

from __future__ import annotations

import asyncio
import hashlib
import json
import os
import re
import time
from collections import deque
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Any, Callable, Awaitable


_SECRET_RE = re.compile(r"(Bearer\s+[A-Za-z0-9._~+/=-]{16,}|eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{10,})")


def redact_secrets(text: str) -> str:
    return _SECRET_RE.sub("[REDACTED]", text)


@dataclass
class AuditEntry:
    ts_utc: str
    ts_ms: int
    event_type: str  # "mcp_tool" | "approval" | "fs" | "shell" | "tunnel" | "auth"
    tool_name: str
    status: str  # "OK" | "ERROR" | "PENDING_APPROVAL" | "DENIED" | "APPROVED" | "EXPIRED"
    latency_ms: int
    summary: str
    details: dict[str, Any]
    prev_hash: str
    entry_hash: str = ""


class AuditLogger:
    """Append-only 0600 JSONL audit log with hash chain and WebSocket subscriber broadcast."""

    def __init__(self, log_path: Path, max_memory: int = 500) -> None:
        self.log_path = log_path
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        self._ring: deque[dict[str, Any]] = deque(maxlen=max_memory)
        self._last_hash = "0" * 64
        self._subscribers: list[Callable[[dict[str, Any]], Awaitable[None]]] = []
        self._load_tail()

    def _load_tail(self) -> None:
        if not self.log_path.exists():
            return
        try:
            with self.log_path.open("r", encoding="utf-8", errors="replace") as f:
                for line in f:
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        rec = json.loads(line)
                        self._ring.append(rec)
                        if rec.get("entry_hash"):
                            self._last_hash = str(rec["entry_hash"])
                    except json.JSONDecodeError:
                        continue
        except OSError:
            pass

    def subscribe(self, cb: Callable[[dict[str, Any]], Awaitable[None]]) -> None:
        self._subscribers.append(cb)

    def unsubscribe(self, cb: Callable[[dict[str, Any]], Awaitable[None]]) -> None:
        if cb in self._subscribers:
            self._subscribers.remove(cb)

    def record(
        self,
        event_type: str,
        tool_name: str,
        status: str,
        latency_ms: int,
        summary: str,
        details: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        now = time.time()
        ts_utc = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now))
        safe_details = json.loads(redact_secrets(json.dumps(details or {}, ensure_ascii=False, default=str)))
        entry = AuditEntry(
            ts_utc=ts_utc,
            ts_ms=int(now * 1000),
            event_type=event_type,
            tool_name=tool_name,
            status=status,
            latency_ms=int(latency_ms),
            summary=redact_secrets(summary)[:500],
            details=safe_details,
            prev_hash=self._last_hash,
        )
        payload = asdict(entry)
        canonical = json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")
        entry_hash = hashlib.sha256(canonical).hexdigest()
        payload["entry_hash"] = entry_hash
        self._last_hash = entry_hash
        self._ring.append(payload)

        try:
            fd = os.open(str(self.log_path), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            try:
                os.write(fd, (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8"))
            finally:
                os.close(fd)
        except OSError:
            pass

        # Schedule async notifications if an event loop is running
        try:
            loop = asyncio.get_running_loop()
            for cb in list(self._subscribers):
                loop.create_task(self._safe_notify(cb, payload))
        except RuntimeError:
            pass

        return payload

    @staticmethod
    async def _safe_notify(cb: Callable[[dict[str, Any]], Awaitable[None]], payload: dict[str, Any]) -> None:
        try:
            await cb(payload)
        except Exception:
            pass

    def recent(self, limit: int = 100, status_filter: str | None = None, tool_filter: str | None = None) -> list[dict[str, Any]]:
        items = list(reversed(self._ring))
        if status_filter and status_filter.upper() != "ALL":
            sf = status_filter.upper()
            items = [x for x in items if str(x.get("status", "")).upper() == sf]
        if tool_filter:
            tf = tool_filter.lower()
            items = [x for x in items if tf in str(x.get("tool_name", "")).lower() or tf in str(x.get("summary", "")).lower()]
        return items[: max(1, min(limit, 500))]
