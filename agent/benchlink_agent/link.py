"""One WebSocket connection to the hub for one device (protocol v1)."""

from __future__ import annotations

import asyncio
import logging
import time
from urllib.parse import urlparse

from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidHandshake, InvalidStatus

from . import AGENT_VERSION, protocol
from .config import Config, DeviceConfig
from .drivers import ActionError, Driver
from .remote_screen import ScreenRelay
from .scpi import _reason

STABLE_AFTER_S = 30.0
WELCOME_TIMEOUT_S = 15.0
DEFAULT_TELEMETRY_INTERVAL_S = 5.0
MAX_TELEMETRY_BATCH = 200  # samples per message, keeps frames well below max_frame_bytes


KEY_REJECTED = ("key rejected: wrong or revoked key, or the device was deleted. Create a new key on the device page "
                "(Manage → New key) and import the new agent config")


def hello_refused(code: str, message: str, device_id: str) -> str:
    """The hub's own reason for refusing a device, with what to do where it is clear."""
    if "does not match" in message:
        return f"the device id '{device_id}' does not match the key: use exactly the id shown in the dashboard"
    if code == "unauthorized" or "key" in message:
        return KEY_REJECTED
    return "hub refused the device: " + (message or code or "no reason given")


def connect_failure(exc: BaseException, hub_url: str) -> str:
    """Why the hub could not be reached, in words that say where to look."""
    import socket
    import ssl

    host = urlparse(hub_url).hostname or hub_url
    if isinstance(exc, socket.gaierror):
        return f"cannot find the hub '{host}': check the hub URL and the internet connection"
    if isinstance(exc, ssl.SSLCertVerificationError):
        return f"TLS certificate check of '{host}' failed (a proxy or antivirus that inspects HTTPS?): {_reason(exc)}"
    return f"connection failed: {_reason(exc)}"


class DeviceLink:
    def __init__(self, cfg: Config, dev: DeviceConfig, driver: Driver):
        self.cfg = cfg
        self.dev = dev
        self.driver = driver
        self.log = logging.getLogger(f"benchlink.{dev.id}.link")
        self._stop = asyncio.Event()
        self._ws = None
        self.connected = asyncio.Event()  # set while a welcomed session is active (used by tests)
        self.chunk_bytes = protocol.DEFAULT_CHUNK_BYTES
        self.max_frame_bytes = protocol.DEFAULT_MAX_FRAME_BYTES
        self.ping_interval_s = protocol.DEFAULT_PING_INTERVAL_S
        self.offline_after_s = protocol.DEFAULT_OFFLINE_AFTER_S
        self.features: set[str] = set()
        self._hub_error: str | None = None  # why the hub refused the last hello (shown in the status)
        self.telemetry_interval_s = DEFAULT_TELEMETRY_INTERVAL_S
        self.live_until = 0.0  # monotonic time until which live values were asked for
        self.live_period_s = 0.25
        self._live_wake = asyncio.Event()
        self.last_close_code: int | None = None
        #: Human-readable state for user interfaces (the GUI's device list); set by run().
        self.status = "starting"

    # -- public -----------------------------------------------------------------------------
    async def run(self) -> None:
        attempt = 0
        self.driver.manifest()  # a driver without its required actions fails here, not in the loop
        while not self._stop.is_set():
            started = time.monotonic()
            close_code = None
            reason = ""
            self.status = "connecting"
            try:
                close_code, welcomed = await self._session()
            except InvalidStatus as exc:
                status = exc.response.status_code
                self.log.warning("hub refused the WebSocket upgrade: HTTP %s", status)
                reason = KEY_REJECTED if status in (401, 403) else f"hub refused: HTTP {status}"
                welcomed = False
                if status in (401, 403):
                    close_code = protocol.CLOSE_UNAUTHORIZED
            except (OSError, InvalidHandshake, asyncio.TimeoutError, ConnectionClosed) as exc:
                self.log.warning("connection failed: %s", _reason(exc))
                reason = connect_failure(exc, self.cfg.hub_url)
                welcomed = False
            self.connected.clear()
            self.last_close_code = close_code
            if self._stop.is_set():
                break
            if welcomed and time.monotonic() - started >= STABLE_AFTER_S:
                attempt = 0
            delay = protocol.backoff_delay(attempt, close_code)
            attempt += 1
            why = reason or self._hub_error or protocol.CLOSE_TEXT.get(close_code or 0, f"closed ({close_code})" if close_code else "disconnected")
            self._hub_error = None
            self.status = f"offline: {why}; retry in {delay:.0f} s"
            self.log.info("reconnecting in %.1f s (close code %s)", delay, close_code)
            try:
                await asyncio.wait_for(self._stop.wait(), delay)
            except asyncio.TimeoutError:
                pass

    async def stop(self) -> None:
        self._stop.set()
        self.status = "stopped"
        ws = self._ws
        if ws is not None:
            try:
                await ws.close(code=protocol.CLOSE_NORMAL, reason="agent shutdown")
            except Exception:
                pass

    # -- session ----------------------------------------------------------------------------
    def _connect_kwargs(self) -> dict:
        headers = {}
        if not self.cfg.key_in_hello:
            headers["Authorization"] = f"Bearer {self.dev.key}"
        host = urlparse(self.cfg.hub_url).hostname or ""
        kwargs = dict(
            additional_headers=headers,
            compression=None,
            ping_interval=None,  # protocol-level pings below
            max_size=4 * 1024 * 1024,
            open_timeout=15,
            close_timeout=3,
            user_agent_header=AGENT_VERSION,
        )
        if host in ("localhost", "127.0.0.1", "::1"):
            kwargs["proxy"] = None
        return kwargs

    def _url(self) -> str:
        if not self.cfg.key_in_hello:
            return self.cfg.hub_url
        # Without the Authorization header the hub routes by this parameter (PROTOCOL.md section 2).
        sep = "&" if "?" in self.cfg.hub_url else "?"
        return f"{self.cfg.hub_url}{sep}device_id={self.dev.id}"

    async def _session(self) -> tuple[int | None, bool]:
        self.log.info("connecting to %s", self.cfg.hub_url)
        async with connect(self._url(), **self._connect_kwargs()) as ws:
            self._ws = ws
            try:
                key = self.dev.key if self.cfg.key_in_hello else None
                # live values (PROTOCOL.md 3.12) for devices with telemetry
                features = ["telemetry_live"] if self.driver.telemetry_channels else None
                self.driver.manifest_signal().clear()  # hello has the current one
                manifest = self.driver.manifest()
                await ws.send(protocol.dumps(protocol.hello(self.dev.id, AGENT_VERSION, manifest, key, features)))
                welcome = await self._await_welcome(ws)
                if welcome is None:
                    await self._wait_closed(ws)
                    return ws.close_code, False
                self._apply_welcome(welcome)
                self.log.info("connected as '%s'", self.dev.id)
                self.status = "connected"
                self.connected.set()
                await self._serve(ws)
                return ws.close_code, True
            finally:
                self._ws = None

    async def _await_welcome(self, ws) -> dict | None:
        deadline = time.monotonic() + WELCOME_TIMEOUT_S
        while True:
            frame = await asyncio.wait_for(ws.recv(), max(0.1, deadline - time.monotonic()))
            try:
                msg = protocol.parse(frame)
            except ValueError:
                continue
            if msg["type"] == "welcome":
                return msg
            if msg["type"] == "error":
                self.log.error("hub rejected hello: %s: %s", msg.get("code"), msg.get("message"))
                self._hub_error = hello_refused(str(msg.get("code") or ""), str(msg.get("message") or ""), self.dev.id)
                return None

    async def _wait_closed(self, ws) -> None:
        try:
            await asyncio.wait_for(ws.wait_closed(), 5)
        except asyncio.TimeoutError:
            await ws.close()

    def _apply_welcome(self, w: dict) -> None:
        self.chunk_bytes = int(w.get("chunk_bytes") or protocol.DEFAULT_CHUNK_BYTES)
        self.max_frame_bytes = int(w.get("max_frame_bytes") or protocol.DEFAULT_MAX_FRAME_BYTES)
        self.ping_interval_s = float(w.get("ping_interval_s") or protocol.DEFAULT_PING_INTERVAL_S)
        self.offline_after_s = float(w.get("offline_after_s") or protocol.DEFAULT_OFFLINE_AFTER_S)
        features = w.get("features")
        self.features = {f for f in features if isinstance(f, str)} if isinstance(features, list) else set()
        self.telemetry_interval_s = max(0.5, float(w.get("telemetry_interval_s") or DEFAULT_TELEMETRY_INTERVAL_S))
        self.live_until = 0.0  # a new connection starts at the normal rate

    def _set_live(self, msg: dict) -> None:
        """telemetry_live from the hub (PROTOCOL.md 3.12): a page watches, sample faster and send each
        sample at once, until the hub says off or stops renewing (for_s)."""
        if msg.get("on") is True:
            period, for_s = msg.get("period_s"), msg.get("for_s")
            self.live_period_s = min(5.0, max(0.1, float(period))) if isinstance(period, (int, float)) and not isinstance(period, bool) else 0.25
            lease = min(600.0, max(1.0, float(for_s))) if isinstance(for_s, (int, float)) and not isinstance(for_s, bool) else 60.0
            if time.monotonic() >= self.live_until:
                self.log.info("live values on (a dashboard page watches): every %.2f s", self.live_period_s)
            self.live_until = time.monotonic() + lease
        else:
            if time.monotonic() < self.live_until:
                self.log.info("live values off")
            self.live_until = 0.0
        self._live_wake.set()

    def live(self) -> bool:
        return time.monotonic() < self.live_until

    async def _serve(self, ws) -> None:
        queue: asyncio.Queue = asyncio.Queue()
        # current: (id, task) of the running request; hub_cancelled: a task the hub cancelled
        state = {"last_rx": time.monotonic(), "current": None, "hub_cancelled": None}
        side_tasks: set[asyncio.Task] = set()
        beside: dict[str, asyncio.Task] = {}  # running requests of concurrent actions, by id

        async def worker():
            while True:
                msg = await queue.get()
                task = asyncio.ensure_future(self._execute(ws, msg))
                state["current"] = (msg.get("id"), task)
                try:
                    await task
                except asyncio.CancelledError:
                    # Only a cancel from the hub ends one request and keeps the worker running.
                    # Anything else (disconnect, shutdown) cancels the worker itself: propagate.
                    if state["hub_cancelled"] is not task:
                        raise
                finally:
                    state["current"] = None
                    state["hub_cancelled"] = None

        async def pinger():
            while True:
                await asyncio.sleep(self.ping_interval_s)
                if time.monotonic() - state["last_rx"] > self.offline_after_s:
                    self.log.warning("no traffic from hub for %.0f s; reconnecting", self.offline_after_s)
                    await ws.close(code=protocol.CLOSE_NORMAL, reason="no traffic")
                    return
                await ws.send(protocol.PING_FRAME)

        async def event_sender():
            signal = self.driver.event_signal()
            while True:
                await signal.wait()
                signal.clear()
                events = self.driver.take_events()
                for i, ev in enumerate(events):
                    try:
                        await ws.send(protocol.dumps(ev))
                    except Exception:
                        self.driver.requeue_events(events[i:])  # sent after the reconnect
                        raise

        async def manifest_sender():
            signal = self.driver.manifest_signal()
            while True:
                await signal.wait()
                signal.clear()
                if "manifest" not in self.features:  # an older hub reads it only when a device connects
                    # first the answers: the running action may be the one that changed it
                    while state["current"] or side_tasks or not queue.empty():
                        await asyncio.sleep(0.05)
                    self.log.info("the manifest changed; reconnecting")
                    await ws.close(code=protocol.CLOSE_NORMAL, reason="the manifest changed")
                    return
                await ws.send(protocol.dumps(protocol.manifest(self.driver.manifest())))
                await asyncio.sleep(1)  # at most one a second

        async def telemetry_sender():
            # Sample every telemetry_period_s, send the samples in one message per interval the hub
            # asked for (one stored row per message on the hub; PROTOCOL.md section 3.10).
            # While a dashboard page watches (live, PROTOCOL.md 3.12): faster, and each sample at once.
            batch: list[tuple[float, dict]] = []
            last_send = time.monotonic()
            while True:
                t0 = time.monotonic()
                live = self.live()
                period = min(self.driver.telemetry_period_s, self.live_period_s) if live else self.driver.telemetry_period_s
                try:
                    values = await asyncio.wait_for(self.driver.read_telemetry(), max(1.0, period * 2))
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    self.log.warning("telemetry read failed: %s", _reason(exc))
                    values = None
                if values:
                    batch.append((self.driver.now(), values))
                if batch and (live or time.monotonic() - last_send >= self.telemetry_interval_s or len(batch) >= MAX_TELEMETRY_BATCH):
                    try:
                        frames = protocol.telemetry_frames(batch, self.max_frame_bytes * 3 // 4)
                    except ValueError as exc:
                        self.log.warning("telemetry dropped: %s", exc)
                        frames = []
                    for frame in frames:
                        await ws.send(frame)
                    batch = []
                    last_send = time.monotonic()
                # wait for the next sample, or less if live values start meanwhile
                try:
                    await asyncio.wait_for(self._live_wake.wait(), max(0.0, period - (time.monotonic() - t0)))
                except asyncio.TimeoutError:
                    pass
                self._live_wake.clear()

        # the remote screen, if the owner switched it on and the hub understands it (PROTOCOL.md 3.11)
        relay = None
        if self.driver.remote_screen_url and "remote_screen" in self.features:
            async def send_text(m: dict) -> None:
                await ws.send(protocol.dumps(m))

            relay = ScreenRelay(self.driver.remote_screen_urls, send_text, ws.send, self.max_frame_bytes, self.log)

        worker_task = asyncio.ensure_future(worker())
        pinger_task = asyncio.ensure_future(pinger())
        extra = [asyncio.ensure_future(event_sender()), asyncio.ensure_future(manifest_sender())]
        if self.driver.telemetry_channels and "telemetry" in self.features:
            extra.append(asyncio.ensure_future(telemetry_sender()))
        try:
            async for frame in ws:
                state["last_rx"] = time.monotonic()
                try:
                    msg = protocol.parse(frame)
                except ValueError as exc:
                    await ws.send(protocol.dumps(protocol.error("bad_message", str(exc))))
                    continue
                t = msg["type"]
                if t == "request":
                    if not isinstance(msg.get("id"), str) or not isinstance(msg.get("action"), str):
                        await ws.send(protocol.dumps(protocol.error("bad_message", "request needs id and action")))
                    elif msg["action"] == "emergency_stop":
                        # bypasses the queue, runs even while another request is in progress
                        task = asyncio.ensure_future(self._execute(ws, msg))
                        side_tasks.add(task)
                        task.add_done_callback(side_tasks.discard)
                    elif self._concurrent(msg["action"]):
                        # the hub sends at most two of them at a time, beside the one from its queue
                        rid = msg["id"]
                        task = asyncio.ensure_future(self._execute(ws, msg))
                        beside[rid] = task
                        side_tasks.add(task)
                        task.add_done_callback(side_tasks.discard)
                        task.add_done_callback(lambda t, rid=rid: beside.pop(rid, None) if beside.get(rid) is t else None)
                    else:
                        queue.put_nowait(msg)
                elif t == "cancel":
                    cur = state["current"]
                    if cur and cur[0] == msg.get("id"):
                        self.log.info("request %s cancelled by hub (%s)", msg.get("id"), msg.get("reason"))
                        state["hub_cancelled"] = cur[1]
                        cur[1].cancel()
                    elif msg.get("id") in beside:
                        self.log.info("request %s cancelled by hub (%s)", msg.get("id"), msg.get("reason"))
                        beside[msg["id"]].cancel()
                    # also drop it if it is still queued
                    remaining = [m for m in _drain(queue) if m.get("id") != msg.get("id")]
                    for m in remaining:
                        queue.put_nowait(m)
                elif t in ("screen_open", "screen_input", "screen_close"):
                    sid = msg.get("sid")
                    if not isinstance(sid, int) or not 0 < sid < 65536:
                        await ws.send(protocol.dumps(protocol.error("bad_message", "screen messages need a sid 1-65535")))
                    elif relay is None:
                        if t == "screen_open":
                            await ws.send(protocol.dumps({"type": "screen_closed", "sid": sid, "reason": "the remote screen is not switched on for this device (remote_screen = true in agent.toml)"}))
                    elif t == "screen_open":
                        await relay.open(sid)
                    elif t == "screen_close":
                        await relay.close(sid)
                    else:
                        x, y = msg.get("x"), msg.get("y")
                        if isinstance(x, (int, float)) and isinstance(y, (int, float)):
                            relay.input(sid, str(msg.get("event")), x, y)
                elif t == "telemetry_live":
                    self._set_live(msg)
                elif t == "ping":
                    await ws.send(protocol.PONG_FRAME)
                elif t in ("pong", "welcome"):
                    pass
                elif t == "error":
                    self.log.warning("hub error: %s: %s", msg.get("code"), msg.get("message"))
                else:
                    await ws.send(protocol.dumps(protocol.error("unknown_type", f"unknown message type '{t}'")))
        except ConnectionClosed:
            pass
        finally:
            if relay is not None:
                await relay.close(None)
            for task in (worker_task, pinger_task, *extra, *side_tasks):
                task.cancel()
            cur = state["current"]
            if cur:
                cur[1].cancel()
            await asyncio.gather(worker_task, pinger_task, *extra, *side_tasks, return_exceptions=True)
            dropped = len(_drain(queue))
            if dropped:
                self.log.info("dropped %d queued request(s) on disconnect", dropped)
            code = ws.close_code
            if code is not None:
                self.log.info("connection closed: %s %s", code, ws.close_reason or "")

    def _concurrent(self, name: str) -> bool:
        spec = self.driver.action_specs().get(name)
        return spec is not None and spec.concurrent

    async def _execute(self, ws, msg: dict) -> None:
        rid = msg["id"]
        action = msg["action"]
        timeout_s = max(0.1, float(msg.get("timeout_ms") or 30000) / 1000.0)
        t0 = time.monotonic()
        ok, content, err = True, [], None
        try:
            content = await asyncio.wait_for(self.driver.handle(action, msg.get("args") or {}), timeout_s)
        except ActionError as exc:
            ok, err = False, str(exc)
        except asyncio.TimeoutError:
            ok, err = False, f"action '{action}' timed out after {timeout_s:.1f} s"
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # driver bug: report it, keep the agent running
            self.log.exception("action %s failed", action)
            ok, err = False, f"internal error: {type(exc).__name__}: {exc}"
        dt = time.monotonic() - t0
        self.log.info("%s %s -> %s in %.2f s%s", rid, action, "ok" if ok else "error", dt, f" ({err})" if err else "")
        try:
            frames = protocol.response_frames(rid, ok, content, err, self.chunk_bytes, self.max_frame_bytes)
        except ValueError as exc:
            frames = protocol.response_frames(rid, False, [], str(exc))
        try:
            for f in frames:
                await ws.send(f)
        except ConnectionClosed:
            self.log.warning("connection closed before response %s was sent", rid)


def _drain(queue: asyncio.Queue) -> list:
    items = []
    while True:
        try:
            items.append(queue.get_nowait())
        except asyncio.QueueEmpty:
            return items
