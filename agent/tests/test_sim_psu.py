"""Simulated power supply driver, and telemetry/events over the link."""

import asyncio
import json
import time
import unittest

from websockets.asyncio.server import serve

from benchlink_agent import config, protocol
from benchlink_agent.drivers import ActionError, create_driver
from benchlink_agent.link import DeviceLink

from test_link import KEY, MiniHub


def psu(**options):
    return create_driver("sim_psu", "psu-sim", {"options": {"noise": 0, "seed": 1, **options}})


class SimPsuDriverTest(unittest.IsolatedAsyncioTestCase):
    async def test_stop_latch_releases_only_by_its_own_actions(self):
        self.assertNotIn("release_stop", [a["name"] for a in psu().manifest()["actions"]])
        d = psu(stop_latch=True)
        access = {a["name"]: a.get("access") for a in d.manifest()["actions"]}
        self.assertEqual((access["release_stop"], access["reset_protection"]), ("explicit", "explicit"))
        await d.handle("set_output", {"voltage_v": 5, "enabled": True})
        await d.handle("emergency_stop", {})
        await d.handle("reset_protection", {})  # another action does not release it
        with self.assertRaisesRegex(ActionError, "release_stop"):
            await d.handle("set_output", {"enabled": True})
        out = (await d.handle("release_stop", {}))[0]["data"]
        self.assertTrue(out["released"])
        self.assertFalse(out["enabled"])  # a release never switches the output on
        self.assertEqual(d.take_events()[-1]["clears"], ["stop_active"])
        self.assertTrue((await d.handle("set_output", {"enabled": True}))[0]["data"]["outputs"][0]["enabled"])

    async def test_a_stop_that_is_not_confirmed_cannot_be_released(self):
        d = psu(stop_latch=True)
        await d.set_output(voltage_v=5, enabled=True)
        await d.set_link(False)
        with self.assertRaisesRegex(ActionError, "does not answer"):
            await d.emergency_stop()
        d.take_events()
        with self.assertRaisesRegex(ActionError, "STOP stays active"):
            await d.release_stop()
        self.assertEqual(d.take_events(), [])  # the warning stays too
        await d.set_link(True)  # the "off" gets through
        out = await d.release_stop()
        self.assertTrue(out["released"])
        self.assertFalse(out["enabled"])

    async def test_a_supply_that_does_not_answer_is_unknown_and_its_stop_is_an_error(self):
        d = psu()
        await d.set_output(voltage_v=5, enabled=True)
        self.assertIsNone((await d.set_link(False))["outputs"][0]["enabled"])
        self.assertEqual(set((await d.read_telemetry()).values()), {None})
        for call in (d.emergency_stop(), d.set_output(enabled=False)):
            with self.assertRaisesRegex(ActionError, "does not answer"):
                await call
        out = (await d.set_link(True))["outputs"][0]
        self.assertFalse(out["enabled"])  # the "off" went through as soon as it could

    def test_manifest_has_access_levels_traits_and_channels(self):
        m = psu().manifest()
        by = {a["name"]: a for a in m["actions"]}
        self.assertEqual(by["set_limits"]["access"], "explicit")
        self.assertTrue(by["set_limits"]["confirm"])
        self.assertEqual(by["reset_protection"]["access"], "dashboard")
        self.assertEqual(by["calibrate"]["access"], "none")
        self.assertNotIn("access", by["set_output"])  # normal is the default and not sent
        self.assertNotIn("access", by["emergency_stop"])
        self.assertEqual(by["set_output"]["ui"]["group"], "Output")
        self.assertEqual(by["set_output"]["input_schema"]["properties"]["voltage_v"]["ui"]["widget"], "slider")
        self.assertIn("power_output/1", m["traits"])
        self.assertEqual([c["name"] for c in m["telemetry"]], ["out1.v", "out1.i", "out1.p", "out1.on", "out1.v_set", "out1.i_set"])

    async def test_cv_and_cc(self):
        d = psu(load_ohm=10)
        st = await d.handle("set_output", {"voltage_v": 12, "current_a": 2, "enabled": True})
        out = st[0]["data"]["outputs"][0]
        self.assertEqual((out["mode"], out["v_meas"], out["i_meas"]), ("CV", 12.0, 1.2))
        st = await d.handle("set_output", {"current_a": 0.5})
        out = st[0]["data"]["outputs"][0]
        self.assertEqual((out["mode"], out["v_meas"], out["i_meas"]), ("CC", 5.0, 0.5))
        t = await d.read_telemetry()
        self.assertEqual(t, {"out1.v": 5.0, "out1.i": 0.5, "out1.p": 2.5, "out1.on": True, "out1.v_set": 12.0, "out1.i_set": 0.5})

    async def test_hard_limit_refuses_and_warns(self):
        d = psu(v_limit=25)
        with self.assertRaisesRegex(ActionError, "hard limit of 25.0 V"):
            await d.handle("set_output", {"voltage_v": 30})
        self.assertEqual(d.v_set, 0)
        ev = d.take_events()
        self.assertEqual((ev[0]["name"], ev[0]["level"]), ("setpoint_refused", "warning"))

    async def test_set_limits_lowers_setpoints(self):
        d = psu(v_limit=25)
        await d.handle("set_output", {"voltage_v": 20})
        r = (await d.handle("set_limits", {"v_max": 15}))[0]["data"]
        self.assertEqual(r["setpoints_lowered"], {"v_set": 15.0})
        self.assertEqual(d.v_set, 15)
        await d.handle("set_limits", {"v_max": 40})
        await d.handle("set_output", {"voltage_v": 30})
        self.assertEqual(d.v_set, 30)

    async def test_short_circuit_trips_until_reset(self):
        d = psu()
        await d.handle("set_output", {"voltage_v": 5, "enabled": True})
        await d.handle("set_load", {"ohms": 0.1})
        t = await d.read_telemetry()
        self.assertEqual(t["out1.on"], False)
        alarm = [e for e in d.take_events() if e["level"] == "alarm"]
        self.assertEqual(alarm[0]["name"], "protection_tripped")
        await d.handle("set_load", {"ohms": 10})
        with self.assertRaisesRegex(ActionError, "reset_protection"):
            await d.handle("set_output", {"enabled": True})
        d.take_events()
        out = (await d.handle("reset_protection", {}))[0]["data"]
        self.assertEqual((out["reset"], out["protection"], out["load_still_short"]), (True, None, False))
        ev = d.take_events()
        self.assertEqual([(e["name"], e["level"], e["clears"]) for e in ev], [("protection_reset", "info", ["protection_tripped"])])
        await d.handle("set_output", {"enabled": True})
        self.assertTrue(d.enabled)

    async def test_reset_always_reports_and_says_when_the_short_is_still_there(self):
        # e.g. after an agent restart, which forgets a trip: the reset still clears the dashboard's alarm
        d = psu()
        out = (await d.handle("reset_protection", {}))[0]["data"]
        self.assertFalse(out["reset"])
        self.assertIn("nothing to reset", out["message"])
        self.assertEqual([e["name"] for e in d.take_events()], ["protection_reset"])
        await d.handle("set_load", {"ohms": 0.1})
        out = (await d.handle("reset_protection", {}))[0]["data"]
        self.assertTrue(out["load_still_short"])
        self.assertIn("still a short circuit", out["message"])

    async def test_emergency_stop(self):
        d = psu()
        await d.handle("set_output", {"voltage_v": 5, "enabled": True})
        await d.handle("emergency_stop", {})
        self.assertFalse(d.enabled)


class TelemetryLinkTest(unittest.IsolatedAsyncioTestCase):
    async def start(self, welcome_extra, **options):
        self.hub = MiniHub(welcome_extra)
        self.server = await serve(self.hub.handler, "127.0.0.1", 0)
        port = self.server.sockets[0].getsockname()[1]
        cfg = config.from_dict({
            "hub": {"url": f"ws://127.0.0.1:{port}"},
            "device": [{"id": "psu-sim", "key": KEY, "driver": "sim_psu", "options": {"telemetry_period_s": 0.1, "noise": 0, **options}}],
        })
        dev = cfg.devices[0]
        self.driver = create_driver(dev.driver, dev.id, dev.raw)
        self.link = DeviceLink(cfg, dev, self.driver)
        self.task = asyncio.ensure_future(self.link.run())
        await asyncio.wait_for(self.hub.connected.wait(), 5)

    async def asyncTearDown(self):
        await self.link.stop()
        await asyncio.wait_for(self.task, 5)
        self.server.close()
        await self.server.wait_closed()

    async def next_of(self, type_, timeout=5):
        deadline = time.monotonic() + timeout
        while True:
            msg = await asyncio.wait_for(self.hub.inbox.get(), max(0.05, deadline - time.monotonic()))
            if msg["type"] == type_:
                return msg

    async def test_batches_per_interval_when_the_hub_supports_telemetry(self):
        await self.start({"features": ["telemetry", "event_levels"], "telemetry_interval_s": 0.5})
        self.assertIn("telemetry", self.hub.hellos[0]["manifest"]["traits"][1])
        msg = await self.next_of("telemetry")
        self.assertGreaterEqual(len(msg["samples"]), 3)  # 0.1 s sampling, 0.5 s per message
        s = msg["samples"][-1]
        self.assertAlmostEqual(s["t"], time.time(), delta=2)
        self.assertEqual(set(s["values"]), {"out1.v", "out1.i", "out1.p", "out1.on", "out1.v_set", "out1.i_set"})

    async def test_presets_with_a_check_before_them(self):
        await self.start({})
        spec = {a["name"]: a for a in self.hub.hellos[0]["manifest"]["actions"]}
        self.assertEqual(spec["recall_preset"]["check_action"], "check_preset")
        self.assertEqual(spec["recall_preset"]["input_schema"]["properties"]["preset"]["ui"]["options_from"]["action"], "list_presets")
        await self.hub.request("c", "check_preset", {"preset": "p1"})
        self.assertIn("sets 5.00 V and at most 1.00 A", (await self.hub.response("c", 2))["content"][0]["text"])
        self.assertEqual(self.driver.v_set, 0.0)
        await self.hub.request("r", "recall_preset", {"preset": "p1"})
        self.assertTrue((await self.hub.response("r", 2))["ok"])
        self.assertEqual((self.driver.v_set, self.driver.i_set, self.driver.enabled), (5.0, 1.0, False))
        for i, name in enumerate(("check_preset", "recall_preset")):
            await self.hub.request(f"x{i}", name, {"preset": "p3"})
            r = await self.hub.response(f"x{i}", 2)
            self.assertFalse(r["ok"])
            self.assertIn("above the hard limits", r["error"])

    async def test_a_changed_limit_sends_the_manifest_on_the_open_connection(self):
        await self.start({"features": ["manifest"]}, stop_latch=True)
        await self.hub.request("r1", "set_limits", {"v_max": 12})
        m = await self.next_of("manifest")
        out = next(a for a in m["manifest"]["actions"] if a["name"] == "set_output")
        self.assertEqual(out["input_schema"]["properties"]["voltage_v"]["maximum"], 12)
        self.assertEqual(len(self.hub.hellos), 1)

    async def test_an_older_hub_gets_a_changed_manifest_with_a_new_connection(self):
        await self.start({}, stop_latch=True)
        await self.hub.request("r1", "set_limits", {"v_max": 12})
        for _ in range(60):
            if len(self.hub.hellos) == 2:
                break
            await asyncio.sleep(0.1)
        out = next(a for a in self.hub.hellos[1]["manifest"]["actions"] if a["name"] == "set_output")
        self.assertEqual(out["input_schema"]["properties"]["voltage_v"]["maximum"], 12)

    async def test_with_an_older_hub_the_running_action_is_answered_first(self):
        await self.start({}, stop_latch=True)
        change = self.driver.set_limits

        async def slow(**kwargs):  # the range has changed, the action is not over yet
            res = await change(**kwargs)
            await asyncio.sleep(0.4)
            return res

        self.driver.set_limits = slow
        await self.hub.request("r1", "set_limits", {"v_max": 12})
        await self.hub.request("r2", "get_limits", {})  # waits in the queue
        self.assertEqual((await self.hub.response("r1", 3))["content"][0]["data"]["v_max"], 12)
        self.assertTrue((await self.hub.response("r2", 3))["ok"])
        for _ in range(60):
            if len(self.hub.hellos) == 2:
                break
            await asyncio.sleep(0.1)
        self.assertEqual(len(self.hub.hellos), 2)

    async def test_a_concurrent_wait_holds_up_nothing(self):
        await self.start({})
        spec = {a["name"]: a for a in self.hub.hellos[0]["manifest"]["actions"]}
        self.assertIs(spec["wait_until_off"]["concurrent"], True)
        self.assertNotIn("concurrent", spec["get_status"])
        self.driver.enabled = True
        for rid in ("w1", "w2"):
            await self.hub.request(rid, "wait_until_off", {"timeout_s": 30})
        await self.hub.request("s", "get_status")
        self.assertTrue((await self.hub.response("s", 2))["ok"])
        await self.hub.conn.send(json.dumps({"type": "cancel", "id": "w1", "reason": "timeout"}))
        await self.hub.request("off", "set_output", {"enabled": False})
        r = await self.hub.response("w2", 2)
        self.assertEqual(r["content"][0]["data"], {"off": True, "protection": None})
        await asyncio.sleep(0.1)
        self.assertFalse([m for m in _drain_inbox(self.hub) if m.get("id") == "w1"])  # cancelled: no answer

    async def test_live_values_while_a_page_watches(self):
        await self.start({"features": ["telemetry", "telemetry_live"], "telemetry_interval_s": 5})
        self.assertEqual(self.hub.hellos[0].get("features"), ["telemetry_live"])
        await self.hub.conn.send(json.dumps({"type": "telemetry_live", "on": True, "period_s": 0.1, "for_s": 60}))
        # each sample on its own, not one batch per 5 s (the first message takes the samples so far)
        await self.next_of("telemetry", 2)
        msgs = [await self.next_of("telemetry", 2) for _ in range(4)]
        self.assertTrue(all("values" in m for m in msgs), msgs)
        await self.hub.conn.send(json.dumps({"type": "telemetry_live", "on": False}))
        await asyncio.sleep(0.3)
        while not self.hub.inbox.empty():
            self.hub.inbox.get_nowait()
        await asyncio.sleep(1)
        self.assertFalse([m for m in _drain_inbox(self.hub) if m["type"] == "telemetry"])  # back to one batch per 5 s

    async def test_live_values_end_without_renewal(self):
        await self.start({"features": ["telemetry", "telemetry_live"], "telemetry_interval_s": 5})
        await self.hub.conn.send(json.dumps({"type": "telemetry_live", "on": True, "period_s": 0.1, "for_s": 1}))
        await self.next_of("telemetry", 2)
        await asyncio.sleep(1.3)
        _drain_inbox(self.hub)
        await asyncio.sleep(1)
        self.assertFalse([m for m in _drain_inbox(self.hub) if m["type"] == "telemetry"])

    async def test_no_telemetry_for_hubs_without_the_feature(self):
        await self.start({})
        await self.hub.request("r1", "get_status")
        await self.hub.response("r1")
        await asyncio.sleep(0.5)
        msgs = []
        while not self.hub.inbox.empty():
            msgs.append(self.hub.inbox.get_nowait())
        self.assertFalse([m for m in msgs if m["type"] == "telemetry"])

    async def test_driver_events_reach_the_hub(self):
        await self.start({"features": ["telemetry"]})
        await self.hub.request("r1", "set_output", {"voltage_v": 30})
        r = await self.hub.response("r1")
        self.assertFalse(r["ok"])
        ev = await self.next_of("event")
        self.assertEqual((ev["name"], ev["level"]), ("setpoint_refused", "warning"))


def _drain_inbox(hub) -> list[dict]:
    out = []
    while not hub.inbox.empty():
        out.append(hub.inbox.get_nowait())
    return out


class ProtocolHelpersTest(unittest.TestCase):
    def test_telemetry_frames_respect_the_frame_limit(self):
        # 200 samples, 32 channels with 64-character names: far above 64 KiB in one message
        values = {f"{'c' * 60}{i:04d}": 12345.678 for i in range(32)}
        samples = [(1765862400.0 + i, values) for i in range(200)]
        frames = protocol.telemetry_frames(samples, 65536)
        self.assertGreater(len(frames), 1)
        self.assertTrue(all(len(f.encode()) <= 65536 for f in frames))
        import json
        back = [s for f in frames for s in json.loads(f)["samples"]]
        self.assertEqual(len(back), 200)
        self.assertEqual(back[-1]["t"], 1765862599.0)
        self.assertEqual(len(protocol.telemetry_frames(samples[:1], 65536)), 1)
        with self.assertRaises(ValueError):
            protocol.telemetry_frames(samples[:1], 100)

    def test_telemetry_message_forms(self):
        self.assertEqual(protocol.telemetry([(1.23456, {"a": 1})]), {"type": "telemetry", "t": 1.235, "values": {"a": 1}})
        m = protocol.telemetry([(1, {"a": 1}), (2, {"a": 2})])
        self.assertEqual(len(m["samples"]), 2)
        with self.assertRaises(ValueError):
            protocol.event("x", level="panic")


if __name__ == "__main__":
    unittest.main()
