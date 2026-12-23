"""Simulated lab power supply (one output, RD6024-like ranges), entirely in the agent.

For building and testing the hub and dashboard side of power supplies before the ESP32 firmware
exists (docs/ROADMAP.md section 6). It follows the conventions planned for the firmware:

- hard limits (`v_max`, `i_max`) are enforced on every setpoint; a setpoint above them is refused
  and reported as a warning event. Changing them is a separate action with access "explicit":
  Claude may only do it when the user explicitly asked for exactly that;
- a short circuit on the output trips the protection (alarm event, output off). Only a person in
  the dashboard can reset it (access "dashboard");
- telemetry: voltage, current, power, output state and the two setpoints;
- emergency_stop switches the output off.

agent.toml:

    [[device]]
    id = "psu-sim"
    driver = "sim_psu"
    key_env = "BENCHLINK_KEY_PSU"
    [device.options]
    v_limit = 25          # initial hard limits
    i_limit = 5
    load_ohm = 10         # simulated load
    stop_latch = true     # a supply that lets AI agents release: after a STOP the output stays off until
                          # release_stop; that and reset_protection have access "explicit". It also sends
                          # the optional parts of the panel: why it is locked, OVP and OCP, out1.cc
    telemetry_period_s = 1
"""

from __future__ import annotations

import asyncio
import copy
import random
import time

from .base import ActionError, Driver, action

HW_MAX_V = 60.0
HW_MAX_I = 24.0
SHORT_OHM = 0.5
OVP_V, OCP_A = 62.0, 25.0

#: Stored setpoints (id, name, volts, amperes); the last one is above the default limits on purpose.
PRESETS = [("p1", "USB, 5 V", 5.0, 1.0), ("p2", "Car battery, 13.8 V", 13.8, 3.0), ("p3", "Motor, 48 V", 48.0, 4.0)]
PRESET_ARG = {
    "type": "object",
    "properties": {
        "preset": {
            "type": "string",
            "maxLength": 32,
            "description": "Id of the preset, from list_presets",
            "ui": {"options_from": {"action": "list_presets", "items": "presets", "value": "id", "label": "name"}},
        }
    },
    "required": ["preset"],
    "additionalProperties": False,
}


def _num(lo: float, hi: float, desc: str, unit: str, step: float, slider: bool = True) -> dict:
    return {
        "type": "number",
        "minimum": lo,
        "maximum": hi,
        "description": desc,
        "ui": {"widget": "slider" if slider else "number", "unit": unit, "step": step},
    }


class SimPsuDriver(Driver):
    vendor = "benchlink"
    model = "Simulated power supply"
    kind = "power_supply"
    description = (
        "Simulated single-output lab power supply (0-60 V, 0-24 A) with hard limits, short-circuit "
        "protection and a simulated resistive load. Nothing real is connected."
    )
    traits = ["power_output/1", "telemetry/1", "limits/1"]
    telemetry_channels = [
        {"name": "out1.v", "unit": "V", "label": "Voltage"},
        {"name": "out1.i", "unit": "A", "label": "Current"},
        {"name": "out1.p", "unit": "W", "label": "Power"},
        {"name": "out1.on", "label": "Output on"},
        {"name": "out1.v_set", "unit": "V", "label": "Voltage setpoint"},
        {"name": "out1.i_set", "unit": "A", "label": "Current limit"},
    ]

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        o = self.options
        self.v_max = min(HW_MAX_V, float(o.get("v_limit", 25.0)))
        self.i_max = min(HW_MAX_I, float(o.get("i_limit", 5.0)))
        self.load_ohm = float(o.get("load_ohm", 10.0))
        self.noise = float(o.get("noise", 0.002))  # relative measurement noise
        self.rng = random.Random(o.get("seed"))
        self.enabled = False
        self.v_set = 0.0
        self.i_set = min(1.0, self.i_max)
        self.tripped: str | None = None
        # release_stop and reset_protection as explicit actions of their own (docs/traits/README.md)
        self.stop_latch = bool(o.get("stop_latch", False))
        self.stopped = False
        self.link = True  # the simulated supply answers
        self.local_url = o.get("local_url")  # e.g. http://192.0.2.10, to try the dashboard's link
        self.off_pending = False  # an "off" that could not be delivered
        if self.stop_latch:
            self.telemetry_channels = [*self.telemetry_channels, {"name": "out1.cc", "label": "Constant current"}]

    def action_enabled(self, name: str) -> bool:
        return self.stop_latch if name == "release_stop" else True

    def manifest(self) -> dict:
        m = super().manifest()
        for a in m["actions"]:
            # the setpoints' ranges follow the hard limits; without stop_latch the driver refuses them itself
            if a["name"] == "set_output" and self.stop_latch:
                a["input_schema"] = copy.deepcopy(a["input_schema"])
                a["input_schema"]["properties"]["voltage_v"]["maximum"] = self.v_max
                a["input_schema"]["properties"]["current_a"]["maximum"] = self.i_max
            if a["name"] == "reset_protection" and self.stop_latch:
                a["access"] = "explicit"
                a["description"] = "Clear a tripped protection (e.g. after a short circuit). Only when the user asked for it and the cause is gone. The output stays off."
        return m

    # -- simulation ---------------------------------------------------------------------------
    def _check_protection(self) -> None:
        if self.enabled and self.load_ohm < SHORT_OHM and self.v_set > 0:
            self.enabled = False
            self.tripped = "SCP"
            self.emit_event(
                "protection_tripped",
                {"protection": "SCP", "message": "short circuit on out1: output switched off; reset it in the dashboard"},
                level="alarm",
            )

    def _measure(self) -> dict:
        self._check_protection()
        if not self.enabled:
            return {"v": 0.0, "i": 0.0, "mode": "OFF"}
        i_load = self.v_set / self.load_ohm
        if i_load > self.i_set:
            v, i, mode = self.i_set * self.load_ohm, self.i_set, "CC"
        else:
            v, i, mode = self.v_set, i_load, "CV"
        n = lambda x: round(x * (1 + self.rng.uniform(-self.noise, self.noise)), 4)  # noqa: E731
        return {"v": n(v), "i": n(i), "mode": mode}

    def _status(self) -> dict:
        m = self._measure()
        if not self.link:
            unknown = dict.fromkeys(("enabled", "v_set", "i_set", "v_meas", "i_meas", "p_meas", "mode"))
            return {"outputs": [{"id": "out1", **unknown}], "message": "the supply does not answer: its values are unknown", **self._lock()}
        return {
            **self._lock(),
            "outputs": [
                {
                    "id": "out1",
                    "enabled": self.enabled,
                    "v_set": self.v_set,
                    "i_set": self.i_set,
                    "v_meas": m["v"],
                    "i_meas": m["i"],
                    "p_meas": round(m["v"] * m["i"], 4),
                    "mode": m["mode"],
                }
            ],
            "protection": self.tripped,
            "limits": {"v_max": self.v_max, "i_max": self.i_max},
            "load_ohm": self.load_ohm,
        }

    def _lock(self) -> dict:
        """The optional parts of the status: why the output cannot simply be changed, OVP and OCP."""
        if not self.stop_latch:
            return {}
        why = None
        if self.stopped:
            why = "STOP is active: the output stays off until it is released."
        elif not self.link:
            why = "The supply does not answer."
        elif self.tripped:
            why = "Reset the protection, then switch the output on."
        return {"locked": why, "stop_active": self.stopped, "ovp_v": OVP_V if self.link else None, "ocp_a": OCP_A if self.link else None}

    async def read_telemetry(self) -> dict:
        m = self._measure()
        if not self.link:  # not known: null, never 0 or the last value
            return {c["name"]: None for c in self.telemetry_channels}
        return {
            "out1.v": m["v"], "out1.i": m["i"], "out1.p": round(m["v"] * m["i"], 4), "out1.on": self.enabled,
            "out1.v_set": self.v_set, "out1.i_set": self.i_set, **({"out1.cc": m["mode"] == "CC"} if self.stop_latch else {}),
        }

    # -- power_output/1 -------------------------------------------------------------------------
    @action(
        "get_status",
        "Output state: enabled, setpoints, measured voltage/current/power, CV/CC mode, protection state and limits.",
        ui={"group": "Output", "widget": "readout", "order": 0},
    )
    async def get_status(self):
        return self._status()

    @action(
        "set_output",
        "Set voltage and/or current setpoint and/or switch the output. Setpoints above the hard limits "
        "(get_limits) are refused; the limits themselves are changed only with set_limits.",
        {
            "type": "object",
            "properties": {
                "voltage_v": _num(0, HW_MAX_V, "Voltage setpoint", "V", 0.01),
                "current_a": _num(0, HW_MAX_I, "Current limit setpoint", "A", 0.001),
                "enabled": {"type": "boolean", "description": "Output on/off", "ui": {"widget": "toggle"}},
            },
            "additionalProperties": False,
        },
        mutating=True,
        ui={"group": "Output", "order": 1},
    )
    async def set_output(self, voltage_v=None, current_a=None, enabled=None):
        if not self.link:
            raise ActionError("the supply does not answer: nothing was changed")
        if voltage_v is None and current_a is None and enabled is None:
            raise ActionError("give voltage_v, current_a and/or enabled")
        if voltage_v is not None and voltage_v > self.v_max:
            self.emit_event("setpoint_refused", {"voltage_v": voltage_v, "v_max": self.v_max, "message": f"{voltage_v} V is above the hard limit {self.v_max} V"}, level="warning")
            raise ActionError(f"voltage {voltage_v} V is above the hard limit of {self.v_max} V; the limit can only be changed with set_limits")
        if current_a is not None and current_a > self.i_max:
            self.emit_event("setpoint_refused", {"current_a": current_a, "i_max": self.i_max, "message": f"{current_a} A is above the hard limit {self.i_max} A"}, level="warning")
            raise ActionError(f"current {current_a} A is above the hard limit of {self.i_max} A; the limit can only be changed with set_limits")
        if enabled and self.stopped:
            raise ActionError("STOP is active: the output stays off until it is released (release_stop)")
        if enabled and self.tripped and self.stop_latch:
            raise ActionError(f"protection tripped ({self.tripped}): the output stays off until it is reset (reset_protection)")
        if enabled and self.tripped:
            raise ActionError(f"protection tripped ({self.tripped}): a person must reset it in the dashboard (reset_protection) first")
        if voltage_v is not None:
            self.v_set = float(voltage_v)
        if current_a is not None:
            self.i_set = float(current_a)
        if enabled is not None:
            self.enabled = bool(enabled)
        return self._status()

    # -- presets: a list from the device, and an action with a check before it ----------------------
    def _preset(self, preset: str) -> tuple[str, float, float]:
        for pid, name, v, i in PRESETS:
            if pid == preset:
                if v > self.v_max or i > self.i_max:
                    raise ActionError(f"{name}: {v:g} V, {i:g} A is above the hard limits of {self.v_max:g} V, {self.i_max:g} A")
                return name, v, i
        raise ActionError(f"there is no preset {preset!r} (see list_presets)")

    @action("list_presets", "The stored presets: id, name, voltage and current limit.", ui={"group": "Presets", "order": 0})
    async def list_presets(self):
        return {"presets": [{"id": p, "name": n, "voltage_v": v, "current_a": i} for p, n, v, i in PRESETS]}

    @action("check_preset", "What recall_preset would set, or why it is refused. Changes nothing.", PRESET_ARG, ui={"group": "Presets", "order": 1})
    async def check_preset(self, preset):
        name, v, i = self._preset(preset)
        return f"{name}: sets {v:.2f} V and at most {i:.2f} A. The output is {'ON and changes at once' if self.enabled else 'off and stays off'}."

    @action(
        "recall_preset",
        "Take over the setpoints of a preset. The output stays as it is, on or off.",
        PRESET_ARG,
        mutating=True,
        confirm=True,
        check_action="check_preset",
        ui={"group": "Presets", "order": 2},
    )
    async def recall_preset(self, preset):
        if not self.link:
            raise ActionError("the supply does not answer: nothing was changed")
        _, self.v_set, self.i_set = self._preset(preset)
        return self._status()

    # -- limits/1 -------------------------------------------------------------------------------
    @action(
        "get_limits",
        "Hard limits enforced by the supply on every setpoint, and the hardware maximum.",
        ui={"group": "Limits", "order": 0},
    )
    async def get_limits(self):
        return {"v_max": self.v_max, "i_max": self.i_max, "hardware": {"v_max": HW_MAX_V, "i_max": HW_MAX_I}}

    @action(
        "set_limits",
        "Change the hard limits. Protected: only when the user explicitly asked for this exact change. "
        "Setpoints above new, lower limits are lowered to them.",
        {
            "type": "object",
            "properties": {
                "v_max": _num(0.1, HW_MAX_V, "Voltage limit", "V", 0.1, slider=False),
                "i_max": _num(0.01, HW_MAX_I, "Current limit", "A", 0.01, slider=False),
            },
            "additionalProperties": False,
        },
        mutating=True,
        access="explicit",
        confirm=True,
        ui={"group": "Limits", "order": 1},
    )
    async def set_limits(self, v_max=None, i_max=None):
        if v_max is None and i_max is None:
            raise ActionError("give v_max and/or i_max")
        old = {"v_max": self.v_max, "i_max": self.i_max}
        if v_max is not None:
            self.v_max = float(v_max)
        if i_max is not None:
            self.i_max = float(i_max)
        lowered = {}
        if self.v_set > self.v_max:
            self.v_set = lowered["v_set"] = self.v_max
        if self.i_set > self.i_max:
            self.i_set = lowered["i_set"] = self.i_max
        self.emit_event("limits_changed", {"old": old, "new": {"v_max": self.v_max, "i_max": self.i_max}, "setpoints_lowered": lowered}, level="warning")
        if self.stop_latch:
            self.manifest_changed()  # the setpoints' ranges follow the limits
        return {"v_max": self.v_max, "i_max": self.i_max, "setpoints_lowered": lowered}

    # -- protection -------------------------------------------------------------------------------
    @action(
        "reset_protection",
        "Clear a tripped protection (e.g. after a short circuit). The output stays off. Only a person in the dashboard may do this.",
        mutating=True,
        access="dashboard",
        confirm=True,
        ui={"group": "Protection"},
    )
    async def reset_protection(self):
        was, self.tripped = self.tripped, None
        short = self.load_ohm < SHORT_OHM
        msg = (f"{was} protection reset" if was else "no protection was tripped (nothing to reset)") + "; the output stays off"
        if short:
            msg += f"; the load is still a short circuit ({self.load_ohm:g} ohm): it trips again when the output is switched on"
        # always an event, also when nothing was tripped (e.g. after an agent restart, which forgets a
        # trip): it clears the alarm the dashboard still shows
        self.emit_event("protection_reset", {"protection": was, "message": msg}, level="info", clears=["protection_tripped"])
        return {"reset": was is not None, "protection": None, "load_still_short": short, "enabled": self.enabled, "message": msg}

    @action(
        "release_stop",
        "Release a STOP, so the output can be used again. Only when the user asked for it and the reason for the STOP is gone. The output stays off: switching it on is a separate set_output.",
        mutating=True,
        access="explicit",
        confirm=True,
        ui={"group": "Protection"},
    )
    async def release_stop(self):
        if not self.link:
            raise ActionError("the supply does not answer: whether its output is off is not known, so the STOP stays active")
        was, self.stopped = self.stopped, False
        msg = "STOP released; the output stays off" if was else "no STOP was active"
        self.emit_event("stop_released", {"message": msg}, clears=["stop_active"])
        return {"released": was, "enabled": self.enabled, "message": msg}

    @action(
        "wait_until_off",
        "Wait until the output is off (switched off, protection tripped, emergency stop), at most timeout_s. Other actions keep working meanwhile. Give the call a timeout_ms longer than timeout_s.",
        {"type": "object", "properties": {"timeout_s": {"type": "number", "minimum": 0.1, "maximum": 280, "default": 20, "description": "Longest wait", "ui": {"unit": "s"}}}, "additionalProperties": False},
        ui={"group": "Waiting"},
        concurrent=True,
    )
    async def wait_until_off(self, timeout_s=20):
        end = time.monotonic() + float(timeout_s)
        while (self.enabled or not self.link) and time.monotonic() < end:
            await asyncio.sleep(0.05)
        return {"off": not self.enabled if self.link else None, "protection": self.tripped}

    @action(
        "calibrate",
        "Calibration of the output. Only on the supply itself (front panel); listed for information.",
        mutating=True,
        access="none",
        ui={"group": "Protection"},
    )
    async def calibrate(self):  # never reached through the hub
        raise ActionError("calibration is only available on the device itself")

    # -- simulation -------------------------------------------------------------------------------
    @action(
        "set_load",
        "Simulation only: resistance of the simulated load. Below 0.5 ohm counts as a short circuit and trips the protection.",
        {"type": "object", "properties": {"ohms": {"type": "number", "minimum": 0.01, "maximum": 100000, "description": "Load resistance"}}, "required": ["ohms"], "additionalProperties": False},
        mutating=True,
        ui={"group": "Simulation", "unit": "Ω"},
    )
    async def set_load(self, ohms):
        self.load_ohm = float(ohms)
        return self._status()

    @action(
        "set_link",
        "Simulation only: whether the supply answers its controller. While it does not, its values are unknown and an emergency stop cannot be confirmed.",
        {"type": "object", "properties": {"answers": {"type": "boolean", "description": "The supply answers"}}, "required": ["answers"], "additionalProperties": False},
        mutating=True,
        ui={"group": "Simulation"},
        advanced=True,
    )
    async def set_link(self, answers):
        self.link = bool(answers)
        if self.link and self.off_pending:
            self.enabled = self.off_pending = False
        return self._status()

    @action("emergency_stop", "Switch the output off immediately.", mutating=True)
    async def emergency_stop(self):
        if self.stop_latch and not self.stopped:
            self.stopped = True
            self.emit_event("stop_active", {"message": "STOP: the output stays off until it is released"}, level="warning")
        if not self.link:  # say so: whoever pressed STOP must not think that the output is off
            self.off_pending = True
            raise ActionError("the supply does not answer: whether its output is off is not known, check it")
        self.enabled = False
        return {"output": "off"}
