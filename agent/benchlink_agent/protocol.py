"""benchlink protocol v1 helpers (see docs/PROTOCOL.md)."""

from __future__ import annotations

import base64
import json
import math
import random
import re
from typing import Any

PROTOCOL_VERSION = 1
PING_FRAME = '{"type":"ping"}'
PONG_FRAME = '{"type":"pong"}'
DEFAULT_CHUNK_BYTES = 49152
DEFAULT_MAX_FRAME_BYTES = 262144
DEFAULT_PING_INTERVAL_S = 20
DEFAULT_OFFLINE_AFTER_S = 60

DEVICE_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
ACTION_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{0,63}$")

# close codes
CLOSE_NORMAL = 1000
CLOSE_PROTOCOL = 4400
CLOSE_UNAUTHORIZED = 4401
CLOSE_REVOKED = 4403
CLOSE_TIMEOUT = 4408
CLOSE_REPLACED = 4409
CLOSE_TOO_LARGE = 4413
SLOW_RETRY_CODES = {CLOSE_UNAUTHORIZED, CLOSE_REVOKED, CLOSE_REPLACED}
CLOSE_TEXT = {
    CLOSE_NORMAL: "disconnected",
    CLOSE_PROTOCOL: "protocol error",
    CLOSE_UNAUTHORIZED: "key rejected: wrong or revoked key, or the device was deleted (dashboard: Manage → New key)",
    CLOSE_REVOKED: "key revoked",
    CLOSE_TIMEOUT: "timed out",
    CLOSE_REPLACED: "replaced by another connection with the same device id",
    CLOSE_TOO_LARGE: "message too large",
}


def _finite(v: Any) -> Any:
    if isinstance(v, float) and not math.isfinite(v):
        return None
    if isinstance(v, dict):
        return {k: _finite(x) for k, x in v.items()}
    if isinstance(v, (list, tuple)):
        return [_finite(x) for x in v]
    return v


def dumps(msg: Any) -> str:
    """Compact JSON. NaN and infinities become null: the hub's JSON.parse refuses them."""
    try:
        return json.dumps(msg, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
    except ValueError:
        return json.dumps(_finite(msg), separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def parse(frame: str | bytes) -> dict:
    if isinstance(frame, bytes):
        raise ValueError("binary frames are not used in protocol v1")
    msg = json.loads(frame)
    if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
        raise ValueError("message must be a JSON object with a string 'type'")
    return msg


# -- content helpers --------------------------------------------------------------------------
def text(t: str) -> dict:
    return {"type": "text", "text": t}


def json_content(data: Any) -> dict:
    return {"type": "json", "data": data}


def image(data: bytes, mime_type: str = "image/png") -> dict:
    return {"type": "image", "mime_type": mime_type, "data": base64.b64encode(data).decode("ascii")}


def audio(data: bytes, mime_type: str = "audio/wav") -> dict:
    """A recording, e.g. a WAV file (PROTOCOL.md section 3.5)."""
    return {"type": "audio", "mime_type": mime_type, "data": base64.b64encode(data).decode("ascii")}


def file(name: str, data: bytes, mime_type: str = "application/octet-stream") -> dict:
    """A whole file with its name, e.g. a CSV (PROTOCOL.md section 3.5)."""
    return {"type": "file", "name": name, "mime_type": mime_type, "data": base64.b64encode(data).decode("ascii")}


def sniff_image_mime(data: bytes) -> str | None:
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith(b"BM"):
        return "image/bmp"
    return None


# -- messages ---------------------------------------------------------------------------------
def hello(device_id: str, agent_version: str, manifest: dict, key: str | None = None, features: list[str] | None = None) -> dict:
    msg = {
        "type": "hello",
        "protocol": PROTOCOL_VERSION,
        "device_id": device_id,
        "agent_version": agent_version,
        "manifest": manifest,
    }
    if key:
        msg["key"] = key
    if features:
        msg["features"] = list(features)  # optional hub messages this device understands (PROTOCOL.md 3.1)
    return msg


EVENT_LEVELS = ("info", "warning", "alarm")


def event(name: str, data: Any = None, level: str = "info", clears: list[str] | None = None) -> dict:
    """An event message (PROTOCOL.md section 3.9). Hubs without levels ignore the field. clears:
    names of earlier events this one resolves (e.g. protection_reset clears protection_tripped)."""
    if level not in EVENT_LEVELS:
        raise ValueError(f"event level must be one of {EVENT_LEVELS}")
    msg = {"type": "event", "name": name, "data": data, "level": level}
    if clears:
        msg["clears"] = list(clears)
    return msg


def telemetry(samples: list[tuple[float, dict]]) -> dict:
    """A telemetry message (PROTOCOL.md section 3.10): samples as (unix_time_s, {channel: value})."""
    if len(samples) == 1:
        t, values = samples[0]
        return {"type": "telemetry", "t": round(t, 3), "values": values}
    return {"type": "telemetry", "samples": [{"t": round(t, 3), "values": v} for t, v in samples]}


def telemetry_frames(samples: list[tuple[float, dict]], max_bytes: int) -> list[str]:
    """Serialized telemetry messages, each at most max_bytes (UTF-8): the samples are split by
    size, not count, so many or long channel names cannot exceed the hub's frame limit."""
    overhead = len(dumps({"type": "telemetry", "samples": []}).encode())
    frames: list[str] = []
    chunk: list[tuple[float, dict]] = []
    size = overhead
    for t, values in samples:
        n = len(dumps({"t": round(t, 3), "values": values}).encode()) + 1  # + separating comma
        if n + overhead > max_bytes:
            raise ValueError(f"one telemetry sample is larger than {max_bytes} bytes")
        if chunk and size + n > max_bytes:
            frames.append(dumps(telemetry(chunk)))
            chunk, size = [], overhead
        chunk.append((t, values))
        size += n
    if chunk:
        frames.append(dumps(telemetry(chunk)))
    return frames


def manifest(m: dict) -> dict:
    """A changed manifest on the open connection (PROTOCOL.md section 3.13)."""
    return {"type": "manifest", "manifest": m}


def error(code: str, message: str, id: str | None = None) -> dict:
    msg = {"type": "error", "code": code, "message": message}
    if id is not None:
        msg["id"] = id
    return msg


def _item_payload(item: dict) -> bytes:
    t = item.get("type")
    if t in ("image", "audio", "file"):
        return base64.b64decode(item["data"])
    if t == "text":
        return item["text"].encode("utf-8")
    if t == "json":
        return dumps(item["data"]).encode("utf-8")  # NaN -> null, as everywhere
    raise ValueError(f"cannot chunk content type {t!r}")


def response_frames(
    id: str,
    ok: bool,
    content: list[dict] | None = None,
    error: str | None = None,
    chunk_bytes: int = DEFAULT_CHUNK_BYTES,
    max_frame_bytes: int = DEFAULT_MAX_FRAME_BYTES,
) -> list[str]:
    """Build the frames for a response, chunking the largest content item if needed."""
    msg: dict = {"type": "response", "id": id, "ok": ok, "content": content or []}
    if error is not None:
        msg["error"] = error
    frame = dumps(msg)
    limit = max_frame_bytes - 1024  # safety margin
    if len(frame.encode("utf-8")) <= limit:
        return [frame]

    items = list(msg["content"])
    sizes = [len(dumps(it)) for it in items]
    big = max(range(len(items)), key=sizes.__getitem__)
    payload = _item_payload(items[big])
    marker = {k: v for k, v in items[big].items() if k not in ("data", "text")}
    marker["chunked"] = True
    items[big] = marker
    n = max(1, -(-len(payload) // chunk_bytes))
    head = dict(msg, content=items, chunks=n)
    head_frame = dumps(head)
    if len(head_frame.encode("utf-8")) > limit:
        raise ValueError("response too large even after chunking one item; return less content")
    frames = [head_frame]
    for seq in range(n):
        part = payload[seq * chunk_bytes : (seq + 1) * chunk_bytes]
        frames.append(
            dumps({"type": "chunk", "id": id, "seq": seq, "data_b64": base64.b64encode(part).decode("ascii")})
        )
    return frames


def reassemble(head: dict, chunks: list[dict]) -> dict:
    """Reference implementation of the hub's reassembly (used in tests)."""
    n = head["chunks"]
    by_seq = {c["seq"]: c for c in chunks}
    if sorted(by_seq) != list(range(n)):
        raise ValueError("missing or duplicate chunks")
    payload = b"".join(base64.b64decode(by_seq[i]["data_b64"]) for i in range(n))
    content = []
    for item in head["content"]:
        if item.get("chunked"):
            item = {k: v for k, v in item.items() if k != "chunked"}
            if item["type"] in ("image", "audio", "file"):
                item["data"] = base64.b64encode(payload).decode("ascii")
            elif item["type"] == "text":
                item["text"] = payload.decode("utf-8")
            elif item["type"] == "json":
                item["data"] = json.loads(payload.decode("utf-8"))
        content.append(item)
    out = {k: v for k, v in head.items() if k != "chunks"}
    out["content"] = content
    return out


# -- args validation (small JSON-schema subset) ------------------------------------------------
_TYPES = {
    "string": str,
    "integer": int,
    "number": (int, float),
    "boolean": bool,
    "object": dict,
    "array": list,
}


def validate_args(args: Any, schema: dict) -> dict:
    """Validate and apply defaults for a flat object schema. Raises ValueError."""
    if args is None:
        args = {}
    if not isinstance(args, dict):
        raise ValueError("args must be an object")
    props = schema.get("properties", {})
    for name in schema.get("required", []):
        if name not in args:
            raise ValueError(f"missing required argument '{name}'")
    if schema.get("additionalProperties") is False:
        extra = set(args) - set(props)
        if extra:
            raise ValueError(f"unknown argument(s): {', '.join(sorted(extra))}")
    out = dict(args)
    for name, spec in props.items():
        if name not in out:
            if "default" in spec:
                out[name] = spec["default"]
            continue
        val = out[name]
        typ = spec.get("type")
        if typ:
            py = _TYPES[typ]
            if isinstance(val, bool) and typ in ("integer", "number"):
                raise ValueError(f"argument '{name}' must be {typ}")
            if typ == "integer" and isinstance(val, float) and val.is_integer():
                val = out[name] = int(val)
            if not isinstance(val, py):
                raise ValueError(f"argument '{name}' must be {typ}")
        if "enum" in spec:
            choices = spec["enum"]
            if isinstance(val, str):
                match = [c for c in choices if isinstance(c, str) and c.upper() == val.upper()]
                if match:
                    val = out[name] = match[0]
            if val not in choices:
                raise ValueError(f"argument '{name}' must be one of {choices}")
        if "minimum" in spec and val < spec["minimum"]:
            raise ValueError(f"argument '{name}' must be >= {spec['minimum']}")
        if "maximum" in spec and val > spec["maximum"]:
            raise ValueError(f"argument '{name}' must be <= {spec['maximum']}")
        if "maxLength" in spec and isinstance(val, str) and len(val) > spec["maxLength"]:
            raise ValueError(f"argument '{name}' is too long")
    return out


# -- reconnect backoff ------------------------------------------------------------------------
def backoff_delay(attempt: int, close_code: int | None = None, rng=random.random) -> float:
    if close_code in SLOW_RETRY_CODES:
        return 60.0
    base = min(60.0, 1.0 * (2 ** min(attempt, 10)))
    return base * (0.5 + 0.5 * rng())
