"""Rigol MHO900 series oscilloscope (tested target: MHO934).

Command syntax from the MHO900 Programming Guide, see docs/RIGOL_MHO900.md.
Only the SCPI port is used; nothing else on the instrument is touched.
"""

from __future__ import annotations

import asyncio
import time

from .. import protocol, waveform
from ..scpi import ScpiError, locked
from .base import ActionError, action
from .scpi_raw import ScpiRawDriver

CHANNELS = ["CHAN1", "CHAN2", "CHAN3", "CHAN4", "MATH1", "MATH2", "MATH3", "MATH4"]
MEASURE_ITEMS = [
    "VMAX", "VMIN", "VPP", "VTOP", "VBASE", "VAMP", "VAVG", "VRMS", "OVERSHOOT", "PRESHOOT",
    "MAREA", "MPAREA", "PERIOD", "FREQUENCY", "RTIME", "FTIME", "PWIDTH", "NWIDTH", "PDUTY",
    "NDUTY", "TVMAX", "TVMIN", "PSLEWRATE", "NSLEWRATE", "VUPPER", "VMID", "VLOWER", "PVRMS",
    "PPULSES", "NPULSES", "PEDGES", "NEDGES", "RRDELAY", "RFDELAY", "FRDELAY", "FFDELAY",
    "RRPHASE", "RFPHASE", "FRPHASE", "FFPHASE", "ACRMS",
]
MEASURE_SOURCES = CHANNELS + [f"D{i}" for i in range(16)]
SCPI_SOURCE = {f"CHAN{i}": f"CHANnel{i}" for i in range(1, 5)}
DEFAULT_ESTOP = [":SOURce1:OUTPut:STATe OFF", ":SOURce2:OUTPut:STATe OFF"]


def _num(text: str):
    try:
        v = float(text)
    except ValueError:
        return text
    if abs(v) >= waveform.INVALID_THRESHOLD:
        return None
    return int(v) if v.is_integer() and abs(v) < 1e15 else v


class RigolMhoDriver(ScpiRawDriver):
    vendor = "RIGOL"
    model = "MHO900 series"
    kind = "oscilloscope"
    description = "Rigol MHO900 series oscilloscope (12-bit, 4 channels)."
    supports_scpi = True
    # its web control serves the screen as H.264 at /ws/display and takes taps at /ws/control
    remote_screen_size = (1024, 600)

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.channels = int(self.options.get("channels", 4))
        self.byteorder = self.options.get("word_byteorder", "little")
        self.raw_max_points = int(self.options.get("raw_max_points", 1_000_000))
        self.raw_window_points = int(self.options.get("raw_window_points", 250_000))
        self.csv_max_bytes = int(self.options.get("csv_max_bytes", 100_000))
        self.screenshot_timeout_s = float(self.options.get("screenshot_timeout_s", 10.0))
        if "emergency_stop_commands" not in self.options:
            self.emergency_stop_commands = list(DEFAULT_ESTOP)

    # -- simple actions ---------------------------------------------------------------------
    @action("screenshot", "Capture the current screen as a PNG image.")
    async def screenshot(self):
        try:
            data = await self.scpi_client.query_block(":DISPlay:DATA? PNG", self.screenshot_timeout_s)
        except ScpiError as exc:
            raise ActionError(f"screenshot failed: {exc}") from None
        if protocol.sniff_image_mime(data) != "image/png":
            raise ActionError(f"instrument returned {len(data)} bytes that are not a PNG")
        return [protocol.image(data, "image/png")]

    @action("run", "Start acquisition (:RUN).", mutating=True)
    async def run(self):
        return await self._simple(":RUN")

    @action("stop", "Stop acquisition (:STOP). Needed before RAW waveform reads.", mutating=True)
    async def stop(self):
        return await self._simple(":STOP")

    @action("single", "Arm a single acquisition (:SINGle).", mutating=True)
    async def single(self):
        return await self._simple(":SINGle")

    async def _simple(self, cmd: str):
        # The MHO934 reports the new trigger status a few hundred ms after the command, so poll
        # briefly until it matches (STOP after :STOP, not STOP after :RUN, changed after :SINGle).
        try:
            before = (await self.scpi_client.query_text(":TRIGger:STATus?")).upper()
            await self.scpi_client.write(cmd)
            deadline = time.monotonic() + 2.0
            while True:
                status = (await self.scpi_client.query_text(":TRIGger:STATus?")).upper()
                settled = {":RUN": status != "STOP", ":STOP": status == "STOP"}.get(cmd, status != before)
                if settled or time.monotonic() >= deadline:
                    break
                await asyncio.sleep(0.1)
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None
        return protocol.json_content({"sent": cmd, "trigger_status": status})

    @action(
        "measure",
        "Read one of the scope's built-in measurements (:MEASure:ITEM?). Returns null if the "
        "measurement is invalid (e.g. no edges). Delay/phase items need source2.",
        {
            "type": "object",
            "properties": {
                "item": {"type": "string", "enum": MEASURE_ITEMS},
                "source": {"type": "string", "enum": MEASURE_SOURCES, "default": "CHAN1"},
                "source2": {"type": "string", "enum": MEASURE_SOURCES},
            },
            "required": ["item"],
            "additionalProperties": False,
        },
    )
    async def measure(self, item: str, source: str = "CHAN1", source2: str | None = None):
        src = SCPI_SOURCE.get(source, source)
        cmd = f":MEASure:ITEM? {item},{src}"
        if source2:
            cmd += f",{SCPI_SOURCE.get(source2, source2)}"
        try:
            ans = await self.scpi_client.query_text(cmd)
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None
        return protocol.json_content({"item": item, "source": source, "source2": source2, "value": _num(ans), "raw": ans})

    # -- settings ---------------------------------------------------------------------------
    @action("get_settings", "Compact JSON with timebase, acquisition, trigger and per-channel settings.")
    async def get_settings(self):
        q = {
            "timebase_scale_s": ":TIMebase:MAIN:SCALe?",
            "timebase_offset_s": ":TIMebase:MAIN:OFFSet?",
            "sample_rate_sa_s": ":ACQuire:SRATe?",
            "memory_depth": ":ACQuire:MDEPth?",
            "acquire_type": ":ACQuire:TYPE?",
        }
        trig = {
            "status": ":TRIGger:STATus?",
            "sweep": ":TRIGger:SWEep?",
            "mode": ":TRIGger:MODE?",
            "source": ":TRIGger:EDGE:SOURce?",
            "level_v": ":TRIGger:EDGE:LEVel?",
        }
        out: dict = {}
        errors: list[str] = []
        async with locked(self.scpi_client) as s:

            async def get(cmd):
                try:
                    return _num(await s.query_text(cmd, 2.0))
                except ScpiError as exc:
                    errors.append(f"{cmd}: {exc}")
                    return None

            for k, cmd in q.items():
                out[k] = await get(cmd)
            out["trigger"] = {k: await get(cmd) for k, cmd in trig.items()}
            chans = {}
            for n in range(1, self.channels + 1):
                ch = {"display": await get(f":CHANnel{n}:DISPlay?")}
                if ch["display"] in (1, "1", "ON"):
                    ch["display"] = True
                    for k, sub in (("scale_v_div", "SCALe"), ("offset_v", "OFFSet"), ("coupling", "COUPling"), ("probe", "PROBe")):
                        ch[k] = await get(f":CHANnel{n}:{sub}?")
                else:
                    ch["display"] = False
                chans[f"CHAN{n}"] = ch
            out["channels"] = chans
        if errors:
            out["errors"] = errors
        return protocol.json_content(out)

    # -- waveform ---------------------------------------------------------------------------
    @action(
        "get_waveform",
        "Read a channel's waveform, converted to volts/seconds. Only changes the waveform export "
        "settings (:WAV:SOUR/MODE/FORM/POIN/STAR/STOP), not the acquisition. mode NORM reads the "
        "screen (<= 1000 points); RAW reads the acquisition memory and needs the scope stopped. "
        "output: summary (default; min/max/mean/RMS/Vpp/frequency), decimated (at most max_points "
        "voltages, default 100: time axis as t0_s plus dt_s, or with more points a min/max "
        "envelope per bucket of bucket_s) or csv (size-capped).",
        {
            "type": "object",
            "properties": {
                "channel": {"type": "string", "enum": CHANNELS, "default": "CHAN1"},
                "mode": {"type": "string", "enum": ["NORM", "RAW"], "default": "NORM"},
                "points": {"type": "integer", "minimum": 1},
                "start": {"type": "integer", "minimum": 1, "default": 1},
                "output": {"type": "string", "enum": ["summary", "decimated", "csv"], "default": "summary"},
                "max_points": {"type": "integer", "minimum": 10, "maximum": 1000, "default": 100},
            },
            "additionalProperties": False,
        },
    )
    async def get_waveform(self, channel="CHAN1", mode="NORM", points=None, start=1, output="summary", max_points=100):
        if mode == "RAW" and channel.startswith("MATH"):
            raise ActionError("MATH channels can only be read in NORM mode")
        t0 = time.monotonic()
        try:
            async with locked(self.scpi_client) as s:
                if mode == "RAW":
                    status = (await s.query_text(":TRIGger:STATus?")).upper()
                    if status != "STOP":
                        raise ActionError(
                            f"RAW mode reads the acquisition memory and needs the scope stopped "
                            f"(trigger status is {status}). Call the 'stop' action first."
                        )
                await s.write(f":WAVeform:SOURce {channel}")
                await s.write(f":WAVeform:MODE {mode}")
                await s.write(":WAVeform:FORMat WORD")
                if mode == "NORM":
                    n = min(points or 1000, 1000)
                    await s.write(f":WAVeform:POINts {n}")
                    pre = waveform.parse_preamble(await s.query_text(":WAVeform:PREamble?"))
                    raw = waveform.decode_raw(await s.query_block(":WAVeform:DATA?", 10.0), "WORD", self.byteorder)
                    start_index = 0
                else:
                    pre = waveform.parse_preamble(await s.query_text(":WAVeform:PREamble?"))
                    # Points in memory: :ACQuire:MDEPth? when numeric, else the preamble (verify
                    # on the instrument which one is authoritative in RAW mode).
                    depth = _num(await s.query_text(":ACQuire:MDEPth?"))
                    available = int(depth) if isinstance(depth, (int, float)) and depth > 0 else pre.points
                    first = max(1, start)
                    if first > available:
                        raise ActionError(f"start {first} is beyond the {available} points in memory")
                    n = min(points or available, available - first + 1, self.raw_max_points)
                    raw = await self._read_raw_windows(s, first, n)
                    start_index = first - 1
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None
        if pre.format != 1:
            raise ActionError(f"instrument reports format {pre.format_name}, expected WORD")
        volts = waveform.raw_to_volts(raw, pre)
        meta = {
            "channel": channel,
            "mode": mode,
            "preamble": pre.to_dict(),
            "read_time_s": round(time.monotonic() - t0, 3),
        }
        if mode == "RAW" and points is None and pre.points > self.raw_max_points:
            meta["note"] = f"memory holds {pre.points} points; read the first {len(volts)} (raw_max_points)"
        if output == "summary":
            return protocol.json_content(dict(meta, summary=waveform.summarize(volts, pre, start_index)))
        if output == "decimated":
            return protocol.json_content(dict(meta, decimated=waveform.decimate_minmax(volts, pre, max_points, start_index)))
        csv = waveform.to_csv(volts, pre, self.csv_max_bytes, start_index)
        meta.pop("preamble")
        return [protocol.json_content(meta), protocol.text(csv)]

    async def _read_raw_windows(self, s, first: int, n: int):
        from array import array

        out = array("H")
        pos = first
        last = first + n - 1
        while pos <= last:
            end = min(last, pos + self.raw_window_points - 1)
            await s.write(f":WAVeform:STARt {pos}")
            await s.write(f":WAVeform:STOP {end}")
            data = await s.query_block(":WAVeform:DATA?", 30.0)
            chunk = waveform.decode_raw(data, "WORD", self.byteorder)
            if len(chunk) == 0:
                raise ActionError(f"instrument returned no data for points {pos}..{end}")
            out.extend(chunk)
            pos += len(chunk)
        return out
