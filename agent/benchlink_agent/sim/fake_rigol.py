"""A simulated Rigol MHO900 on a TCP socket, for tests and local end-to-end runs.

    python -m benchlink_agent.sim.fake_rigol --port 5555

Signals (NORM mode shows 10 divisions of the current timebase):
  CHAN1: 1 kHz square wave 0 V / 3 V (like a probe compensation output)
  CHAN2: DC 1.25 V
  CHAN3: 10 kHz sine, 1 V amplitude
  CHAN4: 0 V (display off)

It implements the commands the rigol_mho driver uses, answers like the real instrument (line
answers, IEEE 488.2 blocks with trailing newline, WORD little-endian), can split its writes into
small random pieces (`--fragment`) to exercise the parser, and logs every command it receives so
tests can check that nothing unexpected was sent.
"""

from __future__ import annotations

import argparse
import asyncio
import math
import random
import re
import struct
import time
import zlib

INVALID = "9.9E37"


def make_png(width: int = 320, height: int = 200, seed: int = 1) -> bytes:
    """A valid PNG with noisy content so it does not compress well (~size of real screenshots)."""
    rng = random.Random(seed)
    raw = bytearray()
    for y in range(height):
        raw.append(0)
        for x in range(width):
            raw += bytes((rng.randrange(256), (x * 255) // width, (y * 255) // height))
    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 6)) + chunk(b"IEND", b"")


def block(data: bytes) -> bytes:
    n = str(len(data))
    return b"#" + str(len(n)).encode() + n.encode() + data + b"\n"


def _canon(header: str) -> str:
    """Reduce a SCPI header to its short form, upper case: ':WAVeform:SOURce' -> ':WAV:SOUR'."""
    out = []
    for part in header.split(":"):
        q = part.endswith("?")
        p = part.rstrip("?")
        m = re.match(r"^([A-Za-z*]+)(\d*)$", p)
        if m:
            word, num = m.groups()
            short = "".join(c for c in word if c.isupper() or c == "*") or word.upper()
            # long form typed in all caps ("WAVEFORM") -> first 4 letters
            if word.isupper() and len(word) > 4 and not word.startswith("*"):
                short = word[:3] if word[3] in "AEIOU" else word[:4]
            p = short.upper() + num
        out.append(p.upper() + ("?" if q else ""))
    return ":".join(out)


class FakeRigol:
    def __init__(self, fragment: bool = False, latency_s: float = 0.0, seed: int = 0, status_lag_s: float = 0.0):
        self.fragment = fragment
        self.latency_s = latency_s
        # The real MHO934 reports the new trigger status a few hundred ms after :RUN/:STOP.
        self.status_lag_s = status_lag_s
        self._prev_running = True
        self._status_changed_at = 0.0
        self.rng = random.Random(seed)
        self.commands: list[str] = []
        self.errors: list[str] = []
        self.running = True
        self.sweep = "AUTO"
        self.timebase = 2e-4  # s/div -> 2 ms on screen = 2 periods of CHAN1
        self.mdepth = 10000
        self.ch = {
            1: {"disp": 1, "scale": 1.0, "offset": -1.5, "coup": "DC", "probe": 10},
            2: {"disp": 1, "scale": 0.5, "offset": 0.0, "coup": "DC", "probe": 10},
            3: {"disp": 1, "scale": 0.5, "offset": 0.0, "coup": "DC", "probe": 1},
            4: {"disp": 0, "scale": 1.0, "offset": 0.0, "coup": "DC", "probe": 1},
        }
        self.gen_out = {1: 1, 2: 0}
        # generator setpoints; like the real MHO934, out-of-range values are clamped silently
        self.gen = {n: {"FUNC": "SIN", "FREQ": 1000.0, "AMPL": 5.0, "OFFS": 0.0, "HIGH": 2.5, "LOW": -2.5} for n in (1, 2)}
        self.arb_loaded: dict[int, str] = {}
        self.arb_sent: dict[int, str] = {}
        self.arb_last_load = -10.0
        self.la_enabled = 0
        self.wav = {"SOUR": "CHAN1", "MODE": "NORM", "FORM": "ASC", "POIN": 1000, "STAR": 1, "STOP": 1000}
        self.png = make_png()
        self.server: asyncio.base_events.Server | None = None

    # -- signal model -------------------------------------------------------------------------
    def signal(self, chan: int, t: float) -> float:
        if chan == 1:
            return 3.0 if (t * 1000.0) % 1.0 < 0.5 else 0.0
        if chan == 2:
            return 1.25
        if chan == 3:
            return math.sin(2 * math.pi * 10000.0 * t)
        return 0.0

    def _chan_num(self) -> int:
        src = self.wav["SOUR"]
        m = re.match(r"CHAN(\d)", src)
        return int(m.group(1)) if m else 1

    def preamble(self):
        n = self._chan_num()
        c = self.ch[n]
        fmt = {"BYTE": 0, "WORD": 1, "ASC": 2}[self.wav["FORM"]]
        mode = self.wav["MODE"]
        if mode == "RAW":
            points = self.mdepth
            xinc = self.timebase * 10 / self.mdepth
            xorig = -self.timebase * 5
        else:
            points = self.wav["POIN"]
            xinc = self.timebase / 100 * (1000 / points)
            xorig = -self.timebase * 5
        if fmt == 0:
            yinc = c["scale"] / 25
            yref = 128
        else:
            yinc = c["scale"] / 7500
            yref = 32768
        yorig = round(c["offset"] / yinc)
        return fmt, {"NORM": 0, "MAX": 1, "RAW": 2}[mode], points, 1, xinc, xorig, 0, yinc, yorig, yref

    def samples(self, first: int, last: int):
        n = self._chan_num()
        fmt, _, _, _, xinc, xorig, _, yinc, yorig, yref = self.preamble()
        vals = []
        for i in range(first - 1, last):
            t = xorig + i * xinc
            v = self.signal(n, t) + self.rng.gauss(0, 0.002)
            vals.append(v)
        if fmt == 2:
            return (",".join(f"{v:+.6E}" for v in vals) + "\n").encode()
        hi = 255 if fmt == 0 else 65535
        raw = [max(0, min(hi, int(round(v / yinc + yorig + yref)))) for v in vals]
        if fmt == 0:
            return block(bytes(raw))
        return block(struct.pack(f"<{len(raw)}H", *raw))

    def measure(self, item: str, src: str) -> str:
        m = re.match(r"CHAN(?:NEL)?(\d)", src.upper())
        if not m:
            return INVALID
        n = int(m.group(1))
        ts = [i * self.timebase * 10 / 2000 - self.timebase * 5 for i in range(2000)]
        vs = [self.signal(n, t) for t in ts]
        vmax, vmin = max(vs), min(vs)
        item = item.upper()
        if item.startswith("VPP"):
            return f"{vmax - vmin:.6E}"
        if item.startswith("VMAX"):
            return f"{vmax:.6E}"
        if item.startswith("VMIN"):
            return f"{vmin:.6E}"
        if item.startswith("VAVG"):
            return f"{sum(vs) / len(vs):.6E}"
        if item.startswith("FREQ"):
            return {1: "1.000000E+03", 3: "1.000000E+04"}.get(n, INVALID)
        if item.startswith("PER"):
            return {1: "1.000000E-03", 3: "1.000000E-04"}.get(n, INVALID)
        return INVALID

    # -- command handling ---------------------------------------------------------------------
    @staticmethod
    def resolve(cmd: str) -> list[str]:
        """The ';' parts of a line, as an instrument reads them: a header without a leading ':'
        continues the path of the one before (':SOUR1:FUNC SIN;VOLT 1.5' sets :SOUR1:VOLT)."""
        out, path = [], ":"
        for part in (p.strip() for p in cmd.split(";")):
            if not part:
                continue
            header = part.split(None, 1)[0]
            if not header.startswith("*"):
                if not header.startswith(":"):
                    part, header = path + part, path + header
                path = header[: header.rfind(":") + 1]
            out.append(part)
        return out

    def handle(self, line: str) -> bytes | None:
        self.commands.append(line)
        header, _, arg = line.strip().partition(" ")
        arg = arg.strip()
        h = _canon(header)
        q = h.endswith("?")
        ok = lambda: None  # noqa: E731
        if h == "*IDN?":
            return b"RIGOL TECHNOLOGIES,MHO934,SIMULATED0001,00.01.00\n"
        if h in (":SYST:ERR?", ":SYST:ERR:NEXT?"):
            e = self.errors.pop(0) if self.errors else '0,"No error"'
            return (e + "\n").encode()
        if h == ":DISP:DATA?":
            if arg.upper() != "PNG":
                self.errors.append('-224,"Illegal parameter value"')
                return block(b"BM" + b"\0" * 64)
            return block(self.png)
        if h in (":RUN", ":STOP", ":SING"):
            self._prev_running = self.running
            self._status_changed_at = time.monotonic()
            self.running = h != ":STOP"
            if h == ":SING":
                self.running = False  # single trigger fires immediately in the simulation
            return ok()
        if h == ":TRIG:STAT?":
            running = self.running
            if time.monotonic() - self._status_changed_at < self.status_lag_s:
                running = self._prev_running  # not updated yet, like the real instrument
            return b"AUTO\n" if running else b"STOP\n"
        if h == ":TRIG:SWE?":
            return (self.sweep + "\n").encode()
        if h == ":TRIG:MODE?":
            return b"EDGE\n"
        if h == ":TRIG:EDGE:SOUR?":
            return b"CHAN1\n"
        if h == ":TRIG:EDGE:LEV?":
            return b"1.500000E+00\n"
        if h == ":TIM:MAIN:SCAL?":
            return f"{self.timebase:.6E}\n".encode()
        if h == ":TIM:MAIN:OFFS?":
            return b"0.000000E+00\n"
        if h == ":ACQ:SRAT?":
            return f"{self.mdepth / (self.timebase * 10):.6E}\n".encode()
        if h == ":ACQ:MDEP?":
            return f"{self.mdepth}\n".encode()
        if h == ":ACQ:TYPE?":
            return b"NORM\n"
        m = re.match(r":CHAN(\d):(DISP|SCAL|OFFS|COUP|PROB)\??$", h)
        if m:
            n, what = int(m.group(1)), m.group(2)
            key = {"DISP": "disp", "SCAL": "scale", "OFFS": "offset", "COUP": "coup", "PROB": "probe"}[what]
            if q:
                v = self.ch[n][key]
                return (f"{v:.6E}" if isinstance(v, float) else str(v)).encode() + b"\n"
            self.ch[n][key] = type(self.ch[n][key])(arg) if key != "disp" else int(arg in ("1", "ON"))
            return ok()
        m = re.match(r":SOUR(\d):OUTP(?::STAT)?\??$", h)
        if m:
            n = int(m.group(1))
            if q:
                return f"{self.gen_out[n]}\n".encode()
            self.gen_out[n] = int(arg.upper() in ("1", "ON"))
            return ok()
        m = re.match(r":WAV:(SOUR|MODE|FORM|POIN|STAR|STOP)(\?)?$", h)
        if m:
            key = m.group(1)
            if q:
                return f"{self.wav[key]}\n".encode()
            a = arg.upper()
            if key == "SOUR":
                a = re.sub(r"^CHANNEL", "CHAN", a)
            elif key == "MODE":
                a = {"NORMAL": "NORM", "MAXIMUM": "MAX"}.get(a, a)
            elif key == "FORM":
                a = {"ASCII": "ASC"}.get(a, a)
            else:
                a = int(a)
            self.wav[key] = a
            return ok()
        if h == ":WAV:PRE?":
            p = self.preamble()
            return (f"{p[0]},{p[1]},{p[2]},{p[3]},{p[4]:.6E},{p[5]:.6E},{p[6]},{p[7]:.6E},{p[8]},{p[9]}\n").encode()
        if h == ":WAV:DATA?":
            if self.wav["MODE"] == "RAW":
                if self.running:
                    self.errors.append('-221,"Settings conflict"')
                    return block(b"")
                first = self.wav["STAR"]
                last = min(self.wav["STOP"], self.mdepth)
                return self.samples(first, last)
            return self.samples(1, self.wav["POIN"])
        if h == ":MEAS:ITEM?":
            parts = [p.strip() for p in arg.split(",")]
            # like the real scope, measuring a source switches it on (a D source: the logic analyser)
            for src in parts[1:]:
                m = re.match(r"CHAN(?:NEL)?(\d)$", src.upper())
                if m:
                    self.ch[int(m.group(1))]["disp"] = 1
                elif re.match(r"D\d+$", src.upper()):
                    self.la_enabled = 1
            return (self.measure(parts[0], parts[1] if len(parts) > 1 else "CHAN1") + "\n").encode()
        if h == ":BUS1:DATA?":  # a decoded bus table: text in a binary block
            return block(b"RS232\nTime,Tx/Rx,Data,Error,\n-1.000000E-03,Tx,0x41,\n")
        if h in (":LA:ENAB", ":LA:ENAB?"):
            if q:
                return f"{self.la_enabled}\n".encode()
            self.la_enabled = int(arg.upper() in ("1", "ON"))
            return ok()
        if h == ":TRIG:EDGE:SLOP?":
            return b"POS\n"
        if h == ":TRIG:COUP?":
            return b"DC\n"
        if h == ":TRIG:NREJ?":
            return b"0\n"
        m = re.match(r":SOUR(\d)?:LOAD:ARB(\?)?$", h)
        if m:  # loads an ARB file the owner (or upload_arb) put into /data/UserData ("C:/...")
            n = int(m.group(1) or 1)
            if m.group(2):  # like the MHO934: the last path sent, whether it loaded or not
                return f"{self.arb_sent.get(n, '')}\n".encode()
            # like the MHO934, never an error: a quoted path, another extension or a load within
            # 1.5 s of the one before is just ignored
            self.arb_sent[n] = arg
            now = time.monotonic()
            if re.fullmatch(r"C:/[^\"'/\s]+\.csv", arg, re.IGNORECASE) and now - self.arb_last_load >= 1.5:
                self.arb_loaded[n] = arg
                self.gen[n]["FUNC"] = "ARB"
            self.arb_last_load = now
            return ok()
        m = re.match(r":SOUR(\d)?:(FUNC|FREQ|VOLT|VOLT:AMPL|VOLT:OFFS|VOLT:HIGH|VOLT:LOW)(\?)?$", h)
        if m:
            n = int(m.group(1) or 1)
            key = {"FUNC": "FUNC", "FREQ": "FREQ", "VOLT": "AMPL", "VOLT:AMPL": "AMPL", "VOLT:OFFS": "OFFS", "VOLT:HIGH": "HIGH", "VOLT:LOW": "LOW"}[m.group(2)]
            if q:
                v = self.gen[n][key]
                return (v if isinstance(v, str) else f"{v:.6E}").encode() + b"\n"
            if key == "FUNC":
                self.gen[n][key] = arg.upper()
                return ok()
            try:
                v = float(arg)
            except ValueError:
                self.errors.append('-224,"Illegal parameter value"')
                return ok()
            lim = {"FREQ": (1e-3, 100e6), "AMPL": (0.002, 10.0), "OFFS": (-5.0, 5.0), "HIGH": (-5.0, 5.0), "LOW": (-5.0, 5.0)}[key]
            self.gen[n][key] = min(max(v, lim[0]), lim[1])
            return ok()
        self.errors.append(f'-113,"Undefined header";{line}')
        return None  # like the real MHO934: no answer at all to an unknown query (the error is queued)

    async def _client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            while True:
                line = await reader.readline()
                if not line:
                    break
                cmd = line.decode(errors="replace").strip()
                if not cmd:
                    continue
                for part in self.resolve(cmd):
                    out = self.handle(part)
                    if out is None:
                        continue
                    if self.latency_s:
                        await asyncio.sleep(self.latency_s)
                    if self.fragment:
                        i = 0
                        while i < len(out):
                            n = self.rng.randint(1, 1500)
                            writer.write(out[i : i + n])
                            await writer.drain()
                            i += n
                            await asyncio.sleep(0)
                    else:
                        writer.write(out)
                        await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            writer.close()

    async def start(self, host: str = "127.0.0.1", port: int = 0) -> int:
        self.server = await asyncio.start_server(self._client, host, port)
        return self.server.sockets[0].getsockname()[1]

    async def stop(self) -> None:
        if self.server:
            self.server.close()
            await self.server.wait_closed()


async def _main(host: str, port: int, fragment: bool, latency: float) -> None:
    sim = FakeRigol(fragment=fragment, latency_s=latency)
    port = await sim.start(host, port)
    print(f"fake Rigol MHO934 listening on {host}:{port}", flush=True)
    await asyncio.Event().wait()


def main() -> None:
    p = argparse.ArgumentParser(description="simulated Rigol MHO900 SCPI server")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=5555)
    p.add_argument("--fragment", action="store_true", help="split answers into small random TCP writes")
    p.add_argument("--latency", type=float, default=0.0, help="seconds to wait before each answer")
    a = p.parse_args()
    try:
        asyncio.run(_main(a.host, a.port, a.fragment, a.latency))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
