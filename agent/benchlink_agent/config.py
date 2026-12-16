"""agent.toml loading and validation (no external schema library)."""

from __future__ import annotations

import os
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


def load(path: str | os.PathLike) -> Config:
    path = Path(path)
    try:
        data = tomllib.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        raise ConfigError(f"config file not found: {path} (copy agent.example.toml)") from None
    except tomllib.TOMLDecodeError as exc:
        raise ConfigError(f"{path}: {exc}") from None
    return from_dict(data, path.parent)


def from_dict(data: dict, base: Path = Path(".")) -> Config:
    hub = data.get("hub", {})
    url = hub.get("url")
    if not url or not str(url).startswith(("ws://", "wss://")):
        raise ConfigError("[hub] url must be set and start with wss:// (or ws:// for local tests)")
    if not str(url).rstrip("/").endswith("/device/connect"):
        url = str(url).rstrip("/") + "/device/connect"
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
