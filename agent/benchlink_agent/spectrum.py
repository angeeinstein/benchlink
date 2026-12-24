"""The spectrum of a recorded waveform: its strongest frequencies as numbers.

Pure Python (no numpy, as waveform.py). The Android app has the same in WaveSpectrum.kt; the parity
test compares the two, so change both.

The whole record counts, however many points it has: for frequencies far below the sample rate it is
low-pass filtered and thinned out first (four moving averages one after the other, whose fall towards
max_hz is corrected afterwards), so a ripple of some kHz can be found in a record at 1 GSa/s.
"""

from __future__ import annotations

import cmath
import math
from itertools import accumulate

MAX_FFT = 65536
MAX_AVERAGES = 8
MIN_POINTS = 64
OVERSAMPLE = 8  # samples kept per period of max_hz: what folds back into the range is 68 dB down
STAGES = 4
PEAK_POWER = 30.0  # a peak is at least this far above the noise
QUARTER = 2.41  # noise: its median power by that of its lower quarter
MAX_TOPS = 300
AROUND = 160  # lines on each side of a peak that show the noise there


class SpectrumError(ValueError):
    pass


def _sig(x: float, digits: int) -> float:
    return float(f"{x:.{digits}g}") if x else 0.0


def _volts(x: float) -> float:
    return _sig(x, 4) if x >= 1e-9 else 0.0


def _hz(x: float) -> str:
    return f"{x:.3g} Hz"


def fft(a: list) -> list:
    """Radix-2 FFT of a list whose length is a power of two."""
    n = len(a)
    if n == 1:
        return a
    if n == 2:
        return [a[0] + a[1], a[0] - a[1]]
    even, odd = fft(a[0::2]), fft(a[1::2])
    step = -2j * math.pi / n
    turned = [cmath.exp(step * k) * o for k, o in enumerate(odd)]
    return [e + t for e, t in zip(even, turned)] + [e - t for e, t in zip(even, turned)]


def thin_out(x: list, d: int) -> list:
    """Every d-th sample after STAGES moving averages over d samples."""
    for _ in range(STAGES):
        s = list(accumulate(x, initial=0.0))
        x = [(b - a) / d for a, b in zip(s, s[d:])]
    return x[::d]


def spectrum(volts, dt: float, min_hz: float | None = None, max_hz: float | None = None,
             peaks: int = 10, max_points: int = 100) -> dict:
    n = len(volts)
    if not dt > 0:
        raise SpectrumError("the scope gave no time step for this record")
    if n < MIN_POINTS:
        raise SpectrumError(f"a spectrum needs at least {MIN_POINTS} points (got {n})")
    fs = 1.0 / dt
    top = min(max_hz or fs / 2, fs / 2)
    lowest = 3.0 / (n * dt)  # below: not to be told from the mean value
    if top <= lowest:
        raise SpectrumError(f"the record is only {n * dt:.3g} s long, so nothing below {_hz(lowest)} can be told from it. "
                            "Record longer (a slower timebase)")
    if min_hz and min_hz >= top:
        raise SpectrumError(f"min_hz must be below max_hz and half the sample rate ({_hz(top)})")
    mean = math.fsum(volts) / n
    x = [v - mean for v in volts]
    d = max(1, min(int(fs / (OVERSAMPLE * top)), n // 256))
    if d > 1:
        x = thin_out(x, d)
    rate = fs / d
    m = len(x)
    seg = min(m, MAX_FFT)
    size = 1
    while size < seg:
        size *= 2
    averages = 1 if m == seg else min(MAX_AVERAGES, 1 + -(-(m - seg) // (seg // 2)))
    window = [0.5 - 0.5 * math.cos(2 * math.pi * i / seg) for i in range(seg)]
    weight = math.fsum(window)
    middle = seg / 2
    lever = math.fsum(w * (i - middle) ** 2 for i, w in enumerate(window))
    half = size // 2
    power = [0.0] * (half + 1)
    for a in range(averages):
        at = (m - seg) * a // (averages - 1) if averages > 1 else 0
        # without mean and drift, as the window sees them: otherwise they leave some of themselves at the low end
        rest = math.fsum(x[at + i] * window[i] for i in range(seg)) / weight
        drift = math.fsum((x[at + i] - rest) * window[i] * (i - middle) for i in range(seg)) / lever
        f = fft([complex((x[at + i] - rest - drift * (i - middle)) * window[i]) for i in range(seg)] + [0j] * (size - seg))
        for k in range(half + 1):
            power[k] += (f[k].real * f[k].real + f[k].imag * f[k].imag) / averages
    bin_hz = rate / size
    if d > 1:  # what the moving averages took away
        for k in range(1, half + 1):
            w = math.pi * k * bin_hz / fs
            g = (math.sin(w * d) / (d * math.sin(w))) ** STAGES
            power[k] = power[k] / (g * g) if g * g > 1e-6 else 0.0
    lowest = 3.0 * rate / seg
    first = max(1, math.ceil(max(min_hz or 0.0, lowest) / bin_hz))
    last = min(half - 1, int(top / bin_hz + 1e-9))
    if last < first:
        raise SpectrumError(f"the range is narrower than one step of this record ({_hz(bin_hz)}). Widen it, or record longer (a slower timebase)")
    by_energy = 2.0 / (size * math.fsum(w * w for w in window))
    by_height = math.sqrt(2.0) / weight
    per_line = size / seg
    width = round(AROUND * per_line)
    # the noise where it is strongest in the range
    end = max(last, min(first + width - 1, half - 1))
    noise = max(_noise(power, k, min(k + width - 1, end)) for k in range(first, end + 1, width) if k == first or k + width - 1 <= end)
    lobe = math.ceil(2 * per_line)

    # Every top counts for telling side lobes from frequencies, also one outside the range (hum below it);
    # listed are those within it, or within one line of its ends.
    line = math.ceil(per_line)
    low = max(math.ceil(lowest / bin_hz), first - line)
    high = min(half - 1, last + line)
    tops = [k for k in range(1, min(half - 1, 2 * last) + 1) if power[k] >= power[k - 1] and power[k] > power[k + 1]]
    strong: list[int] = []
    found: list[int] = []
    for k in sorted(tops, key=lambda k: (-power[k], k)):
        if len(found) >= peaks or len(strong) >= MAX_TOPS or power[k] <= 0:
            break
        leaks = sum(math.sqrt(power[f]) * _leak(abs(k - f) / per_line, f / per_line) for f in strong)
        if (math.sqrt(power[k]) > leaks
                and power[k] > PEAK_POWER * _noise(power, k - width, k + width)):
            strong.append(k)
            if low <= k <= high:
                found.append(k)
    listed = []
    for k in found:
        hz = k * bin_hz
        a, b, c = power[k - 1], power[k], power[k + 1]
        if a > 0 and c > 0:
            a, b, c = math.log(a), math.log(b), math.log(c)
            if a - 2 * b + c < 0:
                hz += 0.5 * (a - c) / (a - 2 * b + c) * bin_hz
        # its whole main lobe, but nothing of a neighbour's: only as far as it falls
        lo = hi = k
        while lo > max(1, k - lobe) and power[lo - 1] <= power[lo]:
            lo -= 1
        while hi < min(half, k + lobe) and power[hi + 1] <= power[hi]:
            hi += 1
        rms = math.sqrt(by_energy * math.fsum(power[lo:hi + 1]))
        listed.append({"hz": _sig(hz, 5), "rms_v": _volts(rms), "vpp_v": _volts(rms * 2 * math.sqrt(2.0))})

    bins = last - first + 1
    buckets = min(max_points, bins)
    curve = []
    for b in range(buckets):
        i = first + b * bins // buckets
        curve.append(_volts(by_height * math.sqrt(max(power[i:first + (b + 1) * bins // buckets]))))
    return {
        "peaks": listed,
        "min_hz": _sig(first * bin_hz, 5),
        "max_hz": _sig(last * bin_hz, 5),
        "resolution_hz": _sig(2.5 * rate / seg, 3),
        "lowest_hz": _sig(lowest, 3),
        "rms_v": _volts(math.sqrt(by_energy * math.fsum(power[first:last + 1]))),
        "floor_v": _volts(by_height * math.sqrt(noise)),
        "averages": averages,
        "duration_s": _sig(n * dt, 6),
        "curve": {"from_hz": _sig(first * bin_hz, 5), "step_hz": _sig(bins * bin_hz / buckets, 5), "rms_v": curve},
    }


def _noise(power: list, a: int, b: int) -> float:
    """The noise from a to b. From the lower quarter: with many lines close together the median is no noise any more."""
    some = sorted(power[max(1, a):min(len(power) - 1, b + 1)])
    return some[len(some) // 4] * QUARTER


def _leak(lines: float, from_zero: float) -> float:
    """How much of a line's height can show up as side lobes that far away (Hann window, with a margin of 2)."""
    if lines < 1.0:
        return 1e9  # the same line
    d = max(lines, 2.0)
    leak = 2.0 / (math.pi * d * (d * d - 1.0))
    # next to 0 Hz it is hum or drift with less than a few periods in the record, which reaches further
    return 10.0 * leak if from_zero < 4.0 else leak
