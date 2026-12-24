"""Rigol MHO900 series oscilloscope (tested target: MHO934).

Command syntax from the MHO900 Programming Guide, see docs/RIGOL_MHO900.md.
Only the SCPI port is used; nothing else on the instrument is touched.
"""

from __future__ import annotations

import asyncio
import math
import os
import re
import tempfile
import time

from .. import protocol, waveform
from ..spectrum import SpectrumError, spectrum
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
FILE_MAX_BYTES = 4 * 1024 * 1024  # of a waveform file: 1,000,000 points as npy; little enough for the app on a scope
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


# ARB upload (opt-in per device, arb_upload = true): a plain list of numbers, written by the agent
# itself as a new file into the instrument's user folder, which :SOURce<n>:LOAD:ARBitrary reads as C:/.
# Field test on the MHO934 (docs/RIGOL_MHO900.md): only .csv files load (a .txt is silently ignored),
# only with exactly 16384 points ("Operation Failed!" otherwise), only with an unquoted path, and a
# load sent within ~1.5 s of the one before is dropped. None of this shows over SCPI.
ARB_DIR = "/data/UserData"
ARB_NAME_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,39}$")
ARB_POINTS = 16384
ARB_MIN_POINTS = 2
ARB_MAX_ABS = 1e15
ARB_LOAD_RE = re.compile(r"^:?SOUR(?:CE)?[12]?:LOAD:ARB(?:ITRARY)?$", re.IGNORECASE)
ARB_LOAD_GAP_S = 1.5


def arb_points(values: list) -> list[float]:
    """values (2..16384 finite numbers, one period) resampled to exactly ARB_POINTS points of one
    period (linear interpolation, wrapping to the first value, so no duplicated end point) and
    scaled to -1..1. The scope scales the file's min..max to the amplitude anyway."""
    if not isinstance(values, list) or not ARB_MIN_POINTS <= len(values) <= ARB_POINTS:
        raise ActionError(f"values: a list of {ARB_MIN_POINTS} to {ARB_POINTS} numbers")
    for v in values:
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) or abs(v) > ARB_MAX_ABS:
            raise ActionError("values: only finite numbers, up to 1e15 in size")
    vals = [float(v) for v in values]
    if min(vals) == max(vals):
        raise ActionError("values: all the same; a waveform needs at least two different values")
    n, out = len(vals), []
    for j in range(ARB_POINTS):
        i, r = divmod(j * n, ARB_POINTS)
        a = vals[i]
        out.append(a if r == 0 else a + (vals[(i + 1) % n] - a) * (r / ARB_POINTS))
    lo, hi = min(out), max(out)
    return [(y - lo) / (hi - lo) * 2 - 1 for y in out]


def arb_number(z: float) -> str:
    """-1..1 with 6 decimals, rounded half up the same way in the app's driver (no locale, no
    float formatting differences)."""
    k = math.floor(z * 1e6 + 0.5)
    return f"{'-' if k < 0 else ''}{abs(k) // 1000000}.{abs(k) % 1000000:06d}"


def arb_text(values: list) -> str:
    """The file: one number per line (LF). Only numbers the agent formatted itself go into it."""
    return "".join(arb_number(z) + "\n" for z in arb_points(values))


def arb_load_check(parts: list[tuple[str, str]]) -> bool:
    """Refuses ARB loads the scope would ignore without any error; True if the command loads one."""
    loads = [(h, a) for h, a in parts if ARB_LOAD_RE.match(h)]
    if len(loads) > 1:
        raise ActionError("refused: one :LOAD:ARBitrary per scpi call; the scope drops a load sent within 1.5 s of another")
    for h, a in loads:
        if a.startswith(("\"", "'")):
            raise ActionError(f"refused: the scope ignores a quoted path; send {h} C:/<file>.csv without quotes")
        if not a.lower().endswith(".csv"):
            raise ActionError("refused: the scope loads only .csv files for :LOAD:ARBitrary (other files are ignored without an error)")
    return bool(loads)


ARB_NOTE = ("Set amplitude and offset before loading. The scope gives no success signal over SCPI (the load "
            "always answers OK, the error queue stays empty, :LOAD:ARBitrary? names the file even if it was not "
            "loaded): check with a screenshot (delay_ms 800 shows the toast 'Operation Success!' or 'Operation "
            "Failed!') or by reading the waveform. A load within 1.5 s of another is dropped; the scpi tool waits "
            "for that. Changing :VOLTage:HIGH/LOW after loading de-synchronises two channels (docs/RIGOL_MHO900.md).")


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
    # the MHO934's web control: 80 from the LAN; on the scope itself it listens on 8080 (80 does not
    # answer on 127.0.0.1 there). Other models or firmware may differ: both are tried.
    web_control_ports = (80, 8080)
    local_web_control_ports = (8080, 80)

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.channels = int(self.options.get("channels", 4))
        self.byteorder = self.options.get("word_byteorder", "little")
        self.raw_max_points = int(self.options.get("raw_max_points", 1_000_000))
        self.raw_window_points = int(self.options.get("raw_window_points", 250_000))
        self.csv_max_bytes = int(self.options.get("csv_max_bytes", 100_000))
        self.screenshot_timeout_s = float(self.options.get("screenshot_timeout_s", 10.0))
        self.generator_channels = int(self.options.get("generator_channels", 2))  # built-in AFG outputs
        # ARB upload: off unless switched on; the PC agent pushes the file with adb to adb_serial
        self.arb_upload = bool(config.get("arb_upload"))
        self._arb_load_lock = asyncio.Lock()
        self._arb_last_load = -ARB_LOAD_GAP_S
        self.adb_path = str(self.options.get("adb_path") or "adb")
        self.adb_serial = str(config.get("adb_serial") or "")
        if self.arb_upload and not self.adb_serial:
            raise ValueError(f"device '{device_id}': arb_upload = true needs adb_serial (the scope's ADB address, e.g. host:5555)")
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
        if arb_load_check(parts):
            async with self._arb_load_lock:
                wait = self._arb_last_load + ARB_LOAD_GAP_S - time.monotonic()
                if wait > 0:
                    await asyncio.sleep(wait)
                try:
                    content = await super().scpi(command, timeout_ms)
                finally:
                    self._arb_last_load = time.monotonic()
        else:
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
        "envelope per bucket of bucket_s), csv (size-capped), spectrum (the strongest frequencies of the "
        "whole record, with their voltages, and a curve of max_points steps) or file (the whole record "
        "to download in the dashboard, up to 4 MB). For the ripple of a supply: stop, then RAW and "
        "spectrum with max_hz (e.g. 1000000); the record has to last some periods of the lowest "
        "frequency you look for, so choose the timebase for it, not the sample rate.",
        {
            "type": "object",
            "properties": {
                "channel": {"type": "string", "enum": CHANNELS, "default": "CHAN1"},
                "mode": {"type": "string", "enum": ["NORM", "RAW"], "default": "NORM"},
                "points": {"type": "integer", "minimum": 1},
                "start": {"type": "integer", "minimum": 1, "default": 1},
                "output": {"type": "string", "enum": ["summary", "decimated", "csv", "spectrum", "file"], "default": "summary"},
                "max_points": {"type": "integer", "minimum": 10, "maximum": 1000, "default": 100},
                "min_hz": {"type": "number", "minimum": 0, "description": "spectrum: from this frequency"},
                "max_hz": {"type": "number", "minimum": 1, "description": "spectrum: up to this frequency (default half the sample rate); a lower one gives finer steps"},
                "peaks": {"type": "integer", "minimum": 1, "maximum": 30, "default": 10, "description": "spectrum: at most so many frequencies"},
                "file_type": {"type": "string", "enum": ["csv", "npy"], "default": "csv", "description": "file: csv (time and volts), or npy (volts as float32; time from t0_s and dt_s)"},
            },
            "additionalProperties": False,
        },
    )
    async def get_waveform(self, channel="CHAN1", mode="NORM", points=None, start=1, output="summary", max_points=100,
                           min_hz=None, max_hz=None, peaks=10, file_type="csv"):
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
        if output == "spectrum":
            try:
                found = await asyncio.to_thread(spectrum, volts, pre.xincrement, min_hz, max_hz, peaks, max_points)
            except SpectrumError as exc:
                raise ActionError(str(exc)) from None
            return protocol.json_content(dict(meta, spectrum=found))
        if output == "file":
            meta.pop("preamble")
            meta["t0_s"] = waveform.time_of(0, pre, start_index)
            meta["dt_s"] = pre.xincrement
            if file_type == "npy":
                n = min(len(volts), FILE_MAX_BYTES // 4 - 64)
                data, mime = await asyncio.to_thread(waveform.to_npy, volts[:n]), "application/octet-stream"
            else:
                csv, n = await asyncio.to_thread(waveform.csv_points, volts, pre, FILE_MAX_BYTES, start_index)
                data, mime = csv.encode(), "text/csv"
            meta["points_in_file"] = n
            if n < wanted:
                meta["truncated"] = True
                meta["note"] = (f"the file has {n} of {wanted} points from point {start_index + 1}; the rest: start = {start_index + 1 + n}"
                                + (", or file_type npy, which holds about 1,000,000" if file_type == "csv" else ""))
            return [protocol.json_content(meta), protocol.file(f"{channel}_{mode}.{file_type}", data, mime)]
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

    # -- ARB upload (opt-in) -----------------------------------------------------------------------
    def action_enabled(self, name: str) -> bool:
        return name != "upload_arb" or self.arb_upload

    @action(
        "upload_arb",
        "Write an arbitrary waveform for the built-in generator as a new file on the scope: values is "
        "a list of 2 to 16384 numbers, one period. The file always has 16384 points (resampled, scaled to "
        "-1..1; the scope scales min..max to the amplitude and offset set, so set those before loading). "
        "Only a new file is written (benchlink_<name>.csv in /data/UserData, never overwritten). Load it "
        "with the scpi tool using load_with from the result; loads less than 1.5 s apart are dropped by "
        "the scope (the scpi tool waits). The load always answers OK: check it with a screenshot "
        "(delay_ms 800 shows the toast 'Operation Success!' or 'Operation Failed!') or the waveform.",
        {
            "type": "object",
            "properties": {
                "name": {"type": "string", "maxLength": 40},
                "values": {"type": "array"},
            },
            "required": ["name", "values"],
            "additionalProperties": False,
        },
        mutating=True,
    )
    async def upload_arb(self, name: str, values: list):
        if not ARB_NAME_RE.match(name):
            raise ActionError("name: 1 to 40 lowercase letters, digits, '-' or '_', starting with a letter or digit")
        text = arb_text(values)
        file = f"benchlink_{name}.csv"
        await self._arb_write(f"{ARB_DIR}/{file}", text)
        return protocol.json_content({
            "file": f"{ARB_DIR}/{file}",
            "original_points": len(values),
            "written_points": ARB_POINTS,
            "mode": "0644",
            "load_with": f":SOURce<n>:LOAD:ARBitrary C:/{file}",
            "note": ARB_NOTE,
        })

    async def _arb_write(self, path: str, text: str) -> None:
        """PC agent: push the file with adb, refusing an existing name. Nothing but this one push
        and its existence check is ever run over ADB."""
        async def adb(*args: str, timeout: float = 30) -> tuple[int, str]:
            proc = await asyncio.create_subprocess_exec(self.adb_path, *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
            try:
                out, _ = await asyncio.wait_for(proc.communicate(), timeout)
            except BaseException as exc:
                # timed out, or the request was cancelled (hub cancel, disconnect): adb must not go on
                # writing to the instrument after the request has ended
                if proc.returncode is None:
                    proc.kill()
                    await asyncio.shield(proc.wait())
                if isinstance(exc, asyncio.TimeoutError):
                    raise ActionError(f"adb {args[0] if args else ''} timed out") from None
                raise
            return proc.returncode or 0, out.decode(errors="replace").strip()

        try:
            if ":" in self.adb_serial:
                await adb("connect", self.adb_serial)
            code, out = await adb("-s", self.adb_serial, "shell", f"if [ -e {path} ]; then echo exists; else echo free; fi")
        except FileNotFoundError:
            raise ActionError(f"adb not found ('{self.adb_path}'): install Android platform-tools or set the option adb_path") from None
        if code != 0 or out.splitlines()[-1:] != ["free"]:
            if out.endswith("exists"):
                raise ActionError(f"{path} exists already; files are never overwritten: choose another name")
            raise ActionError(f"adb cannot reach the scope ({self.adb_serial}): {out[-300:]}")
        fd, tmp = tempfile.mkstemp(suffix=".csv")
        try:
            with os.fdopen(fd, "w", encoding="ascii", newline="\n") as f:
                f.write(text)
            # adb push keeps the mode: the scope's own app (another user) must be able to read it
            os.chmod(tmp, 0o644)
            code, out = await adb("-s", self.adb_serial, "push", tmp, path, timeout=60)
        finally:
            os.unlink(tmp)
        if code != 0:
            raise ActionError(f"adb push failed: {out[-300:]}")
