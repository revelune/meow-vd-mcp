"""CLI entrypoint for meow-vd-mcp."""

from __future__ import annotations

import argparse
import asyncio
from pathlib import Path
import sys

import uvicorn

from server.app import AppRuntime, create_app
from server.config import ServerConfig


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(
        prog="meow-vd-mcp",
        description="Android Virtual Display + Sandboxed FS/Shell MCP Server with Cloudflare Tunnel & Web Studio.",
    )
    p.add_argument("--host", default=None, help="Bind host (default: 127.0.0.1)")
    p.add_argument("--port", type=int, default=None, help="Bind port (default: 8765)")
    p.add_argument("--workspace", default=None, help="Default workspace directory (free read/write inside)")
    p.add_argument("--state-dir", default=None, help="State directory for token & audit logs")
    p.add_argument("--driver", choices=["auto", "android", "mock"], default=None, help="Display driver")
    p.add_argument("--backend", choices=["auto", "legacy", "vdm"], default=None, help="Android VD backend")
    p.add_argument("--daemon-listen", default=None, help="Android vd-daemon IPC endpoint (tcp://127.0.0.1:18765)")
    p.add_argument("--tunnel", choices=["off", "quick", "named"], default="off", help="Start Cloudflare Tunnel on boot")
    p.add_argument("--tunnel-token", default="", help="Cloudflare Named Tunnel token")
    p.add_argument("--tunnel-hostname", default="", help="Cloudflare Named Tunnel public hostname")
    p.add_argument("--allow-shizuku", action="store_true", help="Allow HITL-gated shizuku shell mode")
    p.add_argument("--allow-root", action="store_true", help="Allow HITL-gated root shell mode")
    p.add_argument("--termux-notify", action="store_true", help="Send Termux notification on pending HITL approval")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    cfg = ServerConfig.from_env()
    if args.host:
        cfg.host = args.host
    if args.port:
        cfg.port = args.port
    if args.workspace:
        cfg.workspace_dir = Path(args.workspace).expanduser().resolve()
    if args.state_dir:
        cfg.state_dir = Path(args.state_dir).expanduser().resolve()
    if args.driver:
        cfg.display_driver = args.driver
    if args.backend:
        cfg.display_backend = args.backend
    if args.daemon_listen:
        cfg.daemon_listen = args.daemon_listen
    if args.allow_shizuku:
        cfg.allow_shizuku_shell = True
    if args.allow_root:
        cfg.allow_root_shell = True
    if args.termux_notify:
        cfg.enable_termux_notify = True

    runtime = AppRuntime(cfg)
    app = create_app(cfg, runtime=runtime)
    bootstrap_code = runtime.create_bootstrap_code(ttl_seconds=3600)

    print("=" * 68)
    print("  meow-vd-mcp  |  Android Virtual Display & Sandboxed MCP Server")
    print("=" * 68)
    print(f"  Workspace    : {cfg.workspace_dir}")
    print(f"  Display      : {type(runtime.display).__name__} (backend={cfg.display_backend})")
    print(f"  MCP Endpoint : {cfg.local_base_url()}/mcp")
    print(f"  Web Studio   : {cfg.local_base_url()}/?bootstrap={bootstrap_code}")
    print(f"  Bearer Token : {runtime.token}")
    print("=" * 68)
    sys.stdout.flush()

    if args.tunnel in ("quick", "named"):
        async def _boot_tunnel() -> None:
            await asyncio.sleep(0.8)
            res = await runtime.tunnel.start(
                mode=args.tunnel,
                token=args.tunnel_token,
                hostname=args.tunnel_hostname,
            )
            if res.get("public_url"):
                print(f"  Public URL   : {res['public_url']}")
                print(f"  Public MCP   : {res['public_url']}/mcp")
                sys.stdout.flush()

        # Hook startup to launch tunnel inside uvicorn's loop
        orig_lifespan = app.router.lifespan_context

        from contextlib import asynccontextmanager

        @asynccontextmanager
        async def _wrapped_lifespan(a):
            async with orig_lifespan(a):
                task = asyncio.create_task(_boot_tunnel())
                try:
                    yield
                finally:
                    task.cancel()

        app.router.lifespan_context = _wrapped_lifespan

    uvicorn.run(app, host=cfg.host, port=cfg.port, log_level="info")


if __name__ == "__main__":
    main()
