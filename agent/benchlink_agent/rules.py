"""The hub's message rules (PROTOCOL.md), in Python, for the device test tool.

These functions do what the hub does with a device's messages (worker/src/protocol.ts): reject
what the hub rejects, normalize like the hub, and in addition collect *findings* the hub accepts
silently (an ignored trait, a missing description, ...). Both sides are checked against the same
test cases in `protocol/cases/`, so they cannot drift apart unnoticed.

A finding is `(severity, text)` with severity "fail" (breaks a "must" of PROTOCOL.md) or "note"
(a "should", or something the hub quietly ignores).
"""

from __future__ import annotations

import base64
import json
import math
import re
from typing import Any
from urllib.parse import urlsplit

DEVICE_ID_RE = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}")
ACTION_NAME_RE = re.compile(r"[a-z][a-z0-9_]{0,63}")
TRAIT_RE = re.compile(r"[a-z][a-z0-9_]{0,40}/[0-9]{1,3}")
CHANNEL_RE = re.compile(r"[A-Za-z0-9_.:-]{1,64}")
CATEGORY_RE = re.compile(r"[a-z][a-z0-9_]{0,31}")
ACCESS_LEVELS = ("normal", "explicit", "dashboard", "none")
EVENT_LEVELS = ("info", "warning", "alarm")
SCHEMA_TYPES = ("string", "integer", "number", "boolean", "object", "array", "null")

MAX_MANIFEST_BYTES = 64 * 1024
MAX_TELEMETRY_CHANNELS = 32
MAX_TELEMETRY_SAMPLES = 600
MAX_EVENT_BYTES = 8 * 1024
MAX_FRAME_BYTES = 256 * 1024
MAX_REASSEMBLED_BYTES = 16 * 1024 * 1024  # a chunked answer, put together (PROTOCOL.md 3.6)
IMAGE_MIME_TYPES = ("image/png", "image/jpeg")
# the audio types the hub passes on (worker/src/protocol.ts AUDIO_TYPES)
AUDIO_MIME_TYPES = {"audio/wav", "audio/mpeg", "audio/ogg", "audio/webm", "audio/mp4", "audio/aac", "audio/flac"}

Finding = tuple[str, str]


class RuleError(Exception):
    """The hub would reject this (error code as in PROTOCOL.md 3.3)."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def is_finite_number(v: Any) -> bool:
    """A JSON number the hub's JSON.parse keeps finite: not a bool, not NaN, and an integer that
    fits a double (10**400 parses to Infinity there; math.isfinite would raise on it)."""
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        return False
    try:
        return math.isfinite(float(v))
    except OverflowError:
        return False


def _str(v: Any, limit: int = 1000) -> str:
    return v[:limit] if isinstance(v, str) else ""


def _json_size(v: Any) -> int:
    """UTF-8 size of the compact JSON, as the hub measures it. A lone surrogate (from an escaped
    "\\ud800") counts as its 6-character escape, as JSON.stringify writes it."""
    return len(json.dumps(v, separators=(",", ":"), ensure_ascii=False).encode("utf-8", "backslashreplace"))


def _full(rx: re.Pattern, v: Any) -> bool:
    return isinstance(v, str) and rx.fullmatch(v) is not None


# -- manifest (PROTOCOL.md 3.1) ----------------------------------------------------------------


def normalize_access(v: Any) -> str:
    if v is None or v == "any":
        return "normal"
    return v if v in ACCESS_LEVELS else "dashboard"


def _sanitize_ui(raw: Any) -> dict | None:
    if not isinstance(raw, dict):
        return None
    out: dict = {}
    for key, limit in (("group", 50), ("widget", 20), ("unit", 20), ("label", 100)):
        if isinstance(raw.get(key), str) and raw[key]:
            out[key] = raw[key][:limit]
    order = raw.get("order")
    if is_finite_number(order):
        out["order"] = order
    return out or None


def _local_url(v: Any) -> str | None:
    """A plain http or https address without a user name or password (localUrl() in worker/src/protocol.ts)."""
    if not isinstance(v, str) or len(v) > 200 or not re.match(r"https?://[^\s/]", v, re.I):
        return None
    try:
        u = urlsplit(v)
        u.port  # noqa: B018 - raises for an invalid port
    except ValueError:
        return None
    if not u.hostname or u.username is not None or u.password is not None:
        return None
    return u._replace(scheme=u.scheme.lower(), path=u.path or "/").geturl()


def validate_manifest(raw: Any) -> tuple[dict, list[Finding]]:
    """Validate and normalize like the hub. Raises RuleError where the hub refuses the hello;
    returns (manifest as the hub stores it, findings)."""
    findings: list[Finding] = []
    if not isinstance(raw, dict):
        raise RuleError("bad_message", "manifest must be an object")
    size = _json_size(raw)
    if size > MAX_MANIFEST_BYTES:
        raise RuleError("too_large", f"manifest is {size} bytes (max {MAX_MANIFEST_BYTES})")
    if not isinstance(raw.get("actions"), list):
        raise RuleError("bad_message", "manifest.actions must be an array")
    seen: set[str] = set()
    actions: list[dict] = []
    for a in raw["actions"]:
        if not isinstance(a, dict):
            raise RuleError("bad_message", "manifest action must be an object")
        name = a.get("name") if isinstance(a.get("name"), str) else ""
        if not _full(ACTION_NAME_RE, name):
            raise RuleError("bad_message", f"invalid action name {json.dumps(a.get('name'))}")
        if name in seen:
            raise RuleError("bad_message", f"duplicate action {name}")
        seen.add(name)
        if name == "scpi":
            findings.append(("note", "'scpi' is listed in actions; the hub ignores that entry and offers scpi when supports_scpi is true"))
            continue
        findings.extend(_check_action(a))
        schema = a.get("input_schema") if isinstance(a.get("input_schema"), dict) else {"type": "object"}
        spec: dict = {"name": name, "description": _str(a.get("description"), 2000), "input_schema": schema, "mutating": a.get("mutating") is True}
        access = "normal" if name == "emergency_stop" else normalize_access(a.get("access"))
        if access != "normal":
            spec["access"] = access
        lo = a.get("access_min")
        if name != "emergency_stop" and lo in ACCESS_LEVELS and ACCESS_LEVELS.index(lo) < ACCESS_LEVELS.index(access):
            spec["access_min"] = lo
        if a.get("confirm") is True:
            spec["confirm"] = True
        if a.get("history") is True:
            spec["history"] = True
        if a.get("concurrent") is True and name != "emergency_stop":
            spec["concurrent"] = True
        if a.get("advanced") is True and name != "emergency_stop":
            spec["advanced"] = True
        cat = a.get("category")
        if name != "emergency_stop" and isinstance(cat, str) and _full(CATEGORY_RE, cat):
            spec["category"] = cat
        ui = _sanitize_ui(a.get("ui"))
        if ui:
            spec["ui"] = ui
        actions.append(spec)
    # the check must exist and change nothing: the hub leaves out anything else
    checks = {a["name"]: a.get("check_action") for a in raw["actions"] if isinstance(a, dict)}
    reading = {a["name"] for a in actions if not a["mutating"]}
    for spec in actions:
        check = checks.get(spec["name"])
        if check is None:
            continue
        if spec["name"] != "emergency_stop" and isinstance(check, str) and check != spec["name"] and check in reading:
            spec["check_action"] = check
        else:
            findings.append(("note", f"{spec['name']}: check_action {check!r} is not another action that only reads; the hub ignores it"))
    for spec in actions:
        props = spec["input_schema"].get("properties")
        for arg, p in props.items() if isinstance(props, dict) else ():
            ui = p.get("ui") if isinstance(p, dict) else None
            if not isinstance(ui, dict) or "options_from" not in ui:
                continue
            src = ui["options_from"]
            if not isinstance(src, dict) or not isinstance(src.get("action"), str) or src["action"] not in reading:
                findings.append(("note", f"{spec['name']}.{arg}: options_from does not name an action that only reads; the dashboard shows a text field"))
    if "emergency_stop" not in seen:
        raise RuleError("bad_message", "manifest must include the action 'emergency_stop'")
    manifest: dict = {
        "vendor": _str(raw.get("vendor"), 100),
        "model": _str(raw.get("model"), 100),
        "kind": _str(raw.get("kind"), 50) or "generic",
        "description": _str(raw.get("description"), 2000),
        "supports_scpi": raw.get("supports_scpi") is True,
        "actions": actions,
    }
    for key, limit in (("vendor", 100), ("model", 100), ("kind", 50), ("description", 2000)):
        v = raw.get(key)
        if v is not None and not isinstance(v, str):
            findings.append(("note", f"manifest.{key} is not a string; the hub uses an empty value"))
        elif isinstance(v, str) and len(v) > limit:
            findings.append(("note", f"manifest.{key} is longer than {limit} characters; the hub cuts it"))
    if not manifest["description"]:
        findings.append(("note", "manifest.description is empty; Claude sees it to understand the device"))

    local = raw.get("local_url")
    if local is not None:
        url = _local_url(local)
        if url:
            manifest["local_url"] = url
        else:
            findings.append(("note", "manifest.local_url is ignored by the hub: it must be an http or https address of at most 200 characters, without a user name"))

    traits = raw.get("traits")
    if traits is not None:
        if not isinstance(traits, list):
            findings.append(("note", "manifest.traits is not an array; the hub ignores it"))
        else:
            kept = [t for t in traits if _full(TRAIT_RE, t)][:32]
            bad = [t for t in traits if not _full(TRAIT_RE, t)]
            if bad:
                findings.append(("note", f"traits ignored by the hub (format name/version): {json.dumps(bad)}"))
            if kept:
                manifest["traits"] = list(dict.fromkeys(kept))

    tel = raw.get("telemetry")
    if tel is not None:
        if not isinstance(tel, list):
            findings.append(("note", "manifest.telemetry is not an array; the hub ignores it"))
        else:
            if len(tel) > MAX_TELEMETRY_CHANNELS:
                findings.append(("note", f"{len(tel)} telemetry channels declared; the hub keeps the first {MAX_TELEMETRY_CHANNELS}"))
            chans = []
            for c in tel[:MAX_TELEMETRY_CHANNELS]:
                if not isinstance(c, dict) or not _full(CHANNEL_RE, c.get("name")):
                    findings.append(("note", f"telemetry channel ignored by the hub: {json.dumps(c)[:80]}"))
                    continue
                out = {"name": c["name"]}
                if isinstance(c.get("unit"), str) and c["unit"]:
                    out["unit"] = c["unit"][:20]
                if isinstance(c.get("label"), str) and c["label"]:
                    out["label"] = c["label"][:100]
                chans.append(out)
            if chans:
                manifest["telemetry"] = chans
    return manifest, findings


def _check_action(a: dict) -> list[Finding]:
    """Findings for one action the hub accepts."""
    name = a["name"]
    out: list[Finding] = []
    if name == "emergency_stop":
        if a.get("mutating") is not True:
            out.append(("fail", "emergency_stop must be listed with mutating: true (PROTOCOL.md 3.1)"))
        if a.get("access") not in (None, "normal", "any"):
            out.append(("note", f"emergency_stop has access {json.dumps(a.get('access'))}; the hub always treats it as normal"))
    elif "access" in a and a["access"] not in ACCESS_LEVELS and a["access"] != "any":
        out.append(("note", f"action '{name}': unknown access {json.dumps(a['access'])}, the hub treats it as dashboard"))
    if "access_min" in a:
        lo, access = a["access_min"], "normal" if name == "emergency_stop" else normalize_access(a.get("access"))
        if name == "emergency_stop":
            out.append(("note", "emergency_stop has access_min; it is always normal, the hub ignores it"))
        elif lo not in ACCESS_LEVELS:
            out.append(("note", f"action '{name}': unknown access_min {json.dumps(lo)}, the hub ignores it"))
        elif ACCESS_LEVELS.index(lo) >= ACCESS_LEVELS.index(access):
            out.append(("note", f"action '{name}': access_min {json.dumps(lo)} is not looser than its access {json.dumps(access)}; the hub ignores it"))
    if "mutating" in a and not isinstance(a["mutating"], bool):
        out.append(("note", f"action '{name}': mutating is not a boolean; the hub treats it as false"))
    elif "mutating" not in a and name != "emergency_stop":
        out.append(("note", f"action '{name}': mutating is missing; the hub treats it as false (read-only)"))
    if not _str(a.get("description")):
        out.append(("note", f"action '{name}' has no description; Claude sees it to choose actions"))
    schema = a.get("input_schema")
    if schema is None:
        out.append(("note", f"action '{name}' has no input_schema; the hub assumes {{\"type\": \"object\"}}"))
    elif not isinstance(schema, dict):
        out.append(("note", f"action '{name}': input_schema is not an object; the hub assumes {{\"type\": \"object\"}}"))
    else:
        out.extend(_check_schema(name, schema))
    return out


def _check_schema(name: str, schema: dict) -> list[Finding]:
    out: list[Finding] = []
    if schema.get("type") not in (None, "object"):
        out.append(("note", f"action '{name}': input_schema type is {json.dumps(schema.get('type'))}; args are always an object"))
    props = schema.get("properties", {})
    if not isinstance(props, dict):
        return out + [("note", f"action '{name}': input_schema.properties is not an object")]
    req = schema.get("required", [])
    if not isinstance(req, list) or not all(isinstance(r, str) for r in req):
        out.append(("note", f"action '{name}': input_schema.required is not a list of names"))
    else:
        missing = [r for r in req if r not in props]
        if missing:
            out.append(("note", f"action '{name}': required argument(s) {missing} are not in properties"))
    for arg, spec in props.items():
        if not isinstance(spec, dict):
            out.append(("note", f"action '{name}': schema of argument '{arg}' is not an object"))
            continue
        t = spec.get("type")
        if t is not None and t not in SCHEMA_TYPES:
            out.append(("note", f"action '{name}': argument '{arg}' has type {json.dumps(t)}, which the hub does not check"))
        ui = spec.get("ui")
        if isinstance(ui, dict) and ui.get("widget") == "slider" and not ("minimum" in spec and "maximum" in spec):
            out.append(("note", f"action '{name}': argument '{arg}' asks for a slider but has no minimum and maximum"))
    return out


def required_args(spec: dict) -> list[str]:
    req = spec.get("input_schema", {}).get("required", [])
    return [r for r in req if isinstance(r, str)] if isinstance(req, list) else []


# -- telemetry (PROTOCOL.md 3.10) --------------------------------------------------------------


def _sample_values(raw: Any) -> dict:
    if not isinstance(raw, dict):
        raise RuleError("bad_message", "telemetry values must be an object")
    out: dict = {}
    for n, (k, v) in enumerate(raw.items(), 1):
        if not _full(CHANNEL_RE, k):
            raise RuleError("bad_message", f"invalid telemetry channel name {json.dumps(k)}")
        if n > MAX_TELEMETRY_CHANNELS:
            raise RuleError("too_large", f"more than {MAX_TELEMETRY_CHANNELS} telemetry channels")
        if isinstance(v, bool):
            out[k] = 1 if v else 0
        elif v is None or is_finite_number(v):
            out[k] = v
        else:
            raise RuleError("bad_message", f"telemetry value of '{k}' must be a number, boolean or null")
    return out


def _is_num(v: Any) -> bool:
    return is_finite_number(v)


def parse_telemetry(msg: dict, now_s: float) -> list[tuple[float, dict]]:
    """Samples as (Unix seconds, values), sorted by time, like the hub (without its clock fix)."""
    samples = msg.get("samples")
    if isinstance(samples, list):
        if len(samples) > MAX_TELEMETRY_SAMPLES:
            raise RuleError("too_large", f"more than {MAX_TELEMETRY_SAMPLES} samples in one message")
        out = []
        for s in samples:
            if not isinstance(s, dict):
                raise RuleError("bad_message", "telemetry sample must be an object")
            if not _is_num(s.get("t")):
                raise RuleError("bad_message", "every sample in a batch needs a numeric t (Unix seconds)")
            out.append((float(s["t"]), _sample_values(s.get("values"))))
    else:
        t = float(msg["t"]) if _is_num(msg.get("t")) else now_s
        out = [(t, _sample_values(msg.get("values")))]
    out.sort(key=lambda s: s[0])
    return out


# -- events (PROTOCOL.md 3.9) ------------------------------------------------------------------


def check_event(msg: dict) -> list[Finding]:
    name = msg.get("name")
    if not isinstance(name, str) or not name:
        return [("fail", "event without a name (the hub answers it with an error)")]
    out: list[Finding] = []
    if len(name) > 64:
        out.append(("note", f"event name '{name[:20]}…' is longer than 64 characters; the hub cuts it"))
    level = msg.get("level")
    if level is not None and level not in EVENT_LEVELS:
        out.append(("note", f"event '{name}': unknown level {json.dumps(level)}, the hub shows it as info"))
    if _json_size(msg.get("data")) > MAX_EVENT_BYTES:
        out.append(("note", f"event '{name}': data is larger than 8 KiB; the hub replaces it with {{\"truncated\": true}}"))
    return out


# -- responses (PROTOCOL.md 3.5) ---------------------------------------------------------------


def check_content(items: Any, chunked_ok: bool = False) -> list[Finding]:
    """Findings for a response's content array (after chunk reassembly unless chunked_ok)."""
    if items is None:
        return []
    if not isinstance(items, list):
        return [("fail", "response content must be an array")]
    out: list[Finding] = []
    for i, it in enumerate(items):
        where = f"content[{i}]"
        if not isinstance(it, dict):
            out.append(("fail", f"{where} is not an object"))
            continue
        t = it.get("type")
        if chunked_ok and it.get("chunked") is True:
            continue
        if t == "text":
            if not isinstance(it.get("text"), str):
                out.append(("fail", f"{where}: text item without a string 'text' (the hub drops it)"))
        elif t == "json":
            if "data" not in it:
                out.append(("note", f"{where}: json item without 'data' (the hub uses null)"))
        elif t == "image":
            data = it.get("data")
            if not isinstance(data, str):
                out.append(("fail", f"{where}: image item without base64 'data' (the hub drops it)"))
                continue
            try:
                base64.b64decode(data, validate=True)
            except ValueError:
                out.append(("fail", f"{where}: image data is not valid standard base64"))
            mime = it.get("mime_type")
            if mime not in IMAGE_MIME_TYPES:
                out.append(("note", f"{where}: mime_type {json.dumps(mime)}; expected image/png or image/jpeg"))
        elif t == "audio":
            data = it.get("data")
            if not isinstance(data, str):
                out.append(("fail", f"{where}: audio item without base64 'data' (the hub drops it)"))
                continue
            try:
                base64.b64decode(data, validate=True)
            except ValueError:
                out.append(("fail", f"{where}: audio data is not valid standard base64"))
            if it.get("mime_type", "audio/wav") not in AUDIO_MIME_TYPES:
                out.append(("fail", f"{where}: mime_type {json.dumps(it.get('mime_type'))} is not an audio type the hub passes ({', '.join(sorted(AUDIO_MIME_TYPES))})"))
        elif t == "file":
            data = it.get("data")
            if not isinstance(data, str):
                out.append(("fail", f"{where}: file item without base64 'data' (the hub drops it)"))
                continue
            try:
                base64.b64decode(data, validate=True)
            except ValueError:
                out.append(("fail", f"{where}: file data is not valid standard base64"))
            name = it.get("name")
            if not isinstance(name, str) or not name.strip() or len(name) > 100 or any(c in '\\/:*?"<>|' or ord(c) < 32 for c in name):
                out.append(("note", f"{where}: file name {json.dumps(name)}: the hub changes a name that is empty, a path or longer than 100 characters"))
            if not isinstance(it.get("mime_type"), str):
                out.append(("note", f"{where}: file item without mime_type; an AI agent then does not see its first lines"))
        else:
            out.append(("fail", f"{where}: unknown content type {json.dumps(t)} (the hub drops it)"))
    return out
