"""Configuration, secret token management, and runtime paths for Meow-VD-MCP."""

from __future__ import annotations

import os
import secrets
import stat
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class ServerConfig:
    """Runtime configuration for the MCP server, virtual display, security, and tunnel."""

    host: str = "127.0.0.1"
    port: int = 8765
    workspace_dir: Path = field(default_factory=lambda: Path.home() / "meow-vd-workspace")
    state_dir: Path = field(default_factory=lambda: Path.home() / ".meow-vd-mcp")
    display_driver: str = "auto"  # "auto" | "android" | "mock"
    display_backend: str = "auto"  # "auto" | "legacy" | "vdm"
    display_width: int = 720
    display_height: int = 1280
    display_dpi: int = 240
    daemon_listen: str = "tcp://127.0.0.1:18765"
    daemon_dex_path: str = "/data/local/tmp/vd-daemon.dex"
    daemon_launch_mode: str = "auto"  # "auto" | "adb" | "shizuku" | "root" | "external"
    allow_shizuku_shell: bool = False
    allow_root_shell: bool = False
    approval_ttl_seconds: int = 180
    enable_legacy_sse: bool = False
    enable_termux_notify: bool = False
    public_base_url: str = ""
    allowed_origins: list[str] = field(default_factory=list)
    auth_token: str = ""

    def ensure_dirs(self) -> None:
        self.workspace_dir = self.workspace_dir.expanduser().resolve()
        self.state_dir = self.state_dir.expanduser().resolve()
        self.workspace_dir.mkdir(parents=True, exist_ok=True)
        self.state_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.state_dir, 0o700)
        except OSError:
            pass

    @property
    def token_file(self) -> Path:
        return self.state_dir / "mcp_auth.token"

    @property
    def audit_log_file(self) -> Path:
        return self.state_dir / "audit.jsonl"

    @property
    def tunnel_token_file(self) -> Path:
        return self.state_dir / "cloudflared.token"

    def load_or_create_token(self) -> str:
        """Load persisted 256-bit Bearer token or generate a new 0600-protected one."""
        if self.auth_token:
            return self.auth_token
        self.ensure_dirs()
        env_tok = os.environ.get("MEOW_VD_TOKEN", "").strip()
        if env_tok:
            self.auth_token = env_tok
            return self.auth_token
        if self.token_file.exists():
            tok = self.token_file.read_text(encoding="utf-8").strip()
            if len(tok) >= 24:
                self._harden_file_mode(self.token_file)
                self.auth_token = tok
                return self.auth_token
        return self.rotate_token()

    def rotate_token(self) -> str:
        """Generate and atomically persist a new 256-bit URL-safe Bearer token."""
        self.ensure_dirs()
        new_token = secrets.token_urlsafe(32)
        tmp = self.state_dir / f".mcp_auth.{secrets.token_hex(6)}.tmp"
        fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        try:
            os.write(fd, (new_token + "\n").encode("utf-8"))
            os.fsync(fd)
        finally:
            os.close(fd)
        os.replace(str(tmp), str(self.token_file))
        self._harden_file_mode(self.token_file)
        self.auth_token = new_token
        return new_token

    @staticmethod
    def _harden_file_mode(path: Path) -> None:
        try:
            mode = stat.S_IMODE(path.stat().st_mode)
            if mode & 0o077:
                os.chmod(path, 0o600)
        except OSError:
            pass

    def local_base_url(self) -> str:
        host = "127.0.0.1" if self.host in ("0.0.0.0", "::", "") else self.host
        return f"http://{host}:{self.port}"

    def effective_base_url(self) -> str:
        return self.public_base_url.rstrip("/") if self.public_base_url else self.local_base_url()

    @classmethod
    def from_env(cls) -> "ServerConfig":
        cfg = cls()
        if v := os.environ.get("MEOW_VD_HOST"):
            cfg.host = v.strip()
        if v := os.environ.get("MEOW_VD_PORT"):
            cfg.port = int(v)
        if v := os.environ.get("MEOW_VD_WORKSPACE"):
            cfg.workspace_dir = Path(v)
        if v := os.environ.get("MEOW_VD_STATE_DIR"):
            cfg.state_dir = Path(v)
        if v := os.environ.get("MEOW_VD_DRIVER"):
            cfg.display_driver = v.strip().lower()
        if v := os.environ.get("MEOW_VD_BACKEND"):
            cfg.display_backend = v.strip().lower()
        if v := os.environ.get("MEOW_VD_WIDTH"):
            cfg.display_width = int(v)
        if v := os.environ.get("MEOW_VD_HEIGHT"):
            cfg.display_height = int(v)
        if v := os.environ.get("MEOW_VD_DPI"):
            cfg.display_dpi = int(v)
        if v := os.environ.get("MEOW_VD_DAEMON_LISTEN"):
            cfg.daemon_listen = v.strip()
        if v := os.environ.get("MEOW_VD_DAEMON_DEX"):
            cfg.daemon_dex_path = v.strip()
        if v := os.environ.get("MEOW_VD_LAUNCH_MODE"):
            cfg.daemon_launch_mode = v.strip().lower()
        if os.environ.get("MEOW_VD_ALLOW_SHIZUKU_SHELL", "").lower() in ("1", "true", "yes"):
            cfg.allow_shizuku_shell = True
        if os.environ.get("MEOW_VD_ALLOW_ROOT_SHELL", "").lower() in ("1", "true", "yes"):
            cfg.allow_root_shell = True
        if v := os.environ.get("MEOW_VD_APPROVAL_TTL"):
            cfg.approval_ttl_seconds = max(30, min(600, int(v)))
        if os.environ.get("MEOW_VD_ENABLE_LEGACY_SSE", "").lower() in ("1", "true", "yes"):
            cfg.enable_legacy_sse = True
        if os.environ.get("MEOW_VD_TERMUX_NOTIFY", "").lower() in ("1", "true", "yes"):
            cfg.enable_termux_notify = True
        if v := os.environ.get("MEOW_VD_ALLOWED_ORIGINS"):
            cfg.allowed_origins = [x.strip() for x in v.split(",") if x.strip()]
        cfg.ensure_dirs()
        cfg.load_or_create_token()
        return cfg
