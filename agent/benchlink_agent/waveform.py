"""Waveform preamble parsing, conversion to volts and compact summaries.

Pure Python (no numpy): the agent must run on Termux without compiled extensions.
Conversion formula from the MHO900 Programming Guide, see docs/RIGOL_MHO900.md:

    volts[i] = (raw[i] - yorigin - yreference) * yincrement
    time[i]  = xorigin + (i - xreference) * xincrement
"""

from __future__ import annotations

import math
import struct
from array import array
from dataclasses import asdict, dataclass

FORMATS = {0: "BYTE", 1: "WORD", 2: "ASC"}
MODES = {0: "NORM", 1: "MAX", 2: "RAW"}

# Rigol returns this (or larger) for invalid measurements.
INVALID_THRESHOLD = 9.0e37


@dataclass
class Preamble:
    format: int
    type: int
    points: int
    count: int
    xincrement: float
    xorigin: float
    xreference: float
    yincrement: float
    yorigin: float
    yreference: float

    @property
    def format_name(self) -> str:
        return FORMATS.get(self.format, str(self.format))

    @property
    def mode_name(self) -> str:
        return MODES.get(self.type, str(self.type))

    def to_dict(self) -> dict:
        d = asdict(self)
        d["format"] = self.format_name
        d["type"] = self.mode_name
        return d


def parse_preamble(text: str) -> Preamble:
    parts = [p.strip() for p in text.strip().split(",")]
    if len(parts) < 10:
        raise ValueError(f"preamble has {len(parts)} fields, expected 10: {text!r}")
    try:
        return Preamble(
            format=int(float(parts[0])),
            type=int(float(parts[1])),
            points=int(float(parts[2])),
            count=int(float(parts[3])),
            xincrement=float(parts[4]),
            xorigin=float(parts[5]),
            xreference=float(parts[6]),
            yincrement=float(parts[7]),
            yorigin=float(parts[8]),
            yreference=float(parts[9]),
        )
    except ValueError as exc:
        raise ValueError(f"cannot parse preamble {text!r}: {exc}") from None


def decode_raw(data: bytes, fmt: str, byteorder: str = "little") -> array:
    """Decode BYTE (uint8) or WORD (uint16) samples."""
    if fmt == "BYTE":
        return array("B", data)
    if fmt == "WORD":
        if len(data) % 2:
            data = data[:-1]
        a = array("H")
        a.frombytes(data)
        native = "little" if struct.pack("=H", 1) == b"\x01\x00" else "big"
        if byteorder != native:
            a.byteswap()
        return a
    raise ValueError(f"unsupported raw format {fmt!r}")


def raw_to_volts(raw, pre: Preamble) -> array:
    off = pre.yorigin + pre.yreference
    inc = pre.yincrement
    return array("d", ((r - off) * inc for r in raw))


def parse_ascii(text: str) -> array:
    """ASC format: comma separated volts, no block header (first byte often '+' or '-')."""
    vals = array("d")
    for tok in text.replace("\n", ",").split(","):
        tok = tok.strip()
        if tok:
            vals.append(float(tok))
    return vals


def time_of(index: int, pre: Preamble, start_index: int = 0) -> float:
    return pre.xorigin + (start_index + index - pre.xreference) * pre.xincrement


def _sig(x: float, digits: int = 6) -> float | None:
    if x is None or math.isnan(x) or math.isinf(x):
        return None
    if x == 0:
        return 0.0
    return float(f"{x:.{digits}g}")


def estimate_frequency(volts, xincrement: float) -> float | None:
    """Frequency from midpoint crossings with 10 % hysteresis.

    Uses rising and falling transitions, so two transitions of the same kind (one full period)
    are enough. Returns None for DC, noise, or irregular crossings.
    """
    n = len(volts)
    if n < 4 or xincrement <= 0:
        return None
    vmin, vmax = min(volts), max(volts)
    vpp = vmax - vmin
    if vpp <= 0:
        return None
    mid = (vmax + vmin) / 2
    hi, lo = mid + 0.1 * vpp, mid - 0.1 * vpp
    state = None
    transitions = []  # sample indices, alternating rising/falling
    for i, v in enumerate(volts):
        if v >= hi and state != "high":
            if state is not None:
                transitions.append(i)
            state = "high"
        elif v <= lo and state != "low":
            if state is not None:
                transitions.append(i)
            state = "low"
    if len(transitions) < 3:
        return None
    # full periods between transitions of the same kind
    periods = [transitions[k + 2] - transitions[k] for k in range(len(transitions) - 2)]
    mean = sum(periods) / len(periods)
    if mean <= 0:
        return None
    if len(periods) >= 3:
        var = sum((p - mean) ** 2 for p in periods) / len(periods)
        if math.sqrt(var) / mean > 0.2:  # irregular: noise, not a periodic signal
            return None
    last = len(transitions) - 1 - (len(transitions) - 1) % 2
    return 1.0 / ((transitions[last] - transitions[0]) / (last / 2) * xincrement)


def summarize(volts, pre: Preamble, start_index: int = 0) -> dict:
    n = len(volts)
    if n == 0:
        return {"points": 0}
    vmin = min(volts)
    vmax = max(volts)
    s = math.fsum(volts)
    mean = s / n
    rms = math.sqrt(math.fsum(v * v for v in volts) / n)
    freq = estimate_frequency(volts, pre.xincrement)
    return {
        "points": n,
        "min_v": _sig(vmin),
        "max_v": _sig(vmax),
        "vpp_v": _sig(vmax - vmin),
        "mean_v": _sig(mean),
        "rms_v": _sig(rms),
        "frequency_hz": _sig(freq) if freq else None,
        "xincrement_s": _sig(pre.xincrement),
        "t_start_s": _sig(time_of(0, pre, start_index)),
        "duration_s": _sig(n * pre.xincrement),
    }


def decimate_minmax(volts, pre: Preamble, max_points: int = 100, start_index: int = 0) -> dict:
    """Compact waveform for the model: at most `max_points` voltage values.

    The time axis is given as start time and step instead of a list. With more points than
    `max_points`, the waveform is split into max_points/2 buckets and each bucket's minimum and
    maximum are kept, so short peaks are not lost.
    """
    n = len(volts)
    t0 = _sig(time_of(0, pre, start_index))
    if n <= max_points:
        return {
            "points_total": n,
            "points_returned": n,
            "method": "all points",
            "t0_s": t0,
            "dt_s": _sig(pre.xincrement),
            "v": [_sig(v, 4) for v in volts],
        }
    buckets = max(1, max_points // 2)
    size = n / buckets
    v_min, v_max = [], []
    for b in range(buckets):
        i0 = int(b * size)
        i1 = max(i0 + 1, min(n, int((b + 1) * size)))
        seg = volts[i0:i1]
        v_min.append(_sig(min(seg), 4))
        v_max.append(_sig(max(seg), 4))
    return {
        "points_total": n,
        "points_returned": 2 * buckets,
        "method": "min/max per bucket",
        "buckets": buckets,
        "t0_s": t0,
        "bucket_s": _sig(size * pre.xincrement),
        "v_min": v_min,
        "v_max": v_max,
    }


def to_npy(volts) -> bytes:
    """A NumPy file (.npy, version 1.0) with the voltages as float32."""
    head = f"{{'descr': '<f4', 'fortran_order': False, 'shape': ({len(volts)},), }}"
    head += " " * (-(len(head) + 11) % 64) + "\n"
    a = array("f", volts)
    if struct.pack("=H", 1) != b"\x01\x00":
        a.byteswap()
    return b"\x93NUMPY\x01\x00" + struct.pack("<H", len(head)) + head.encode("latin-1") + a.tobytes()


def to_csv(volts, pre: Preamble, max_bytes: int = 100_000, start_index: int = 0) -> str:
    return csv_points(volts, pre, max_bytes, start_index)[0]


def csv_points(volts, pre: Preamble, max_bytes: int, start_index: int = 0) -> tuple[str, int]:
    """The CSV and how many points are in it."""
    lines = ["time_s,volts"]
    size = len(lines[0]) + 1
    n = len(volts)
    written = 0
    for i in range(n):
        line = f"{time_of(i, pre, start_index):.9g},{volts[i]:.6g}"
        if size + len(line) + 1 > max_bytes:
            break
        lines.append(line)
        size += len(line) + 1
        written += 1
    if written < n:
        lines.append(f"# truncated: {written} of {n} points returned (limit {max_bytes} bytes)")
    return "\n".join(lines) + "\n", written
