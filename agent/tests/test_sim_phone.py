"""The simulated phone: camera, sensors and microphone as one device, like the app's phone driver."""

import asyncio
import unittest

from benchlink_agent import rules
from benchlink_agent.drivers import create_driver


def phone(**options):
    return create_driver("sim_phone", "sim-phone", {"options": options})


class SimPhoneTest(unittest.TestCase):
    def test_one_manifest_with_every_feature(self):
        m = phone().manifest()
        self.assertEqual(m["kind"], "phone")
        self.assertEqual(set(m["traits"]), {"camera/1", "telemetry/1", "audio/1"})
        names = [a["name"] for a in m["actions"]]
        for n in ("capture", "get_orientation", "record_audio", "get_info", "emergency_stop"):
            self.assertIn(n, names)
        self.assertEqual((names.count("get_info"), names.count("emergency_stop")), (1, 1))
        acts = {a["name"]: a for a in m["actions"]}
        self.assertEqual(acts["capture"]["access"], "explicit")  # the features' own rules stay
        self.assertEqual(acts["record_audio"]["access"], "explicit")
        _, findings = rules.validate_manifest(m)
        self.assertEqual([f for f in findings if f.level == "error"], [])

    def test_get_info_sections_actions_and_stop(self):
        d = phone()
        info = asyncio.run(d.handle("get_info", {}))[0]["data"]
        self.assertEqual(info["features"], ["camera", "sensors", "microphone"])
        self.assertIn("cameras", info["camera"])
        out = asyncio.run(d.handle("capture", {}))
        self.assertIn("image", [c["type"] for c in out])
        t = asyncio.run(d.read_telemetry())
        self.assertTrue(t and any(k.startswith("tilt") for k in t), t)
        stop = asyncio.run(d.handle("emergency_stop", {}))[0]["text"]
        self.assertTrue(stop.startswith("camera:") and "microphone:" in stop, stop)

    def test_one_feature_failing_keeps_the_others_telemetry(self):
        d = phone()

        async def broken():
            raise RuntimeError("no microphone")
        d.parts["microphone"].telemetry_channels = [{"name": "sound.level"}]
        d.parts["microphone"].read_telemetry = broken
        t = asyncio.run(d.read_telemetry())
        self.assertTrue(t and any(k.startswith("tilt") for k in t) and "sound.level" not in t, t)

    def test_listed_features_and_events(self):
        d = phone(features=["sensors"])
        self.assertEqual(d.manifest()["traits"], ["telemetry/1"])
        d.parts["sensors"].emit_event("out_of_range:tilt.angle", 5, "warning")
        self.assertEqual([e["name"] for e in d.take_events()], ["out_of_range:tilt.angle"])
        with self.assertRaises(ValueError):
            phone(features=["laser"])
        with self.assertRaises(ValueError):
            phone(features=[])


if __name__ == "__main__":
    unittest.main()
