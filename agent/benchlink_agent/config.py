"""agent.toml loading and validation (no external schema library)."""

from __future__ import annotations

import os
import stat
import sys
from dataclasses import dataclass, field
from pathlib import Path

if sys.version_info >= (3, 11):
    import tomllib
else:  # pragma: no cover
    import tomli as tomllib

from .protocol import DEVICE_ID_RE


class ConfigError(Exception):
    pass


@dataclass
class DeviceConfig:
    id: str
    key: str
    driver: str
    raw: dict = field(default_factory=dict)


@dataclass
class Config:
    hub_url: str
    key_in_hello: bool = False
    log_file: str | None = "benchlink-agent.log"
    log_level: str = "INFO"
    devices: list[DeviceConfig] = field(default_factory=list)


def _resolve_key(dev: dict, base: Path) -> str:
    if dev.get("key"):
        return str(dev["key"]).strip()
    if dev.get("key_env"):
        val = os.environ.get(dev["key_env"], "").strip()
        if not val:
            raise ConfigError(f"device '{dev.get('id')}': environment variable {dev['key_env']} is empty")
        return val
    if dev.get("key_file"):
        p = Path(dev["key_file"]).expanduser()
        if not p.is_absolute():
            p = base / p
        try:
            return p.read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise ConfigError(f"device '{dev.get('id')}': cannot read key_file: {exc}") from None
    raise ConfigError(f"device '{dev.get('id')}': set one of key, key_env or key_file")


def load_data(path: str | os.PathLike) -> dict:
    """The raw TOML document (for editing, e.g. in the GUI)."""
    path = Path(path)
    try:
        return tomllib.loads(path.read_text(encoding="utf-8"))
    except tomllib.TOMLDecodeError as exc:
        raise ConfigError(f"{path}: {exc}") from None


def _toml_value(v) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (int, float)):
        return repr(v)
    if isinstance(v, str):
        return '"' + v.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\t", "\\t") + '"'
    if isinstance(v, (list, tuple)):
        return "[" + ", ".join(_toml_value(x) for x in v) + "]"
    raise ConfigError(f"cannot write {type(v).__name__} to TOML")


def dumps(data: dict) -> str:
    """Write an agent config ({"hub": {...}, "logging": {...}, "device": [{..., "options": {...}}]})
    as TOML that load() reads back unchanged. Only the shapes agent.toml uses are supported."""
    out: list[str] = ["# benchlink-agent configuration (written by the benchlink agent GUI)", ""]

    def table(name: str, values: dict, array: bool = False) -> None:
        out.append(f"[[{name}]]" if array else f"[{name}]")
        subs = []
        for k, v in values.items():
            if isinstance(v, dict):
                subs.append((k, v))
            elif v is not None:
                out.append(f"{k} = {_toml_value(v)}")
        for k, v in subs:
            out.append(f"[{name}.{k}]")
            for kk, vv in v.items():
                if vv is not None:
                    out.append(f"{kk} = {_toml_value(vv)}")
        out.append("")

    for key in ("hub", "logging"):
        if isinstance(data.get(key), dict):
            table(key, data[key])
    for key, val in data.items():
        if key in ("hub", "logging", "device"):
            continue
        if isinstance(val, dict):
            table(key, val)
    for dev in data.get("device", []):
        table("device", dev, array=True)
    return "\n".join(out)


def save_data(path: str | os.PathLike, data: dict) -> None:
    """Write the config atomically. The file can hold device keys: a new file is owner-only
    (0600 on POSIX), an existing file keeps its permissions, and the temporary file is private
    from the start."""
    text = dumps(data)
    tomllib.loads(text)  # never write a file that cannot be read back
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        mode = stat.S_IMODE(path.stat().st_mode)
    except FileNotFoundError:
        mode = 0o600
    tmp = path.with_suffix(path.suffix + ".tmp")
    try:
        tmp.unlink()
    except FileNotFoundError:
        pass
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(text)
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise


def hub_url(url: object) -> str:
    """The hub's device address from what a person enters: the dashboard address (https://) works too."""
    u = str(url or "").strip()
    if u.startswith("https://"):
        u = "wss://" + u[len("https://"):]
    elif u.startswith("http://"):
        u = "ws://" + u[len("http://"):]
    host = u.split("://", 1)[1].split("/", 1)[0] if "://" in u else ""
    if not u.startswith(("ws://", "wss://")) or not host:
        raise ConfigError("[hub] url: enter your benchlink address, e.g. wss://benchlink.example.com "
                          "(the dashboard address https://... works too; ws:// only for local tests)")
    u = u.rstrip("/")
    return u if u.endswith("/device/connect") else u + "/device/connect"


def load(path: str | os.PathLike) -> Config:
    path = Path(path)
    try:
        data = tomllib.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        raise ConfigError(f"config file not found: {path}. Pair this PC first (benchlink-agent pair <link>, the link from "
                          "the dashboard: Devices → + Add device → Phone, tablet, scope or PC), or copy agent.example.toml and edit it") from None
    except tomllib.TOMLDecodeError as exc:
        raise ConfigError(f"{path}: {exc}") from None
    return from_dict(data, path.parent)


def from_dict(data: dict, base: Path = Path(".")) -> Config:
    hub = data.get("hub", {})
    url = hub_url(hub.get("url"))
    logging_cfg = data.get("logging", {})
    cfg = Config(
        hub_url=url,
        key_in_hello=bool(hub.get("key_in_hello", False)),
        log_file=logging_cfg.get("file", "benchlink-agent.log") or None,
        log_level=str(logging_cfg.get("level", "INFO")).upper(),
    )
    devices = data.get("device", [])
    if not isinstance(devices, list) or not devices:
        raise ConfigError("at least one [[device]] section is required")
    seen = set()
    for dev in devices:
        did = dev.get("id")
        if not did or not DEVICE_ID_RE.match(str(did)):
            raise ConfigError(f"invalid device id {did!r} (lowercase letters, digits, '-', '_')")
        if did in seen:
            raise ConfigError(f"duplicate device id {did!r}")
        seen.add(did)
        if not dev.get("driver"):
            raise ConfigError(f"device '{did}': driver is required")
        if dev.get("enabled", True) is False:
            continue
        cfg.devices.append(DeviceConfig(id=did, key=_resolve_key(dev, base), driver=dev["driver"], raw=dict(dev)))
    if not cfg.devices:
        raise ConfigError("all devices are disabled")
    return cfg
