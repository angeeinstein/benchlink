"""Remote screen (PROTOCOL.md section 3.11): relays an instrument's web-control screen and taps
between the hub and the instrument, for one device link.

Only two addresses are ever opened, both on the instrument: <base>/ws/display (the screen as H.264)
and <base>/ws/control (taps). Nothing else of the instrument's web interface is reachable through
benchlink. The device's owner switches it on in agent.toml (`remote_screen = true`); the hub offers
it in the dashboard only, never to Claude.
"""

from __future__ import annotations

import asyncio
import collections
import inspect
import json
import logging
import time

from websockets.asyncio.client import connect

from .scpi import _reason

SCREEN_DATA = 0x01
FLUSH_S = 0.1  # screen data is sent at most 10 times a second (fewer hub requests)
RETRIES = 5  # display connections that may fail in a row before the stream is given up
STABLE_S = 10.0  # a stream that delivered pictures this long starts the failure count again
EVENT_TYPES = {"down": "onmousedown", "move": "onmousemove", "up": "onmouseup"}
MAX_TAPS = 200  # input events waiting for the instrument (moves give way to presses and releases)


def has_key_picture(data: bytes) -> bool:
    """True if H.264 Annex B data holds a key picture (IDR slice, NAL type 5) or a sequence
    parameter set (NAL type 7, which comes right before one)."""
    i = data.find(b"\x00\x00\x01")
    while 0 <= i < len(data) - 3:
        if data[i + 3] & 0x1F in (5, 7):
            return True
        i = data.find(b"\x00\x00\x01", i + 3)
    return False


def _connect_kwargs() -> dict:
    kwargs = dict(compression=None, max_size=4 * 1024 * 1024, open_timeout=10, close_timeout=2, ping_interval=20)
    # the instrument is on the local network: never through a proxy (the option exists from websockets 15)
    if "proxy" in inspect.signature(connect.__init__).parameters:
        kwargs["proxy"] = None
    return kwargs


class ScreenRelay:
    def __init__(self, base_url: str | list[str], send_text, send_bytes, max_frame_bytes: int, log: logging.Logger):
        # candidates for the web control's address, tried in order; the one that serves is kept
        self.bases = [u.rstrip("/") for u in ([base_url] if isinstance(base_url, str) else base_url)]
        self.base = self.bases[0]
        self._send_text = send_text
        self._send_bytes = send_bytes
        self.max_payload = max(4096, max_frame_bytes - 1024)
        self.log = log
        self.sid: int | None = None
        self._task: asyncio.Task | None = None
        self._tap_task: asyncio.Task | None = None
        self._taps: collections.deque[tuple[str, str]] = collections.deque()  # (event, message)
        self._tap_signal = asyncio.Event()
        self._control = None
        self._picture_since: float | None = None  # when the current stream sent its first picture
        self._kwargs = _connect_kwargs()

    # -- from the hub ----------------------------------------------------------------------------
    async def open(self, sid: int) -> None:
        await self.close(None)
        self.sid = sid
        self._task = asyncio.ensure_future(self._run(sid))
        self._tap_task = asyncio.ensure_future(self._send_taps())
        self.log.info("remote screen %d opened", sid)

    async def close(self, sid: int | None) -> None:
        if sid is not None and sid != self.sid:
            return
        for task in (self._task, self._tap_task):
            if task:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        self._task = self._tap_task = None
        await self._drop_input()
        if self.sid is not None:
            self.log.info("remote screen %d closed", self.sid)
        self.sid = None

    async def _drop_input(self) -> None:
        """No input may reach the instrument once a session is over: pending taps go, and so does
        the control connection."""
        self._taps.clear()
        control, self._control = self._control, None
        if control is not None:
            await control.close()

    def input(self, sid: int, event: str, x: float, y: float) -> None:
        """Queues a tap; taps reach the instrument one after the other, in order."""
        if sid != self.sid or event not in EVENT_TYPES:
            return
        if len(self._taps) >= MAX_TAPS:
            # a press or release must not be lost (the instrument would be left mid-gesture): moves
            # give way, a new move is dropped
            move = next((m for m in self._taps if m[0] == "move"), None)
            if event == "move" or move is None:
                self.log.warning("remote screen: too many taps waiting; one dropped")
                return
            self._taps.remove(move)
        self._taps.append((event, json.dumps({"type": EVENT_TYPES[event], "downDelta": None, "clientX": x, "clientY": y})))
        self._tap_signal.set()

    async def _send_taps(self) -> None:
        while True:
            while not self._taps:
                self._tap_signal.clear()
                await self._tap_signal.wait()
            _, msg = self._taps.popleft()
            self.log.debug("remote screen: tap %s", msg)
            for attempt in (1, 2):
                try:
                    if self._control is None:
                        self._control = await self._open("/ws/control")
                    await self._control.send(msg)
                    break
                except Exception as exc:  # refused upgrade, network error, ...: this loop must go on
                    self._control = None
                    if attempt == 2:
                        self.log.warning("remote screen: tap not delivered: %s", _reason(exc))

    async def _open(self, path: str):
        """A WebSocket to path on the web control: the address that worked last first, then the other
        candidates; the first that accepts is kept for the next connections."""
        errors = []
        for base in [self.base] + [b for b in self.bases if b != self.base]:
            try:
                ws = await connect(base + path, **self._kwargs)
            except Exception as exc:  # refused, no WebSocket there, unreachable: try the next one
                errors.append((base, _reason(exc)))
                continue
            if base != self.base:
                self.log.info("remote screen: the web control answers at %s", base)
                self.base = base
            return ws
        if len(errors) == 1:
            raise ConnectionError(errors[0][1])
        raise ConnectionError("; ".join(f"{b}: {r}" for b, r in errors))

    # -- the stream ------------------------------------------------------------------------------
    async def _run(self, sid: int) -> None:
        failures = 0
        reason = "the instrument's screen stream ended"
        while failures < RETRIES:
            self._picture_since = None
            try:
                await self._stream(sid)
                reason = "the instrument closed its screen stream"
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # also a refused upgrade (HTTP error): retry, then tell the hub
                reason = f"no connection to the instrument's screen: {_reason(exc)}"
                self.log.warning("remote screen: %s", reason)
            # the instrument ends a stream now and then (its own page reconnects as well): a stream
            # that delivered pictures for a while starts the count again; time spent waiting for a
            # handshake or a first picture does not
            since = self._picture_since
            failures = 0 if since is not None and time.monotonic() - since > STABLE_S else failures + 1
            await asyncio.sleep(0.5 * failures)
        # given up: end the session here as well (the hub sends no screen_close after screen_closed)
        tap_task, self._tap_task = self._tap_task, None
        if tap_task is not None:
            tap_task.cancel()
            await asyncio.gather(tap_task, return_exceptions=True)
        await self._drop_input()
        self.sid = None
        await self._send_text({"type": "screen_closed", "sid": sid, "reason": reason})

    async def _stream(self, sid: int) -> None:
        header = bytes([SCREEN_DATA, sid >> 8, sid & 0xFF])
        async with await self._open("/ws/display") as disp:
            await disp.send(json.dumps({"type": "SET_ENCODER", "size": None, "rate": None}))
            buf = bytearray()
            last = time.monotonic()
            resync = False

            async def flush():
                nonlocal last
                if buf:
                    await self._send_bytes(header + bytes(buf))
                    buf.clear()
                last = time.monotonic()

            while True:
                try:
                    msg = await asyncio.wait_for(disp.recv(), max(0.01, FLUSH_S - (time.monotonic() - last)) if buf else 30)
                except asyncio.TimeoutError:
                    if not buf:
                        raise
                    await flush()
                    continue
                if isinstance(msg, str):
                    info = json.loads(msg)
                    if info.get("action") == "init":
                        await flush()
                        await self._send_text({"type": "screen_info", "sid": sid, "width": info.get("width"), "height": info.get("height")})
                    continue
                if self._picture_since is None:
                    self._picture_since = time.monotonic()
                if len(buf) + len(msg) > self.max_payload:
                    await flush()
                if len(msg) > self.max_payload:
                    # dropped: the pictures after it build on it, so wait for the next key picture
                    self.log.warning("remote screen: %d-byte frame from the instrument is too large to relay; skipped until the next key picture", len(msg))
                    resync = True
                    continue
                if resync:
                    if not has_key_picture(msg):
                        continue
                    resync = False
                buf += msg
                if time.monotonic() - last >= FLUSH_S:
                    await flush()
