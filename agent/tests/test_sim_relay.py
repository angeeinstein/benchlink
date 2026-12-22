"""The simulated relay box: what a bench needs to build controls for any device."""
import unittest

from benchlink_agent.drivers import ActionError, create_driver


class SimRelayTest(unittest.IsolatedAsyncioTestCase):
    async def test_actions_change_the_channels_they_name(self):
        d = create_driver("sim_relay", "relay", {})
        await d.handle("set_relay", {"relay": "2", "on": True})
        res = await d.handle("set_fan", {"percent": 40})
        t = await d.read_telemetry()
        self.assertEqual((t["relay1.on"], t["relay2.on"], t["fan.percent"]), (False, True, 40))
        self.assertEqual(res[0]["data"], {"percent": 40})
        names = {c["name"] for c in d.manifest()["telemetry"]}
        self.assertEqual(names, set(t))
        # every hint "channel" names a channel the device declares
        for a in d.manifest()["actions"]:
            props = a["input_schema"].get("properties", {})
            for arg, spec in props.items():
                ch = (spec.get("ui") or {}).get("channel")
                if ch:
                    for r in props.get("relay", {}).get("enum", [""]):
                        self.assertIn(ch.replace("{relay}", r), names, f"{a['name']}.{arg}")

    async def test_sensor_fault_reports_null(self):
        d = create_driver("sim_relay", "relay", {})
        await d.handle("set_sensor_fault", {"on": True})
        t = await d.read_telemetry()
        self.assertEqual((set(t.values()), len(t)), ({None}, len(d.manifest()["telemetry"])))

    async def test_limits_and_emergency_stop(self):
        d = create_driver("sim_relay", "relay", {})
        with self.assertRaises(ActionError):
            await d.handle("set_fan", {"percent": 95})
        await d.handle("set_relay", {"relay": "1", "on": True})
        await d.handle("set_fan", {"percent": 50})
        await d.handle("emergency_stop", {})
        self.assertFalse(any((await d.read_telemetry()).values()))
        self.assertNotIn("outputs", d.manifest())
