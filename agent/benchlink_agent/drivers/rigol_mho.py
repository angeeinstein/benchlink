"""Rigol MHO900 series oscilloscope (tested target: MHO934).

Command syntax from the MHO900 Programming Guide, see docs/RIGOL_MHO900.md.
Only the SCPI port is used; nothing else on the instrument is touched.
"""

from __future__ import annotations

import asyncio
import re
import time

from .. import protocol, waveform
from ..scpi import ScpiError, locked, split_commands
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
NORM_POINTS = 1000  # NORM reads the screen: 1000 points
MEASURE_RETRY_S = 0.3  # the first value after a setting change is often invalid; one retry after this


# Generator setpoints in raw SCPI (short or long form, any case): what limits and read-back cover.
GEN_SET_RE = re.compile(
    r"^:?SOUR(?:CE)?([12])?:(?:"
    r"(?P<freq>FREQ(?:UENCY)?(?::FIX(?:ED)?)?)"
    r"|VOLT(?:AGE)?(?::LEV(?:EL)?)?(?::IMM(?:EDIATE)?)?(?:(?P<ampl>:AMPL(?:ITUDE)?)|(?P<offs>:OFFS(?:ET)?)|(?P<high>:HIGH)|(?P<low>:LOW))?"
    r")$",
    re.IGNORECASE,
)
GEN_QUERY = {"freq": ":SOURce{n}:FREQuency?", "ampl": ":SOURce{n}:VOLTage:AMPLitude?", "offs": ":SOURce{n}:VOLTage:OFFSet?",
             "high": ":SOURce{n}:VOLTage:HIGH?", "low": ":SOURce{n}:VOLTage:LOW?"}
_SI = {"G": 1e9, "MA": 1e6, "K": 1e3, "M": 1e-3, "U": 1e-6, "N": 1e-9}


def parse_scpi_number(text: str, freq: bool = False) -> float | None:
    """A SCPI number with optional SI prefix and unit (5, 5V, 500mV, 1kHz, 1MHz, 1E3); None if it is
    not one (MAX, MIN, ...). As in SCPI, M is milli, except MHZ (mega)."""
    m = re.fullmatch(r"\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)\s*([A-Za-z]*)\s*", text)
    if not m:
        return None
    v, unit = float(m.group(1)), m.group(2).upper()
    for u in ("VPP", "HZ", "V"):
        if unit.endswith(u):
            if u == "HZ" and unit == "MHZ":
                return v * 1e6
            unit = unit[: -len(u)]
            break
    if not unit:
        return v
    if freq and unit == "M":  # bare "M" on a frequency: milli, as SCPI says
        return v * 1e-3
    return v * _SI[unit] if unit in _SI else None


def resolve_headers(command: str) -> list[tuple[str, str]]:
    """(absolute header, argument) for each ';' part, with SCPI's relative paths resolved: a header
    without a leading ':' continues the path of the one before (':SOUR1:FUNC SIN;VOLT 10' sets
    :SOUR1:VOLT). Any whitespace separates header and argument; common commands (*RST) keep the path."""
    out, path = [], ":"
    for part in split_commands(command):
        bits = part.strip().split(None, 1)
        if not bits:
            continue
        header, arg = bits[0], (bits[1].strip() if len(bits) > 1 else "")
        if header.startswith("*"):
            out.append((header, arg))
            continue
        full = header if header.startswith(":") else path + header
        path = full[: full.rfind(":") + 1]
        out.append((full, arg))
    return out


GEN_RISKY_RE = re.compile(r"^:?SOUR(?:CE)?[12]?:.*(APPL|VOLT|FREQ|AMPL|OFFS|HIGH|LOW|LEV)", re.IGNORECASE)


def generator_setpoint(header: str, arg: str) -> tuple[int, str, str] | None:
    """(channel, kind, value text) if an absolute header with its argument sets a generator value."""
    m = GEN_SET_RE.match(header)
    if not m or header.endswith("?") or not arg.strip():
        return None
    kind = next(k for k in ("freq", "ampl", "offs", "high", "low") if m.group(k)) if any(m.group(k) for k in ("freq", "ampl", "offs", "high", "low")) else "ampl"
    return int(m.group(1) or 1), kind, arg.strip()


def measure_unit(item: str) -> str | None:
    """Unit of a :MEASure:ITEM? result (phase in degrees)."""
    if item.endswith("PHASE"):
        return "deg"
    if item.endswith("DELAY") or item in ("PERIOD", "RTIME", "FTIME", "PWIDTH", "NWIDTH", "TVMAX", "TVMIN"):
        return "s"
    if item == "FREQUENCY":
        return "Hz"
    if item in ("PDUTY", "NDUTY", "OVERSHOOT", "PRESHOOT"):
        return "%"
    if item in ("MAREA", "MPAREA"):
        return "V*s"
    if item in ("PSLEWRATE", "NSLEWRATE"):
        return "V/s"
    if item in ("PPULSES", "NPULSES", "PEDGES", "NEDGES"):
        return None  # counts
    return "V"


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
        self.generator_channels = int(self.options.get("generator_channels", 2))  # built-in AFG outputs
        # optional generator limits, checked on raw SCPI before anything is sent (options)
        self.gen_limits = {
            "ampl": self.options.get("generator_max_vpp"),
            "freq": self.options.get("generator_max_frequency_hz"),
            "offs": self.options.get("generator_max_abs_v"),
            "high": self.options.get("generator_max_abs_v"),
            "low": self.options.get("generator_max_abs_v"),
        }
        if "emergency_stop_commands" not in self.options:
            self.emergency_stop_commands = list(DEFAULT_ESTOP)

    # -- raw SCPI with generator limits and read-back ---------------------------------------------
    @action(
        "scpi",
        "Send a raw SCPI command; queries return the answer.",
        {
            "type": "object",
            "properties": {
                "command": {"type": "string", "maxLength": 4096},
                "timeout_ms": {"type": "integer", "minimum": 100, "maximum": 600000},
            },
            "required": ["command"],
            "additionalProperties": False,
        },
        mutating=True,
    )
    async def scpi(self, command: str, timeout_ms: int | None = None):
        parts = resolve_headers(command)
        sets = [g for g in (generator_setpoint(h, a) for h, a in parts) if g]
        if any(v is not None for v in self.gen_limits.values()):
            # with limits set, other ways of setting levels or the frequency (APPLy, modulation, ...)
            # are refused rather than passed unchecked
            for h, a in parts:
                if not h.endswith("?") and not generator_setpoint(h, a) and GEN_RISKY_RE.match(h):
                    raise ActionError(f"refused: '{h}' may change the generator's level or frequency, and limits are set in the agent "
                                      "config; use :SOURce<n>:VOLTage[:AMPLitude], :VOLTage:OFFSet, :VOLTage:HIGH/LOW or :FREQuency")
        for n, kind, arg in sets:
            if kind in ("high", "low") and self.gen_limits["ampl"] is not None:
                # high and low together set the amplitude as well: with an amplitude limit only the
                # direct setters, each checked against its own limit, are allowed
                raise ActionError("refused: :VOLTage:HIGH/LOW change the amplitude too, and generator_max_vpp is set in the agent "
                                  "config; use :VOLTage:AMPLitude and :VOLTage:OFFSet")
            limit = self.gen_limits.get(kind)
            if limit is None:
                continue
            v = parse_scpi_number(arg, freq=kind == "freq")
            name = {"ampl": "amplitude", "freq": "frequency", "offs": "offset", "high": "high level", "low": "low level"}[kind]
            if v is None:
                raise ActionError(f"refused: generator {name} '{arg}' is not a number, and a limit is set for it (options in the agent config)")
            if abs(v) > float(limit):
                unit = {"ampl": "Vpp", "freq": "Hz"}.get(kind, "V")
                raise ActionError(f"refused: generator {name} {arg} on SOURce{n} exceeds the limit {limit} {unit} set in the agent config; nothing was sent")
        content = await super().scpi(command, timeout_ms)
        if not sets:
            return content
        # the MHO900 clamps out-of-range values silently: say what it actually took
        readback = {}
        try:
            for n, kind, arg in dict.fromkeys(sets):
                key = f"SOUR{n}:{kind}"
                readback[key] = {"sent": arg, "now": _num(await self.scpi_client.query_text(GEN_QUERY[kind].format(n=n), 2.0))}
        except ScpiError as exc:
            readback["error"] = f"read-back failed: {exc}"
        return content + [protocol.json_content({"generator_readback": readback, "note": "the instrument clamps values it cannot set without an error: compare sent and now"})]

    # -- simple actions ---------------------------------------------------------------------
    @action(
        "screenshot",
        "Capture the current screen as a PNG image. delay_ms waits first, e.g. after a change at a "
        "slow timebase, in roll mode or XY, where the screen needs a few seconds to show it.",
        {
            "type": "object",
            "properties": {"delay_ms": {"type": "integer", "minimum": 0, "maximum": 30000, "default": 0}},
            "additionalProperties": False,
        },
    )
    async def screenshot(self, delay_ms: int = 0):
        if delay_ms:
            await asyncio.sleep(delay_ms / 1000)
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
        "measurement is invalid (e.g. no edges); value with its unit (phase in degrees). Delay and "
        "phase items need source2. On the scope this adds the item to the measurement panel and "
        "switches the source on; a source that was off is switched off again afterwards.",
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
        mutating=True,  # adds the item to the panel and switches its sources on (restored if they were off)
        history=True,  # still a measurement: kept in the dashboard's measurement history
    )
    async def measure(self, item: str, source: str = "CHAN1", source2: str | None = None):
        if (item.endswith("DELAY") or item.endswith("PHASE")) and not source2:
            raise ActionError(f"{item} compares two sources: give source2 (else the scope picks one itself)")
        src = SCPI_SOURCE.get(source, source)
        cmd = f":MEASure:ITEM? {item},{src}"
        if source2:
            cmd += f",{SCPI_SOURCE.get(source2, source2)}"
        restored: list[str] = []
        try:
            async with locked(self.scpi_client) as s:
                # what the measurement switches on (a channel's display, the logic analyser)
                off: list[str] = []
                for x in dict.fromkeys(v for v in (source, source2) if v):
                    if x.startswith("CHAN"):
                        if _num(await s.query_text(f":CHANnel{x[4:]}:DISPlay?")) in (0, "0", "OFF"):
                            off.append(f":CHANnel{x[4:]}:DISPlay OFF")
                    elif x.startswith("D") and ":LA:ENABle OFF" not in off:
                        if _num(await s.query_text(":LA:ENABle?")) in (0, "0", "OFF"):
                            off.append(":LA:ENABle OFF")
                ans = await s.query_text(cmd)
                if _num(ans) is None:
                    await asyncio.sleep(MEASURE_RETRY_S)
                    ans = await s.query_text(cmd)
                for c in off:
                    await s.write(c)
                    await s.query_text(c.split(" ")[0] + "?")  # confirms it (and keeps the order)
                    restored.append(c)
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None
        out = {"item": item, "source": source, "source2": source2, "value": _num(ans), "unit": measure_unit(item), "raw": ans}
        if restored:
            out["restored"] = restored
        return protocol.json_content(out)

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
            "slope": ":TRIGger:EDGE:SLOPe?",
            "coupling": ":TRIGger:COUPling?",
            "noise_reject": ":TRIGger:NREJect?",
        }
        gen = {
            "output": ":SOURce{n}:OUTPut:STATe?",
            "function": ":SOURce{n}:FUNCtion?",
            "frequency_hz": ":SOURce{n}:FREQuency?",
            "amplitude_vpp": ":SOURce{n}:VOLTage:AMPLitude?",
            "offset_v": ":SOURce{n}:VOLTage:OFFSet?",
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
            if self.generator_channels:
                generator = {}
                for n in range(1, self.generator_channels + 1):  # a loop: nested await comprehensions need Python 3.11
                    generator[f"SOUR{n}"] = {k: await get(cmd.format(n=n)) for k, cmd in gen.items()}
                out["generator"] = generator
        if errors:
            out["errors"] = errors
        return protocol.json_content(out)

    # -- waveform ---------------------------------------------------------------------------
    @action(
        "get_waveform",
        "Read a channel's waveform, converted to volts/seconds. Only changes the waveform export "
        "settings (:WAV:SOUR/MODE/FORM/POIN/STAR/STOP), not the acquisition. mode NORM reads the "
        "screen (1000 points); RAW reads the acquisition memory and needs the scope stopped (at most "
        "raw_max_points per call, default 1,000,000: truncated=true says more is in memory, read it "
        "with start/points). start (1-based) and points select a window in both modes; "
        "record_points is the length of the screen or memory record. "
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
                    # the whole screen, then the window here: the same whatever the scope does with
                    # STARt/STOP in NORM (and no leftovers from an earlier RAW read)
                    await s.write(f":WAVeform:POINts {NORM_POINTS}")
                    await s.write(":WAVeform:STARt 1")
                    await s.write(f":WAVeform:STOP {NORM_POINTS}")
                    pre = waveform.parse_preamble(await s.query_text(":WAVeform:PREamble?"))
                    screen = waveform.decode_raw(await s.query_block(":WAVeform:DATA?", 10.0), "WORD", self.byteorder)
                    available = len(screen)
                    first = max(1, start)
                    if first > available:
                        raise ActionError(f"start {first} is beyond the {available} points on the screen")
                    n = min(points or available, available - first + 1)
                    raw = screen[first - 1 : first - 1 + n]
                    start_index = first - 1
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
        preamble = pre.to_dict()
        if mode == "RAW" and preamble["points"] != available:
            # the scope's preamble reflects the last STARt/STOP window, not the record
            preamble["points_reported"] = preamble["points"]
            preamble["points"] = available
        wanted = min(points or available, available - start_index)
        meta = {
            "channel": channel,
            "mode": mode,
            "preamble": preamble,
            "record_points": available,
            "start": start_index + 1,
            "points_read": len(volts),
            "truncated": len(volts) < wanted,
            "read_time_s": round(time.monotonic() - t0, 3),
        }
        if len(volts) < wanted:
            meta["note"] = (f"read {len(volts)} of {wanted} points from point {start_index + 1} (limit raw_max_points = "
                            f"{self.raw_max_points}); read the rest with start = {start_index + 1 + len(volts)}")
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
