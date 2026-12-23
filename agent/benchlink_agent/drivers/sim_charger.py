"""Simulated power supply that also charges batteries, runs programs and records (docs/traits/README.md).

For building and testing the traits battery_charger/1, sequencer/1 and recorder/1 without hardware. It
is the simulated supply (sim_psu) with a latched STOP; a charge or a program controls its output while it
runs, supervises itself and goes on when the connection to benchlink is lost.

agent.toml:

    [[device]]
    id = "charger-sim"
    driver = "sim_charger"
    key_env = "BENCHLINK_KEY_CHARGER"
    [device.options]
    charge_s = 20         # how long a simulated charge takes
    step_s = 0.5          # how long one step of a program takes
"""

from __future__ import annotations

import asyncio
import time
from datetime import datetime, timezone

from .. import protocol
from .base import ActionError, action
from .sim_psu import SimPsuDriver

BATTERIES = [
    {"id": "b1", "name": "Drone pack 1", "cells": 4, "capacity_ah": 5.0, "chemistry": "NMC", "v_full": 16.8, "current_a": 2.5},
    {"id": "b2", "name": "Car battery", "cells": 6, "capacity_ah": 60.0, "chemistry": "lead", "v_full": 14.4, "current_a": 4.0},
    {"id": "b3", "name": "E-bike pack", "cells": 13, "capacity_ah": 12.0, "chemistry": "NMC", "v_full": 54.6, "current_a": 2.0},
]
#: Stored programs: a list of voltages; the format is the device's own (sequencer/1 does not define it).
SEQUENCES = [
    {"id": "p1", "name": "Sweep 0 to 10 V", "current_a": 1.0, "volts": [float(v) for v in range(11)], "end": "off"},
    {"id": "p2", "name": "Soft start 12 V", "current_a": 2.0, "volts": [3.0, 6.0, 9.0, 12.0], "end": "off"},
    {"id": "p3", "name": "Relay test 48 V", "current_a": 1.0, "volts": [24.0, 48.0], "end": "off"},
]


def _id_arg(name: str, action_name: str, items: str, what: str, **more) -> dict:
    ui = {"options_from": {"action": action_name, "items": items, "value": "id", "label": "name"}}
    return {
        "type": "object",
        "properties": {name: {"type": "string", "maxLength": 32, "description": f"{what}, from {action_name}", "ui": ui}, **more},
        "required": [name],
        "additionalProperties": False,
    }


BATTERY = _id_arg("battery_id", "list_batteries", "batteries", "The battery")
CHARGE = _id_arg(
    "battery_id",
    "list_batteries",
    "batteries",
    "The battery",
    current_a={"type": "number", "minimum": 0.1, "maximum": 24, "description": "Charge current; without it the battery's own", "ui": {"unit": "A", "step": 0.1}},
    storage={"type": "boolean", "description": "Charge only to the storage level (60 %)"},
)
SEQUENCE = _id_arg("sequence_id", "list_sequences", "sequences", "The program")
RECORDING = _id_arg("recording_id", "list_recordings", "recordings", "The recording")


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


class SimChargerDriver(SimPsuDriver):
    model = "Simulated charger"
    description = (
        "Simulated single-output power supply that also charges batteries, runs programs and records. Nothing real is "
        "connected. When the connection to benchlink is lost, its output stays as it is: a charge or a program supervises itself."
    )
    traits = [*SimPsuDriver.traits, "battery_charger/1", "sequencer/1", "recorder/1"]

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.stop_latch = True
        self.telemetry_channels = [*SimPsuDriver.telemetry_channels, {"name": "out1.cc", "label": "Constant current"}, {"name": "charge.soc", "unit": "%", "label": "Battery charge"}]
        self.charge_s = float(self.options.get("charge_s", 20))
        self.step_s = float(self.options.get("step_s", 0.5))
        self.job: asyncio.Task | None = None  # the charge or the program that controls the output
        self.needs = (0.0, 0.0)  # the highest voltage and current it sets
        self.charge: dict = {"active": False, "phase": None, "text": "No charge yet.", "outcome": None}
        self.charges: dict[str, list[dict]] = {}
        self.run: dict = {"active": False, "state": "idle", "text": "No program has run yet."}
        self.results: list[list[float]] = []
        self.recordings: list[dict] = []
        self.recorder: asyncio.Task | None = None

    # -- the supply underneath: locked while something controls it --------------------------------
    @property
    def busy(self) -> str | None:
        return "A charge controls the output." if self.charge["active"] else "A program controls the output." if self.run["active"] else None

    def _lock(self) -> dict:
        d = super()._lock()
        return {**d, "locked": d["locked"] or self.busy}

    async def read_telemetry(self) -> dict:
        return {**await super().read_telemetry(), "charge.soc": self.charge.get("soc") and round(self.charge["soc"] * 100, 1)}

    async def set_output(self, voltage_v=None, current_a=None, enabled=None):
        if self.busy:
            raise ActionError(f"{self.busy} Stop it first; nothing was changed.")
        return await super().set_output(voltage_v, current_a, enabled)

    async def recall_preset(self, preset):
        if self.busy:
            raise ActionError(f"{self.busy} Stop it first; nothing was changed.")
        return await super().recall_preset(preset)

    async def set_limits(self, v_max=None, i_max=None):
        """Lower limits always take effect; a charge or a program that needs more than them ends."""
        res = await super().set_limits(v_max, i_max)
        if self.busy and (self.needs[0] > self.v_max or self.needs[1] > self.i_max):
            await self._end_job(f"it needs more than the new hard limits of {self.v_max:g} V, {self.i_max:g} A")
        return res

    async def emergency_stop(self):
        try:
            return await super().emergency_stop()
        finally:  # also when the supply does not answer: nothing goes on
            await self._end_job("stopped by STOP")

    async def close(self) -> None:
        for t in (self.job, self.recorder):
            if t:
                t.cancel()
        await super().close()

    def _may_start(self) -> None:
        if self.busy:
            raise ActionError(f"{self.busy} Stop it first.")
        lock = super()._lock()["locked"]
        if lock:
            raise ActionError(lock)
        if self.enabled:
            raise ActionError("The output is on: switch it off first.")

    async def _end_job(self, why: str) -> None:
        job, self.job = self.job, None
        if job and not job.done():
            job.cancel(why)
            await asyncio.wait([job])

    # -- battery_charger/1 ------------------------------------------------------------------------
    def _battery(self, battery_id: str) -> dict:
        for b in BATTERIES:
            if b["id"] == battery_id:
                return b
        raise ActionError(f"there is no battery {battery_id!r} (see list_batteries)")

    def _plan(self, battery_id: str, current_a: float | None, storage: bool) -> tuple[dict, float, str]:
        b = self._battery(battery_id)
        amps = float(current_a or b["current_a"])
        self._may_start()
        if b["v_full"] > self.v_max or amps > self.i_max:
            raise ActionError(f"{b['name']}: {b['v_full']:.2f} V at {amps:.2f} A is above the hard limits of {self.v_max:g} V, {self.i_max:g} A")
        end = "to the storage level (60 %)" if storage else f"to {b['v_full']:.2f} V"
        return b, amps, f"{b['cells']} cells of {b['chemistry']}, {end} at {amps:.2f} A."

    @action("list_batteries", "The stored batteries with their ids.", ui={"group": "Charging", "order": 0})
    async def list_batteries(self):
        return {"batteries": BATTERIES}

    @action("check_charge", "Check a charge without starting it: what would happen, or why it may not start.", CHARGE, ui={"group": "Charging", "order": 1})
    async def check_charge(self, battery_id, current_a=None, storage=False):
        return f"Ready: {self._plan(battery_id, current_a, storage)[2]}"

    @action(
        "start_charge",
        "Charge a stored battery. Call check_charge with the same arguments first and tell the user what it says; start only when "
        "they asked for it. Follow it with get_charge_status.",
        CHARGE,
        mutating=True,
        access="explicit",
        confirm=True,
        check_action="check_charge",
        ui={"group": "Charging", "order": 2},
    )
    async def start_charge(self, battery_id, current_a=None, storage=False):
        b, amps, text = self._plan(battery_id, current_a, storage)
        self.charge = {
            "active": True, "battery": {"id": b["id"], "name": b["name"]}, "phase": "cc", "phase_name": "constant current", "outcome": "running",
            "text": f"Charging {b['name']}: {text}", "started_utc": _now(), "elapsed_s": 0, "remaining_s": self.charge_s,
            "v": None, "i": None, "ah": 0.0, "wh": 0.0, "soc": 0.3,
        }  # fmt: skip
        self.needs = (b["v_full"], amps)
        self.job = asyncio.create_task(self._charge(b, amps, 0.6 if storage else 1.0))
        await asyncio.sleep(0)  # started: a stop right after this ends it properly
        self.emit_event("charge_started", {"message": self.charge["text"]})
        return self.charge

    async def _charge(self, b: dict, amps: float, goal: float) -> None:
        c, t0 = self.charge, time.monotonic()
        self.v_set, self.i_set, self.enabled = b["v_full"], amps, True
        outcome, why = "aborted", ""
        try:
            while True:
                t = time.monotonic() - t0
                f = min(1.0, t / self.charge_s)
                cv = f > 0.7
                amps_now = amps * (1 - (f - 0.7) / 0.3 * 0.9) if cv else amps
                volts = b["v_full"] * (1 if cv else 0.88 + 0.12 * f / 0.7)
                self.load_ohm = volts / amps_now  # the simulated load draws what the battery would
                soc = 0.3 + (goal - 0.3) * f
                ah = (soc - 0.3) * b["capacity_ah"]
                c.update(
                    phase="cv" if cv else "cc", phase_name="constant voltage" if cv else "constant current", soc=round(soc, 3), v=round(volts, 3), i=round(amps_now, 3),
                    ah=round(ah, 3), wh=round(ah * volts, 2), elapsed_s=round(t, 1), remaining_s=round(self.charge_s - min(t, self.charge_s), 1),
                )  # fmt: skip
                if not self.enabled or self.tripped:
                    why = "the output went off"
                    break
                if f >= 1:
                    outcome = "done"
                    break
                await asyncio.sleep(0.1)
        except asyncio.CancelledError as e:
            why = str(e) or "stopped"
        finally:
            self.enabled = False
            text = f"Charged {b['name']}: {c['ah']:.2f} Ah, {c['wh']:.1f} Wh." if outcome == "done" else f"Charge of {b['name']} ended: {why}. {c['ah']:.2f} Ah charged."
            c.update(active=False, outcome=outcome, phase=outcome, phase_name=outcome, text=text, v=None, i=None, remaining_s=None)
            self.charges.setdefault(b["id"], []).insert(0, {k: c[k] for k in ("started_utc", "elapsed_s", "outcome", "text", "ah", "wh")})
            self.emit_event("charge_done" if outcome == "done" else "charge_aborted", {"message": text}, level="info" if outcome == "done" else "warning")

    @action("get_charge_status", "The running charge or the last one: phase, voltage, current, charge, energy, time left, and how it ended.", ui={"group": "Charging", "order": 3})
    async def get_charge_status(self):
        return self.charge

    @action("stop_charge", "End the running charge; the output goes off.", mutating=True, ui={"group": "Charging", "order": 4})
    async def stop_charge(self):
        if self.charge["active"]:
            await self._end_job("stopped")
        return self.charge

    @action("get_charge_history", "The last charges of a battery, newest first.", BATTERY, ui={"group": "Charging", "order": 5})
    async def get_charge_history(self, battery_id):
        return {"charges": self.charges.get(self._battery(battery_id)["id"], [])[:50]}

    # -- sequencer/1 --------------------------------------------------------------------------------
    def _sequence(self, sequence_id: str) -> dict:
        for s in SEQUENCES:
            if s["id"] == sequence_id:
                return s
        raise ActionError(f"there is no program {sequence_id!r} (see list_sequences)")

    @action("list_sequences", "The stored programs with their ids.", ui={"group": "Programs", "order": 0})
    async def list_sequences(self):
        return {"sequences": [{"id": s["id"], "name": s["name"], "steps": len(s["volts"])} for s in SEQUENCES]}

    @action("get_sequence", "A stored program with its steps.", SEQUENCE, ui={"group": "Programs", "order": 1})
    async def get_sequence(self, sequence_id):
        return self._sequence(sequence_id)

    @action("check_sequence", "Check a program without running it: what it does, or why it cannot run.", SEQUENCE, ui={"group": "Programs", "order": 2})
    async def check_sequence(self, sequence_id):
        s = self._sequence(sequence_id)
        self._may_start()
        top = max(s["volts"])
        if top > self.v_max or s["current_a"] > self.i_max:
            raise ActionError(f"{s['name']}: {top:g} V, {s['current_a']:g} A is above the hard limits of {self.v_max:g} V, {self.i_max:g} A")
        return f"Ready: {len(s['volts'])} steps, at most {top:.2f} V and {s['current_a']:.2f} A, about {len(s['volts']) * self.step_s:.0f} s, ends with the output off."

    @action(
        "run_sequence",
        "Run a stored program. It controls the output until it ends; follow it with get_sequence_status.",
        SEQUENCE,
        mutating=True,
        check_action="check_sequence",
        ui={"group": "Programs", "order": 3},
    )
    async def run_sequence(self, sequence_id):
        await self.check_sequence(sequence_id)
        s = self._sequence(sequence_id)
        self.results = []
        self.run = {"active": True, "state": "running", "name": s["name"], "step": 1, "steps": len(s["volts"]), "progress": 0.0, "elapsed_s": 0, "remaining_s": len(s["volts"]) * self.step_s, "text": ""}
        self.needs = (max(s["volts"]), s["current_a"])
        self.job = asyncio.create_task(self._program(s))
        await asyncio.sleep(0)  # started: a stop right after this ends it properly
        self.emit_event("program_started", {"message": f"{s['name']} started"})
        return self.run

    async def _program(self, s: dict) -> None:
        r, n, t0 = self.run, len(s["volts"]), time.monotonic()
        self.load_ohm, self.i_set, self.v_set, self.enabled = 10.0, s["current_a"], 0.0, True
        state, why = "aborted", "the output went off"
        try:
            for k, volts in enumerate(s["volts"]):
                self.v_set = volts
                end = t0 + (k + 1) * self.step_s
                while (left := end - time.monotonic()) > 0:
                    t = time.monotonic() - t0
                    r.update(step=k + 1, progress=round(min(1.0, t / (n * self.step_s)), 3), elapsed_s=round(t, 1), remaining_s=round(n * self.step_s - t, 1), text=f"Step {k + 1} of {n}: hold {volts:.2f} V.")
                    await asyncio.sleep(min(0.1, left))
                m = self._measure()
                if not self.enabled:
                    break
                self.results.append([k + 1, volts, m["v"], m["i"]])
            else:
                state = "done"
        except asyncio.CancelledError as e:
            why = str(e) or "stopped"
        finally:
            self.enabled = False
            text = f"{s['name']}: finished, {len(self.results)} readings." if state == "done" else f"{s['name']} ended at step {r['step']}: {why}."
            r.update(active=False, state=state, text=text, remaining_s=None, progress=1.0 if state == "done" else r["progress"])
            self.emit_event("program_done" if state == "done" else "program_aborted", {"message": text}, level="info" if state == "done" else "warning")

    @action("get_sequence_status", "The running program or the last one: state, step, progress, time.", ui={"group": "Programs", "order": 4})
    async def get_sequence_status(self):
        return self.run

    @action("get_sequence_results", "The readings of the running or last program, as columns and rows.", ui={"group": "Programs", "order": 5})
    async def get_sequence_results(self):
        return {
            "name": self.run.get("name"),
            "columns": [{"name": "Step"}, {"name": "Setpoint", "unit": "V"}, {"name": "Voltage", "unit": "V"}, {"name": "Current", "unit": "A"}],
            "rows": self.results,
        }

    @action("stop_sequence", "End the running program; the output goes off.", mutating=True, ui={"group": "Programs", "order": 6})
    async def stop_sequence(self):
        if self.run["active"]:
            await self._end_job("stopped")
        return self.run

    # -- recorder/1 -----------------------------------------------------------------------------------
    def _listed(self, r: dict) -> dict:
        return {
            "id": r["id"], "name": r["name"], "active": r["active"], "started_utc": r["started_utc"],
            "duration_s": round(r["rows"][-1][0], 1) if r["rows"] else 0, "rows": len(r["rows"]), "bytes": len(self._csv(r)),
        }  # fmt: skip

    @staticmethod
    def _csv(r: dict) -> bytes:
        return ("t_s,voltage_v,current_a\r\n" + "".join(f"{t:.1f},{v:.3f},{i:.4f}\r\n" for t, v, i in r["rows"])).encode()

    @action("list_recordings", "The recordings, newest first; the running one has active: true.", ui={"group": "Recording", "order": 0})
    async def list_recordings(self):
        return {"recordings": [self._listed(r) for r in reversed(self.recordings)]}

    @action(
        "start_recording",
        "Record voltage and current until stop_recording.",
        {"type": "object", "properties": {"name": {"type": "string", "maxLength": 48, "description": "Name of the recording"}}, "additionalProperties": False},
        mutating=True,
        ui={"group": "Recording", "order": 1},
    )
    async def start_recording(self, name=""):
        if self.recorder and not self.recorder.done():
            raise ActionError("a recording is running: stop it first")
        n = len(self.recordings) + 1
        rec = {"id": f"r{n}", "name": name.strip() or f"Recording {n}", "active": True, "started_utc": _now(), "rows": []}
        self.recordings.append(rec)
        self.recorder = asyncio.create_task(self._record(rec))
        await asyncio.sleep(0)  # started: a stop right after this ends it properly
        return self._listed(rec)

    async def _record(self, rec: dict) -> None:
        t0 = time.monotonic()
        try:
            while len(rec["rows"]) < 36000:
                m = self._measure()
                rec["rows"].append((time.monotonic() - t0, m["v"], m["i"]))
                await asyncio.sleep(0.1)
        finally:
            rec["active"] = False

    @action("stop_recording", "End the running recording.", mutating=True, ui={"group": "Recording", "order": 2})
    async def stop_recording(self):
        if not self.recorder or self.recorder.done():
            raise ActionError("no recording is running")
        self.recorder.cancel()
        await asyncio.wait([self.recorder])
        self.recordings[-1]["active"] = False
        return self._listed(self.recordings[-1])

    @action("get_recording_csv", "A recording as a CSV file.", RECORDING, ui={"group": "Recording", "order": 3})
    async def get_recording_csv(self, recording_id):
        for r in self.recordings:
            if r["id"] == recording_id:
                return protocol.file(f"{r['name']}.csv", self._csv(r), "text/csv")
        raise ActionError(f"there is no recording {recording_id!r} (see list_recordings)")
