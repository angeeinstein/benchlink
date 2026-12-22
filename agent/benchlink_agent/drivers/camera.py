"""Camera (trait camera/1, docs/traits/README.md): single pictures from a webcam, a Raspberry Pi
camera, any program that prints a picture, or a simulated test picture.

Backends (the agent stays pure Python; the capture tools are separate programs):

    ffmpeg   webcams: Windows (DirectShow), Linux (V4L2), macOS (AVFoundation). Needs ffmpeg in
             the PATH (Windows: winget install ffmpeg).
    rpicam   Raspberry Pi camera modules (rpicam-still, or libcamera-still on older systems).
    command  any program that writes one JPEG or PNG to stdout, e.g. gphoto2 or a phone tool.
    sim      a generated test picture; nothing real is used.
    auto     (default) rpicam if rpicam-still is installed, else ffmpeg.

agent.toml:

    [[device]]
    id = "cam1"
    driver = "camera"
    [device.options]
    backend = "ffmpeg"
    device = "Integrated Camera"     # Windows: the name `benchlink-agent cameras` prints
                                     # Linux: /dev/video0, macOS: 0
    width = 1280                     # largest size; the aspect ratio is kept
    height = 720
    quality = 80                     # JPEG, 1-100
    warmup_s = 1.0                   # let the exposure settle before the picture
    # several cameras on one device: cameras = { front = "USB Camera", desk = "Integrated Camera" }
    # backend command: command = ["gphoto2", "--capture-image-and-download", "--stdout"]

Taking a picture is allowed for Claude only on explicit request until you switch the camera to
free mode in the dashboard (access "explicit", access_min "normal").
"""

from __future__ import annotations

import asyncio
import dataclasses
import datetime as dt
import math
import os
import shutil
import struct
import sys
import time
import zlib

from .. import protocol
from .base import ActionError, Driver, action

MAX_DELAY_S = 30.0
CAPTURE_TIMEOUT_S = 30.0
MAX_SIDE = 4096


def image_size(data: bytes) -> tuple[int, int] | None:
    """Width and height of a PNG or JPEG, or None."""
    if data[:8] == b"\x89PNG\r\n\x1a\n" and len(data) >= 24:
        w, h = struct.unpack(">II", data[16:24])
        return w, h
    if data[:2] == b"\xff\xd8":
        i = 2
        while i + 9 < len(data):
            if data[i] != 0xFF:
                i += 1
                continue
            marker = data[i + 1]
            if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
                i += 2
                continue
            length = struct.unpack(">H", data[i + 2 : i + 4])[0]
            if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):  # start of frame
                h, w = struct.unpack(">HH", data[i + 5 : i + 9])
                return w, h
            i += 2 + length
    return None


def jpeg_qscale(quality: int) -> int:
    """JPEG quality 1-100 -> ffmpeg's mjpeg qscale 31 (worst) .. 2 (best)."""
    q = max(1, min(100, int(quality)))
    return max(2, min(31, round(31 - (q - 1) * 29 / 99)))


def ffmpeg_input(device: str, platform: str = sys.platform) -> list[str]:
    if platform.startswith("win"):
        return ["-f", "dshow", "-i", f"video={device}"]
    if platform == "darwin":
        return ["-f", "avfoundation", "-framerate", "30", "-i", device or "0"]
    return ["-f", "v4l2", "-i", device or "/dev/video0"]


def ffmpeg_command(device: str, width: int, height: int, quality: int, warmup_s: float, platform: str = sys.platform) -> list[str]:
    return [
        "ffmpeg", "-hide_banner", "-loglevel", "error",
        *ffmpeg_input(device, platform),
        "-ss", f"{max(0.0, warmup_s):g}",  # skip the first frames: exposure and focus settle
        "-frames:v", "1",
        "-vf", f"scale={width}:{height}:force_original_aspect_ratio=decrease",
        "-q:v", str(jpeg_qscale(quality)),
        "-f", "image2pipe", "-vcodec", "mjpeg", "-",
    ]


def rpicam_command(tool: str, camera: str, width: int, height: int, quality: int, warmup_s: float) -> list[str]:
    cmd = [tool, "-n", "-o", "-", "--encoding", "jpg", "--width", str(width), "--height", str(height),
           "-q", str(max(1, min(100, int(quality)))), "-t", str(max(1, int(warmup_s * 1000)))]
    if camera:
        cmd += ["--camera", camera]
    return cmd


def test_picture(width: int, height: int, n: int) -> bytes:
    """A PNG test card that changes with every picture (pure Python, small)."""
    w, h = max(16, width), max(16, height)
    t = n * 0.6
    rows = []
    bar = int((n * 37) % w)
    block = 8  # flat 8-pixel blocks: compresses to a few KB
    for y in range(h):
        row = bytearray([0])  # filter: none
        by = y // block * block
        for x in range(w):
            if abs(x - bar) < max(2, w // 40):
                row += b"\xff\xff\xff"
                continue
            bx = x // block * block
            r = int(127 + 127 * math.sin(bx / w * 6.28 + t))
            g = int(127 + 127 * math.sin(by / h * 6.28 + t * 0.7))
            b = (bx + by) * 255 // (w + h)
            row += bytes((r, g, b & 0xFF))
        rows.append(bytes(row))

    def chunk(kind: bytes, body: bytes) -> bytes:
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(b"".join(rows), 6)) + chunk(b"IEND", b"")


class CameraDriver(Driver):
    vendor = "benchlink"
    model = "Camera"
    kind = "camera"
    category = "camera"
    description = "A camera for single pictures, e.g. to look at a screen or a board while debugging."
    traits = ["camera/1"]
    outputs = False  # a webcam switches nothing

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        o = self.options
        self.backend = str(o.get("backend", "auto"))
        if self.backend == "auto":
            self.backend = "rpicam" if (shutil.which("rpicam-still") or shutil.which("libcamera-still")) else "ffmpeg"
        if self.backend not in ("ffmpeg", "rpicam", "command", "sim"):
            raise ValueError(f"camera: backend must be auto, ffmpeg, rpicam, command or sim (not {self.backend!r})")
        cams = o.get("cameras")
        if isinstance(cams, dict) and cams:
            self.cameras = {str(k): str(v) for k, v in cams.items()}
        else:
            self.cameras = {"main": str(o.get("device", ""))}
        self.command = o.get("command")
        if self.backend == "command" and not (isinstance(self.command, list) and self.command and all(isinstance(c, str) for c in self.command)):
            raise ValueError('camera: backend "command" needs command = ["program", "arg", ...]')
        self.width = int(o.get("width", 1280 if self.backend != "sim" else 320))
        self.height = int(o.get("height", 720 if self.backend != "sim" else 200))
        self.quality = int(o.get("quality", 80))
        self.warmup_s = float(o.get("warmup_s", 1.0))
        self.shots = 0
        if config.get("model"):
            self.model = str(config["model"])
        elif self.backend == "sim":
            self.model = "Simulated camera"

    def action_specs(self):
        specs = super().action_specs()
        if len(self.cameras) > 1:  # the camera argument lists the names
            cap = specs["capture"]
            props = dict(cap.input_schema["properties"])
            props["camera"] = {"type": "string", "enum": list(self.cameras), "description": "which camera (default: the first)"}
            specs["capture"] = dataclasses.replace(cap, input_schema={**cap.input_schema, "properties": props})
        return specs

    # -- camera/1 ---------------------------------------------------------------------------
    @action(
        "capture",
        "Take one picture (JPEG; PNG for the simulated camera). Optional: largest width/height of the camera's "
        "frame (one of its own sizes that fits; with only one given, the other follows the default size's "
        "aspect ratio), JPEG quality, and delay_s to wait before taking it (e.g. for a screen to update). "
        "The picture comes upright; the result's width and height are as shown (a portrait picture: swapped).",
        {
            "type": "object",
            "properties": {
                "width": {"type": "integer", "minimum": 16, "maximum": MAX_SIDE, "description": "largest width in pixels"},
                "height": {"type": "integer", "minimum": 16, "maximum": MAX_SIDE, "description": "largest height in pixels"},
                "quality": {"type": "integer", "minimum": 1, "maximum": 100, "description": "JPEG quality"},
                "delay_s": {"type": "number", "minimum": 0, "maximum": MAX_DELAY_S, "description": "wait before taking the picture"},
                "camera": {"type": "string", "description": "which camera, on devices with several"},
            },
            "additionalProperties": False,
        },
        access="explicit",
        access_min="normal",
        ui={"group": "Camera"},
    )
    async def capture(self, width=None, height=None, quality=None, delay_s=None, camera=None):
        name = camera or next(iter(self.cameras))
        if name not in self.cameras:
            raise ActionError(f"unknown camera '{name}' (cameras: {', '.join(self.cameras)})")
        # only one side given: the other follows the default size's aspect ratio (960 wide: 960 x 540 for 1280 x 720)
        if width and not height:
            w, h = int(width), max(16, int(int(width) * self.height / self.width + 0.5))
        elif height and not width:
            w, h = max(16, int(int(height) * self.width / self.height + 0.5)), int(height)
        else:
            w, h = int(width or self.width), int(height or self.height)
        q = int(quality or self.quality)
        if delay_s:
            await asyncio.sleep(float(delay_s))
        data = await self._take(self.cameras[name], w, h, q)
        mime = protocol.sniff_image_mime(data)
        if not mime:
            raise ActionError(f"the {self.backend} backend did not return a JPEG or PNG picture ({len(data)} bytes)")
        size = image_size(data) or (None, None)
        self.shots += 1
        meta = {
            "width": size[0],
            "height": size[1],
            "taken_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z"),
            "camera": name,
            "bytes": len(data),
        }
        return [protocol.image(data, mime), protocol.json_content(meta)]

    @action("get_info", "The cameras of this device, the default picture size and what they can do.", ui={"group": "Camera"})
    async def get_info(self):
        return {
            "cameras": [{"id": k, "name": v or k} for k, v in self.cameras.items()],
            "default_size": [self.width, self.height],
            "quality": self.quality,
            "backend": self.backend,
            "light": False,
            "zoom": False,
        }

    @action("emergency_stop", "Nothing to switch off on a camera; answers ok.", mutating=True)
    async def emergency_stop(self):
        return "nothing to switch off: the camera only takes pictures"

    # -- backends -----------------------------------------------------------------------------
    async def _take(self, device: str, w: int, h: int, q: int) -> bytes:
        if self.backend == "sim":
            n = self.shots + int(time.time() * 2)
            return await asyncio.get_running_loop().run_in_executor(None, test_picture, min(w, 640), min(h, 480), n)
        if self.backend == "ffmpeg":
            cmd = ffmpeg_command(device, w, h, q, self.warmup_s)
        elif self.backend == "rpicam":
            tool = shutil.which("rpicam-still") or shutil.which("libcamera-still") or "rpicam-still"
            cmd = rpicam_command(tool, device, w, h, q, self.warmup_s)
        else:
            cmd = list(self.command)
        return await self._run(cmd, {"BENCHLINK_WIDTH": str(w), "BENCHLINK_HEIGHT": str(h), "BENCHLINK_QUALITY": str(q)})

    async def _run(self, cmd: list[str], extra_env: dict) -> bytes:
        env = dict(os.environ, **extra_env)
        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd, stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, env=env
            )
        except FileNotFoundError:
            hint = " (install ffmpeg, e.g. winget install ffmpeg)" if cmd[0] == "ffmpeg" else ""
            raise ActionError(f"'{cmd[0]}' was not found{hint}") from None
        try:
            out, err = await asyncio.wait_for(proc.communicate(), CAPTURE_TIMEOUT_S)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise ActionError(f"'{cmd[0]}' gave no picture within {CAPTURE_TIMEOUT_S:.0f} s") from None
        except asyncio.CancelledError:
            proc.kill()
            raise
        if proc.returncode != 0 or not out:
            text = err.decode("utf-8", "replace").strip().splitlines()
            raise ActionError(f"'{cmd[0]}' failed (exit {proc.returncode}): {text[-1] if text else 'no output'}")
        return out


# -- finding cameras (benchlink-agent cameras) ------------------------------------------------------


def _run_text(cmd: list[str], timeout: float = 15) -> str:
    import subprocess

    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.SubprocessError):
        return ""
    return (p.stdout or "") + (p.stderr or "")


def parse_dshow_devices(text: str) -> list[str]:
    """Video device names from `ffmpeg -list_devices true -f dshow -i dummy`."""
    import re

    names = []
    for line in text.splitlines():
        m = re.search(r'"([^"]+)"\s*\(video\)', line)
        if m:
            names.append(m.group(1))
    if not names:  # older ffmpeg: a "DirectShow video devices" heading, then quoted names
        section = False
        for line in text.splitlines():
            if "DirectShow video devices" in line:
                section = True
            elif "DirectShow audio devices" in line:
                break
            elif section and "Alternative name" not in line:
                m = re.search(r'"([^"]+)"', line)
                if m:
                    names.append(m.group(1))
    return names


def parse_avfoundation_devices(text: str) -> list[tuple[str, str]]:
    """(index, name) of video devices from `ffmpeg -f avfoundation -list_devices true -i ""`."""
    import re

    out, video = [], False
    for line in text.splitlines():
        if "video devices" in line:
            video = True
        elif "audio devices" in line:
            video = False
        elif video:
            m = re.search(r"\[(\d+)\]\s+(.+)$", line)
            if m:
                out.append((m.group(1), m.group(2).strip()))
    return out


def list_cameras(platform: str = sys.platform) -> list[str]:
    """Lines describing the cameras found on this computer, with the options to use."""
    from pathlib import Path

    lines: list[str] = []
    has_ffmpeg = shutil.which("ffmpeg") is not None
    rpicam = shutil.which("rpicam-still") or shutil.which("libcamera-still")
    if rpicam:
        tool = "rpicam-hello" if shutil.which("rpicam-hello") else "libcamera-hello"
        text = _run_text([tool, "--list-cameras"])
        lines.append("Raspberry Pi cameras (backend = \"rpicam\"):")
        lines += ["  " + ln for ln in text.strip().splitlines()[:12]] or ["  none found"]
    if platform.startswith("win"):
        if has_ffmpeg:
            names = parse_dshow_devices(_run_text(["ffmpeg", "-hide_banner", "-list_devices", "true", "-f", "dshow", "-i", "dummy"]))
            lines.append('Webcams (backend = "ffmpeg"):')
            lines += [f'  device = "{n}"' for n in names] or ["  none found"]
    elif platform == "darwin":
        if has_ffmpeg:
            devs = parse_avfoundation_devices(_run_text(["ffmpeg", "-hide_banner", "-f", "avfoundation", "-list_devices", "true", "-i", ""]))
            lines.append('Cameras (backend = "ffmpeg"):')
            lines += [f'  device = "{i}"      # {n}' for i, n in devs] or ["  none found"]
    else:
        found = []
        for dev in sorted(Path("/sys/class/video4linux").glob("video*")):
            try:
                name = (dev / "name").read_text().strip()
            except OSError:
                name = "?"
            found.append(f'  device = "/dev/{dev.name}"      # {name}')
        lines.append('Video devices (backend = "ffmpeg"; a camera often has two, the first takes pictures):')
        lines += found or ["  none found"]
    if not has_ffmpeg:
        lines.append("ffmpeg was not found: install it for webcams (Windows: winget install ffmpeg; Linux: apt install ffmpeg; macOS: brew install ffmpeg).")
    return lines
