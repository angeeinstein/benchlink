"""A stand-in for a phone's session recordings (trait session/1, docs/SESSIONS.md) and picture series
(series/1, docs/SERIES.md) for the browser check: the actions the dashboard's cards use, with one
finished session and one finished series. Its session_read fails once in
the middle of the sound file, as when a phone changes its network."""
import base64
import json
import struct
import sys
import time
import zlib

from websockets.sync.client import connect

PIECE = 1 << 20
AUDIO = bytes((i * 31 + (i >> 8)) & 255 for i in range(PIECE + 5000))
FILES = {"audio.wav": AUDIO, "session.json": b"{}"}


def act(name: str, props: dict | None = None, **extra) -> dict:
    return {"name": name, "description": name, "mutating": False, "category": "sessions", "ui": {"group": "Sessions"},
            "input_schema": {"type": "object", "properties": props or {}}, **extra}


def png(w: int, h: int, value: int) -> bytes:
    def chunk(kind: bytes, body: bytes) -> bytes:
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    rows = b"".join(b"\0" + bytes((value + x) & 255 for x in range(w)) for _ in range(h))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 0, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def image(b: bytes) -> dict:
    return {"type": "image", "mime_type": "image/png", "data": base64.b64encode(b).decode()}


# 45 pictures, one every 10 s
PICTURES = [png(64, 36, i * 5) for i in range(45)]
SERIES_FILES = {"video.mp4": b"not really a video", "pictures.mjpeg": b"".join(PICTURES), "series.json": b"{}", "pictures.csv": ("t_s,offset,bytes,width,height,changed_percent\n" + "".join(
    f"{i * 10},{sum(map(len, PICTURES[:i]))},{len(p)},64,36,\n" for i, p in enumerate(PICTURES))).encode()}
TEXT, FLAG, INT = {"type": "string"}, {"type": "boolean"}, {"type": "integer"}
BY_HAND = {
    "exposure_ev": {"type": "number", "minimum": -4, "maximum": 4}, "exposure_ms": {"type": "number", "minimum": 0.01, "maximum": 100},
    "iso": {"type": "integer", "minimum": 50, "maximum": 3200}, "focus_m": {"type": "number", "minimum": 0.02, "maximum": 100},
    "white_balance": {"type": "string", "enum": ["daylight", "warm_fluorescent"]},
}
MANIFEST = {
    "vendor": "benchlink", "model": "Session stand-in", "kind": "phone", "description": "", "supports_scpi": False,
    "traits": ["session/1", "series/1", "camera/1", "audio/1"], "outputs": False,
    "actions": [
        act("session_start", {"name": TEXT, "sensors": FLAG, "audio": FLAG, "signal": TEXT}, mutating=True, uses={"sensors": "sensors", "audio": "microphone", "signal": "bluetooth"}),
        act("scan", category="bluetooth"),
        act("session_mark", {"text": TEXT}, mutating=True), act("session_stop", mutating=True), act("session_list"),
        act("session_info", {"session": TEXT}), act("session_sensors", {"session": TEXT}),
        act("session_keep", {"session": TEXT, "keep": FLAG}, mutating=True),
        act("session_delete", {"session": TEXT}, mutating=True, access="dashboard", confirm=True),
        act("session_read", {"session": TEXT, "file": TEXT, "offset": INT, "length": INT}, access="dashboard"),
        act("capture", BY_HAND, category="camera"),
        act("record_audio", {"seconds": {"type": "number"}, "channels": {"type": "integer", "enum": [1, 2]}}, category="microphone"),
        act("series_start", {"name": TEXT, "every_s": {"type": "number", "minimum": 0.5}, "on_change": FLAG, "light": FLAG, "crop": {"type": "object"}, **BY_HAND}, mutating=True, category="camera"),
        act("clip_record", {"name": TEXT, "seconds": {"type": "number"}, "fps": {"type": "integer", "enum": [30, 240]}, "light": FLAG}, mutating=True, category="camera"),
        act("long_exposure", {"name": TEXT, "seconds": {"type": "number", "maximum": 43200}, "confirm_seconds": {"type": "number"}, "combine": {"type": "string", "enum": ["sum", "brightest"]}, "focus_m": BY_HAND["focus_m"]}, mutating=True, category="camera"),
        act("series_stop", mutating=True, category="camera"), act("series_list", category="camera"), act("series_info", {"series": TEXT}, category="camera"),
        act("series_sheet", {"series": TEXT, "from_n": INT, "to_n": INT, "count": INT}, category="camera"),
        act("series_picture", {"series": TEXT, "n": INT}, category="camera"),
        act("series_keep", {"series": TEXT, "keep": FLAG}, mutating=True, category="camera"),
        act("series_delete", {"series": TEXT}, mutating=True, access="dashboard", confirm=True, category="camera"),
        act("series_read", {"series": TEXT, "file": TEXT, "offset": INT, "length": INT}, access="dashboard", category="camera"),
        act("emergency_stop", mutating=True, category=None),
    ],
}


class Phone:
    def __init__(self) -> None:
        self.sessions = {"20261201-100000": dict(name="engine at idle", state="done", ended_by="stopped", duration_s=75.4, inputs=["sensors", "audio"], kept=False,
                                                 marks=[{"t_s": 12.5, "text": "throttle open"}], started="2026-12-01T10:00:00Z")}
        self.recording: str | None = None
        self.t0 = 0.0
        self.failed = False
        self.series = {"20261201-120000": dict(name="battery discharge", state="done", ended_by="stopped", duration_s=441, every_s=10, on_change=False, kept=False,
                                               pictures=len(PICTURES), started="2026-12-01T12:00:00Z", bytes=len(SERIES_FILES["pictures.mjpeg"]))}
        self.taking: str | None = None

    def run_series(self, action: str, a: dict) -> list:
        sid = a.get("series") or self.taking or max(self.series, default="")
        if action == "series_list":
            return [{"type": "json", "data": {"running": self.taking, "series": [dict(self.series[s], series=s) for s in sorted(self.series, reverse=True)], "bytes": 30000, "bytes_limit": 2_000_000_000}}]
        if action == "series_start":
            self.taking = sid = "20261201-130000"
            self.series[sid] = dict(name=a.get("name", ""), state="recording", every_s=a["every_s"], on_change=a.get("on_change", False), crop=a.get("crop"), kept=False,
                                    pictures=1, started="2026-12-01T13:00:00Z", duration_s=0, bytes=len(PICTURES[0]))
            return [image(PICTURES[0]), {"type": "json", "data": dict(self.series[sid], series=sid)}]
        if action == "clip_record":
            sid = "20261201-140000"
            self.series[sid] = dict(name=a.get("name", ""), state="done", video=True, fps=239.8, every_s=None, kept=False, pictures=45, started="2026-12-01T14:00:00Z", duration_s=0.19, bytes=5000)
            return [image(PICTURES[0]), {"type": "json", "data": dict(self.series[sid], series=sid)}]
        if action == "long_exposure":
            if a["seconds"] > 60 and a.get("confirm_seconds") != a["seconds"]:
                return [{"type": "json", "data": {"started": False}}]
            self.taking = sid = "20261201-150000"
            self.series[sid] = dict(name=a.get("name", ""), state="recording", every_s=10, on_change=False, long={"seconds": a["seconds"], "combine": a["combine"], "frames": 9, "light_s": 90}, kept=False,
                                    pictures=2, started="2026-12-01T15:00:00Z", duration_s=95, bytes=len(PICTURES[0]))
            return [image(PICTURES[0]), {"type": "json", "data": dict(self.series[sid], series=sid)}]
        if action == "series_stop":
            self.series[sid].update(state="done", ended_by="stopped")
            self.taking = None
        elif action == "series_info":
            return [{"type": "json", "data": dict(self.series[sid], series=sid)}]
        elif action == "series_sheet":
            all_n = [n for n in range(1, self.series[sid]["pictures"] + 1) if a.get("from_n", 1) <= n <= a.get("to_n", 10**6)]
            k = min(a.get("count", 20), len(all_n))
            shown = all_n if len(all_n) <= k else [all_n[round(i * (len(all_n) - 1) / (k - 1))] for i in range(k)]
            cols = min(4, k)
            w, h = cols * 100, -(-k // cols) * 80
            return [image(png(w, h, 100)), {"type": "json", "data": {"series": sid, "pictures": self.series[sid]["pictures"], "columns": cols, "width": w, "height": h, "cell_width": 100, "cell_height": 80,
                                                                     "shown": [{"n": n, "t_s": round((n - 1) / 240, 5) if self.series[sid].get("video") else (n - 1) * 10} for n in shown]}}]
        elif action == "series_picture":
            return [image(PICTURES[a["n"] - 1]), {"type": "json", "data": {"n": a["n"], "t_s": (a["n"] - 1) * 10}}]
        elif action == "series_keep":
            self.series[sid]["kept"] = a.get("keep", True)
        elif action == "series_delete":
            del self.series[sid]
        elif action == "series_read":
            data, off = SERIES_FILES[a["file"]], a.get("offset", 0)
            piece = data[off:off + a.get("length", PIECE)]
            return [{"type": "data", "mime_type": "application/octet-stream", "data": piece}, {"type": "json", "data": {"offset": off, "bytes": len(piece), "size": len(data)}}]
        return [{"type": "text", "text": "ok"}]

    def short(self, sid: str) -> dict:
        s = dict(self.sessions[sid], session=sid, bytes=sum(map(len, FILES.values())))
        s["marks"] = len(s["marks"])
        if sid == self.recording:
            s["duration_s"] = round(time.time() - self.t0, 1)
        return s

    def run(self, action: str, a: dict) -> list:
        if action == "scan":
            return [{"type": "json", "data": {"count": 2, "devices": [{"address": "A4:C1:38:00:00:01", "name": "Thermo 1", "type": "le", "rssi": -60, "seen": True},
                                                                       {"address": "98:D3:31:00:00:02", "name": "HC-05", "type": "classic", "rssi": -70, "seen": True}]}}]
        if action == "record_audio":
            two = a.get("channels") == 2
            return [{"type": "json", "data": {"rms_dbfs": -20, "peak_dbfs": -10, **({"channels": 2, "stereo": {"verdict": "two different channels"}} if two else {})}}]
        if action == "capture":
            return [image(PICTURES[0]), {"type": "json", "data": {"width": 64, "height": 36, "exposure_ms": a.get("exposure_ms", 10), "iso": a.get("iso", 400)}}]
        if action.startswith("series_") or action in ("clip_record", "long_exposure"):
            return self.run_series(action, a)
        sid = a.get("session") or self.recording or max(self.sessions, default="")
        if action == "session_list":
            return [{"type": "json", "data": {"recording": self.recording, "sessions": [self.short(s) for s in sorted(self.sessions, reverse=True)], "bytes": len(AUDIO), "bytes_limit": 2_000_000_000}}]
        if action == "session_start":
            self.recording, self.t0 = "20261201-110000", time.time()
            self.sessions[self.recording] = dict(name=a.get("name", ""), state="recording", inputs=[k for k in ("sensors", "audio", "signal") if a.get(k)], kept=False, marks=[], started="2026-12-01T11:00:00Z", duration_s=0)
        elif action == "session_mark":
            self.sessions[self.recording]["marks"].append({"t_s": round(time.time() - self.t0, 2), "text": a.get("text", "")})
        elif action == "session_stop":
            self.sessions[self.recording].update(state="done", ended_by="stopped", duration_s=round(time.time() - self.t0, 1))
            self.recording = None
        elif action == "session_info":
            return [{"type": "json", "data": dict(self.sessions[sid], session=sid, files=[{"name": n, "bytes": len(b)} for n, b in FILES.items()])}]
        elif action == "session_keep":
            self.sessions[sid]["kept"] = a.get("keep", True)
        elif action == "session_delete":
            del self.sessions[sid]
        elif action == "session_read":
            data, off = FILES[a["file"]], a.get("offset", 0)
            if off and not self.failed:
                self.failed = True
                raise RuntimeError("the phone was away for a moment")
            piece = data[off:off + a.get("length", PIECE)]
            return [{"type": "data", "mime_type": "application/octet-stream", "data": piece}, {"type": "json", "data": {"offset": off, "bytes": len(piece), "size": len(data)}}]
        return [{"type": "text", "text": "ok"}]


def main(url: str, device: str, key: str) -> None:
    phone = Phone()
    with connect(f"{url}/device/connect?device_id={device}", proxy=None) as c:
        c.send(json.dumps({"type": "hello", "protocol": 1, "device_id": device, "agent_version": "session-standin", "key": key, "manifest": MANIFEST}))
        step = json.loads(c.recv())["chunk_bytes"]
        while True:
            try:
                m = json.loads(c.recv(timeout=20))
            except TimeoutError:
                c.send(json.dumps({"type": "ping"}))
                continue
            if m.get("type") != "request":
                continue
            head = {"type": "response", "id": m["id"], "ok": True}
            try:
                content = phone.run(m["action"], m.get("args") or {})
            except Exception as e:  # noqa: BLE001
                c.send(json.dumps(dict(head, ok=False, error=str(e), content=[])))
                continue
            raw = next((i for i in content if i["type"] == "data"), None)
            if raw is None:
                c.send(json.dumps(dict(head, content=content)))
                continue
            blob = raw.pop("data")
            raw["chunked"] = True
            n = max(1, -(-len(blob) // step))
            c.send(json.dumps(dict(head, content=content, chunks=n)))
            for i in range(n):
                c.send(json.dumps({"type": "chunk", "id": m["id"], "seq": i, "data_b64": base64.b64encode(blob[i * step:(i + 1) * step]).decode()}))


if __name__ == "__main__":
    main(*sys.argv[1:4])
