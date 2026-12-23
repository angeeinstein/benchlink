"""The ESP32 library built for the PC (firmware/host), tested end to end.

1. The device test tool (benchlink-agent conform) checks both examples.
2. A small hub of its own drives what the tool does not call: setpoints, limits, the ramp with its
   deferred answer, emergency stop and cancel during the ramp, the protection trip, argument checks,
   and the safe state when the hub is unreachable.

    cmake -S firmware/host -B build/firmware && cmake --build build/firmware -j
    python firmware/host/test_host.py          (needs the agent's requirements: websockets)
"""

import asyncio
import base64
import json
import os
import subprocess
import sys
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "agent"))

from websockets.asyncio.server import serve  # noqa: E402

from benchlink_agent.conform import Conformance  # noqa: E402

BIN = Path(os.environ.get("BENCHLINK_RUN_EXAMPLE", ROOT / "build" / "firmware" / "run_example"))
KEY = "k" * 43


def start_device(example: str, port: int, device_id: str, *extra: str) -> subprocess.Popen:
    return subprocess.Popen([str(BIN), example, f"ws://127.0.0.1:{port}", device_id, KEY, "--quiet", *extra], stderr=subprocess.PIPE, text=True)


def stop_device(proc: subprocess.Popen) -> str:
    proc.terminate()
    try:
        return proc.communicate(timeout=5)[1]
    except subprocess.TimeoutExpired:
        proc.kill()
        return proc.communicate()[1]


@unittest.skipUnless(BIN.exists(), f"build the host examples first ({BIN} missing)")
class ConformTest(unittest.IsolatedAsyncioTestCase):
    async def run_tool(self, example, *extra, **kw):
        lines = []
        tool = Conformance(host="127.0.0.1", port=0, quick=True, ping_interval_s=1, telemetry_interval_s=1, action_timeout_s=5, reply_timeout_s=2, wait_s=10, out=lines.append, **kw)
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        proc = start_device(example, tool.port, f"{example.replace('_', '-')}-host", *extra)
        try:
            report = await asyncio.wait_for(task, 60)
        finally:
            err = stop_device(proc)
        log = "\n".join(lines) + "\n--- device ---\n" + err
        self.assertNotIn("Sanitizer", err)  # the sanitizer build in CI: memory errors and leaks
        return report, log

    def assertClean(self, report, log, passes):
        st = {}
        for c in report.checks:
            st.setdefault(c.status, set()).add(c.name)
        self.assertFalse(report.failed, log)
        self.assertNotIn("note", st, log)
        for name in passes:
            self.assertIn(name, st.get("pass", set()), log)

    async def test_sensor(self):
        report, log = await self.run_tool("sensor", max_frame_bytes=16384, chunk_bytes=4096)
        self.assertClean(report, log, ("connect: manifest", "request: read", "request: get_log", "large answers", "telemetry", "emergency stop", "reconnect", "telemetry: older hub"))

    async def test_power_supply_with_key_in_hello(self):
        report, log = await self.run_tool("sim_power_supply", "--key-in-hello")
        self.assertClean(report, log, ("connect: manifest", "request: get_status", "concurrent actions", "telemetry", "emergency stop", "cancel"))
        self.assertTrue(any("key in the hello" in c.detail for c in report.checks), log)


class Hub:
    """A minimal hub: welcome, requests, and everything else collected."""

    def __init__(self):
        self.ws = None
        self.connected = asyncio.Event()
        self.welcomes = 0
        self.msgs: list[dict] = []
        self.new_msg = asyncio.Event()
        self.n = 0
        self.handshake_delay = 0.0
        self.chunk_bytes = 49152
        self.features = ["telemetry", "event_levels"]

    async def process_request(self, connection, request):
        if self.handshake_delay:
            await asyncio.sleep(self.handshake_delay)  # a slow hub: the device waits in connect()
        return None

    async def handler(self, ws):
        hello = json.loads(await ws.recv())
        assert hello["type"] == "hello", hello
        self.hello = hello
        await ws.send(json.dumps({"type": "welcome", "protocol": 1, "device_id": hello["device_id"], "server_time": time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime()),
                                  "ping_interval_s": 1, "offline_after_s": 60, "max_frame_bytes": 262144, "chunk_bytes": self.chunk_bytes, "features": self.features, "telemetry_interval_s": 1}))
        self.ws = ws
        self.welcomes += 1
        self.connected.set()
        try:
            async for frame in ws:
                msg = json.loads(frame)
                if msg["type"] == "ping":
                    await ws.send('{"type":"pong"}')
                    continue
                self.msgs.append(msg)
                self.new_msg.set()
        finally:
            self.connected.clear()

    async def wait_for(self, pred, timeout=5.0):
        deadline = time.monotonic() + timeout
        while True:
            for m in self.msgs:
                if pred(m):
                    return m
            left = deadline - time.monotonic()
            if left <= 0:
                raise AssertionError(f"timed out; got {[m.get('type') + ':' + str(m.get('name') or m.get('id')) for m in self.msgs]}")
            self.new_msg.clear()
            try:
                await asyncio.wait_for(self.new_msg.wait(), left)
            except asyncio.TimeoutError:
                pass

    async def send_request(self, action, args=None, timeout_ms=10000, by=None):
        self.n += 1
        rid = f"h-{self.n}"
        await self.ws.send(json.dumps({"type": "request", "id": rid, "action": action, "args": args or {}, "timeout_ms": timeout_ms, **({"by": by} if by else {})}))
        return rid

    async def call(self, action, args=None, timeout=5.0):
        rid = await self.send_request(action, args)
        return await self.response(rid, timeout)

    async def response(self, rid, timeout=5.0):
        return await self.wait_for(lambda m: m.get("type") == "response" and m.get("id") == rid, timeout)

    def event(self, name):
        return next((m for m in self.msgs if m.get("type") == "event" and m.get("name") == name), None)


@unittest.skipUnless(BIN.exists(), f"build the host examples first ({BIN} missing)")
class SensorTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.hub = Hub()
        self.hub.chunk_bytes = 1024  # the CSV log (about 12 KB) goes out in 12 chunks
        self.server = await serve(self.hub.handler, "127.0.0.1", 0)
        self.proc = start_device("sensor", self.server.sockets[0].getsockname()[1], "sensor-host")
        await asyncio.wait_for(self.hub.connected.wait(), 10)

    async def asyncTearDown(self):
        log = stop_device(self.proc)
        self.server.close()
        await self.server.wait_closed()
        self.assertNotIn("Sanitizer", log)

    async def test_emergency_stop_is_answered_between_the_chunks_of_a_large_answer(self):
        h = self.hub
        ws = h.ws
        # both requests in one write, so they are waiting on the device together
        for rid, action in (("big", "get_log"), ("stop", "emergency_stop")):
            ws.protocol.send_text(json.dumps({"type": "request", "id": rid, "action": action, "args": {}, "timeout_ms": 10000}).encode())
        ws.transport.write(b"".join(ws.protocol.data_to_send()))
        head = await h.wait_for(lambda m: m.get("type") == "response" and m.get("id") == "big")
        n = head["chunks"]
        await h.wait_for(lambda m: m.get("type") == "chunk" and m.get("id") == "big" and m.get("seq") == n - 1)
        order = [(m["type"], m.get("id"), m.get("seq")) for m in h.msgs if m.get("id") in ("big", "stop")]
        stop_at = order.index(("response", "stop", None))
        last_at = order.index(("chunk", "big", n - 1))
        self.assertLess(stop_at, last_at, order)  # not after the whole transfer
        data = b"".join(base64.b64decode(m["data_b64"]) for m in h.msgs if m.get("type") == "chunk" and m.get("id") == "big")
        self.assertTrue(data.startswith(b"time_s,temperature_c,humidity_pct\n"))
        self.assertEqual(data.count(b"\n"), 601)

    async def together(self, *requests):
        ws = self.hub.ws
        for rid, action in requests:
            ws.protocol.send_text(json.dumps({"type": "request", "id": rid, "action": action, "args": {}, "timeout_ms": 10000}).encode())
        ws.transport.write(b"".join(ws.protocol.data_to_send()))
        return [await self.hub.wait_for(lambda m, rid=rid: m.get("type") == "response" and m.get("id") == rid) for rid, _ in requests]

    async def test_a_file_has_a_name_when_the_hub_knows_files(self):
        head = (await self.together(("big", "get_log")))[0]
        self.assertEqual(head["content"], [{"type": "text", "chunked": True}])  # an older hub: a text as before
        self.hub.features = [*self.hub.features, "files"]
        self.hub.msgs.clear()
        self.hub.connected.clear()
        await self.hub.ws.close()
        await asyncio.wait_for(self.hub.connected.wait(), 10)
        head = (await self.together(("big", "get_log")))[0]
        self.assertEqual(head["content"], [{"type": "file", "mime_type": "text/csv", "name": "sensor log.csv", "chunked": True}])

    async def test_a_request_during_a_large_answer_runs_after_it(self):
        _, a, b = await self.together(("big", "get_log"), ("r1", "read"), ("r2", "read"))
        self.assertTrue(a["ok"] and b["ok"], (a, b))
        order = [(m["type"], m["id"]) for m in self.hub.msgs if m.get("id") in ("big", "r1", "r2")]
        self.assertEqual(order[-2:], [("response", "r1"), ("response", "r2")])
        self.assertEqual(sum(k == ("chunk", "big") for k in order), len(order) - 3)

    async def test_a_stop_ends_what_waits_for_a_large_answer(self):
        _, a, stop = await self.together(("big", "get_log"), ("r1", "read"), ("stop", "emergency_stop"))
        self.assertTrue(stop["ok"])
        self.assertFalse(a["ok"])  # asked before the stop, so it must not run after it
        self.assertIn("emergency_stop", a["error"])


@unittest.skipUnless(BIN.exists(), f"build the host examples first ({BIN} missing)")
class PowerSupplyTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.hub = Hub()
        self.server = await serve(self.hub.handler, "127.0.0.1", 0, process_request=self.hub.process_request)
        self.port = self.server.sockets[0].getsockname()[1]
        self.proc = start_device("sim_power_supply", self.port, "psu-host")
        await asyncio.wait_for(self.hub.connected.wait(), 10)

    async def asyncTearDown(self):
        log = stop_device(self.proc)
        self.server.close()
        await self.server.wait_closed()
        self.assertNotIn("Sanitizer", log)  # the sanitizer build in CI: memory errors and leaks

    def data(self, r):
        self.assertTrue(r["ok"], r)
        return next(i["data"] for i in r["content"] if i["type"] == "json")

    async def test_setpoints_limits_and_telemetry(self):
        h = self.hub
        st = self.data(await h.call("set_output", {"voltage_v": 5, "current_a": 2, "enabled": True}))
        out = st["outputs"][0]
        self.assertTrue(out["enabled"])
        self.assertAlmostEqual(out["v_meas"], 5)
        self.assertAlmostEqual(out["i_meas"], 0.5)  # 5 V into 10 ohm
        r = await h.call("set_output", {"voltage_v": 30})
        self.assertFalse(r["ok"])
        self.assertIn("hard limit", r["error"])
        ev = await h.wait_for(lambda m: m.get("type") == "event" and m.get("name") == "setpoint_refused")
        self.assertEqual(ev["level"], "warning")
        lim = self.data(await h.call("set_limits", {"v_max": 3}))
        self.assertEqual(lim["setpoints_lowered"], {"v_set": 3})
        self.assertEqual((await h.wait_for(lambda m: m.get("name") == "limits_changed"))["level"], "warning")
        tel = await h.wait_for(lambda m: m.get("type") == "telemetry" and any(s["values"].get("out1.on") == 1 for s in m["samples"]), 4)
        s = tel["samples"][-1]
        self.assertGreater(s["t"], time.time() - 60)  # the device took its clock from welcome
        self.assertEqual(set(s["values"]), {"out1.v", "out1.i", "out1.p", "out1.on", "out1.v_set", "out1.i_set", "out1.cc"})

    async def test_argument_checks(self):
        h = self.hub
        for args, part in (({"voltage_v": "5"}, "must be number"), ({"voltage_v": 99}, "<= 60"), ({"volts": 1}, "unknown argument"), ({"enabled": 1}, "must be boolean")):
            r = await h.call("set_output", args)
            self.assertFalse(r["ok"], args)
            self.assertIn(part, r["error"])
        r = await h.call("ramp_voltage", {"target_v": 1})
        self.assertIn("missing required argument 'seconds'", r["error"])
        r = await h.call("calibrate")
        self.assertFalse(r["ok"])

    async def test_a_list_of_steps_as_an_argument(self):
        h = self.hub
        spec = next(a for a in h.hello["manifest"]["actions"] if a["name"] == "run_profile")
        self.assertEqual(spec["input_schema"]["properties"]["steps"]["items"]["required"], ["voltage_v", "seconds"])
        await h.call("set_output", {"enabled": True})
        for steps, part in (("5", "must be an array"), ({"voltage_v": 1}, "must be an array"), ([], "1 to 20"), ([{"voltage_v": 1}], "voltage_v and seconds"), ([{"voltage_v": 30, "seconds": 1}], "hard limit")):
            r = await h.call("run_profile", {"steps": steps})
            self.assertFalse(r["ok"], steps)
            self.assertIn(part, r["error"])
        t0 = time.monotonic()
        r = await h.call("run_profile", {"steps": [{"voltage_v": 2, "seconds": 0.2}, {"voltage_v": 3, "seconds": 0.3}]})
        self.assertEqual(self.data(r)["steps_done"], 2)
        self.assertGreater(time.monotonic() - t0, 0.45)
        self.assertEqual(self.data(await h.call("get_status"))["outputs"][0]["v_set"], 3)

    async def test_live_values_while_a_page_watches(self):
        h = self.hub
        self.assertEqual(h.hello.get("features"), ["telemetry_live"])
        tele = lambda: [m for m in h.msgs if m.get("type") == "telemetry"]  # noqa: E731
        await h.ws.send(json.dumps({"type": "telemetry_live", "on": True, "period_s": 0.1, "for_s": 60}))
        await asyncio.sleep(1.5)
        live = tele()
        self.assertGreater(len(live), 8)
        self.assertTrue(all(len(m["samples"]) == 1 and len(m["samples"][0]["values"]) == 7 for m in live[2:]), live[2:4])
        await h.ws.send(json.dumps({"type": "telemetry_live", "on": False}))
        await asyncio.sleep(0.3)
        n = len(tele())
        await asyncio.sleep(1.5)
        self.assertLessEqual(len(tele()) - n, 2)  # one message per second again
        # without a renewal it ends by itself
        await h.ws.send(json.dumps({"type": "telemetry_live", "on": True, "period_s": 0.1, "for_s": 1}))
        await asyncio.sleep(1.3)
        n = len(tele())
        await asyncio.sleep(1.5)
        self.assertLessEqual(len(tele()) - n, 2)

    async def test_a_long_wait_holds_up_nothing(self):
        h = self.hub
        spec = next(a for a in h.hello["manifest"]["actions"] if a["name"] == "wait_until_off")
        self.assertIs(spec["concurrent"], True)
        await h.call("set_output", {"voltage_v": 5, "enabled": True})
        waits = [await h.send_request("wait_until_off", {"timeout_s": 60}, 70000) for _ in range(2)]
        self.assertTrue((await h.call("get_status"))["ok"])
        await h.call("set_output", {"voltage_v": 6})
        self.assertFalse([m for m in h.msgs if m.get("id") in waits])
        await h.call("set_output", {"enabled": False})
        for w in waits:
            self.assertEqual(self.data(await h.response(w)), {"off": True, "protection": None})
        # three of them open, and STOP still gets through at once
        await h.call("set_output", {"enabled": True})
        waits = [await h.send_request("wait_until_off", {"timeout_s": 60}, 70000) for _ in range(3)]
        self.assertTrue((await h.call("emergency_stop", timeout=2))["ok"])
        for w in waits:
            self.assertFalse((await h.response(w))["ok"])

    async def test_events_say_who_asked(self):
        h = self.hub
        rid = await h.send_request("emergency_stop", by={"source": "mcp", "user": "alice", "client": "Claude"})
        await h.response(rid)
        ev = await h.wait_for(lambda m: m.get("name") == "stopped")
        self.assertEqual(ev["data"]["message"], "emergency stop, by Claude")
        await h.response(await h.send_request("reset_protection", by={"source": "dashboard", "user": "alice"}))
        ev = await h.wait_for(lambda m: m.get("name") == "protection_reset")
        self.assertEqual(ev["data"]["message"], "protection reset, by alice")
        self.assertEqual(ev["clears"], ["protection_tripped"])

    async def test_a_changed_range_reaches_the_hub_without_a_new_connection(self):
        h = self.hub
        target = lambda m: next(a for a in m["actions"] if a["name"] == "ramp_voltage")["input_schema"]["properties"]["target_v"]["maximum"]  # noqa: E731
        # an older hub reads a manifest only when a device connects: it gets a new connection
        await h.call("set_limits", {"v_max": 20})
        for _ in range(100):
            if h.welcomes == 2:
                break
            await asyncio.sleep(0.1)
        self.assertEqual((h.welcomes, target(h.hello["manifest"])), (2, 20))
        # a hub that takes it gets it on the open connection
        h.features = [*h.features, "manifest"]
        h.connected.clear()
        await h.ws.close()
        await asyncio.wait_for(h.connected.wait(), 10)
        await h.call("set_limits", {"v_max": 12})
        await h.call("set_limits", {"v_max": 10})
        m = await h.wait_for(lambda m: m.get("type") == "manifest" and target(m["manifest"]) == 10)
        self.assertEqual(m["manifest"]["actions"][-1]["name"], "emergency_stop")
        self.assertEqual(h.welcomes, 3)  # still the same connection
        r = await h.call("ramp_voltage", {"target_v": 11, "seconds": 1})  # the library checks the new range
        self.assertIn("target_v", r["error"])
        self.assertEqual((await h.call("set_limits", {"v_max": 12}))["ok"], True)

    async def test_ramp_answers_later(self):
        h = self.hub
        t0 = time.monotonic()
        r = await h.call("ramp_voltage", {"target_v": 4, "seconds": 0.6})
        self.assertGreater(time.monotonic() - t0, 0.5)
        self.assertEqual(self.data(r)["v_set"], 4)

    async def test_emergency_stop_ends_a_running_ramp(self):
        h = self.hub
        await h.call("set_output", {"enabled": True})
        ramp = await h.send_request("ramp_voltage", {"target_v": 10, "seconds": 20})
        await asyncio.sleep(0.3)
        t0 = time.monotonic()
        stop = await h.response(await h.send_request("emergency_stop"))
        self.assertLess(time.monotonic() - t0, 1)
        self.assertTrue(stop["ok"])
        self.assertEqual("output off, confirmed", stop["content"][0]["text"])
        r = await h.response(ramp)
        self.assertFalse(r["ok"])
        self.assertIn("emergency_stop", r["error"])
        st = self.data(await h.call("get_status"))
        self.assertFalse(st["outputs"][0]["enabled"])
        self.assertLess(st["outputs"][0]["v_set"], 10)

    async def test_a_stop_that_cannot_be_confirmed_is_an_error(self):
        h = self.hub
        await h.call("set_output", {"voltage_v": 5, "enabled": True})
        st = self.data(await h.call("set_link", {"answers": False}))
        self.assertIsNone(st["outputs"][0]["enabled"])
        t0 = time.monotonic()
        first = await h.send_request("emergency_stop")
        # other requests are answered while the stop waits
        self.assertTrue((await h.call("get_limits"))["ok"])
        stop = await h.response(first)
        self.assertFalse(stop["ok"])
        self.assertIn("did not confirm", stop["error"])
        self.assertGreater(time.monotonic() - t0, 1.8)
        tel = await h.wait_for(lambda m: m.get("type") == "telemetry" and m["samples"][-1]["values"].get("out1.on", 0) is None, 4)
        self.assertEqual(set(tel["samples"][-1]["values"].values()), {None})
        # the supply answers again: the "off" went through, and a new stop is confirmed
        self.assertFalse(self.data(await h.call("set_link", {"answers": True}))["outputs"][0]["enabled"])
        self.assertTrue((await h.call("emergency_stop"))["ok"])

    async def test_nothing_switches_on_while_a_stop_is_being_confirmed(self):
        h = self.hub
        stop = await h.send_request("emergency_stop")
        on = await h.call("set_output", {"voltage_v": 5, "enabled": True})  # within the 150 ms of the read back
        self.assertFalse(on["ok"])
        self.assertIn("not confirmed yet", on["error"])
        self.assertTrue((await h.response(stop))["ok"])
        self.assertFalse(self.data(await h.call("get_status"))["outputs"][0]["enabled"])

    async def test_a_stop_pressed_again_and_again_always_gets_through(self):
        h = self.hub
        await h.call("set_link", {"answers": False})
        ids = [await h.send_request("emergency_stop") for _ in range(6)]
        early = await h.response(ids[0], 1)  # room for the newer ones
        self.assertIn("a newer emergency_stop took its place", early["error"])
        await h.call("set_link", {"answers": True})
        for rid in ids[-2:]:  # one confirmation is the answer to all that wait
            r = await h.response(rid)
            self.assertTrue(r["ok"], r)
            self.assertEqual(r["content"][0]["text"], "output off, confirmed")

    async def test_cancel_stops_the_ramp_without_an_answer(self):
        h = self.hub
        ramp = await h.send_request("ramp_voltage", {"target_v": 10, "seconds": 20})
        await asyncio.sleep(0.3)
        await h.ws.send(json.dumps({"type": "cancel", "id": ramp, "reason": "timeout"}))
        st = self.data(await h.call("get_status"))
        v = st["outputs"][0]["v_set"]
        await asyncio.sleep(0.5)
        self.assertEqual(self.data(await h.call("get_status"))["outputs"][0]["v_set"], v)  # stopped where it was
        self.assertFalse(any(m.get("id") == ramp for m in h.msgs))

    async def test_a_trip_or_a_new_setpoint_answers_the_running_ramp(self):
        h = self.hub
        await h.call("set_load", {"ohms": 0.1})
        await h.call("set_output", {"voltage_v": 0, "enabled": True})  # 0 V: no short yet
        ramp = await h.send_request("ramp_voltage", {"target_v": 5, "seconds": 10})
        r = await h.response(ramp, 3)  # trips as soon as the voltage rises
        self.assertFalse(r["ok"])
        self.assertIn("protection tripped", r["error"])
        await h.call("reset_protection")
        await h.call("set_load", {"ohms": 10})
        ramp = await h.send_request("ramp_voltage", {"target_v": 5, "seconds": 10})
        await asyncio.sleep(0.2)
        self.assertTrue((await h.call("set_output", {"voltage_v": 1}))["ok"])
        r = await h.response(ramp, 3)
        self.assertFalse(r["ok"])
        self.assertIn("replaced", r["error"])

    async def test_short_circuit_trips_until_a_person_resets(self):
        h = self.hub
        await h.call("set_output", {"voltage_v": 5, "enabled": True})
        await h.call("set_load", {"ohms": 0.1})
        ev = await h.wait_for(lambda m: m.get("name") == "protection_tripped")
        self.assertEqual(ev["level"], "alarm")
        r = await h.call("set_output", {"enabled": True})
        self.assertIn("reset_protection", r["error"])
        self.assertEqual(self.data(await h.call("reset_protection"))["reset"], "SCP")

    async def test_unknown_messages(self):
        h = self.hub
        await h.ws.send('{"type":"something_new"}')
        err = await h.wait_for(lambda m: m.get("type") == "error")
        self.assertEqual(err["code"], "unknown_type")
        await h.ws.send("not json")
        await h.wait_for(lambda m: m.get("type") == "error" and m.get("code") == "bad_message")

    async def test_safe_state_even_if_the_reconnect_itself_takes_longer(self):
        h = self.hub
        await h.call("set_output", {"voltage_v": 5, "enabled": True})
        h.handshake_delay = 6.5  # the reconnect blocks in the handshake past the 5 s deadline, then succeeds
        h.msgs.clear()
        await h.ws.close(1001, "going away")
        ev = await h.wait_for(lambda m: m.get("name") == "safe_state_entered", 20)
        self.assertGreaterEqual(ev["data"]["offline_s"], 5)
        h.handshake_delay = 0
        self.assertFalse(self.data(await h.call("get_status"))["outputs"][0]["enabled"])

    async def test_safe_state_when_the_hub_is_unreachable(self):
        h = self.hub
        await h.call("set_output", {"voltage_v": 5, "enabled": True})
        # take the hub away for longer than the 5 s of onConnectionLost
        self.server.close()
        await h.ws.close(1001, "going away")
        await self.server.wait_closed()
        await asyncio.sleep(6.5)
        h.msgs.clear()
        self.server = await serve(h.handler, "127.0.0.1", self.port, process_request=h.process_request)
        await asyncio.wait_for(h.connected.wait(), 20)
        ev = await h.wait_for(lambda m: m.get("name") == "safe_state_entered")
        self.assertEqual(ev["level"], "warning")
        self.assertGreaterEqual(ev["data"]["offline_s"], 5)
        self.assertFalse(self.data(await h.call("get_status"))["outputs"][0]["enabled"])



@unittest.skipUnless(BIN.exists(), f"build the host examples first ({BIN} missing)")
class PairTest(unittest.IsolatedAsyncioTestCase):
    """benchlink::pair() against a hub that answers what a test wants."""

    SECRET = "AbCdEfGhIjKlMnOpQrSt_-"
    KEY = "k" * 43

    async def asyncSetUp(self):
        self.requests, self.answer = [], b""
        self.server = await asyncio.start_server(self.serve, "127.0.0.1", 0)
        self.host = f"127.0.0.1:{self.server.sockets[0].getsockname()[1]}"

    async def asyncTearDown(self):
        self.server.close()

    async def serve(self, reader, writer):
        head = (await reader.readuntil(b"\r\n\r\n")).decode()
        length = int(next(line.split(":")[1] for line in head.split("\r\n") if line.lower().startswith("content-length")))
        self.requests.append((head, json.loads(await reader.readexactly(length))))
        for part in self.answer if isinstance(self.answer, list) else [self.answer]:
            writer.write(part)
            await writer.drain()
            await asyncio.sleep(0.02)
        writer.close()

    def reply(self, status, body, extra=""):
        data = json.dumps(body).encode()
        return f"HTTP/1.1 {status} X\r\nContent-Type: application/json\r\n{extra}Content-Length: {len(data)}\r\n\r\n".encode() + data

    async def pair(self, link, address=None):
        proc = await asyncio.create_subprocess_exec(str(BIN), "pair", link, "RD 6024", *([address] if address else []), stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        out, err = await asyncio.wait_for(proc.communicate(), 10)
        self.assertNotIn(b"Sanitizer", err)
        self.assertNotIn(self.SECRET.encode(), err)
        self.assertNotIn(self.KEY.encode(), err)  # the key is in the result only, never in a log
        r = json.loads(out)
        self.assertNotIn(self.SECRET, r["error"])
        return r

    async def test_a_link_and_a_code(self):
        ok = {"ok": True, "device_id": "rd-6024", "label": "x", "key": self.KEY, "hub_url": f"ws://{self.host}"}
        self.answer = self.reply(200, ok)
        for link, address, token in (
            (f" http://{self.host}/device/connect/pair#{self.SECRET}\n", None, self.SECRET),
            (f"benchlink://pair?hub=ws%3A%2F%2F{self.host.replace(':', '%3A')}&t={self.SECRET}", None, self.SECRET),
            ("1234 5678", f"http://{self.host}/", "12345678"),
            ("1234-5678", f"ws://{self.host}", "12345678"),
        ):
            r = await self.pair(link, address)
            self.assertEqual((r["status"], r["device_id"], r["key"], r["hub_url"]), ("ok", "rd-6024", self.KEY, f"ws://{self.host}"), r)
            head, body = self.requests[-1]
            self.assertTrue(head.startswith("POST /device/connect/pair HTTP/1.1\r\n"), head)
            self.assertIn(f"Host: {self.host}\r\n", head)
            self.assertEqual(body, {"token": token, "name": "RD 6024", "label": "paired by run_example"})

    async def test_an_answer_in_chunks(self):
        data = json.dumps({"ok": True, "device_id": "rd-6024", "key": self.KEY, "hub_url": "nonsense"}).encode()
        self.answer = [b"HTTP/1.1 200 OK\r\nTransfer-Enc", b"oding: chunked\r\n\r\n%x\r\n" % 20 + data[:7], data[7:20] + b"\r\n%x\r\n" % (len(data) - 20) + data[20:] + b"\r", b"\n0\r\n\r\n"]
        r = await self.pair("12345678", f"http://{self.host}")
        self.assertEqual((r["status"], r["key"], r["hub_url"]), ("ok", self.KEY, f"ws://{self.host}"), r)

    async def test_every_problem_has_a_clear_error(self):
        link = f"http://{self.host}/device/connect/pair#{self.SECRET}"
        for text, address, part in (("hello", None, "not a pairing link"), (link[:-1], None, "not a pairing link"), ("1234567", self.host, "not a pairing link"), ("12345678", None, "address"), ("12345678", "a b", "address")):
            r = await self.pair(text, address)
            self.assertEqual(r["status"], "bad_input", r)
            self.assertIn(part, r["error"])
        self.assertEqual(self.requests, [])
        self.answer = self.reply(410, {"ok": False, "error": "This pairing link is unknown, used already or expired"})
        r = await self.pair(link)
        self.assertEqual((r["status"], r["error"]), ("refused", "This pairing link is unknown, used already or expired"))
        self.answer = b"HTTP/1.1 302 Found\r\nLocation: /login\r\nContent-Length: 0\r\n\r\n"
        r = await self.pair(link)
        self.assertEqual(r["status"], "failed")
        self.assertIn("HTTP 302", r["error"])
        for broken in (b"", b"HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n{", self.reply(200, {"ok": True})):
            self.answer = broken
            r = await self.pair(link)
            self.assertEqual((r["status"], r["key"]), ("failed", ""), r)
            self.assertIn("make a new one", r["error"])
        self.server.close()
        await self.server.wait_closed()
        r = await self.pair(link)
        self.assertEqual(r["status"], "not_reachable", r)
        self.assertIn("still works", r["error"])


if __name__ == "__main__":
    unittest.main()
