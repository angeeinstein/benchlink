"""Pairing and instruments behind this PC (docs/DEVICE_MODEL.md sections 1 and 2, PROTOCOL.md 2.1/2.2).

The PC agent pairs with a one-time link from the dashboard and becomes one device of its own (the
`computer` driver): the gateway for the instruments it reaches. Each instrument (a scope on the
network, a webcam) is added in benchlink with the PC's key and gets its own id and key. No key is
copied by hand; agent.toml is the PC's own settings file, written here.
"""

from __future__ import annotations

import json
import re
import socket
import urllib.error
import urllib.parse
import urllib.request

from . import config

PAIR_PATH = "/device/connect/pair"
INSTRUMENT_PATH = "/device/connect/instrument"
TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{22}$")
KEY_RE = re.compile(r"^[A-Za-z0-9_.-]{16,200}$")
DEVICE_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
#: The PC itself in agent.toml.
COMPUTER = "computer"


class PairingError(Exception):
    pass


def parse_link(text: str) -> tuple[str, str, str]:
    """A pairing link (https://host/device/connect/pair#<secret> or benchlink://pair?hub=…&t=…):
    (the hub's device address, the pairing request's address, the secret). Raises PairingError."""
    s = (text or "").strip()
    if s.startswith("benchlink://pair"):
        q = urllib.parse.parse_qs(s.partition("?")[2].partition("#")[0])
        hub, token = (q.get("hub") or [""])[0], (q.get("t") or [""])[0]
    elif s.startswith(("https://", "http://")) and s.partition("#")[0].rstrip("/").endswith(PAIR_PATH):
        hub, token = s.partition("#")[0].rstrip("/")[: -len(PAIR_PATH)], s.partition("#")[2]
    else:
        raise PairingError("that is no pairing link: make one in the benchlink dashboard (Devices, + Add device, Phone, tablet or PC) and copy it")
    try:
        hub_url = config.hub_url(hub)
    except config.ConfigError:
        raise PairingError("the pairing link has no valid benchlink address") from None
    if not TOKEN_RE.match(token):
        raise PairingError("the pairing link is incomplete: copy it again from the dashboard")
    return hub_url, base_url(hub_url) + PAIR_PATH, token


def base_url(hub_url: str) -> str:
    """https://host for wss://host/device/connect."""
    u = hub_url.rstrip("/")
    if u.endswith("/device/connect"):
        u = u[: -len("/device/connect")]
    return "https://" + u[len("wss://"):] if u.startswith("wss://") else "http://" + u[len("ws://"):]


def _request(method: str, url: str, body: dict | None = None, key: str | None = None, timeout: float = 30) -> tuple[int, dict]:
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json"} if data is not None else {}
    if key:
        headers["Authorization"] = "Bearer " + key
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            status, raw = resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        status, raw = exc.code, exc.read()
    except (urllib.error.URLError, OSError) as exc:
        reason = getattr(exc, "reason", exc)
        raise PairingError(f"no connection to {urllib.parse.urlparse(url).hostname}: {reason}") from None
    try:
        answer = json.loads(raw.decode("utf-8") or "{}")
    except (UnicodeDecodeError, json.JSONDecodeError):
        answer = {}
    return status, answer if isinstance(answer, dict) else {}


def _checked(status: int, answer: dict) -> tuple[str, str, str]:
    if status != 200 or answer.get("ok") is not True:
        raise PairingError(str(answer.get("error") or f"benchlink answered HTTP {status}"))
    did, key = str(answer.get("device_id", "")), str(answer.get("key", ""))
    if not DEVICE_ID_RE.match(did) or not KEY_RE.match(key):
        raise PairingError("benchlink's answer has no valid device id and key")
    return did, key, str(answer.get("label", ""))


def pair(pair_url: str, token: str, name: str, label: str = "") -> tuple[str, str, str]:
    """Sends the secret and this PC's name: (device id, key, label)."""
    return _checked(*_request("POST", pair_url, {"token": token, "name": name[:100], "label": label[:100]}))


def add_instrument(hub_url: str, gateway_key: str, name: str, label: str = "") -> tuple[str, str, str]:
    """Adds an instrument behind this PC in benchlink: (device id, key, label)."""
    return _checked(*_request("POST", base_url(hub_url) + INSTRUMENT_PATH, {"name": name[:100], "label": label[:100]}, gateway_key))


def remove_instrument(hub_url: str, gateway_key: str, device_id: str) -> bool:
    """Deletes an instrument behind this PC: True when it is gone, False when it is not this PC's
    (added with a key from the dashboard: deleted there)."""
    status, answer = _request("DELETE", base_url(hub_url) + INSTRUMENT_PATH + "/" + urllib.parse.quote(device_id), None, gateway_key)
    if status in (200, 404):
        return True
    if status == 403:
        return False
    raise PairingError(str(answer.get("error") or f"benchlink answered HTTP {status}"))


def adopt_instrument(hub_url: str, gateway_key: str, instrument_key: str) -> None:
    """This PC (paired again) takes over the instrument whose key it holds."""
    status, answer = _request("POST", base_url(hub_url) + INSTRUMENT_PATH + "/adopt", {"key": instrument_key}, gateway_key)
    if status != 200:
        raise PairingError(str(answer.get("error") or f"benchlink answered HTTP {status}"))


def default_name() -> str:
    """This PC's name, as the pairing suggests it."""
    return (socket.gethostname() or "pc").split(".")[0][:60] or "pc"


def computer_of(data: dict | None) -> dict | None:
    """The PC's own device in agent.toml's data, if paired."""
    for dev in (data or {}).get("device", []) or []:
        if isinstance(dev, dict) and dev.get("driver") == COMPUTER:
            return dev
    return None


def plan(data: dict | None, hub_url: str, device_id: str, key: str, label: str = "") -> tuple[dict, list[dict], str | None]:
    """agent.toml's data with this PC paired as [device_id]: (the new data, the instruments kept
    (the same benchlink: they move to the new identity), the other benchlink it replaces or None).
    Another benchlink, or none yet: a new file with only this PC (logging settings kept)."""
    me = {"id": device_id, "driver": COMPUTER, "key": key}
    if label:
        me["description"] = label
    old_hub = None
    if data:
        try:
            old_hub = config.hub_url((data.get("hub") or {}).get("url"))
        except config.ConfigError:
            old_hub = None
    if not data or old_hub != hub_url:
        fresh = {"hub": {"url": hub_url, **{k: v for k, v in (data or {}).get("hub", {}).items() if k != "url"}}, "device": [me]}
        if isinstance((data or {}).get("logging"), dict):
            fresh["logging"] = data["logging"]
        return fresh, [], old_hub if data and old_hub else None
    kept = [d for d in data.get("device", []) or [] if isinstance(d, dict) and d.get("driver") != COMPUTER and d.get("id") != device_id]
    new = dict(data)
    new["device"] = [me] + kept
    return new, kept, None
