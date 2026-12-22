"""Simulated relay box with a fan: a small self-built device, entirely in the agent.

Shows how any device gets switches, sliders and knobs on a bench without a trait: a boolean or a
number with limits becomes a control, and the hint "channel" names the telemetry channel with its
current value (docs/PROTOCOL.md section 3.1). An ESP32 relay board would declare the same.

agent.toml:

    [[device]]
    id = "relay-sim"
    driver = "sim_relay"
    key_env = "BENCHLINK_KEY_RELAY"
"""

from __future__ import annotations

from .base import ActionError, Driver, action

RELAYS = ["1", "2", "3"]


class SimRelayDriver(Driver):
    vendor = "benchlink"
    model = "Simulated relay box"
    kind = "relay"
    description = "Simulated box with three relays, a fan with adjustable speed and a buzzer. Nothing real is connected."
    traits = ["telemetry/1"]
    telemetry_period_s = 1
    telemetry_channels = [
        *({"name": f"relay{r}.on", "label": f"Relay {r}"} for r in RELAYS),
        {"name": "fan.percent", "unit": "%", "label": "Fan setting"},
        {"name": "fan.rpm", "unit": "rpm", "label": "Fan speed"},
    ]

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.on = {r: False for r in RELAYS}
        self.fan = 0
        self.buzzer = False
        self.dimmer = 5
        self.blind = False

    async def read_telemetry(self) -> dict:
        if self.blind:  # None: the box does not know (docs/PROTOCOL.md section 3.10)
            return {c["name"]: None for c in self.telemetry_channels}
        return {**{f"relay{r}.on": v for r, v in self.on.items()}, "fan.percent": self.fan, "fan.rpm": self.fan * 24}

    @action("get_state", "The relays, the fan and the buzzer.", ui={"group": "Relay box", "widget": "readout", "order": 0})
    async def get_state(self):
        return {"relays": dict(self.on), "fan_percent": self.fan, "buzzer": self.buzzer, "dimmer": self.dimmer}

    @action(
        "set_relay",
        "Switch one relay on or off.",
        {
            "type": "object",
            "properties": {
                "relay": {"type": "string", "enum": RELAYS, "description": "Which relay"},
                "on": {"type": "boolean", "description": "On or off", "ui": {"widget": "toggle", "channel": "relay{relay}.on"}},
            },
            "required": ["relay", "on"],
            "additionalProperties": False,
        },
        mutating=True,
        ui={"group": "Relay box", "label": "Relay", "order": 1},
    )
    async def set_relay(self, relay, on):
        self.on[relay] = bool(on)
        return {"relay": relay, "on": self.on[relay]}

    @action(
        "set_fan",
        "Fan speed. The fan stands still below 10 %.",
        {
            "type": "object",
            "properties": {
                "percent": {
                    "type": "integer", "minimum": 0, "maximum": 100, "description": "Speed",
                    "ui": {"widget": "slider", "unit": "%", "channel": "fan.percent"},
                },
            },
            "required": ["percent"],
            "additionalProperties": False,
        },
        mutating=True,
        ui={"group": "Relay box", "label": "Fan", "order": 2},
    )
    async def set_fan(self, percent):
        if percent > 90:
            raise ActionError("the fan is limited to 90 %")
        self.fan = 0 if percent < 10 else int(percent)
        return {"percent": self.fan}

    # no telemetry channel for it: a bench shows an On and an Off button instead of a switch
    @action(
        "set_buzzer",
        "Buzzer on or off (the box does not report its state).",
        {"type": "object", "properties": {"on": {"type": "boolean", "description": "On or off"}}, "required": ["on"], "additionalProperties": False},
        mutating=True,
        ui={"group": "Relay box", "label": "Buzzer", "order": 3},
    )
    async def set_buzzer(self, on):
        self.buzzer = bool(on)
        return "ok"

    # not reported either, in steps from a minimum of 1: the slider starts without a value
    @action(
        "set_dimmer",
        "Lamp level in five steps: 1, 3, 5, 7, 9 (the box does not report it).",
        {
            "type": "object",
            "properties": {"level": {"type": "integer", "minimum": 1, "maximum": 9, "description": "Level", "ui": {"widget": "slider", "step": 2}}},
            "required": ["level"],
            "additionalProperties": False,
        },
        mutating=True,
        ui={"group": "Relay box", "label": "Dimmer", "order": 4},
    )
    async def set_dimmer(self, level):
        if level % 2 == 0:
            raise ActionError("the dimmer has the levels 1, 3, 5, 7 and 9")
        self.dimmer = int(level)
        return "ok"

    @action(
        "set_sensor_fault",
        "Simulation only: the box no longer knows the state of its relays and fan and reports no values (null), until switched off.",
        {"type": "object", "properties": {"on": {"type": "boolean", "description": "Fault on or off"}}, "required": ["on"], "additionalProperties": False},
        mutating=True,
        ui={"group": "Simulation", "label": "Sensor fault", "order": 5},
    )
    async def set_sensor_fault(self, on):
        self.blind = bool(on)
        return "ok"

    @action("emergency_stop", "Every relay, the fan and the buzzer off.", mutating=True)
    async def emergency_stop(self):
        self.on = {r: False for r in RELAYS}
        self.fan = 0
        self.buzzer = False
        return "all relays, the fan and the buzzer are off"
