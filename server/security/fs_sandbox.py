"""Descriptor-bound filesystem sandbox (openat + O_NOFOLLOW) with workspace boundary & HITL approvals.

Security invariants:
1. Reading is allowed anywhere the OS permits EXCEPT immutable sensitive denylist paths.
2. Writing, editing, mkdir, moving, and deleting inside the configured default workspace directory
   execute immediately using step-by-step POSIX `openat(..., dir_fd=..., O_NOFOLLOW | O_DIRECTORY)`
   traversal to prevent CWE-367 TOCTOU symlink-escape races.
3. Writing, editing, mkdir, moving (if either src or dst is outside), and deleting OUTSIDE the
   default workspace directory require explicit HITL approval via ApprovalQueue (unless covered by
   an active in-memory session directory grant).
"""

from __future__ import annotations

import base64
import difflib
import errno
import hashlib
import mimetypes
import os
import secrets
import stat
import time
from pathlib import Path
from typing import Any

from server.security.approval_queue import ApprovalQueue
from server.security.audit import AuditLogger


# Hard-blocked paths even for reads or after approval
_HARD_DENY_PREFIXES = (
    "/dev/block",
    "/dev/mem",
    "/dev/kmem",
    "/dev/input",
    "/dev/binder",
    "/dev/hwbinder",
    "/proc/kcore",
    "/proc/kmsg",
    "/proc/sysrq-trigger",
    "/sys/kernel/debug",
)

_HARD_DENY_PROC_LEAF = frozenset({"mem", "environ", "maps", "pagemap"})


class SandboxSecurityError(PermissionError):
    """Raised on path traversal, symlink escape, or immutable denylist violations."""


class FileSandbox:
    """POSIX descriptor-bound filesystem manager with Android storage alias awareness."""

    def __init__(
        self,
        workspace_root: Path,
        state_dir: Path,
        approvals: ApprovalQueue,
        audit: AuditLogger,
    ) -> None:
        self.workspace_root = workspace_root.expanduser().resolve()
        self.workspace_root.mkdir(parents=True, exist_ok=True)
        self.state_dir = state_dir.expanduser().resolve()
        self.approvals = approvals
        self.audit = audit
        ws_st = os.stat(self.workspace_root)
        self._ws_dev_ino = (ws_st.st_dev, ws_st.st_ino)
        # Resolve known Android storage aliases (e.g., /sdcard -> /storage/emulated/0)
        self._android_aliases = self._probe_android_aliases()

    @staticmethod
    def _probe_android_aliases() -> list[tuple[str, str]]:
        aliases: list[tuple[str, str]] = []
        for candidate in ("/sdcard", "/storage/self/primary", "/storage/emulated/0"):
            if os.path.exists(candidate):
                real = os.path.realpath(candidate)
                if real != candidate:
                    aliases.append((candidate, real))
        return aliases

    def _validate_raw_path(self, raw_path: str) -> str:
        if not raw_path or "\x00" in raw_path:
            raise SandboxSecurityError("Invalid path: empty or contains NUL byte")
        return raw_path

    def _canonicalize_for_policy(self, raw_path: str) -> Path:
        raw_path = self._validate_raw_path(raw_path)
        p = Path(raw_path).expanduser()
        if not p.is_absolute():
            p = self.workspace_root / p
        # Resolve existing prefix via realpath so symlinks are canonicalized cleanly
        resolved = Path(os.path.realpath(str(p)))
        return resolved

    def _check_hard_denylist(self, resolved: Path) -> None:
        s = str(resolved)
        # Never allow touching the server's own state/token/audit directory
        if resolved == self.state_dir or self.state_dir in resolved.parents:
            raise SandboxSecurityError(f"Access denied: protected MCP state path ({s})")
        for prefix in _HARD_DENY_PREFIXES:
            if s == prefix or s.startswith(prefix + "/"):
                raise SandboxSecurityError(f"Access denied: sensitive system path ({s})")
        parts = resolved.parts
        if len(parts) >= 4 and parts[1] == "proc" and parts[3] in _HARD_DENY_PROC_LEAF:
            raise SandboxSecurityError(f"Access denied: sensitive procfs path ({s})")
        leaf = resolved.name.lower()
        if leaf == ".env" or leaf.startswith(".env.") or leaf in ("id_rsa", "id_ed25519", "id_ecdsa", "authorized_keys"):
            raise SandboxSecurityError(f"Access denied: sensitive credential file ({s})")

    def is_inside_workspace(self, resolved: Path) -> bool:
        if resolved == self.workspace_root or self.workspace_root in resolved.parents:
            return True
        # Also verify inode equivalence in case of Android storage bind/symlink aliases
        cur = resolved
        while True:
            try:
                st = os.stat(cur)
                if (st.st_dev, st.st_ino) == self._ws_dev_ino:
                    return True
            except OSError:
                pass
            if cur.parent == cur:
                break
            cur = cur.parent
        return False

    def _open_dir_walk_no_follow(self, base_dir: Path, rel_parts: tuple[str, ...], create_parents: bool = False) -> int:
        """Walk directory components from a pinned root fd using openat + O_NOFOLLOW | O_DIRECTORY."""
        cur_fd = os.open(str(base_dir), os.O_RDONLY | os.O_DIRECTORY | os.O_CLOEXEC)
        try:
            for part in rel_parts:
                if part in ("", ".", ".."):
                    raise SandboxSecurityError(f"Illegal path segment: {part!r}")
                try:
                    next_fd = os.open(
                        part,
                        os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC,
                        dir_fd=cur_fd,
                    )
                except OSError as exc:
                    if exc.errno == errno.ELOOP:
                        raise SandboxSecurityError(f"Symlink traversal blocked at segment: {part!r}") from exc
                    if exc.errno == errno.ENOENT and create_parents:
                        os.mkdir(part, 0o755, dir_fd=cur_fd)
                        next_fd = os.open(
                            part,
                            os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC,
                            dir_fd=cur_fd,
                        )
                    else:
                        raise
                os.close(cur_fd)
                cur_fd = next_fd
            return cur_fd
        except Exception:
            os.close(cur_fd)
            raise

    def _split_anchor_and_rel(self, resolved: Path, inside_ws: bool) -> tuple[Path, tuple[str, ...]]:
        if inside_ws:
            rel = resolved.relative_to(self.workspace_root)
            return self.workspace_root, rel.parts
        # Outside workspace: anchor at root "/"
        parts = tuple(p for p in resolved.parts if p != "/")
        return Path("/"), parts

    def _atomic_write_at(self, resolved: Path, data: bytes, inside_ws: bool, create_parents: bool, mode: int) -> tuple[bool, str]:
        anchor, parts = self._split_anchor_and_rel(resolved, inside_ws)
        if not parts:
            raise SandboxSecurityError("Cannot overwrite root directory")
        parent_parts, leaf = parts[:-1], parts[-1]
        if leaf in ("", ".", ".."):
            raise SandboxSecurityError(f"Illegal filename: {leaf!r}")

        parent_fd = self._open_dir_walk_no_follow(anchor, parent_parts, create_parents=create_parents)
        try:
            existed = False
            try:
                st = os.lstat(leaf, dir_fd=parent_fd)
                if stat.S_ISLNK(st.st_mode):
                    raise SandboxSecurityError(f"Refusing to write through symlink: {resolved}")
                if not stat.S_ISREG(st.st_mode):
                    raise SandboxSecurityError(f"Target is not a regular file: {resolved}")
                existed = True
            except FileNotFoundError:
                existed = False

            tmp_name = f".meow_tmp_{secrets.token_hex(6)}"
            tmp_fd = os.open(
                tmp_name,
                os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC,
                mode,
                dir_fd=parent_fd,
            )
            try:
                view = memoryview(data)
                written = 0
                while written < len(view):
                    written += os.write(tmp_fd, view[written:])
                os.fsync(tmp_fd)
            except Exception:
                os.close(tmp_fd)
                try:
                    os.unlink(tmp_name, dir_fd=parent_fd)
                except OSError:
                    pass
                raise
            else:
                os.close(tmp_fd)

            os.replace(tmp_name, leaf, src_dir_fd=parent_fd, dst_dir_fd=parent_fd)
            return (not existed), hashlib.sha256(data).hexdigest()
        finally:
            os.close(parent_fd)

    def _unlink_tree_at(self, dir_fd: int) -> int:
        """Recursively delete entries using dir_fd + unlinkat without following symlinks."""
        count = 0
        dup_fd = os.dup(dir_fd)
        with os.scandir(dup_fd) as it:
            entries = list(it)
        for entry in entries:
            name = entry.name
            st = os.lstat(name, dir_fd=dir_fd)
            if stat.S_ISDIR(st.st_mode) and not stat.S_ISLNK(st.st_mode):
                child_fd = os.open(
                    name,
                    os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC,
                    dir_fd=dir_fd,
                )
                try:
                    count += self._unlink_tree_at(child_fd)
                finally:
                    os.close(child_fd)
                os.rmdir(name, dir_fd=dir_fd)
                count += 1
            else:
                os.unlink(name, dir_fd=dir_fd)
                count += 1
        return count

    def _delete_at(self, resolved: Path, inside_ws: bool, recursive: bool) -> int:
        if resolved == self.workspace_root or str(resolved) == "/":
            raise SandboxSecurityError(f"Refusing to delete protected root: {resolved}")
        anchor, parts = self._split_anchor_and_rel(resolved, inside_ws)
        parent_parts, leaf = parts[:-1], parts[-1]
        parent_fd = self._open_dir_walk_no_follow(anchor, parent_parts, create_parents=False)
        try:
            st = os.lstat(leaf, dir_fd=parent_fd)
            if stat.S_ISDIR(st.st_mode) and not stat.S_ISLNK(st.st_mode):
                if recursive:
                    target_fd = os.open(
                        leaf,
                        os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC,
                        dir_fd=parent_fd,
                    )
                    try:
                        deleted = self._unlink_tree_at(target_fd)
                    finally:
                        os.close(target_fd)
                    os.rmdir(leaf, dir_fd=parent_fd)
                    return deleted + 1
                os.rmdir(leaf, dir_fd=parent_fd)
                return 1
            os.unlink(leaf, dir_fd=parent_fd)
            return 1
        finally:
            os.close(parent_fd)

    # ---------- Read Operations (Always permitted except hard denylist) ----------

    def list_dir(
        self,
        path: str,
        *,
        recursive: bool = False,
        max_depth: int = 1,
        include_hidden: bool = False,
        limit: int = 200,
        offset: int = 0,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        if not resolved.exists():
            raise FileNotFoundError(f"Path not found: {resolved}")
        if not resolved.is_dir():
            raise NotADirectoryError(f"Not a directory: {resolved}")

        inside = self.is_inside_workspace(resolved)
        entries: list[dict[str, Any]] = []

        def walk(cur: Path, depth: int) -> None:
            try:
                items = sorted(cur.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))
            except PermissionError:
                return
            for child in items:
                if not include_hidden and child.name.startswith("."):
                    continue
                try:
                    self._check_hard_denylist(child)
                except SandboxSecurityError:
                    continue
                try:
                    st = child.lstat()
                except OSError:
                    continue
                if stat.S_ISLNK(st.st_mode):
                    ftype = "symlink"
                elif stat.S_ISDIR(st.st_mode):
                    ftype = "dir"
                elif stat.S_ISREG(st.st_mode):
                    ftype = "file"
                else:
                    ftype = "other"
                entries.append({
                    "name": child.name,
                    "path": str(child),
                    "type": ftype,
                    "size_bytes": st.st_size,
                    "mode": oct(stat.S_IMODE(st.st_mode)),
                    "mtime": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(st.st_mtime)),
                })
                if recursive and ftype == "dir" and depth < max_depth:
                    walk(child, depth + 1)

        walk(resolved, 1)
        total = len(entries)
        sliced = entries[offset : offset + limit]
        return {
            "path": path,
            "resolved_path": str(resolved),
            "inside_workspace": inside,
            "total": total,
            "truncated": (offset + len(sliced)) < total,
            "entries": sliced,
        }

    def stat_path(self, path: str, follow_symlinks: bool = True) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        inside = self.is_inside_workspace(resolved)
        exists = resolved.exists() if follow_symlinks else os.path.lexists(str(resolved))
        if not exists:
            return {
                "path": path,
                "resolved_path": str(resolved),
                "exists": False,
                "inside_workspace": inside,
                "writable_without_approval": inside or self.approvals.is_dir_session_granted(str(resolved)),
            }
        st = os.stat(str(resolved)) if follow_symlinks else os.lstat(str(resolved))
        if stat.S_ISDIR(st.st_mode):
            ftype = "dir"
        elif stat.S_ISLNK(st.st_mode):
            ftype = "symlink"
        elif stat.S_ISREG(st.st_mode):
            ftype = "file"
        else:
            ftype = "other"
        mime, _ = mimetypes.guess_type(str(resolved))
        return {
            "path": path,
            "resolved_path": str(resolved),
            "exists": True,
            "type": ftype,
            "size_bytes": st.st_size,
            "mode": oct(stat.S_IMODE(st.st_mode)),
            "uid": st.st_uid,
            "gid": st.st_gid,
            "mtime": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(st.st_mtime)),
            "mime_type": mime or "application/octet-stream",
            "inside_workspace": inside,
            "writable_without_approval": inside or self.approvals.is_dir_session_granted(str(resolved)),
        }

    def read_file(
        self,
        path: str,
        *,
        encoding: str = "utf8",
        start_line: int | None = None,
        end_line: int | None = None,
        offset_bytes: int = 0,
        max_bytes: int = 65536,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        st = os.stat(str(resolved))
        if stat.S_ISBLK(st.st_mode) or stat.S_ISCHR(st.st_mode):
            raise SandboxSecurityError(f"Refusing to read device node: {resolved}")
        if not stat.S_ISREG(st.st_mode):
            raise IsADirectoryError(f"Not a regular file: {resolved}")

        inside = self.is_inside_workspace(resolved)
        max_bytes = max(1, min(max_bytes, 524288))
        offset_bytes = max(0, offset_bytes)

        with resolved.open("rb") as f:
            if start_line is not None or end_line is not None:
                raw = f.read(max_bytes)
                text = raw.decode("utf-8", errors="replace")
                lines = text.splitlines(keepends=True)
                s_idx = max(0, (start_line or 1) - 1)
                e_idx = end_line if end_line is not None else len(lines)
                content = "".join(lines[s_idx:e_idx])
                truncated = len(raw) < st.st_size
                return {
                    "path": path,
                    "resolved_path": str(resolved),
                    "inside_workspace": inside,
                    "encoding": "utf8",
                    "content": content,
                    "size_bytes": st.st_size,
                    "bytes_returned": len(content.encode("utf-8")),
                    "truncated": truncated,
                    "next_offset_bytes": len(raw) if truncated else None,
                }

            f.seek(offset_bytes)
            chunk = f.read(max_bytes)
            truncated = (offset_bytes + len(chunk)) < st.st_size
            next_off = offset_bytes + len(chunk) if truncated else None
            if encoding == "base64":
                out_content = base64.b64encode(chunk).decode("ascii")
            else:
                out_content = chunk.decode("utf-8", errors="replace")
            return {
                "path": path,
                "resolved_path": str(resolved),
                "inside_workspace": inside,
                "encoding": encoding,
                "content": out_content,
                "size_bytes": st.st_size,
                "bytes_returned": len(chunk),
                "truncated": truncated,
                "next_offset_bytes": next_off,
                "sha256": hashlib.sha256(chunk).hexdigest() if not truncated and offset_bytes == 0 else None,
            }

    # ---------- Mutating Operations (Free in workspace, HITL outside) ----------

    def _compute_diff_preview(self, target: Path, new_bytes: bytes) -> str:
        try:
            new_text = new_bytes.decode("utf-8")
        except UnicodeDecodeError:
            return f"[binary file write: {len(new_bytes)} bytes]"
        old_lines: list[str] = []
        if target.exists() and target.is_file():
            try:
                old_lines = target.read_text(encoding="utf-8", errors="replace").splitlines(keepends=True)
            except OSError:
                old_lines = []
        new_lines = new_text.splitlines(keepends=True)
        diff = "".join(
            difflib.unified_diff(old_lines, new_lines, fromfile=f"a/{target.name}", tofile=f"b/{target.name}", n=3)
        )
        if not diff:
            return f"(no content change, {len(new_bytes)} bytes)"
        return diff[:6144]

    async def write_file(
        self,
        path: str,
        content: str,
        *,
        encoding: str = "utf8",
        create_parents: bool = True,
        mode: str = "0644",
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        data = base64.b64decode(content) if encoding == "base64" else content.encode("utf-8")
        file_mode = int(mode, 8) if isinstance(mode, str) else 0o644
        inside = self.is_inside_workspace(resolved)

        async def _do_write() -> dict[str, Any]:
            created, sha = self._atomic_write_at(resolved, data, inside, create_parents, file_mode)
            return {
                "status": "EXECUTED",
                "path": path,
                "resolved_path": str(resolved),
                "inside_workspace": inside,
                "bytes_written": len(data),
                "sha256": sha,
                "created": created,
            }

        if inside or self.approvals.is_dir_session_granted(str(resolved)):
            return await _do_write()

        # Capture fingerprint before approval to prevent swap-between-prompt-and-exec
        fp_before = self._fingerprint(resolved)
        diff_preview = self._compute_diff_preview(resolved, data)

        async def _verified_write() -> dict[str, Any]:
            if self._fingerprint(resolved) != fp_before:
                raise SandboxSecurityError("Target file changed while waiting for approval; aborted safely")
            return await _do_write()

        item = await self.approvals.enqueue(
            action="fs_write",
            target=str(resolved),
            executor=_verified_write,
            scope_dir=str(resolved.parent),
            risk_level="medium",
            diff_preview=diff_preview,
            reason=reason,
            metadata={"bytes": len(data), "encoding": encoding},
        )
        return await self._await_or_return_pending(item, wait_seconds)

    async def edit_file(
        self,
        path: str,
        edits: list[dict[str, Any]],
        *,
        expected_sha256: str | None = None,
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        if not resolved.exists() or not resolved.is_file():
            raise FileNotFoundError(f"File not found: {resolved}")
        raw_old = resolved.read_bytes()
        if expected_sha256 and hashlib.sha256(raw_old).hexdigest() != expected_sha256:
            raise ValueError("expected_sha256 mismatch; file was modified")
        text = raw_old.decode("utf-8")
        applied = 0
        for ed in edits:
            old_t = ed["old_text"]
            new_t = ed["new_text"]
            replace_all = bool(ed.get("replace_all", False))
            if old_t not in text:
                raise ValueError(f"old_text snippet not found in {resolved}")
            if replace_all:
                count = text.count(old_t)
                text = text.replace(old_t, new_t)
                applied += count
            else:
                text = text.replace(old_t, new_t, 1)
                applied += 1
        new_bytes = text.encode("utf-8")
        diff_preview = self._compute_diff_preview(resolved, new_bytes)
        inside = self.is_inside_workspace(resolved)

        async def _do_edit() -> dict[str, Any]:
            _, sha = self._atomic_write_at(resolved, new_bytes, inside, False, 0o644)
            return {
                "status": "EXECUTED",
                "path": path,
                "resolved_path": str(resolved),
                "inside_workspace": inside,
                "edits_applied": applied,
                "sha256": sha,
                "diff_preview": diff_preview,
            }

        if inside or self.approvals.is_dir_session_granted(str(resolved)):
            return await _do_edit()

        fp_before = self._fingerprint(resolved)

        async def _verified_edit() -> dict[str, Any]:
            if self._fingerprint(resolved) != fp_before:
                raise SandboxSecurityError("Target file changed while waiting for approval; aborted safely")
            return await _do_edit()

        item = await self.approvals.enqueue(
            action="fs_edit",
            target=str(resolved),
            executor=_verified_edit,
            scope_dir=str(resolved.parent),
            risk_level="medium",
            diff_preview=diff_preview,
            reason=reason,
            metadata={"edits_count": len(edits)},
        )
        return await self._await_or_return_pending(item, wait_seconds)

    async def mkdir(
        self,
        path: str,
        *,
        parents: bool = True,
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        inside = self.is_inside_workspace(resolved)

        async def _do_mkdir() -> dict[str, Any]:
            existed = resolved.exists()
            anchor, parts = self._split_anchor_and_rel(resolved, inside)
            fd = self._open_dir_walk_no_follow(anchor, parts, create_parents=parents or True)
            os.close(fd)
            return {
                "status": "EXECUTED",
                "path": path,
                "resolved_path": str(resolved),
                "inside_workspace": inside,
                "created": not existed,
            }

        if inside or self.approvals.is_dir_session_granted(str(resolved)):
            return await _do_mkdir()

        item = await self.approvals.enqueue(
            action="fs_mkdir",
            target=str(resolved),
            executor=_do_mkdir,
            scope_dir=str(resolved.parent),
            risk_level="low",
            diff_preview=f"mkdir -p {resolved}",
            reason=reason,
        )
        return await self._await_or_return_pending(item, wait_seconds)

    async def move_path(
        self,
        source_path: str,
        destination_path: str,
        *,
        overwrite: bool = False,
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        src = self._canonicalize_for_policy(source_path)
        dst = self._canonicalize_for_policy(destination_path)
        self._check_hard_denylist(src)
        self._check_hard_denylist(dst)
        if not src.exists():
            raise FileNotFoundError(f"Source not found: {src}")
        if dst.exists() and not overwrite:
            raise FileExistsError(f"Destination exists: {dst}")

        src_in = self.is_inside_workspace(src)
        dst_in = self.is_inside_workspace(dst)
        both_in = src_in and dst_in

        async def _do_move() -> dict[str, Any]:
            dst.parent.mkdir(parents=True, exist_ok=True)
            os.replace(str(src), str(dst))
            return {
                "status": "EXECUTED",
                "source_resolved": str(src),
                "destination_resolved": str(dst),
                "inside_workspace": both_in,
            }

        if both_in or (
            (src_in or self.approvals.is_dir_session_granted(str(src)))
            and (dst_in or self.approvals.is_dir_session_granted(str(dst)))
        ):
            return await _do_move()

        item = await self.approvals.enqueue(
            action="fs_move",
            target=f"{src} -> {dst}",
            executor=_do_move,
            scope_dir=str(dst.parent if not dst_in else src.parent),
            risk_level="high",
            diff_preview=f"mv {src} {dst}",
            reason=reason,
            metadata={"source": str(src), "destination": str(dst)},
        )
        return await self._await_or_return_pending(item, wait_seconds)

    async def delete_path(
        self,
        path: str,
        *,
        recursive: bool = False,
        wait_seconds: int = 0,
        reason: str | None = None,
    ) -> dict[str, Any]:
        resolved = self._canonicalize_for_policy(path)
        self._check_hard_denylist(resolved)
        if not os.path.lexists(str(resolved)):
            raise FileNotFoundError(f"Path not found: {resolved}")
        inside = self.is_inside_workspace(resolved)

        async def _do_delete() -> dict[str, Any]:
            deleted = self._delete_at(resolved, inside, recursive=recursive)
            return {
                "status": "EXECUTED",
                "path": path,
                "resolved_path": str(resolved),
                "inside_workspace": inside,
                "deleted_entries": deleted,
            }

        if inside:
            return await _do_delete()

        fp_before = self._fingerprint(resolved)
        st = os.lstat(str(resolved))
        preview = f"DELETE {'directory (recursive)' if recursive else 'path'}: {resolved} ({st.st_size} bytes)"

        async def _verified_delete() -> dict[str, Any]:
            if self._fingerprint(resolved) != fp_before:
                raise SandboxSecurityError("Target changed while waiting for approval; delete aborted")
            return await _do_delete()

        item = await self.approvals.enqueue(
            action="fs_delete",
            target=str(resolved),
            executor=_verified_delete,
            scope_dir=str(resolved.parent),
            risk_level="high" if recursive else "medium",
            diff_preview=preview,
            reason=reason,
            metadata={"recursive": recursive, "size_bytes": st.st_size},
        )
        return await self._await_or_return_pending(item, wait_seconds)

    async def _await_or_return_pending(self, item: Any, wait_seconds: int) -> dict[str, Any]:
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

    @staticmethod
    def _fingerprint(path: Path) -> tuple[int, int, int] | None:
        try:
            st = os.lstat(str(path))
            return (st.st_dev, st.st_ino, int(st.st_mtime_ns))
        except FileNotFoundError:
            return None
