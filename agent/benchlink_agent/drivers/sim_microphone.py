"""Simulated microphone: 0.2 s beeps every 0.5 s over quiet noise, entirely in the agent.

The same actions and access levels as the Android app's `microphone` driver (record_audio is
free for AI agents unless the owner chooses otherwise), for trying the hub, the MCP tools and the dashboard's
player without a phone. The real thing, with the spectrogram, is the app's driver (android/README.md).

agent.toml:

    [[device]]
    id = "mic-sim"
    driver = "sim_microphone"
    key_env = "BENCHLINK_KEY_MIC"
    [device.options]
    tone_hz = 1000
"""

from __future__ import annotations

import math
import random
import struct

from .. import protocol
from .base import ActionError, Driver, action

RATES = [8000, 16000, 22050, 44100, 48000]


def wav(samples: list[int], rate: int) -> bytes:
    """16-bit mono PCM as a WAV file."""
    data = struct.pack(f"<{len(samples)}h", *samples)
    return b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVE" + b"fmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) \
        + b"data" + struct.pack("<I", len(data)) + data


def dbfs(v: float) -> float:
    return -120.0 if v <= 1e-6 else round(20 * math.log10(v), 1)


class SimMicrophoneDriver(Driver):
    vendor = "benchlink"
    model = "Simulated microphone"
    kind = "microphone"
    category = "microphone"
    description = "Simulated microphone: beeps of one tone every 0.5 s over quiet noise. Nothing real is listening."
    traits = ["audio/1"]
    outputs = False

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.tone_hz = float(self.options.get("tone_hz", 1000))
        self.rate = int(self.options.get("sample_rate", 16000))
        if self.rate not in RATES:
            raise ValueError(f"device '{device_id}': sample_rate must be one of {RATES}")

    def _sound(self, seconds: float, rate: int) -> list[int]:
        rnd = random.Random(1)
        out = []
        for i in range(int(seconds * rate)):
            t = i / rate
            v = (0.5 * math.sin(2 * math.pi * self.tone_hz * t) if t % 0.5 < 0.2 else 0.0) + 0.003 * rnd.gauss(0, 1)
            out.append(max(-32767, min(32767, round(v * 32767))))
        return out

    @action(
        "record_audio",
        "Record sound with the microphone. Returns the recording as a WAV file (if audio is true) and a summary "
        "(loudness and the beeps found: start, end, frequency).",
        {
            "type": "object",
            "properties": {
                "seconds": {"type": "number", "minimum": 0.1, "maximum": 30, "description": "length (default 5 s)"},
                "sample_rate": {"type": "integer", "enum": RATES, "description": "samples per second (default 16000)"},
                "audio": {"type": "boolean", "description": "include the WAV file (default true)"},
                "spectrogram": {"type": "boolean", "description": "include the spectrogram picture (the app's microphone; none here)"},
            },
            "additionalProperties": False,
        },
        access="explicit",
        access_min="normal",
        ui={"group": "Microphone"},
    )
    async def record_audio(self, seconds: float = 5.0, sample_rate: int | None = None, audio: bool = True, spectrogram: bool = True):
        rate = sample_rate or self.rate
        if rate not in RATES:
            raise ActionError(f"sample_rate must be one of {RATES}")
        s = self._sound(seconds, rate)
        if not s:
            raise ActionError("the microphone gave no sound")
        rms = math.sqrt(sum((v / 32768) ** 2 for v in s) / len(s))
        peak = max(abs(v) for v in s) / 32768
        beeps = [{"start_s": round(k * 0.5, 3), "end_s": round(min(seconds, k * 0.5 + 0.2), 3), "hz": round(self.tone_hz), "db": -6.0}
                 for k in range(int(math.ceil(seconds / 0.5))) if k * 0.5 < seconds]
        summary = {
            "duration_s": round(len(s) / rate, 3), "sample_rate": rate, "rms_dbfs": dbfs(rms), "peak_dbfs": dbfs(peak),
            "clipped_samples": 0, "loudest": [{"hz": round(self.tone_hz), "db": -6.0}], "tones": beeps,
        }
        out = [protocol.audio(wav(s, rate))] if audio else []
        return out + [protocol.json_content(summary)]

    @action("get_info", "What this microphone can do.", ui={"group": "Microphone"})
    async def get_info(self):
        return {"backend": "sim", "sample_rates": RATES, "default_sample_rate": self.rate, "max_seconds": 30, "level_telemetry": False, "recording": False}

    @action("emergency_stop", "Stops a recording that is running (nothing else to switch off).", mutating=True)
    async def emergency_stop(self):
        return "nothing to stop: no recording is running"
