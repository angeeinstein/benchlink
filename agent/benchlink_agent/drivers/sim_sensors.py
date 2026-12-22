"""Simulated phone sensors: a phone lying on a slowly rocking surface, entirely in the agent.

The same channels and zero actions as the Android app's `sensors` driver (tilt, heading, light,
air pressure, battery), for trying the dashboard's level panel and the hub side without a phone.
The real thing, with recordings and watches, is the app's driver (android/README.md).

agent.toml:

    [[device]]
    id = "level-sim"
    driver = "sim_sensors"
    key_env = "BENCHLINK_KEY_LEVEL"
"""

from __future__ import annotations

import math
import time

from .base import Driver, action


class SimSensorsDriver(Driver):
    vendor = "benchlink"
    model = "Simulated sensors"
    kind = "sensors"
    category = "sensors"
    description = (
        "Simulated phone sensors on a slowly rocking surface: tilt (as a spirit level, with a zero you set), "
        "heading, light, air pressure. Nothing real is connected."
    )
    traits = ["telemetry/1"]
    outputs = False
    telemetry_period_s = 1
    telemetry_channels = [
        {"name": "tilt.pitch", "unit": "°", "label": "Pitch"},
        {"name": "tilt.roll", "unit": "°", "label": "Roll"},
        {"name": "tilt.angle", "unit": "°", "label": "Tilt"},
        {"name": "heading", "unit": "°", "label": "Heading"},
        {"name": "light", "unit": "lx", "label": "Light"},
        {"name": "pressure", "unit": "hPa", "label": "Air pressure"},
        {"name": "battery.level", "unit": "%", "label": "Battery"},
    ]

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.t0 = time.monotonic()
        self.zero: tuple[float, float] | None = None

    def _raw(self) -> tuple[float, float]:
        s = time.monotonic() - self.t0
        return 2.0 * math.sin(s * 0.5) + 3.0, 1.0 * math.sin(s * 0.3) - 1.5  # pitch, roll around (3°, -1.5°)

    def _now(self) -> dict:
        p, r = self._raw()
        if self.zero:
            p, r = p - self.zero[0], r - self.zero[1]
        angle = math.degrees(math.acos(min(1.0, math.cos(math.radians(p)) * math.cos(math.radians(r)))))
        return {"tilt.pitch": round(p, 2), "tilt.roll": round(r, 2), "tilt.angle": round(angle, 2)}

    async def read_telemetry(self) -> dict:
        return {**self._now(), "heading": 87.5, "light": 320.0, "pressure": 1013.2, "battery.level": 87.0}

    @action("get_orientation", "Current tilt (relative to the zero if one is set), heading and the other values.", ui={"group": "Sensors"})
    async def get_orientation(self):
        return {**(await self.read_telemetry()), "zero_set": self.zero is not None}

    @action("zero", "Take the current position as level (0°).", ui={"group": "Sensors"})
    async def zero_(self):
        self.zero = self._raw()
        return {"zero": True}

    @action("clear_zero", "Report the tilt relative to true level again.", ui={"group": "Sensors"})
    async def clear_zero(self):
        self.zero = None
        return {"zero": False}

    @action("emergency_stop", "Nothing to switch off on sensors.", mutating=True)
    async def emergency_stop(self):
        return "nothing to switch off: the sensors only measure"
