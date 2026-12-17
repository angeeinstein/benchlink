"""A stand-in for the web control of a Rigol MHO900 (its remote screen), for tests and the built-in
simulator. Like the instrument it serves two WebSockets:

- /ws/display: after {"type": "SET_ENCODER", ...} it sends {"action": "init", "width": 1024,
  "height": 600} and then the screen as H.264 (Annex B), one access unit per binary message;
- /ws/control: taps as {"type": "onmousedown"|"onmousemove"|"onmouseup", "clientX", "clientY"}.

The picture is a solid colour (two short clips, screen_red.h264 and screen_blue.h264); each tap
switches the colour when it is released (onmouseup), so a test can see a tap arrive. Only one display connection at a time, as on
the instrument: a new one ends the previous one.
"""

from __future__ import annotations

import asyncio
import json
import logging
from importlib import resources

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

WIDTH, HEIGHT = 1024, 600
FPS = 10
log = logging.getLogger("benchlink.sim.webcontrol")


def access_units(stream: bytes) -> list[bytes]:
    """Splits an H.264 Annex B stream into access units: parameter sets and SEI go with the next
    picture, every picture (slice NAL 1 or 5) ends one unit."""
    starts = []
    i = 0
    while True:
        j = stream.find(b"\x00\x00\x01", i)
        if j < 0:
            break
        starts.append(j - 1 if j > 0 and stream[j - 1] == 0 else j)
        i = j + 3
    units, cur = [], b""
    for k, s in enumerate(starts):
        nal = stream[s:starts[k + 1] if k + 1 < len(starts) else len(stream)]
        cur += nal
        header = nal[4] if nal.startswith(b"\x00\x00\x00\x01") else nal[3]
        if header & 0x1F in (1, 5):
            units.append(cur)
            cur = b""
    return units


def _clip(name: str) -> list[bytes]:
    # importlib.resources: also works inside the single-file build (a zip)
    return access_units(resources.files(__package__).joinpath(f"screen_{name}.h264").read_bytes())


class FakeWebControl:
    def __init__(self) -> None:
        self.clips = {"red": _clip("red"), "blue": _clip("blue")}
        self.colour = "red"
        self.taps: list[dict] = []  # every control message received (tests read it)
        self.encoder_messages: list[dict] = []
        self.display_connections = 0
        self._display = None
        self._switch = asyncio.Event()
        self.server = None
        self.port = 0

    async def start(self, host: str = "127.0.0.1", port: int = 0) -> int:
        self.server = await serve(self._handler, host, port, compression=None)
        self.port = self.server.sockets[0].getsockname()[1]
        return self.port

    async def stop(self) -> None:
        if self.server:
            self.server.close()
            await self.server.wait_closed()

    async def _handler(self, ws) -> None:
        path = ws.request.path
        if path == "/ws/display":
            await self._display_conn(ws)
        elif path == "/ws/control":
            await self._control_conn(ws)
        else:
            await ws.close(1008, "unknown path")

    async def _display_conn(self, ws) -> None:
        if self._display is not None:
            await self._display.close(1000, "another client connected")
        self._display = ws
        self.display_connections += 1
        try:
            first = await asyncio.wait_for(ws.recv(), 5)
            self.encoder_messages.append(json.loads(first))
            await ws.send(json.dumps({"action": "init", "width": WIDTH, "height": HEIGHT}))
            while True:
                self._switch.clear()
                for unit in self.clips[self.colour]:
                    await ws.send(unit)
                    try:
                        await asyncio.wait_for(self._switch.wait(), 1 / FPS)
                        break  # a tap: start the other colour with its key frame
                    except asyncio.TimeoutError:
                        pass
        except (ConnectionClosed, asyncio.TimeoutError, ValueError):
            pass
        finally:
            if self._display is ws:
                self._display = None

    async def _control_conn(self, ws) -> None:
        try:
            async for msg in ws:
                ev = json.loads(msg)
                self.taps.append(ev)
                if ev.get("type") == "onmouseup":
                    self.colour = "blue" if self.colour == "red" else "red"
                    self._switch.set()
        except (ConnectionClosed, ValueError):
            pass
