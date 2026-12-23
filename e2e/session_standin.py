"""A stand-in for a phone's session recordings (trait session/1, docs/SESSIONS.md) for the browser check:
the actions the dashboard's Sessions card uses, with one finished session. Its session_read fails once in
the middle of the sound file, as when a phone changes its network."""
import base64
import json
import sys
import time

from websockets.sync.client import connect

PIECE = 1 << 20
AUDIO = bytes((i * 31 + (i >> 8)) & 255 for i in range(PIECE + 5000))
FILES = {"audio.wav": AUDIO, "session.json": b"{}"}


def act(name: str, props: dict | None = None, **extra) -> dict:
    return {"name": name, "description": name, "mutating": False, "category": "sessions", "ui": {"group": "Sessions"},
            "input_schema": {"type": "object", "properties": props or {}}, **extra}


TEXT, FLAG, INT = {"type": "string"}, {"type": "boolean"}, {"type": "integer"}
MANIFEST = {
    "vendor": "benchlink", "model": "Session stand-in", "kind": "phone", "description": "", "supports_scpi": False,
    "traits": ["session/1"], "outputs": False,
    "actions": [
        act("session_start", {"name": TEXT, "sensors": FLAG, "audio": FLAG}, mutating=True, uses={"sensors": "sensors", "audio": "microphone"}),
        act("session_mark", {"text": TEXT}, mutating=True), act("session_stop", mutating=True), act("session_list"),
        act("session_info", {"session": TEXT}), act("session_sensors", {"session": TEXT}),
        act("session_keep", {"session": TEXT, "keep": FLAG}, mutating=True),
        act("session_delete", {"session": TEXT}, mutating=True, access="dashboard", confirm=True),
        act("session_read", {"session": TEXT, "file": TEXT, "offset": INT, "length": INT}, access="dashboard"),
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

    def short(self, sid: str) -> dict:
        s = dict(self.sessions[sid], session=sid, bytes=sum(map(len, FILES.values())))
        s["marks"] = len(s["marks"])
        if sid == self.recording:
            s["duration_s"] = round(time.time() - self.t0, 1)
        return s

    def run(self, action: str, a: dict) -> list:
        sid = a.get("session") or self.recording or max(self.sessions, default="")
        if action == "session_list":
            return [{"type": "json", "data": {"recording": self.recording, "sessions": [self.short(s) for s in sorted(self.sessions, reverse=True)], "bytes": len(AUDIO), "bytes_limit": 2_000_000_000}}]
        if action == "session_start":
            self.recording, self.t0 = "20261201-110000", time.time()
            self.sessions[self.recording] = dict(name=a.get("name", ""), state="recording", inputs=[k for k in ("sensors", "audio") if a.get(k)], kept=False, marks=[], started="2026-12-01T11:00:00Z", duration_s=0)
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
