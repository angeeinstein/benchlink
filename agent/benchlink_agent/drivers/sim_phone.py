"""A simulated phone as one device (driver sim_phone): the PC agent's counterpart of the Android app's
`phone` driver, for tests and trying the dashboard without a phone.

    [[device]]
    id = "sim-phone"
    driver = "sim_phone"
    [device.options]
    features = ["camera", "sensors", "microphone"]   # default: all three
    [device.options.sensors]
    location = false

Its features are the simulated camera (camera driver, backend "sim"), sim_sensors and sim_microphone.
Their actions, traits, telemetry and events are the phone's; `get_info` has a section per feature and
`emergency_stop` stops them all (docs/traits/README.md).
"""

from __future__ import annotations

import asyncio
from typing import Any

from .base import ActionError, ActionSpec, Driver
from .camera import CameraDriver
from .sim_microphone import SimMicrophoneDriver
from .sim_sensors import SimSensorsDriver

FEATURES = ("camera", "sensors", "microphone")


class SimPhoneDriver(Driver):
    vendor = "benchlink"
    model = "Simulated phone"
    kind = "phone"

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        features = self.options.get("features", list(FEATURES))
        if not isinstance(features, list) or not features or any(f not in FEATURES for f in features):
            raise ValueError(f"sim_phone: features must be a non-empty list of {', '.join(FEATURES)}")
        self.parts: dict[str, Driver] = {}
        for f in FEATURES:
            if f not in features:
                continue
            opts = dict(self.options.get(f, {}) or {})
            if f == "camera":
                opts.setdefault("backend", "sim")
                part: Driver = CameraDriver(device_id, {"options": opts})
            elif f == "sensors":
                part = SimSensorsDriver(device_id, {"options": opts})
            else:
                part = SimMicrophoneDriver(device_id, {"options": opts})
            part.emit_event = self.emit_event  # type: ignore[method-assign]  # its events are the phone's
            self.parts[f] = part
        self.traits = list(dict.fromkeys(t for p in self.parts.values() for t in p.traits))
        self.outputs = any(p.outputs for p in self.parts.values())
        self.telemetry_channels = [c for p in self.parts.values() for c in p.telemetry_channels]
        if not config.get("description"):
            self.description = "A simulated phone: " + ", ".join(self.parts) + "."
        self._routes: dict[str, tuple[ActionSpec, Driver | None]] = {}
        for f, p in self.parts.items():
            for name, spec in p.action_specs().items():
                if name in ("get_info", "emergency_stop") or not p.action_enabled(name):
                    continue
                if name in self._routes:
                    raise ValueError(f"sim_phone: action {name} is in two features")
                self._routes[name] = (p._with_category(spec), p)
        self._routes["get_info"] = (ActionSpec(
            "get_info", f"What this phone offers: one section per feature ({', '.join(self.parts)}), each as the feature's own get_info.",
            ui={"group": "Phone"}), None)
        self._routes["emergency_stop"] = (ActionSpec(
            "emergency_stop", "Stops every feature at once: the light off, a recording stopped.", mutating=True), None)

    def action_specs(self) -> dict[str, ActionSpec]:  # type: ignore[override]  # per instance: the features'
        return {name: spec for name, (spec, _) in self._routes.items()}

    async def handle(self, action_name: str, args: Any) -> list[dict]:
        route = self._routes.get(action_name)
        if route is None:
            raise ActionError(f"unknown action '{action_name}'")
        if route[1] is not None:
            return await route[1].handle(action_name, args)
        if action_name == "get_info":
            info: dict[str, Any] = {"features": list(self.parts)}
            for f, p in self.parts.items():
                if "get_info" not in p.action_specs():  # sim_sensors has none: what it measures
                    info[f] = {"telemetry": [c["name"] for c in p.telemetry_channels]}
                    continue
                out = await p.handle("get_info", {})
                info[f] = next((c["data"] for c in out if c.get("type") == "json"), " ".join(c.get("text", "") for c in out))
            return [{"type": "json", "data": info}]
        results = await asyncio.gather(*(p.handle("emergency_stop", {}) for p in self.parts.values()), return_exceptions=True)
        parts = []
        failed = False
        for f, r in zip(self.parts, results):
            if isinstance(r, BaseException):
                failed = True
                parts.append(f"{f}: FAILED: {r}")
            else:
                parts.append(f"{f}: " + " ".join(c.get("text", "") for c in r))
        if failed:
            raise ActionError("emergency stop incomplete (" + "; ".join(parts) + ")")
        return [{"type": "text", "text": "; ".join(parts)}]

    async def read_telemetry(self) -> dict | None:
        merged: dict = {}
        for f, p in self.parts.items():
            if not p.telemetry_channels:
                continue
            try:  # one feature that cannot measure must not stop the others
                merged.update(await p.read_telemetry() or {})
            except Exception as exc:  # noqa: BLE001 - asyncio.CancelledError is a BaseException and passes
                self.log.warning("telemetry of %s: %s", f, exc)
        return merged or None

    async def start(self) -> None:
        for p in self.parts.values():
            await p.start()

    async def close(self) -> None:
        for p in self.parts.values():
            try:
                await p.close()
            except Exception as exc:  # noqa: BLE001 - close the others too
                self.log.warning("closing %s: %s", p.kind, exc)
