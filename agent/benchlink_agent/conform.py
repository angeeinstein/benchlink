"""Device test tool: a hub on your computer that checks whether a device speaks protocol v1.

    python -m benchlink_agent.conform [--port 8799] [--device-id ID] [--skip ACTION,...] [--quick]
    python benchlink-agent.pyzw conform ...

Point the device at ws://<this computer>:8799/device/connect (any key) and it runs the checks of
docs/DEVICE_SDK.md ("Test tool for devices") and prints a report. Each check is

    pass  the device does what PROTOCOL.md asks
    note  a "should" is not followed, or something the hub quietly ignores
    fail  a "must" is broken: the device will not work properly with the hub
    skip  not tested (the device does not use the feature, or --skip)

The tool calls every read-only action (mutating: false) that needs no arguments, and
emergency_stop (it puts the device into its safe state; skip it with --skip emergency_stop).
It never calls other mutating actions. Exit code 1 if a check failed.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import binascii
import json
import re
import socket
import sys
import time
from dataclasses import dataclass, field
from typing import Any, Callable
from urllib.parse import parse_qs, urlparse

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from . import AGENT_VERSION, rules

DEFAULT_PORT = 8799
HELLO_TIMEOUT_S = 10.0
RECONNECT_WAIT_S = 75.0
#: The job traits of docs/traits/README.md: what the dashboard's panel needs.
JOB_TRAITS = {
    "battery_charger/1": {
        "read": ("list_batteries", "check_charge", "get_charge_status"), "change": ("start_charge", "stop_charge"),
        "check": "check_charge", "list": ("list_batteries", "batteries"), "status": "get_charge_status", "share": "soc",
    },
    "sequencer/1": {
        "read": ("list_sequences", "check_sequence", "get_sequence_status"), "change": ("run_sequence", "stop_sequence"),
        "check": "check_sequence", "list": ("list_sequences", "sequences"), "status": "get_sequence_status", "share": "progress",
    },
    "recorder/1": {
        "read": ("list_recordings", "get_recording_csv"), "change": ("start_recording", "stop_recording"),
        "list": ("list_recordings", "recordings"),
    },
}  # fmt: skip
ESTOP_FAST_S = 2.0
ESTOP_TIMEOUT_S = 10.0
SLOW_ACTION_S = 0.5
PING_FRAME = '{"type":"ping"}'
PONG_FRAME = '{"type":"pong"}'
STATUSES = ("pass", "note", "fail", "skip")


def _no_constant(name: str):
    raise ValueError(f"{name} is not JSON")


def loads(text: str | bytes):
    """json.loads, but strict like the hub's JSON.parse: no NaN, Infinity or -Infinity."""
    return json.loads(text, parse_constant=_no_constant)


# -- report ------------------------------------------------------------------------------------


@dataclass
class Check:
    status: str
    name: str
    detail: str


class Report:
    def __init__(self, out: Callable[[str], None] = print):
        self.checks: list[Check] = []
        self.out = out

    def add(self, status: str, name: str, detail: str) -> None:
        assert status in STATUSES
        detail = detail.encode("utf-8", "backslashreplace").decode("utf-8")  # printable, whatever the device sent
        self.checks.append(Check(status, name, detail))
        self.out(f"  {status.upper():4}  {name}: {detail}")

    def findings(self, name: str, findings: list[rules.Finding], ok: str) -> None:
        """One line per finding, or a pass line if there are none."""
        for sev, text in findings:
            self.add(sev, name, text)
        if not findings:
            self.add("pass", name, ok)

    def count(self, status: str) -> int:
        return sum(1 for c in self.checks if c.status == status)

    @property
    def failed(self) -> bool:
        return self.count("fail") > 0

    def summary(self) -> str:
        counts = ", ".join(f"{self.count(s)} {s}" for s in STATUSES)
        return f"{'FAIL' if self.failed else 'PASS'} ({counts})"

    def to_dict(self) -> dict:
        return {"result": "fail" if self.failed else "pass", "checks": [c.__dict__ for c in self.checks]}


# -- connections and sessions ------------------------------------------------------------------


@dataclass
class Arrival:
    """One WebSocket connection, up to its hello."""

    ws: Any
    opened: float
    path: str
    query: dict
    auth: str | None
    hello: dict | None = None
    hello_after_s: float | None = None
    problem: str | None = None
    problem_code: int = 4400  # close code for the problem, as the hub would send it
    done: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())

    @property
    def device_id(self) -> str | None:
        return self.hello.get("device_id") if self.hello else None


class Pending:
    """A request the tool sent, and what came back for it."""

    def __init__(self, rid: str, action: str, chunk_bytes: int):
        self.rid = rid
        self.action = action
        self.chunk_bytes = chunk_bytes
        self.sent = time.monotonic()
        self.head: dict | None = None
        self.chunks: list[bytes] = []
        self.received = 0  # bytes in chunks so far
        self.reported = 0  # findings already in the report
        self.findings: list[rules.Finding] = []
        self.done = asyncio.Event()
        self.done_at: float | None = None
        self.cancelled_at: float | None = None
        self.content: list = []

    @property
    def ok(self) -> bool:
        return bool(self.head and self.head.get("ok") is True)

    @property
    def duration(self) -> float:
        return (self.done_at or time.monotonic()) - self.sent

    @property
    def error(self) -> str:
        return str(self.head.get("error") or "") if self.head else ""

    def _finish(self, now: float) -> None:
        self.done_at = now
        self.done.set()

    def on_response(self, now: float, msg: dict) -> None:
        if self.head is not None:
            self.findings.append(("fail", f"a second response for request {self.rid}"))
            return
        self.head = msg
        if not isinstance(msg.get("ok"), bool):
            self.findings.append(("fail", "response without a boolean 'ok'"))
        if msg.get("ok") is False and not isinstance(msg.get("error"), str):
            self.findings.append(("note", "failed response without an 'error' text"))
        n = msg.get("chunks")
        if "chunks" not in msg:  # present but null is an invalid count, as in the hub
            self.findings.extend(rules.check_content(msg.get("content")))
            content = msg.get("content")
            self.content = content if isinstance(content, list) else []  # the finding above says why
            self._finish(now)
            return
        content = msg.get("content")
        marked = [c for c in content if isinstance(c, dict) and c.get("chunked") is True] if isinstance(content, list) else []
        integral = rules.is_finite_number(n) and float(n).is_integer()
        if integral:
            n = msg["chunks"] = int(n)  # 2.0 is fine, as Number.isInteger() in the hub
        if not integral or n < 1 or n > -(-rules.MAX_REASSEMBLED_BYTES // 1024):
            self.findings.append(("fail", f"invalid 'chunks' count {json.dumps(n)} (the hub fails the request)"))
            self._finish(now)
        elif len(marked) != 1:
            self.findings.append(("fail", "a chunked response must mark exactly one content item with chunked: true"))
            self._finish(now)
        else:
            self.findings.extend(rules.check_content(content, chunked_ok=True))

    def on_chunk(self, now: float, msg: dict) -> None:
        if self.head is None:
            self.findings.append(("fail", "chunk before its response"))
            return
        if self.done.is_set():
            self.findings.append(("fail", f"chunk seq {msg.get('seq')} after all {self.head.get('chunks')} chunks"))
            return
        seq = msg.get("seq")
        if seq != len(self.chunks) or isinstance(seq, bool):
            self.findings.append(("fail", f"chunk seq {msg.get('seq')}, expected {len(self.chunks)} (in order, from 0)"))
            self._finish(now)
            return
        try:
            data = base64.b64decode(msg.get("data_b64") or "", validate=True) if isinstance(msg.get("data_b64"), str) else None
        except (binascii.Error, ValueError):
            data = None
        if data is None:
            self.findings.append(("fail", f"chunk {msg.get('seq')}: data_b64 missing or not valid base64"))
            self._finish(now)
            return
        self.received += len(data)
        if self.received > rules.MAX_REASSEMBLED_BYTES:
            self.findings.append(("fail", f"the chunks add up to more than {rules.MAX_REASSEMBLED_BYTES // (1024 * 1024)} MiB (the hub fails the request with too_large)"))
            self.chunks = []
            self._finish(now)
            return
        self.chunks.append(data)
        if len(self.chunks) == self.head["chunks"]:
            self._assemble()
            self._finish(now)

    def _assemble(self) -> None:
        sizes = [len(c) for c in self.chunks]
        if any(s != self.chunk_bytes for s in sizes[:-1]) or sizes[-1] > self.chunk_bytes or sizes[-1] == 0:
            self.findings.append(("fail", f"chunk sizes {sizes}: every chunk but the last must be exactly chunk_bytes ({self.chunk_bytes}) long, the last at most that"))
        data = b"".join(self.chunks)
        items = []
        for item in self.head.get("content") or []:
            if not (isinstance(item, dict) and item.get("chunked") is True):
                items.append(item)
                continue
            item = {k: v for k, v in item.items() if k != "chunked"}
            try:
                if item.get("type") in ("image", "audio", "file"):
                    item["data"] = base64.b64encode(data).decode()
                elif item.get("type") == "text":
                    item["text"] = data.decode("utf-8")
                elif item.get("type") == "json":
                    item["data"] = loads(data.decode("utf-8"))
                else:
                    self.findings.append(("fail", f"cannot chunk content type {json.dumps(item.get('type'))}"))
            except (UnicodeDecodeError, ValueError) as exc:
                self.findings.append(("fail", f"chunked {item.get('type')} item does not decode: {exc}"))
            items.append(item)
        self.findings.extend(rules.check_content(items))
        self.content = items


class Session:
    """A welcomed connection: reads everything the device sends and keeps it for the checks."""

    def __init__(self, ws, welcome: dict):
        self.ws = ws
        self.welcome = welcome
        self.started = time.monotonic()
        self.chunk_bytes = welcome["chunk_bytes"]
        self.max_frame_bytes = welcome["max_frame_bytes"]
        self.pending: dict[str, Pending] = {}
        self.pings: list[float] = []
        self.inexact_pings: list[str] = []
        self.pong = asyncio.Event()
        self.errors: list[dict] = []
        self.error_signal = asyncio.Event()
        self.telemetry: list[tuple[float, dict]] = []
        self.events: list[dict] = []
        self.manifests = 0  # changed ones sent on this connection
        self.stray: list[str] = []
        self.unknown_types: list[str] = []
        self.problems: list[rules.Finding] = []
        self.frames = 0
        self.closed = asyncio.Event()
        self._n = 0
        self.task = asyncio.ensure_future(self._reader())

    async def _reader(self) -> None:
        try:
            async for frame in self.ws:
                now = time.monotonic()
                self.frames += 1
                if isinstance(frame, bytes):
                    self.problems.append(("fail", "binary frame (only text frames are used; the hub closes with 4400)"))
                    continue
                size = len(frame.encode("utf-8"))
                if size > self.max_frame_bytes:
                    sev = "fail" if size > rules.MAX_FRAME_BYTES else "note"
                    self.problems.append((sev, f"frame of {size} bytes; welcome said max_frame_bytes {self.max_frame_bytes} (the hub closes with 4413 above {rules.MAX_FRAME_BYTES})"))
                try:
                    msg = loads(frame)
                except ValueError as exc:
                    self.problems.append(("fail", f"frame is not valid JSON ({exc}): {frame[:60]!r}"))
                    continue
                if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
                    self.problems.append(("fail", f"message is not an object with a string 'type': {frame[:60]!r}"))
                    continue
                await self._dispatch(now, frame, msg)
        except ConnectionClosed:
            pass
        # Only a real end of the connection gets here; stop() cancels the reader without it.
        self.closed.set()

    async def _dispatch(self, now: float, frame: str, msg: dict) -> None:
        t = msg["type"]
        if t == "ping":
            self.pings.append(now)
            if frame != PING_FRAME:
                self.inexact_pings.append(frame[:60])
            await self.ws.send(PONG_FRAME)
        elif t == "pong":
            self.pong.set()
        elif t in ("response", "chunk"):
            rid = msg.get("id")
            p = self.pending.get(rid) if isinstance(rid, str) else None
            if p is None:
                self.stray.append(f"{t} for unknown id {json.dumps(msg.get('id'))}")
            elif t == "response":
                p.on_response(now, msg)
            else:
                p.on_chunk(now, msg)
        elif t == "telemetry":
            self.telemetry.append((now, msg))
        elif t == "manifest":  # a changed one on the open connection (PROTOCOL.md 3.13)
            self.manifests += 1
            try:
                self.problems.extend(rules.validate_manifest(msg.get("manifest"))[1])
            except rules.RuleError as exc:
                self.problems.append(("fail", f"manifest message: {exc.message} (the hub keeps the old one)"))
        elif t == "event":
            self.events.append(msg)
        elif t == "error":
            self.errors.append(msg)
            self.error_signal.set()
        elif t == "hello":
            self.problems.append(("fail", "hello sent again after welcome"))
        else:
            self.unknown_types.append(t)

    async def send(self, msg: dict | str) -> None:
        await self.ws.send(msg if isinstance(msg, str) else json.dumps(msg))

    async def request(self, action: str, args: Any = None, timeout_ms: int = 30000) -> Pending:
        self._n += 1
        p = Pending(f"conform-{self._n}", action, self.chunk_bytes)
        self.pending[p.rid] = p
        # an unknown field on every request: devices must ignore unknown fields (PROTOCOL.md 1)
        await self.send({"type": "request", "id": p.rid, "action": action, "args": {} if args is None else args, "timeout_ms": timeout_ms, "x_conform": True})
        return p

    async def cancel(self, p: Pending) -> None:
        p.cancelled_at = time.monotonic()
        await self.send({"type": "cancel", "id": p.rid, "reason": "conformance test"})

    @staticmethod
    async def wait(p: Pending, timeout: float) -> bool:
        try:
            await asyncio.wait_for(p.done.wait(), max(0.0, timeout))
        except asyncio.TimeoutError:
            return False
        return True

    async def stop(self) -> None:
        self.task.cancel()
        await asyncio.gather(self.task, return_exceptions=True)


# -- the checks --------------------------------------------------------------------------------


class Conformance:
    def __init__(
        self,
        host: str = "0.0.0.0",
        port: int = DEFAULT_PORT,
        device_id: str | None = None,
        key: str | None = None,
        skip: tuple[str, ...] = (),
        action_timeout_s: float = 30.0,
        ping_interval_s: float = 5.0,
        telemetry_interval_s: float = 2.0,
        chunk_bytes: int = 49152,
        max_frame_bytes: int = rules.MAX_FRAME_BYTES,
        quick: bool = False,
        reply_timeout_s: float = 5.0,
        tls_cert: str | None = None,
        tls_key: str | None = None,
        wait_s: float = 300.0,
        out: Callable[[str], None] = print,
    ):
        self.host, self.port = host, port
        self.device_id = device_id
        self.key = key
        self.skip = set(skip)
        self.action_timeout_s = action_timeout_s
        self.ping_interval_s = ping_interval_s
        self.telemetry_interval_s = telemetry_interval_s
        self.chunk_bytes = chunk_bytes
        self.max_frame_bytes = max_frame_bytes
        self.quick = quick
        self.reply_timeout_s = reply_timeout_s
        self.ssl = None
        if tls_cert:  # wss://, e.g. to test a device's TLS with a test CA (its rootCA)
            import ssl

            self.ssl = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            self.ssl.load_cert_chain(tls_cert, tls_key)
        self.wait_s = wait_s
        self.out = out
        self.report = Report(out)
        self.listening = asyncio.Event()
        self._arrivals: asyncio.Queue[Arrival] = asyncio.Queue()
        self._accepting = True
        self._tested_id: str | None = None
        self._open: list[Arrival] = []
        self._answers: dict[str, Pending] = {}  # first answer of each read-only action

    # -- server side --------------------------------------------------------------------------
    async def _handler(self, ws) -> None:
        req = ws.request
        url = urlparse(req.path)
        arr = Arrival(ws=ws, opened=time.monotonic(), path=url.path, query={k: v[0] for k, v in parse_qs(url.query).items()}, auth=req.headers.get("Authorization"))
        try:
            frame = await asyncio.wait_for(ws.recv(), HELLO_TIMEOUT_S)
        except asyncio.TimeoutError:
            arr.problem = f"no hello within {HELLO_TIMEOUT_S:.0f} s of the WebSocket opening"
            arr.problem_code = 4408
        except ConnectionClosed:
            arr.problem = "the device closed the connection before sending hello"
        else:
            arr.hello_after_s = time.monotonic() - arr.opened
            size = len(frame.encode("utf-8")) if isinstance(frame, str) else len(frame)
            try:
                msg = loads(frame) if isinstance(frame, str) else None
            except ValueError:
                msg = None
            if size > rules.MAX_FRAME_BYTES:
                arr.problem = f"the hello frame is {size} bytes; frames may be at most {rules.MAX_FRAME_BYTES} (the hub closes with 4413)"
                arr.problem_code = 4413
            elif not isinstance(msg, dict):
                arr.problem = f"first frame is not a JSON object: {str(frame)[:60]!r}"
            elif msg.get("type") != "hello":
                arr.problem = f"first message is {json.dumps(msg.get('type'))}, it must be hello"
            else:
                arr.hello = msg
        wanted = self.device_id or self._tested_id
        if arr.device_id and wanted and arr.device_id != wanted:
            self.out(f"  (closing a connection from '{arr.device_id}': testing '{wanted}')")
            await ws.close(4401, f"the test tool is testing '{wanted}'")
            return
        if not self._accepting:
            self.report.add("note", "connections", "the device opened a second connection while the first was open; the hub closes the older one with 4409")
            await ws.close(4409, "the test tool keeps the first connection")
            return
        self._accepting = False
        self._open.append(arr)
        await self._arrivals.put(arr)
        try:
            await arr.done
        except asyncio.CancelledError:
            pass

    async def _next_arrival(self, timeout: float, since: float | None = None) -> tuple[Arrival | None, float]:
        """The next connection and when it opened, in seconds after `since` (default: now)."""
        self._accepting = True
        t0 = time.monotonic() if since is None else since
        try:
            arr = await asyncio.wait_for(self._arrivals.get(), max(0.0, t0 + timeout - time.monotonic()))
        except asyncio.TimeoutError:
            return None, time.monotonic() - t0
        return arr, arr.opened - t0

    async def _close(self, arr: Arrival, code: int, reason: str) -> None:
        try:
            await arr.ws.close(code, reason)
        finally:
            if not arr.done.done():
                arr.done.set_result(None)

    # -- run ----------------------------------------------------------------------------------
    async def run(self) -> Report:
        async with serve(self._handler, self.host, self.port, ssl=self.ssl, max_size=8 * 1024 * 1024, compression=None, ping_interval=None, server_header=AGENT_VERSION + " conform") as server:
            self.port = server.sockets[0].getsockname()[1]
            self._banner()
            self.listening.set()
            try:
                await self._checks()
            except ConnectionClosed as exc:  # any other place: still a report, not a traceback
                self.report.add("fail", "connection", f"the device closed the connection during the test ({exc})")
            finally:
                for arr in self._open:
                    if not arr.done.done():
                        arr.done.set_result(None)
        self.out("")
        self.out(f"Result: {self.report.summary()}")
        return self.report

    def _banner(self) -> None:
        self.out(f"benchlink device test tool ({AGENT_VERSION})")
        self.out("Point the device at:")
        for ip in _addresses(self.host):
            self.out(f"    {'wss' if self.ssl else 'ws'}://{ip}:{self.port}/device/connect")
        self.out("with any device key" + (" (--key: only that key)" if self.key else "") + ". Waiting for the device...")
        if "emergency_stop" not in self.skip:
            self.out("Note: the test runs emergency_stop (safe state, e.g. outputs off). --skip emergency_stop to leave it out.")
        self.out("")

    async def _checks(self) -> None:
        r = self.report
        arr, _ = await self._next_arrival(self.wait_s)
        if arr is None:
            r.add("fail", "connect", f"no device connected within {self.wait_s:.0f} s")
            return
        manifest = await self._hello_checks(arr, "connect")
        if manifest is None:
            return
        self._tested_id = arr.device_id
        sess = None
        try:
            sess = await self._welcome(arr, features=True)
            await self._session_checks(sess, manifest)
        except ConnectionClosed:
            pass
        if sess is None or sess.closed.is_set() or arr.ws.close_code is not None:
            r.add("fail", "connection", f"the device closed the connection during the test (code {arr.ws.close_code})")
            if sess:
                await sess.stop()
            await self._close(arr, 1000, "done")
            return

        # Reconnect after a normal hub-side close, to a hub without optional features.
        self._accepting = True
        closed_at = time.monotonic()
        await self._close(arr, 4408, "conformance test: reconnect please")
        await sess.stop()
        arr2, delay = await self._next_arrival(RECONNECT_WAIT_S, closed_at)
        if arr2 is None:
            r.add("fail", "reconnect", f"did not come back within {RECONNECT_WAIT_S:.0f} s after the hub closed the connection (4408)")
            return
        if delay < 0.25:
            r.add("note", "reconnect", f"came back after {delay:.2f} s; reconnect with backoff and jitter (PROTOCOL.md 6: at least 0.5 s)")
        else:
            r.add("pass", "reconnect", f"came back after {delay:.1f} s")
        if await self._hello_checks(arr2, "reconnect", quiet=True) is None:
            return
        try:
            sess2 = await self._welcome(arr2, features=False)
        except ConnectionClosed:
            r.add("fail", "connection", f"the device closed the connection right after reconnecting (code {arr2.ws.close_code})")
            await self._close(arr2, 1000, "done")
            return
        await self._old_hub_checks(sess2)
        dropped = sess2.closed.is_set()
        await sess2.stop()
        if dropped:
            r.add("skip", "reconnect after 4401", "the device had closed the connection")
            await self._close(arr2, 1000, "done")
            return
        if self.quick:
            r.add("skip", "reconnect after 4401", "--quick")
            await self._close(arr2, 1000, "done")
            return

        # After "unauthorized" a device must not hammer the hub.
        self.out("  ....  waiting up to 75 s: after close code 4401 a device should wait 60 s before it retries")
        self._accepting = True
        closed_at = time.monotonic()
        await self._close(arr2, 4401, "conformance test: unauthorized")
        arr3, delay = await self._next_arrival(RECONNECT_WAIT_S, closed_at)
        if arr3 is None:
            r.add("pass", "reconnect after 4401", f"did not retry within {RECONNECT_WAIT_S:.0f} s")
        elif delay < 25:
            r.add("note", "reconnect after 4401", f"retried after {delay:.1f} s; after 4401 a device should wait the maximum delay of 60 s (PROTOCOL.md 6)")
        else:
            r.add("pass", "reconnect after 4401", f"retried after {delay:.0f} s")
        if arr3 is not None:
            await self._close(arr3, 1000, "done")

    # -- hello -------------------------------------------------------------------------------
    async def _hello_checks(self, arr: Arrival, name: str, quiet: bool = False) -> dict | None:
        """Checks the hello like the hub; returns the normalized manifest, or None after closing."""
        r = self.report
        if arr.problem:
            r.add("fail", f"{name}: hello", arr.problem)
            await self._close(arr, arr.problem_code, "bad hello")
            return None
        h = arr.hello
        problems: list[rules.Finding] = []
        if h.get("protocol") != 1 or isinstance(h.get("protocol"), bool):  # strict, like the hub: true is not 1
            r.add("fail", f"{name}: hello", f"protocol is {json.dumps(h.get('protocol'))}, must be 1")
            await self._close(arr, 4400, "unsupported protocol")
            return None
        did = h.get("device_id")
        if not (isinstance(did, str) and rules.DEVICE_ID_RE.fullmatch(did)):
            r.add("fail", f"{name}: hello", f"device_id {json.dumps(did)} is not valid ([a-z0-9][a-z0-9_-]*, at most 64)")
            await self._close(arr, 4401, "bad device_id")
            return None
        if self.device_id and did != self.device_id:
            r.add("fail", f"{name}: hello", f"device_id is '{did}', expected '{self.device_id}'")
            await self._close(arr, 4401, "wrong device_id")
            return None
        # the key: header preferred, else in hello with ?device_id= in the URL (PROTOCOL.md 2)
        # the key, checked as the hub's /device/connect does (worker/src/app.ts)
        qid = arr.query.get("device_id")
        if qid is not None and not rules.DEVICE_ID_RE.fullmatch(qid):
            r.add("fail", f"{name}: key", f"the URL's device_id {qid!r} is not valid (the hub answers HTTP 400)")
            await self._close(arr, 4400, "invalid device_id in URL")
            return None
        if arr.auth:  # a header is used as it is: no fallback to a key in hello
            m = re.fullmatch(r"Bearer\s+(\S+)", arr.auth, re.IGNORECASE)
            if not m:
                r.add("fail", f"{name}: key", "the Authorization header is not 'Bearer <key>' (the hub answers HTTP 401)")
                await self._close(arr, 4401, "bad Authorization header")
                return None
            bearer, key = m.group(1), m.group(1)
            if qid is not None and qid != did:
                r.add("fail", f"{name}: key", f"the URL names device '{qid}' but the key and hello are for '{did}' (the hub answers HTTP 401)")
                await self._close(arr, 4401, "device_id mismatch")
                return None
        else:
            bearer = None
            key = h.get("key") if isinstance(h.get("key"), str) and h.get("key") else None
            if not key:
                r.add("fail", f"{name}: key", "no key: send 'Authorization: Bearer <key>' or the key in hello")
                await self._close(arr, 4401, "no key")
                return None
            if qid != did:
                r.add("fail", f"{name}: key", "the key is in hello, so the URL must name the device: /device/connect?device_id=<id>")
                await self._close(arr, 4401, "device_id missing in URL")
                return None
        if self.key and key != self.key:
            r.add("fail", f"{name}: key", "the device sent a different key than --key")
            await self._close(arr, 4401, "wrong key")
            return None
        if not arr.path.rstrip("/").endswith("/device/connect"):
            problems.append(("note", f"URL path is '{arr.path}'; the hub listens on /device/connect"))
        if not isinstance(h.get("agent_version"), str):
            problems.append(("note", "hello has no agent_version (shown in the dashboard)"))
        try:
            manifest, findings = rules.validate_manifest(h.get("manifest"))
        except rules.RuleError as exc:
            r.add("fail", f"{name}: manifest", f"the hub refuses it: {exc.message}")
            await self._close(arr, 4413 if exc.code == "too_large" else 4400, exc.message[:100])
            return None
        if quiet:  # already reported for the first connection
            return manifest
        via = "Authorization header" if bearer else "hello (with ?device_id= in the URL)"
        r.findings(f"{name}: hello", problems, f"'{did}' sent hello after {arr.hello_after_s:.2f} s, key in the {via}")
        acts = ", ".join(a["name"] for a in manifest["actions"])
        r.findings(f"{name}: manifest", findings, f"{manifest['vendor']} {manifest['model']} ({manifest['kind']}); actions: {acts}" + ("; scpi" if manifest["supports_scpi"] else ""))
        return manifest

    async def _welcome(self, arr: Arrival, features: bool) -> Session:
        welcome = {
            "type": "welcome",
            "protocol": 1,
            "device_id": arr.device_id,
            "server_time": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "ping_interval_s": self.ping_interval_s,
            "offline_after_s": 60,
            "max_frame_bytes": self.max_frame_bytes,
            "chunk_bytes": self.chunk_bytes,
        }
        if features:
            welcome["features"] = ["telemetry", "event_levels", "files", "manifest"]
            welcome["telemetry_interval_s"] = self.telemetry_interval_s
        await arr.ws.send(json.dumps(welcome))
        return Session(arr.ws, welcome)

    # -- one session ---------------------------------------------------------------------------
    async def _session_checks(self, s: Session, manifest: dict) -> None:
        r = self.report
        # the hub may ping too; the device must answer
        await s.send(PING_FRAME)
        try:
            await asyncio.wait_for(s.pong.wait(), self.reply_timeout_s)
            r.add("pass", "keepalive: hub ping", "answered with pong")
        except asyncio.TimeoutError:
            r.add("fail", "keepalive: hub ping", f"no pong within {self.reply_timeout_s:g} s for the hub's {PING_FRAME}")

        # unknown message types are answered with an error, and the connection stays open
        s.error_signal.clear()
        await s.send({"type": "x_conform_probe"})
        try:
            await asyncio.wait_for(s.error_signal.wait(), self.reply_timeout_s)
        except asyncio.TimeoutError:
            pass
        if any(e.get("code") == "unknown_type" for e in s.errors):
            r.add("pass", "unknown message type", "answered with error unknown_type")
        elif s.closed.is_set():
            r.add("fail", "unknown message type", "the device closed the connection")
            return
        else:
            r.add("note", "unknown message type", f"no error unknown_type within {self.reply_timeout_s:g} s (PROTOCOL.md 1: unknown types are answered with an error)")

        durations = await self._request_checks(s, manifest)
        if s.closed.is_set():
            return
        await self._cancel_check(s, durations)
        await self._estop_check(s, manifest, durations)
        await self._ping_check(s)
        await self._telemetry_checks(s, manifest)
        self._trait_checks(manifest)
        self._message_checks(s)

    def _report(self, check: str, p: Pending, ok: str) -> None:
        self.report.findings(check, p.findings, ok)
        p.reported = len(p.findings)

    async def _call(self, s: Session, name: str, check: str, args: Any = None) -> Pending | None:
        """Run one request; None (and a fail) if no answer came."""
        p = await s.request(name, args, int(self.action_timeout_s * 1000))
        if not await s.wait(p, self.action_timeout_s + self.reply_timeout_s):
            self.report.add("fail", check, f"no response within {self.action_timeout_s + self.reply_timeout_s:.0f} s (every request must be answered)")
            return None
        return p

    async def _request_checks(self, s: Session, manifest: dict) -> dict[str, float]:
        r = self.report
        durations: dict[str, float] = {}
        p = await self._call(s, "x_conform_no_such_action", "request: unknown action")
        if p:
            if p.ok:
                p.findings.append(("note", "answered ok: true for an action it does not have; answer with ok: false"))
            self._report("request: unknown action", p, f"answered with an error: {p.error or '(no text)'}")

        actions = manifest["actions"]
        read_only = [a for a in actions if not a["mutating"] and a["name"] != "emergency_stop"]
        callable_ = [a for a in read_only if not rules.required_args(a) and a["name"] not in self.skip]
        for a in [a for a in read_only if a["name"] in self.skip]:
            r.add("skip", f"request: {a['name']}", "--skip")
        if not callable_:
            r.add("skip", "request: read-only actions", "no read-only action without required arguments to call")
        for a in callable_:
            check = f"request: {a['name']}"
            p = await self._call(s, a["name"], check)
            if p is None:
                continue
            self._answers[a["name"]] = p
            if p.ok:
                durations[a["name"]] = p.duration
            else:
                p.findings.append(("note", f"answered with an error: {p.error or '(no text)'}"))
            kinds = ",".join(str(i.get("type")) for i in p.content if isinstance(i, dict)) or "empty"
            chunked = f", {len(p.chunks)} chunks" if p.chunks else ""
            self._report(check, p, f"ok in {p.duration:.2f} s ({kinds}{chunked})")

        if manifest["supports_scpi"]:
            if "scpi" in self.skip:
                r.add("skip", "request: scpi", "--skip")
            else:
                p = await self._call(s, "scpi", "request: scpi", {"command": "*IDN?"})
                if p:
                    texts = [i["text"] for i in p.content if isinstance(i, dict) and i.get("type") == "text" and isinstance(i.get("text"), str)]
                    if not p.ok:
                        p.findings.append(("note", f"*IDN? failed: {p.error}"))
                    elif not texts:
                        p.findings.append(("note", "*IDN? should return a text item with the answer (PROTOCOL.md 4)"))
                    self._report("request: scpi", p, f"*IDN? -> {(texts or [''])[0][:80]!r}")

        beside = [a["name"] for a in callable_ if a.get("concurrent")]
        if beside:
            # as the hub does it: at most two of them at once, beside one request from its queue
            names = (beside * 2)[:2] + [a["name"] for a in callable_ if not a.get("concurrent")][:1]
            sent = [(n, await s.request(n, None, int(self.action_timeout_s * 1000))) for n in names]
            lost = [n for n, q in sent if not await s.wait(q, self.action_timeout_s + self.reply_timeout_s)]
            refused = [f"{n}: {q.error}" for n, q in sent if q.done.is_set() and not q.ok and n in durations]
            if lost:
                r.add("fail", "concurrent actions", f"sent at the same time: {', '.join(names)}; no answer to {', '.join(lost)}")
            elif refused:
                r.add("fail", "concurrent actions", f"work one by one, but not at the same time: {'; '.join(refused)}")
            else:
                r.add("pass", "concurrent actions", f"{', '.join(names)} sent at the same time, all answered")

        needs_args = [a for a in read_only if rules.required_args(a) and a["name"] not in self.skip]
        if not needs_args:
            r.add("skip", "request: missing argument", "no read-only action with required arguments")
        else:
            a = needs_args[0]
            p = await self._call(s, a["name"], "request: missing argument")
            if p:
                missing = ", ".join(rules.required_args(a))
                if p.ok:
                    p.findings.append(("note", f"'{a['name']}' accepted a request without its required argument(s) {missing}; the hub checks arguments, but the device should too"))
                self._report("request: missing argument", p, f"'{a['name']}' without {missing} -> error: {p.error or '(no text)'}")
        return durations

    async def _cancel_check(self, s: Session, durations: dict[str, float]) -> None:
        r = self.report
        if durations:
            name = max(durations, key=durations.get)
            p = await s.request(name, None, int(self.action_timeout_s * 1000))
            await s.cancel(p)
        else:
            name, p = None, None
            await s.send({"type": "cancel", "id": "conform-not-running", "reason": "conformance test"})
        q = await self._call(s, "x_conform_no_such_action", "cancel")
        if q is None:
            return
        if p is None:
            r.add("pass", "cancel", "keeps working after a cancel for an unknown request")
            return
        await s.wait(p, max(0.5, durations[name]) + 1)
        if not p.done.is_set():
            r.add("pass", "cancel", f"stopped '{name}' and kept working")
        elif durations[name] >= SLOW_ACTION_S and p.done_at and p.done_at > (p.cancelled_at or 0) + 0.2:
            r.add("note", "cancel", f"answered the cancelled '{name}' anyway; allowed (the hub ignores it), stopping saves time (PROTOCOL.md 3.7)")
        else:
            r.add("pass", "cancel", f"kept working ('{name}' is fast, it finished before the cancel arrived)")

    async def _estop_check(self, s: Session, manifest: dict, durations: dict[str, float]) -> None:
        r = self.report
        if "emergency_stop" in self.skip:
            r.add("skip", "emergency stop", "--skip")
            return
        bg = max(durations, key=durations.get) if durations else None
        busy = await s.request(bg, None, int(self.action_timeout_s * 1000)) if bg else None
        p = await s.request("emergency_stop", {}, int(ESTOP_TIMEOUT_S * 1000))
        limit = ESTOP_TIMEOUT_S + (durations[bg] if bg else 0) + self.reply_timeout_s
        if not await s.wait(p, limit):
            r.add("fail", "emergency stop", f"no answer to emergency_stop within {limit:.0f} s")
        else:
            if not p.ok:
                p.findings.append(("fail", f"emergency_stop failed: {p.error or '(no text)'}"))
            during = ""
            if busy is not None:
                if not busy.done.is_set() or (busy.done_at or 0) > (p.done_at or 0):
                    during = f", while '{bg}' was still running"
                else:
                    during = f" ('{bg}' had already finished, so running both at once was not shown)"
            if p.duration > ESTOP_FAST_S:
                p.findings.append(("note", f"answered after {p.duration:.1f} s; emergency_stop should run at once, without waiting for a running request (PROTOCOL.md 3.4)"))
            self._report("emergency stop", p, f"answered in {p.duration:.2f} s{during}")
        if busy is not None and not await s.wait(busy, self.action_timeout_s + self.reply_timeout_s):
            r.add("fail", "emergency stop", f"the request '{bg}' sent just before emergency_stop was never answered")

    async def _ping_check(self, s: Session) -> None:
        r = self.report
        interval = self.ping_interval_s
        await _sleep_until(s.started + interval * 2 + 2)
        if not s.pings:
            self.out("  ....  no ping yet; waiting up to 25 s for the default interval of 20 s")
            await _sleep_until(s.started + 25)
        if not s.pings:
            r.add("fail", "keepalive: device pings", "no ping within 25 s (the hub shows a device offline after 60 s without traffic)")
            return
        times = [s.started] + s.pings
        gap = max(b - a for a, b in zip(times, times[1:] + [time.monotonic()]))
        if gap > interval * 1.5 + 1:
            r.add("note", "keepalive: device pings", f"longest gap {gap:.1f} s; use ping_interval_s from welcome ({interval:g} s here)")
        else:
            r.add("pass", "keepalive: device pings", f"{len(s.pings)} pings, at most {gap:.1f} s apart (welcome asked for {interval:g} s)")
        if s.inexact_pings:
            r.add("note", "keepalive: ping format", f"send pings byte for byte as {PING_FRAME} so the hub answers without waking up; got {s.inexact_pings[0]}")

    def _job_findings(self, trait: str, manifest: dict) -> list[rules.Finding]:
        """The actions of a job trait, and the shape of the lists and the status that were read."""
        t = JOB_TRAITS[trait]
        acts = {a["name"]: a for a in manifest["actions"]}
        out: list[rules.Finding] = []
        for name in (*t["read"], *t["change"]):
            if name not in acts:
                out.append(("fail", f"{trait} needs the action '{name}'"))
            elif acts[name]["mutating"] != (name in t["change"]):
                out.append(("fail" if name in t["change"] else "note", f"'{name}' should {'' if name in t['change'] else 'not '}be mutating"))
        start = acts.get(t["change"][0])
        if t.get("check") and start and not start.get("check_action"):
            out.append(("note", f"'{t['change'][0]}' does not name '{t['check']}' as its check_action; only the dashboard's panel runs it then"))
        if trait == "battery_charger/1" and start and start.get("access", "normal") == "normal":
            out.append(("note", "start_charge has access \"normal\": an AI agent may start a charge without being asked; the trait uses \"explicit\""))

        def data(name: str):
            p = self._answers.get(name)
            return next((i.get("data") for i in p.content if isinstance(i, dict) and i.get("type") == "json"), None) if p is not None and p.ok else None

        name, items = t["list"]
        if (d := data(name)) is not None:
            got = d.get(items) if isinstance(d, dict) else None
            if not isinstance(got, list):
                out.append(("fail", f"'{name}' should answer {{\"{items}\": [...]}}"))
            elif any(not isinstance(i, dict) or not isinstance(i.get("id"), (str, int)) or not i.get("name") for i in got):
                out.append(("fail", f"every entry of '{name}' needs an id and a name"))
        if t.get("status") and (d := data(t["status"])) is not None:
            if not isinstance(d, dict) or not isinstance(d.get("active"), bool) or not isinstance(d.get("text"), str):
                out.append(("fail", f"'{t['status']}' needs active (true or false) and text"))
            elif (v := d.get(t["share"])) is not None and not (rules.is_finite_number(v) and 0 <= v <= 1):
                out.append(("fail", f"'{t['status']}': {t['share']} is a share from 0 to 1, not {json.dumps(v)}"))
        return out

    def _trait_checks(self, manifest: dict) -> None:
        """Conventions the device declares (docs/traits/README.md): camera/1 and the jobs."""
        for trait in JOB_TRAITS:
            if trait in manifest.get("traits", []):
                self.report.findings(f"trait {trait}", self._job_findings(trait, manifest), "actions and answers as agreed")
        if "camera/1" not in manifest.get("traits", []):
            return
        r = self.report
        acts = {a["name"]: a for a in manifest["actions"]}
        findings: list[rules.Finding] = []
        for name in ("capture", "get_info"):
            if name not in acts:
                findings.append(("fail", f"camera/1 needs the action '{name}'"))
            elif acts[name]["mutating"]:
                findings.append(("note", f"'{name}' should not be mutating (taking a picture changes nothing)"))
        cap = acts.get("capture")
        if cap and cap.get("access", "normal") != "explicit":
            findings.append(("note", f"capture has access {json.dumps(cap.get('access', 'normal'))}; camera/1 uses \"explicit\" with access_min \"normal\", so the owner chooses the picture mode"))
        elif cap and cap.get("access_min") != "normal":
            findings.append(("note", "capture has no access_min \"normal\": the owner cannot switch the camera to free mode"))
        p = self._answers.get("capture")
        if cap and p is None and "capture" not in self.skip:
            findings.append(("note", "capture was not called (it needs arguments?)"))
        elif p is not None and p.ok:
            images = [i for i in p.content if isinstance(i, dict) and i.get("type") == "image"]
            if len(images) != 1:
                findings.append(("fail", f"capture returned {len(images)} images; camera/1 returns exactly one"))
            elif images[0].get("mime_type") not in ("image/jpeg", "image/png"):
                findings.append(("fail", f"capture returned {json.dumps(images[0].get('mime_type'))}; camera/1 returns image/jpeg or image/png"))
            meta = next((i.get("data") for i in p.content if isinstance(i, dict) and i.get("type") == "json"), None)
            if not (isinstance(meta, dict) and "width" in meta and "height" in meta):
                findings.append(("note", "capture should also return a json item with width and height"))
        size = ""
        if p is not None and p.ok:
            meta = next((i.get("data") for i in p.content if isinstance(i, dict) and i.get("type") == "json"), None)
            if isinstance(meta, dict):
                size = f": a {meta.get('width')}x{meta.get('height')} picture"
        r.findings("trait camera/1", findings, f"capture and get_info as agreed{size}")

    async def _telemetry_checks(self, s: Session, manifest: dict) -> None:
        r = self.report
        declared = [c["name"] for c in manifest.get("telemetry", [])]
        uses = bool(declared) or "telemetry/1" in manifest.get("traits", [])
        if uses:
            await _sleep_until(s.started + self.telemetry_interval_s * 3 + 1)
        if not s.telemetry:
            if uses:
                r.add("note", "telemetry", f"declares telemetry but sent none in {time.monotonic() - s.started:.0f} s although the hub offered it")
            else:
                r.add("skip", "telemetry", "the device does not use telemetry")
        else:
            findings: list[rules.Finding] = []
            undeclared: set[str] = set()
            samples = 0
            for _, msg in s.telemetry:
                try:
                    parsed = rules.parse_telemetry(msg, time.time())
                except rules.RuleError as exc:
                    findings.append(("fail", f"the hub rejects a telemetry message: {exc.message}"))
                    break
                samples += len(parsed)
                for _, values in parsed:
                    undeclared |= set(values) - set(declared)
            if undeclared:
                findings.append(("note", f"channels not declared in the manifest (stored without unit): {sorted(undeclared)}"))
            times = [t for t, _ in s.telemetry]
            close = sum(1 for a, b in zip(times, times[1:]) if b - a < self.telemetry_interval_s * 0.75)
            if close:
                findings.append(("note", f"{close} message(s) closer together than telemetry_interval_s ({self.telemetry_interval_s:g} s); collect samples and send one message per interval"))
            r.findings("telemetry", findings, f"{len(s.telemetry)} messages, {samples} samples, at most one per {self.telemetry_interval_s:g} s")
        if not s.events:
            r.add("skip", "events", "no events sent (optional)")
        else:
            findings = [f for e in s.events for f in rules.check_event(e)]
            names = sorted({str(e.get("name")) for e in s.events})
            r.findings("events", findings, f"{len(s.events)} events: {', '.join(names)[:100]}")

    @staticmethod
    def _message_findings(s: Session) -> list[rules.Finding]:
        findings = list(s.problems)
        for p in s.pending.values():  # found after a request was reported, or in one never reported
            findings.extend((sev, f"request '{p.action}' ({p.rid}): {text}") for sev, text in p.findings[p.reported:])
            p.reported = len(p.findings)
        if s.stray:
            findings.append(("note", f"answers for ids the hub never sent: {s.stray[:3]}"))
        if s.unknown_types:
            findings.append(("note", f"message types the hub does not know (it answers unknown_type): {sorted(set(s.unknown_types))}"))
        return findings

    def _message_checks(self, s: Session) -> None:
        r = self.report
        late = [p for p in s.pending.values() if p.cancelled_at is not None]
        r.findings("messages", self._message_findings(s), f"{s.frames} frames, all JSON text within max_frame_bytes")
        chunked = [p for p in s.pending.values() if p.head and p.head.get("chunks") is not None and p not in late]
        if chunked:
            ok = [p for p in chunked if not any(sev == "fail" for sev, _ in p.findings)]
            r.add("pass" if len(ok) == len(chunked) else "fail", "large answers", f"{len(chunked)} chunked answer(s), {len(ok)} reassembled correctly")
        else:
            hint = "; --max-frame-bytes 65536 --chunk-bytes 16384 makes smaller answers chunked" if self.max_frame_bytes >= rules.MAX_FRAME_BYTES else ""
            r.add("skip", "large answers", f"no answer was large enough to need chunks (frames above max_frame_bytes, {self.max_frame_bytes}){hint}")

    async def _old_hub_checks(self, s: Session) -> None:
        """Second session: a hub without 'features' gets no telemetry."""
        r = self.report
        try:
            await asyncio.wait_for(s.closed.wait(), max(3 * self.telemetry_interval_s, 6 if not self.quick else 3))
        except asyncio.TimeoutError:
            pass
        findings = self._message_findings(s) + [f for e in s.events for f in rules.check_event(e)]
        r.findings("messages: after reconnecting", findings, f"{s.frames} frames, all JSON text within max_frame_bytes")
        if s.closed.is_set():
            r.add("fail", "telemetry: older hub", f"the device closed the connection after a welcome without 'features' (code {s.ws.close_code}); it must work with hubs that do not send optional fields")
            return
        if s.telemetry:
            r.add("note", "telemetry: older hub", "sent telemetry although welcome had no 'features'; older hubs answer it with unknown_type (PROTOCOL.md 3.2)")
        else:
            r.add("pass", "telemetry: older hub", "no telemetry when the hub does not offer it")
        if s.manifests:
            r.add("note", "manifest: older hub", "sent a manifest message although welcome did not offer it; an older hub reads a manifest only in hello (PROTOCOL.md 3.13)")
        if any(e.get("name") == "safe_state_entered" for e in s.events):
            r.add("pass", "safe state on connection loss", "reported safe_state_entered after reconnecting")
        else:
            r.add("skip", "safe state on connection loss", "no safe_state_entered event (sent by devices built with the benchlink library; check the safe state on the device itself, or that its description says what goes on without a connection)")


async def _sleep_until(t: float) -> None:
    delay = t - time.monotonic()
    if delay > 0:
        await asyncio.sleep(delay)


def _addresses(host: str) -> list[str]:
    if host not in ("0.0.0.0", "", "::"):
        return [host]
    ips = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sk:
            sk.connect(("10.255.255.255", 1))  # no packet is sent; picks the LAN interface
            ips.append(sk.getsockname()[0])
    except OSError:
        pass
    return [ip for ip in ips if not ip.startswith("127.")] + ["127.0.0.1"]


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="benchlink-agent conform", description="Test whether a device speaks the benchlink protocol: a local hub that runs checks.")
    p.add_argument("--host", default="0.0.0.0", help="address to listen on (default: all)")
    p.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"port (default {DEFAULT_PORT})")
    p.add_argument("--device-id", help="only test this device id (others are refused)")
    p.add_argument("--key", help="accept only this key (default: any)")
    p.add_argument("--skip", action="append", default=[], metavar="ACTION[,ACTION]", help="actions not to call, e.g. emergency_stop")
    p.add_argument("--timeout", type=float, default=30.0, help="seconds to wait for each action (default 30)")
    p.add_argument("--ping-interval", type=float, default=5.0, help="ping_interval_s sent in welcome (default 5)")
    p.add_argument("--telemetry-interval", type=float, default=2.0, help="telemetry_interval_s sent in welcome (default 2)")
    p.add_argument("--chunk-bytes", type=int, default=49152, help="chunk_bytes sent in welcome (default 49152)")
    p.add_argument("--max-frame-bytes", type=int, default=rules.MAX_FRAME_BYTES, help="max_frame_bytes sent in welcome (default 262144; smaller values test chunked answers)")
    p.add_argument("--quick", action="store_true", help="leave out the slow check (75 s) after close code 4401")
    p.add_argument("--wait", type=float, default=300.0, help="seconds to wait for the device to connect (default 300)")
    p.add_argument("--tls-cert", metavar="PEM", help="serve wss:// with this certificate (chain) ...")
    p.add_argument("--tls-key", metavar="PEM", help="... and this private key (default: in --tls-cert)")
    p.add_argument("--json", metavar="FILE", help="also write the report as JSON")
    ns = p.parse_args(argv)
    skip = tuple(x.strip() for s in ns.skip for x in s.split(",") if x.strip())
    tool = Conformance(
        host=ns.host, port=ns.port, device_id=ns.device_id, key=ns.key, skip=skip, action_timeout_s=ns.timeout,
        ping_interval_s=ns.ping_interval, telemetry_interval_s=ns.telemetry_interval, chunk_bytes=ns.chunk_bytes,
        max_frame_bytes=ns.max_frame_bytes, quick=ns.quick, wait_s=ns.wait, tls_cert=ns.tls_cert, tls_key=ns.tls_key,
    )
    try:
        report = asyncio.run(tool.run())
    except KeyboardInterrupt:
        print("\nstopped")
        return 130
    except OSError as exc:
        print(f"cannot listen on {ns.host}:{ns.port}: {exc}", file=sys.stderr)
        return 2
    if ns.json:
        with open(ns.json, "w", encoding="utf-8") as f:
            json.dump(report.to_dict(), f, indent=2)
    return 1 if report.failed else 0


if __name__ == "__main__":
    sys.exit(main())
