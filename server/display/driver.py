"""Virtual Display Driver abstraction: AndroidDaemonDriver (vd-daemon.dex) + interactive MockDisplayDriver."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import io
import json
import os
import re
import secrets
import shutil
import socket
import struct
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from typing import Any

from PIL import Image, ImageDraw, ImageFont


FRAME_TYPE_JSON = 0x01
FRAME_TYPE_JPEG = 0x02
MAX_FRAME_BYTES = 16 * 1024 * 1024
MAX_ANNOTATIONS = 64
MIN_ANNOTATION_TTL_MS = 300
MAX_ANNOTATION_TTL_MS = 30000
DEFAULT_ANNOTATION_TTL_MS = 4000
DEFAULT_ANNOTATION_COLOR = "#FF4D6D"
DEFAULT_ANNOTATION_STROKE_WIDTH = 6.0
VALID_ANNOTATION_SHAPES = ("circle", "rect", "arrow", "text")
_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")


@dataclass
class ScreenshotMeta:
    screenshot_id: str
    display_id: str
    image_width: int
    image_height: int
    display_width: int
    display_height: int
    scale: float
    scale_x: float
    scale_y: float
    rotation: int
    mime_type: str
    byte_size: int
    timestamp_ms: int
    changed: bool | None = None
    sha256_prefix: str | None = None

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "screenshot_id": self.screenshot_id,
            "display_id": self.display_id,
            "image_width": self.image_width,
            "image_height": self.image_height,
            "width": self.image_width,
            "height": self.image_height,
            "display_width": self.display_width,
            "display_height": self.display_height,
            "scale": round(self.scale, 6),
            "scale_x": round(self.scale_x, 6),
            "scale_y": round(self.scale_y, 6),
            "rotation": self.rotation,
            "mime_type": self.mime_type,
            "byte_size": self.byte_size,
            "bytes": self.byte_size,
            "timestamp_ms": self.timestamp_ms,
        }
        if self.changed is not None:
            out["changed"] = self.changed
        if self.sha256_prefix is not None:
            out["sha256_prefix"] = self.sha256_prefix
        return out


class DisplayDriver(ABC):
    """Unified interface for both real Android vd-daemon and local Mock driver."""

    def __init__(self) -> None:
        self._last_screenshots: dict[str, ScreenshotMeta] = {}
        self._last_frame_hashes: dict[str, str] = {}
        self._annotations: dict[str, list[dict[str, Any]]] = {}

    def get_last_screenshot(self, display_id: str = "default") -> ScreenshotMeta | None:
        return self._last_screenshots.get(display_id)

    def record_frame_hash(self, display_id: str, raw: bytes, meta: ScreenshotMeta) -> ScreenshotMeta:
        prefix = hashlib.sha256(raw).digest()[:8].hex()
        prev = self._last_frame_hashes.get(display_id)
        self._last_frame_hashes[display_id] = prefix
        meta.sha256_prefix = prefix
        meta.changed = (prev is None) or (prev != prefix)
        return meta

    def _prune_annotations(self, display_id: str, now_ms: int | None = None) -> list[dict[str, Any]]:
        ts = int(time.time() * 1000) if now_ms is None else int(now_ms)
        items = self._annotations.get(display_id, [])
        active = [item for item in items if int(item.get("expires_at_ms", 0)) > ts]
        self._annotations[display_id] = active
        return active

    def get_annotations(self, display_id: str = "default", now_ms: int | None = None) -> list[dict[str, Any]]:
        return [dict(item) for item in self._prune_annotations(display_id, now_ms=now_ms)]

    def _build_annotation_item(self, spec: dict[str, Any], now_ms: int) -> dict[str, Any]:
        shape = str(spec.get("type") or spec.get("shape") or "").strip().lower()
        if shape not in VALID_ANNOTATION_SHAPES:
            raise ValueError(f"Unsupported annotation shape '{shape}'. Expected one of {VALID_ANNOTATION_SHAPES}.")
        if spec.get("x") is None or spec.get("y") is None:
            raise ValueError("Annotation requires numeric x and y coordinates.")
        x = float(spec["x"])
        y = float(spec["y"])
        normalized = bool(spec.get("normalized", True))
        if normalized and not (0.0 <= x <= 1.0 and 0.0 <= y <= 1.0):
            raise ValueError(f"Normalized annotation coordinates must be in [0.0, 1.0], got ({x}, {y}).")

        x2 = float(spec["x2"]) if spec.get("x2") is not None else None
        y2 = float(spec["y2"]) if spec.get("y2") is not None else None
        if shape in ("rect", "arrow"):
            if x2 is None or y2 is None:
                raise ValueError(f"Annotation shape '{shape}' requires x2 and y2.")
            if normalized and not (0.0 <= x2 <= 1.0 and 0.0 <= y2 <= 1.0):
                raise ValueError(f"Normalized annotation end coordinates must be in [0.0, 1.0], got ({x2}, {y2}).")
        elif normalized and x2 is not None and y2 is not None:
            if not (0.0 <= x2 <= 1.0 and 0.0 <= y2 <= 1.0):
                raise ValueError(f"Normalized annotation end coordinates must be in [0.0, 1.0], got ({x2}, {y2}).")

        raw_radius = spec.get("radius")
        if raw_radius is not None:
            radius = float(raw_radius)
            if radius <= 0.0:
                raise ValueError(f"Annotation radius must be positive, got {radius}.")
        else:
            radius = (0.05 if normalized else 40.0) if shape == "circle" else None

        text = str(spec["text"]) if spec.get("text") is not None else None
        if shape == "text" and not (text and text.strip()):
            raise ValueError("Annotation shape 'text' requires non-empty text.")

        color = str(spec.get("color") or DEFAULT_ANNOTATION_COLOR).strip()
        if not _HEX_COLOR_RE.match(color):
            raise ValueError(f"Invalid annotation color '{color}'. Use hex format like #FF4D6D.")

        stroke_width = max(1.0, min(48.0, float(spec.get("stroke_width", DEFAULT_ANNOTATION_STROKE_WIDTH))))
        ttl_ms = max(MIN_ANNOTATION_TTL_MS, min(MAX_ANNOTATION_TTL_MS, int(spec.get("ttl_ms", DEFAULT_ANNOTATION_TTL_MS))))
        ann_id = str(spec.get("id") or f"ann_{secrets.token_hex(4)}")

        return {
            "id": ann_id,
            "type": shape,
            "x": x,
            "y": y,
            "x2": x2,
            "y2": y2,
            "radius": radius,
            "text": text,
            "color": color,
            "stroke_width": stroke_width,
            "normalized": normalized,
            "ttl_ms": ttl_ms,
            "created_at_ms": now_ms,
            "expires_at_ms": now_ms + ttl_ms,
        }

    def annotate(
        self,
        *,
        display_id: str = "default",
        annotation_type: str | None = None,
        x: float | None = None,
        y: float | None = None,
        x2: float | None = None,
        y2: float | None = None,
        radius: float | None = None,
        text: str | None = None,
        color: str = DEFAULT_ANNOTATION_COLOR,
        stroke_width: float = DEFAULT_ANNOTATION_STROKE_WIDTH,
        normalized: bool = True,
        ttl_ms: int = DEFAULT_ANNOTATION_TTL_MS,
        annotation_id: str | None = None,
        items: list[dict[str, Any]] | None = None,
        now_ms: int | None = None,
    ) -> dict[str, Any]:
        ts = int(time.time() * 1000) if now_ms is None else int(now_ms)
        active = self._prune_annotations(display_id, now_ms=ts)
        specs: list[dict[str, Any]]
        if items is not None:
            if not isinstance(items, list) or not items:
                raise ValueError("items must be a non-empty list of annotation objects.")
            specs = items
        else:
            specs = [
                {
                    "id": annotation_id,
                    "type": annotation_type,
                    "x": x,
                    "y": y,
                    "x2": x2,
                    "y2": y2,
                    "radius": radius,
                    "text": text,
                    "color": color,
                    "stroke_width": stroke_width,
                    "normalized": normalized,
                    "ttl_ms": ttl_ms,
                }
            ]
        added: list[dict[str, Any]] = []
        for spec in specs:
            if not isinstance(spec, dict):
                raise ValueError("Each annotation item must be an object.")
            item = self._build_annotation_item(spec, ts)
            active = [existing for existing in active if existing["id"] != item["id"]]
            active.append(item)
            added.append(dict(item))
        if len(active) > MAX_ANNOTATIONS:
            active = active[-MAX_ANNOTATIONS:]
        self._annotations[display_id] = active
        return {
            "ok": True,
            "action": "add",
            "display_id": display_id,
            "added": added,
            "active_count": len(active),
            "annotations": [dict(a) for a in active],
        }

    def clear_annotations(self, display_id: str = "default", annotation_id: str | None = None) -> dict[str, Any]:
        active = self._prune_annotations(display_id)
        if annotation_id:
            remaining = [item for item in active if item["id"] != annotation_id]
            cleared = len(active) - len(remaining)
            self._annotations[display_id] = remaining
        else:
            cleared = len(active)
            remaining = []
            self._annotations[display_id] = []
        return {
            "ok": True,
            "action": "clear",
            "display_id": display_id,
            "cleared": cleared,
            "active_count": len(remaining),
        }

    def resolve_coordinates(
        self,
        x: float,
        y: float,
        *,
        display_id: str = "default",
        coordinate_space: str | None = None,
        screenshot_id: str | None = None,
        display_width: int,
        display_height: int,
        rotation: int,
    ) -> dict[str, Any]:
        last = self._last_screenshots.get(display_id)
        eff_space = coordinate_space or ("image" if last is not None else "display")
        if eff_space == "screenshot_px":
            eff_space = "image"
        elif eff_space == "display_px":
            eff_space = "display"
        geom_changed = False
        used_sid: str | None = None

        if eff_space == "image":
            if last is None:
                eff_space = "display"
                dx, dy = int(round(x)), int(round(y))
            else:
                used_sid = last.screenshot_id
                if screenshot_id and screenshot_id != last.screenshot_id:
                    geom_changed = True
                if last.display_width != display_width or last.display_height != display_height or last.rotation != rotation:
                    geom_changed = True
                dx = int(round(x / last.scale_x))
                dy = int(round(y / last.scale_y))
        elif eff_space == "normalized":
            if not (0.0 <= x <= 1.0 and 0.0 <= y <= 1.0):
                raise ValueError(f"Normalized coordinates must be in [0.0, 1.0], got ({x}, {y})")
            dx = int(round(x * (display_width - 1)))
            dy = int(round(y * (display_height - 1)))
        elif eff_space == "display":
            dx, dy = int(round(x)), int(round(y))
        else:
            raise ValueError(f"Invalid coordinate_space: {eff_space}")

        if dx < 0 or dx >= display_width or dy < 0 or dy >= display_height:
            raise ValueError(
                f"Mapped display coordinates ({dx}, {dy}) out of bounds for {display_width}x{display_height}"
            )
        return {
            "effective_coordinate_space": eff_space,
            "screenshot_id_used": used_sid,
            "geometry_changed": geom_changed,
            "input_x": x,
            "input_y": y,
            "mapped_display_x": dx,
            "mapped_display_y": dy,
            "display_width": display_width,
            "display_height": display_height,
        }

    async def sensitive_status(self, display_id: str = "default") -> dict[str, Any]:
        return {
            "display_id": display_id,
            "sensitive": False,
            "protect_sensitive": True,
            "reason": "",
            "package_name": "",
            "activity": "",
            "has_password_field": False,
            "supported": False,
        }

    @abstractmethod
    async def create_or_get(self, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def set_mode(self, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def screenshot(
        self,
        *,
        display_id: str = "default",
        fmt: str = "jpeg",
        quality: int = 80,
        max_dimension: int = 1280,
    ) -> tuple[bytes, ScreenshotMeta]: ...

    @abstractmethod
    async def ui_tree(self, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def tap(self, x: float, y: float, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def swipe(self, start_x: float, start_y: float, end_x: float, end_y: float, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def send_keys(self, keys: list[str], **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def type_text(self, text: str, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def list_apps(self, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def launch_app(self, **kwargs: Any) -> dict[str, Any]: ...

    @abstractmethod
    async def pin_app(self, package_name: str, pinned: bool, display_id: str = "default") -> dict[str, Any]: ...

    @abstractmethod
    async def diagnostics(self, display_id: str = "default") -> dict[str, Any]: ...

    @abstractmethod
    async def close(self) -> None: ...


class MockDisplayDriver(DisplayDriver):
    """High-craft interactive simulated Android virtual display for testing & demo without hardware."""

    _APPS = [
        {"package_name": "com.android.launcher3", "label": "Home", "version_name": "17.0", "main_activity": ".Launcher"},
        {"package_name": "com.android.settings", "label": "Settings", "version_name": "17.0", "main_activity": ".Settings"},
        {"package_name": "com.meow.notes", "label": "Meow Notes", "version_name": "2.1.0", "main_activity": ".MainActivity"},
        {"package_name": "com.android.chrome", "label": "Browser", "version_name": "134.0", "main_activity": ".Main"},
        {"package_name": "com.termux", "label": "Termux", "version_name": "0.119", "main_activity": ".app.TermuxActivity"},
        {"package_name": "com.hypergryph.arknights", "label": "Arknights", "version_name": "2.6.0", "main_activity": ".MainActivity"},
    ]

    def __init__(self, width: int = 720, height: int = 1280, dpi: int = 240, backend: str = "auto") -> None:
        super().__init__()
        self.display_id = "default"
        self.android_display_id = 42
        self.width = width
        self.height = height
        self.dpi = dpi
        self.rotation = 0
        self.state = "ON"
        self.backend = backend
        self.active_backend = "VDM" if backend in ("auto", "vdm") else "LEGACY"
        self.display_group_id = 7 if self.active_backend == "VDM" else 2
        self.current_package = "com.android.launcher3"
        self.pinned_packages: list[str] = []
        self.typed_text: str = "Hello from Meow-VD-MCP!"
        self.last_action_text: str = "Virtual display ready (Mock mode)"
        self.last_tap: tuple[int, int, float] | None = None
        self.screen_off = False
        self.keep_awake = True
        self.protect_sensitive = True
        self.state_seq = 0
        self.frame_seq = 0

    def _effective_dims(self) -> tuple[int, int]:
        if self.rotation in (90, 270):
            return self.height, self.width
        return self.width, self.height

    async def create_or_get(self, **kwargs: Any) -> dict[str, Any]:
        created = False
        if kwargs.get("width"):
            self.width = int(kwargs["width"])
        if kwargs.get("height"):
            self.height = int(kwargs["height"])
        if kwargs.get("dpi"):
            self.dpi = int(kwargs["dpi"])
        if kwargs.get("backend"):
            self.backend = str(kwargs["backend"]).lower()
            self.active_backend = "VDM" if self.backend in ("auto", "vdm") else "LEGACY"
            self.display_group_id = 7 if self.active_backend == "VDM" else 2
        if self.state == "DESTROYED" or kwargs.get("force_create") or kwargs.get("recreate"):
            self.state = "ON"
            created = True
        self.state_seq += 1
        w, h = self._effective_dims()
        return {
            "display_id": self.display_id,
            "android_display_id": self.android_display_id,
            "created": created,
            "width": w,
            "height": h,
            "dpi": self.dpi,
            "rotation": self.rotation,
            "state": self.state,
            "backend_requested": self.backend,
            "backend_active": self.active_backend,
            "display_group_id": self.display_group_id,
            "pinned_packages": list(self.pinned_packages),
        }

    async def set_mode(self, **kwargs: Any) -> dict[str, Any]:
        action = str(kwargs.get("action", "configure"))
        recreated = False
        if action == "wake":
            self.state = "ON"
        elif action == "sleep":
            self.state = "OFF"
        elif action == "destroy":
            self.state = "DESTROYED"
        elif action == "configure":
            if kwargs.get("width") and int(kwargs["width"]) != self.width:
                self.width = int(kwargs["width"])
                recreated = True
            if kwargs.get("height") and int(kwargs["height"]) != self.height:
                self.height = int(kwargs["height"])
                recreated = True
            if kwargs.get("dpi"):
                self.dpi = int(kwargs["dpi"])
            if kwargs.get("rotation") is not None:
                self.rotation = int(kwargs["rotation"]) % 360
            if kwargs.get("screen_off") is not None:
                self.screen_off = bool(kwargs["screen_off"])
            if kwargs.get("keep_awake") is not None:
                self.keep_awake = bool(kwargs["keep_awake"])
            if kwargs.get("protect_sensitive") is not None:
                self.protect_sensitive = bool(kwargs["protect_sensitive"])
            if kwargs.get("backend"):
                self.backend = str(kwargs["backend"]).lower()
                self.active_backend = "VDM" if self.backend in ("auto", "vdm") else "LEGACY"
                self.display_group_id = 7 if self.active_backend == "VDM" else 2
                recreated = True
            self.state = "ON"
        self.state_seq += 1
        w, h = self._effective_dims()
        return {
            "display_id": self.display_id,
            "action": action,
            "state": self.state,
            "width": w,
            "height": h,
            "dpi": self.dpi,
            "rotation": self.rotation,
            "screen_off": self.screen_off,
            "keep_awake": self.keep_awake,
            "protect_sensitive": self.protect_sensitive,
            "backend_active": self.active_backend,
            "recreated": recreated,
        }

    def _render_frame(self) -> Image.Image:
        w, h = self._effective_dims()
        img = Image.new("RGB", (w, h), (11, 13, 20))
        draw = ImageDraw.Draw(img)
        font = ImageFont.load_default()

        if self.state != "ON":
            draw.text((w // 2 - 60, h // 2), f"DISPLAY {self.state}", fill=(120, 120, 130), font=font)
            return img

        # Subtle gradient-like background bands
        for i in range(0, h, 32):
            c = 12 + int(10 * (i / max(1, h)))
            draw.rectangle([0, i, w, min(h, i + 32)], fill=(c, c + 2, c + 10))

        # Status bar
        draw.rectangle([0, 0, w, 46], fill=(18, 20, 28))
        draw.text((18, 16), f"VD #{self.android_display_id} ({self.active_backend})", fill=(228, 228, 236), font=font)
        draw.text((w - 135, 16), f"{w}x{h} · G{self.display_group_id}", fill=(52, 211, 153), font=font)

        # App header card
        draw.rounded_rectangle([24, 70, w - 24, 175], radius=18, fill=(24, 27, 38), outline=(56, 62, 82), width=2)
        draw.text((44, 90), f"ACTIVE APP: {self.current_package}", fill=(52, 211, 153), font=font)
        draw.text((44, 118), f"LAST EVENT: {self.last_action_text[:54]}", fill=(230, 232, 240), font=font)
        draw.text((44, 144), f"STATE #{self.state_seq}  •  PINNED: {len(self.pinned_packages)}", fill=(148, 163, 184), font=font)

        # Interactive app tiles grid
        tiles = self._APPS[1:5]
        cols = 2
        card_w = (w - 72) // cols
        card_h = 120
        start_y = 205
        colors = [(16, 185, 129), (14, 165, 233), (245, 158, 11), (168, 85, 247)]
        for idx, app in enumerate(tiles):
            r, c = divmod(idx, cols)
            x0 = 24 + c * (card_w + 24)
            y0 = start_y + r * (card_h + 20)
            active = app["package_name"] == self.current_package
            fill = (30, 38, 54) if active else (21, 24, 34)
            outline = colors[idx] if active else (48, 52, 68)
            draw.rounded_rectangle([x0, y0, x0 + card_w, y0 + card_h], radius=16, fill=fill, outline=outline, width=2)
            draw.ellipse([x0 + 18, y0 + 20, x0 + 50, y0 + 52], fill=colors[idx])
            draw.text((x0 + 62, y0 + 28), app["label"], fill=(244, 244, 248), font=font)
            draw.text((x0 + 18, y0 + 74), app["package_name"][:24], fill=(148, 163, 184), font=font)

        # Input preview box
        box_y = start_y + 2 * (card_h + 20) + 16
        if box_y + 110 < h - 80:
            draw.rounded_rectangle([24, box_y, w - 24, box_y + 110], radius=14, fill=(15, 18, 26), outline=(52, 211, 153), width=1)
            draw.text((40, box_y + 16), "TEXT INPUT BUFFER", fill=(113, 113, 122), font=font)
            draw.text((40, box_y + 48), self.typed_text[:60], fill=(244, 244, 248), font=font)

        # Bottom Android Nav Bar
        draw.rectangle([0, h - 64, w, h], fill=(16, 18, 25))
        draw.text((w // 4 - 20, h - 40), "< BACK", fill=(180, 185, 198), font=font)
        draw.text((w // 2 - 20, h - 40), "O HOME", fill=(228, 228, 236), font=font)
        draw.text((3 * w // 4 - 28, h - 40), "[] RECENTS", fill=(180, 185, 198), font=font)

        # Draw recent tap ripple
        if self.last_tap and (time.time() - self.last_tap[2]) < 2.5:
            tx, ty, _ = self.last_tap
            draw.ellipse([tx - 26, ty - 26, tx + 26, ty + 26], outline=(52, 211, 153), width=3)
            draw.ellipse([tx - 8, ty - 8, tx + 8, ty + 8], fill=(52, 211, 153))

        return img

    async def screenshot(
        self,
        *,
        display_id: str = "default",
        fmt: str = "jpeg",
        quality: int = 80,
        max_dimension: int = 1280,
    ) -> tuple[bytes, ScreenshotMeta]:
        self.frame_seq += 1
        img = self._render_frame()
        dw, dh = img.size
        long_edge = max(dw, dh)
        if max_dimension and long_edge > max_dimension:
            scale = max_dimension / float(long_edge)
            iw, ih = max(1, int(round(dw * scale))), max(1, int(round(dh * scale)))
            img = img.resize((iw, ih), Image.Resampling.LANCZOS)
        else:
            iw, ih = dw, dh

        buf = io.BytesIO()
        fmt_l = fmt.lower()
        if fmt_l == "png":
            img.save(buf, format="PNG")
            mime = "image/png"
        elif fmt_l == "webp":
            img.save(buf, format="WEBP", quality=quality)
            mime = "image/webp"
        else:
            img.save(buf, format="JPEG", quality=quality)
            mime = "image/jpeg"

        raw = buf.getvalue()
        meta = ScreenshotMeta(
            screenshot_id=f"scr_{secrets.token_hex(5)}",
            display_id=display_id,
            image_width=iw,
            image_height=ih,
            display_width=dw,
            display_height=dh,
            scale=iw / float(dw),
            scale_x=iw / float(dw),
            scale_y=ih / float(dh),
            rotation=self.rotation,
            mime_type=mime,
            byte_size=len(raw),
            timestamp_ms=int(time.time() * 1000),
        )
        self.record_frame_hash(display_id, raw, meta)
        self._last_screenshots[display_id] = meta
        return raw, meta

    async def ui_tree(self, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        w, h = self._effective_dims()
        last = self._last_screenshots.get(display_id)
        sx = last.scale_x if last else 1.0
        sy = last.scale_y if last else 1.0

        def make_node(nid: str, cls: str, text: str, res_id: str, bounds: list[int], clickable: bool = True, editable: bool = False) -> dict[str, Any]:
            l, t, r, b = bounds
            n: dict[str, Any] = {
                "id": nid,
                "class_name": cls,
                "text": text,
                "content_desc": text,
                "resource_id": res_id,
                "clickable": clickable,
                "scrollable": False,
                "editable": editable,
                "checked": False,
                "enabled": True,
                "focused": editable,
                "bounds_display": [l, t, r, b],
                "center_display": [(l + r) // 2, (t + b) // 2],
            }
            if last:
                bl = [int(round(l * sx)), int(round(t * sy)), int(round(r * sx)), int(round(b * sy))]
                n["bounds_image"] = bl
                n["center_image"] = [(bl[0] + bl[2]) // 2, (bl[1] + bl[3]) // 2]
            return n

        card_w = (w - 72) // 2
        nodes = [
            make_node("n0", "android.widget.TextView", self.current_package, "com.meow:id/active_app", [24, 70, w - 24, 175], clickable=False),
            make_node("n1", "android.widget.Button", "Settings", "com.meow:id/tile_settings", [24, 205, 24 + card_w, 325]),
            make_node("n2", "android.widget.Button", "Meow Notes", "com.meow:id/tile_notes", [48 + card_w, 205, 48 + 2 * card_w, 325]),
            make_node("n3", "android.widget.Button", "Browser", "com.meow:id/tile_browser", [24, 345, 24 + card_w, 465]),
            make_node("n4", "android.widget.Button", "Termux", "com.meow:id/tile_termux", [48 + card_w, 345, 48 + 2 * card_w, 465]),
            make_node("n5", "android.widget.EditText", self.typed_text, "com.meow:id/input_box", [24, 481, w - 24, 591], clickable=True, editable=True),
        ]
        if kwargs.get("interactive_only"):
            nodes = [n for n in nodes if n["clickable"] or n["editable"]]
        if ft := kwargs.get("filter_text"):
            nodes = [n for n in nodes if str(ft).lower() in str(n["text"]).lower()]

        return {
            "display_id": display_id,
            "package_name": self.current_package,
            "activity": ".MainActivity",
            "truncated": False,
            "total_nodes": len(nodes),
            "screenshot_id_ref": last.screenshot_id if last else None,
            "nodes": nodes,
        }

    async def tap(self, x: float, y: float, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        w, h = self._effective_dims()
        mapped = self.resolve_coordinates(
            x,
            y,
            display_id=display_id,
            coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"),
            display_width=w,
            display_height=h,
            rotation=self.rotation,
        )
        dx, dy = mapped["mapped_display_x"], mapped["mapped_display_y"]
        self.last_tap = (dx, dy, time.time())
        self.state_seq += 1
        self.last_action_text = f"TAP ({dx}, {dy}) count={kwargs.get('count', 1)}"

        # Interactive tile hit-test
        card_w = (w - 72) // 2
        if 205 <= dy <= 325:
            self.current_package = "com.android.settings" if dx < w // 2 else "com.meow.notes"
        elif 345 <= dy <= 465:
            self.current_package = "com.android.chrome" if dx < w // 2 else "com.termux"

        return {
            "ok": True,
            "display_id": display_id,
            **mapped,
            "duration_ms": int(kwargs.get("duration_ms", kwargs.get("press_duration_ms", 50))),
        }

    async def swipe(self, start_x: float, start_y: float, end_x: float, end_y: float, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        w, h = self._effective_dims()
        m1 = self.resolve_coordinates(
            start_x, start_y,
            display_id=display_id,
            coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"),
            display_width=w, display_height=h, rotation=self.rotation,
        )
        m2 = self.resolve_coordinates(
            end_x, end_y,
            display_id=display_id,
            coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"),
            display_width=w, display_height=h, rotation=self.rotation,
        )
        self.last_tap = (m2["mapped_display_x"], m2["mapped_display_y"], time.time())
        self.state_seq += 1
        self.last_action_text = f"SWIPE ({m1['mapped_display_x']},{m1['mapped_display_y']})->({m2['mapped_display_x']},{m2['mapped_display_y']})"
        return {
            "ok": True,
            "display_id": display_id,
            "effective_coordinate_space": m1["effective_coordinate_space"],
            "screenshot_id_used": m1["screenshot_id_used"],
            "geometry_changed": m1["geometry_changed"] or m2["geometry_changed"],
            "mapped_start": [m1["mapped_display_x"], m1["mapped_display_y"]],
            "mapped_end": [m2["mapped_display_x"], m2["mapped_display_y"]],
            "duration_ms": int(kwargs.get("duration_ms", 300)),
        }

    async def send_keys(self, keys: list[str], **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        if any(k.lower() in ("home", "keycode_home") for k in keys):
            self.current_package = "com.android.launcher3"
        self.state_seq += 1
        self.last_action_text = f"KEYS: {', '.join(keys)}"
        return {"ok": True, "display_id": display_id, "dispatched_keycodes": list(keys)}

    async def type_text(self, text: str, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        if kwargs.get("clear_existing"):
            self.typed_text = text
        else:
            self.typed_text = text
        is_ascii = all(32 <= ord(c) <= 126 or c in "\n\t" for c in text)
        strategy = "ime" if is_ascii else "clipboard"
        self.state_seq += 1
        self.last_action_text = f"TEXT ({strategy}): {text[:28]}"
        return {
            "ok": True,
            "display_id": display_id,
            "strategy_used": strategy,
            "chars_sent": len(text),
            "submitted": bool(kwargs.get("submit", False)),
        }

    async def list_apps(self, **kwargs: Any) -> dict[str, Any]:
        q = str(kwargs.get("query") or "").lower()
        limit = int(kwargs.get("limit", 50))
        apps = []
        for a in self._APPS:
            if q and q not in a["package_name"].lower() and q not in a["label"].lower():
                continue
            apps.append({
                **a,
                "running": a["package_name"] == self.current_package,
                "pinned_display_id": self.display_id if a["package_name"] in self.pinned_packages else None,
            })
        return {"total": len(apps), "apps": apps[:limit]}

    async def launch_app(self, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        pkg = str(kwargs.get("package_name") or "com.android.settings")
        act = str(kwargs.get("activity") or ".MainActivity")
        self.current_package = pkg
        if kwargs.get("pin_to_display") and pkg not in self.pinned_packages:
            self.pinned_packages.append(pkg)
        self.state_seq += 1
        self.last_action_text = f"LAUNCH: {pkg}"
        return {
            "ok": True,
            "display_id": display_id,
            "package_name": pkg,
            "launched_component": f"{pkg}/{act}",
            "pinned": pkg in self.pinned_packages,
            "elapsed_ms": 42,
        }

    async def pin_app(self, package_name: str, pinned: bool, display_id: str = "default") -> dict[str, Any]:
        if pinned and package_name not in self.pinned_packages:
            self.pinned_packages.append(package_name)
        elif not pinned and package_name in self.pinned_packages:
            self.pinned_packages.remove(package_name)
        return {
            "ok": True,
            "package_name": package_name,
            "pinned": package_name in self.pinned_packages,
            "display_id": display_id if pinned else None,
            "pinned_packages": list(self.pinned_packages),
        }

    async def sensitive_status(self, display_id: str = "default") -> dict[str, Any]:
        return {
            "display_id": display_id,
            "sensitive": False,
            "protect_sensitive": self.protect_sensitive,
            "reason": "",
            "package_name": self.current_package,
            "activity": ".MainActivity",
            "has_password_field": False,
            "driver": "mock",
        }

    async def diagnostics(self, display_id: str = "default") -> dict[str, Any]:
        w, h = self._effective_dims()
        last = self._last_screenshots.get(display_id)
        return {
            "driver": "mock",
            "display_id": display_id,
            "android_display_id": self.android_display_id,
            "state": self.state,
            "width": w,
            "height": h,
            "dpi": self.dpi,
            "rotation": self.rotation,
            "screen_off": self.screen_off,
            "keep_awake": self.keep_awake,
            "protect_sensitive": self.protect_sensitive,
            "focused_package": self.current_package,
            "focused_window": f"{self.current_package}/.MainActivity",
            "ime_active": True,
            "ime_package": "com.android.inputmethod.latin",
            "accessibility_service_connected": True,
            "capture_backend": f"mock-{self.active_backend.lower()}",
            "display_group_id": self.display_group_id,
            "last_frame_latency_ms": 8,
            "last_screenshot": last.to_dict() if last else None,
            "pinned_packages": list(self.pinned_packages),
            "active_annotations": len(self._prune_annotations(display_id)),
            "hyperos_checks": {
                "persist_security_adbinput": "1 (simulated)",
                "allows_content_mode_switch": False,
                "force_fullscreen_launch": True,
            },
            "recent_errors": [],
        }

    async def close(self) -> None:
        self.state = "DESTROYED"


class AndroidDaemonDriver(DisplayDriver):
    """Client for the standalone Java/DEX `vd-daemon.dex` running via Android `app_process` (UID 2000).

    Wire framing: 4-byte big-endian length + 1-byte type (`0x01` UTF-8 JSON-RPC, `0x02` raw JPEG).
    Supports both `tcp://127.0.0.1:<port>` (ADB / Termux / Shizuku / Droidspaces Host)
    and `unix:///path/to/vd.sock` (Droidspaces NAT bind-mount).
    """

    def __init__(self, listen_uri: str, daemon_token: str = "") -> None:
        super().__init__()
        self.listen_uri = listen_uri
        self.daemon_token = daemon_token
        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._lock = asyncio.Lock()
        self._req_id = 0
        self._cached_dims = (720, 1280, 0)

    async def _ensure_connected(self) -> None:
        if self._writer is not None and not self._writer.is_closing():
            return
        if self.listen_uri.startswith("unix://"):
            sock_path = self.listen_uri[len("unix://"):]
            self._reader, self._writer = await asyncio.open_unix_connection(sock_path)
        elif self.listen_uri.startswith("tcp://"):
            host_port = self.listen_uri[len("tcp://"):]
            host, port_s = host_port.rsplit(":", 1)
            self._reader, self._writer = await asyncio.open_connection(host, int(port_s))
        else:
            raise ValueError(f"Unsupported daemon listen URI: {self.listen_uri}")

        # Handshake AUTH frame
        await self._send_json({"id": 0, "method": "auth", "params": {"token": self.daemon_token, "proto": 1}})
        ftype, payload = await self._recv_frame()
        if ftype != FRAME_TYPE_JSON:
            raise RuntimeError("Unexpected non-JSON auth response from vd-daemon")
        resp = json.loads(payload.decode("utf-8"))
        if resp.get("error"):
            raise PermissionError(f"vd-daemon auth failed: {resp['error']}")

    async def _send_json(self, obj: dict[str, Any]) -> None:
        assert self._writer is not None
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        header = struct.pack(">IB", len(raw) + 1, FRAME_TYPE_JSON)
        self._writer.write(header + raw)
        await self._writer.drain()

    async def _recv_frame(self) -> tuple[int, bytes]:
        assert self._reader is not None
        hdr = await self._reader.readexactly(5)
        length, ftype = struct.unpack(">IB", hdr)
        if length < 1 or length > MAX_FRAME_BYTES:
            raise RuntimeError(f"Invalid vd-daemon frame length: {length}")
        payload = await self._reader.readexactly(length - 1)
        return ftype, payload

    async def _rpc(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        async with self._lock:
            await self._ensure_connected()
            self._req_id += 1
            await self._send_json({"id": self._req_id, "method": method, "params": params or {}})
            ftype, payload = await self._recv_frame()
            if ftype != FRAME_TYPE_JSON:
                raise RuntimeError(f"Expected JSON response for {method}, got frame type {ftype}")
            resp = json.loads(payload.decode("utf-8"))
            if err := resp.get("error"):
                raise RuntimeError(f"vd-daemon {method} error: {err}")
            return resp.get("result") or {}

    async def create_or_get(self, **kwargs: Any) -> dict[str, Any]:
        res = await self._rpc("display.create_or_get", kwargs)
        self._cached_dims = (int(res.get("width", 720)), int(res.get("height", 1280)), int(res.get("rotation", 0)))
        return res

    async def set_mode(self, **kwargs: Any) -> dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        res = await self._rpc("display.set_mode", params)
        if "width" in res and "height" in res:
            self._cached_dims = (int(res["width"]), int(res["height"]), int(res.get("rotation", 0)))
        return res

    async def screenshot(
        self,
        *,
        display_id: str = "default",
        fmt: str = "jpeg",
        quality: int = 80,
        max_dimension: int = 1280,
    ) -> tuple[bytes, ScreenshotMeta]:
        res = await self._rpc(
            "display.screenshot",
            {"display_id": display_id, "format": fmt, "quality": quality, "max_dimension": max_dimension},
        )
        raw = base64.b64decode(res["data_base64"])
        iw = int(res.get("image_width", res.get("width", self._cached_dims[0])))
        ih = int(res.get("image_height", res.get("height", self._cached_dims[1])))
        dw = int(res.get("display_width", self._cached_dims[0] or iw))
        dh = int(res.get("display_height", self._cached_dims[1] or ih))
        rot = int(res.get("rotation", 0))
        self._cached_dims = (dw, dh, rot)
        meta = ScreenshotMeta(
            screenshot_id=res.get("screenshot_id") or f"scr_{secrets.token_hex(5)}",
            display_id=display_id,
            image_width=iw,
            image_height=ih,
            display_width=dw,
            display_height=dh,
            scale=iw / float(max(1, dw)),
            scale_x=iw / float(max(1, dw)),
            scale_y=ih / float(max(1, dh)),
            rotation=rot,
            mime_type=res.get("mime_type", f"image/{fmt}"),
            byte_size=len(raw),
            timestamp_ms=int(res.get("timestamp_ms", time.time() * 1000)),
        )
        self.record_frame_hash(display_id, raw, meta)
        self._last_screenshots[display_id] = meta
        return raw, meta

    async def ui_tree(self, **kwargs: Any) -> dict[str, Any]:
        return await self._rpc("display.ui_tree", kwargs)

    async def tap(self, x: float, y: float, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        dw, dh, rot = self._cached_dims
        mapped = self.resolve_coordinates(
            x, y,
            display_id=display_id,
            coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"),
            display_width=dw, display_height=dh, rotation=rot,
        )
        dur_ms = int(kwargs.get("duration_ms", kwargs.get("press_duration_ms", 50)))
        await self._rpc(
            "input.tap",
            {
                "x": mapped["mapped_display_x"],
                "y": mapped["mapped_display_y"],
                "count": int(kwargs.get("count", 1)),
                "press_duration_ms": dur_ms,
            },
        )
        return {"ok": True, "display_id": display_id, **mapped, "duration_ms": dur_ms}

    async def swipe(self, start_x: float, start_y: float, end_x: float, end_y: float, **kwargs: Any) -> dict[str, Any]:
        display_id = str(kwargs.get("display_id", "default"))
        dw, dh, rot = self._cached_dims
        m1 = self.resolve_coordinates(
            start_x, start_y, display_id=display_id, coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"), display_width=dw, display_height=dh, rotation=rot,
        )
        m2 = self.resolve_coordinates(
            end_x, end_y, display_id=display_id, coordinate_space=kwargs.get("coordinate_space"),
            screenshot_id=kwargs.get("screenshot_id"), display_width=dw, display_height=dh, rotation=rot,
        )
        await self._rpc(
            "input.swipe",
            {
                "start_x": m1["mapped_display_x"],
                "start_y": m1["mapped_display_y"],
                "end_x": m2["mapped_display_x"],
                "end_y": m2["mapped_display_y"],
                "duration_ms": int(kwargs.get("duration_ms", 300)),
                "steps": int(kwargs.get("steps", 20)),
            },
        )
        return {
            "ok": True,
            "display_id": display_id,
            "effective_coordinate_space": m1["effective_coordinate_space"],
            "screenshot_id_used": m1["screenshot_id_used"],
            "geometry_changed": m1["geometry_changed"] or m2["geometry_changed"],
            "mapped_start": [m1["mapped_display_x"], m1["mapped_display_y"]],
            "mapped_end": [m2["mapped_display_x"], m2["mapped_display_y"]],
            "duration_ms": int(kwargs.get("duration_ms", 300)),
        }

    async def send_keys(self, keys: list[str], **kwargs: Any) -> dict[str, Any]:
        return await self._rpc("input.keys", {"keys": keys, **kwargs})

    async def type_text(self, text: str, **kwargs: Any) -> dict[str, Any]:
        return await self._rpc("input.text", {"text": text, **kwargs})

    async def list_apps(self, **kwargs: Any) -> dict[str, Any]:
        return await self._rpc("app.list", kwargs)

    async def launch_app(self, **kwargs: Any) -> dict[str, Any]:
        return await self._rpc("app.launch", kwargs)

    async def pin_app(self, package_name: str, pinned: bool, display_id: str = "default") -> dict[str, Any]:
        return await self._rpc("app.pin", {"package_name": package_name, "pinned": pinned, "display_id": display_id})

    async def sensitive_status(self, display_id: str = "default") -> dict[str, Any]:
        try:
            res = await self._rpc("display.sensitive_status", {"display_id": display_id})
            return {
                "display_id": display_id,
                "sensitive": bool(res.get("sensitive", False)),
                "reason": str(res.get("reason", "")),
                "package_name": str(res.get("package_name", "")),
                "activity": str(res.get("activity", "")),
                "has_password_field": bool(res.get("has_password_field", False)),
                "supported": True,
                **{k: v for k, v in res.items() if k not in ("display_id", "sensitive", "reason", "package_name", "activity", "has_password_field")},
            }
        except Exception as exc:
            return {
                "display_id": display_id,
                "sensitive": False,
                "reason": "",
                "package_name": "",
                "activity": "",
                "has_password_field": False,
                "supported": False,
                "error": str(exc),
            }

    async def diagnostics(self, display_id: str = "default") -> dict[str, Any]:
        return await self._rpc("display.diagnostics", {"display_id": display_id})

    async def close(self) -> None:
        if self._writer:
            try:
                await self._send_json({"id": 999999, "method": "shutdown", "params": {}})
            except Exception:
                pass
            self._writer.close()
            self._writer = None
            self._reader = None


def probe_daemon_reachable(listen_uri: str, timeout: float = 0.4) -> bool:
    try:
        if listen_uri.startswith("unix://"):
            path = listen_uri[len("unix://"):]
            if not os.path.exists(path):
                return False
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.settimeout(timeout)
            try:
                s.connect(path)
                return True
            finally:
                s.close()
        if listen_uri.startswith("tcp://"):
            host, port_s = listen_uri[len("tcp://"):].rsplit(":", 1)
            with socket.create_connection((host, int(port_s)), timeout=timeout):
                return True
    except OSError:
        return False
    return False
