"""rigol_mho driver against the simulated scope (fragmented TCP writes)."""

import asyncio
import base64
import unittest

from benchlink_agent.drivers import ActionError, create_driver
from benchlink_agent.sim.fake_rigol import FakeRigol


class RigolSimTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sim = FakeRigol(fragment=True, seed=1)
        port = await self.sim.start()
        self.drv = create_driver("rigol_mho", "mho934", {"host": "127.0.0.1", "port": port, "options": {"raw_window_points": 3000}})

    async def asyncTearDown(self):
        await self.drv.close()
        await self.sim.stop()

    async def call(self, action, args=None):
        return await self.drv.handle(action, args or {})

    def test_manifest(self):
        m = self.drv.manifest()
        names = {a["name"]: a for a in m["actions"]}
        self.assertTrue(m["supports_scpi"])
        self.assertNotIn("scpi", names)
        for n in ["screenshot", "get_settings", "get_waveform", "measure", "run", "stop", "single", "emergency_stop", "identify"]:
            self.assertIn(n, names)
        self.assertFalse(names["get_waveform"]["mutating"])
        self.assertFalse(names["screenshot"]["mutating"])
        self.assertTrue(names["run"]["mutating"])
        self.assertTrue(names["emergency_stop"]["mutating"])

    async def test_identify_and_scpi(self):
        out = await self.call("identify")
        self.assertIn("MHO934", out[0]["text"])
        out = await self.call("scpi", {"command": "*IDN?"})
        self.assertIn("RIGOL", out[0]["text"])
        out = await self.call("scpi", {"command": ":WAV:SOUR CHAN2"})
        self.assertEqual(out[0]["text"], "OK")
        out = await self.call("scpi", {"command": ":WAV:SOUR?"})
        self.assertEqual(out[0]["text"], "CHAN2")

    async def test_screenshot(self):
        out = await self.call("screenshot")
        self.assertEqual(out[0]["type"], "image")
        self.assertEqual(base64.b64decode(out[0]["data"]), self.sim.png)
        # raw scpi with a block answer is also recognized as an image
        out = await self.call("scpi", {"command": ":DISPlay:DATA? PNG"})
        self.assertEqual(out[0]["type"], "image")

    async def test_settings(self):
        s = (await self.call("get_settings"))[0]["data"]
        self.assertEqual(s["trigger"]["status"], "AUTO")
        self.assertEqual(s["channels"]["CHAN1"]["scale_v_div"], 1)
        self.assertEqual(s["channels"]["CHAN1"]["probe"], 10)
        self.assertFalse(s["channels"]["CHAN4"]["display"])
        self.assertNotIn("errors", s)

    async def test_waveform_summary_square(self):
        d = (await self.call("get_waveform", {"channel": "CHAN1"}))[0]["data"]
        s = d["summary"]
        self.assertEqual(s["points"], 1000)
        self.assertAlmostEqual(s["vpp_v"], 3.0, delta=0.05)
        self.assertAlmostEqual(s["min_v"], 0.0, delta=0.03)
        self.assertAlmostEqual(s["mean_v"], 1.5, delta=0.1)
        self.assertAlmostEqual(s["frequency_hz"], 1000, delta=20)
        # only export settings were changed
        self.assertTrue(self.sim.running)

    async def test_waveform_dc_level(self):
        s = (await self.call("get_waveform", {"channel": "CHAN2"}))[0]["data"]["summary"]
        self.assertAlmostEqual(s["mean_v"], 1.25, delta=0.01)
        self.assertIsNone(s["frequency_hz"])

    async def test_waveform_decimated_and_csv(self):
        d = (await self.call("get_waveform", {"channel": "CHAN3", "output": "decimated"}))[0]["data"]["decimated"]
        self.assertLessEqual(d["points_returned"], 100)
        self.assertAlmostEqual(max(d["v_max"]), 1.0, delta=0.05)
        self.assertAlmostEqual(min(d["v_min"]), -1.0, delta=0.05)
        d = (await self.call("get_waveform", {"channel": "CHAN3", "output": "decimated", "max_points": 1000}))[0]["data"]["decimated"]
        self.assertEqual(d["method"], "all points")
        self.assertEqual(len(d["v"]), 1000)
        with self.assertRaises(ActionError):
            await self.call("get_waveform", {"output": "decimated", "max_points": 5000})
        out = await self.call("get_waveform", {"channel": "CHAN3", "output": "csv"})
        self.assertEqual(out[1]["type"], "text")
        self.assertTrue(out[1]["text"].startswith("time_s,volts\n"))

    async def test_raw_requires_stop(self):
        with self.assertRaises(ActionError) as cm:
            await self.call("get_waveform", {"mode": "RAW"})
        self.assertIn("stop", str(cm.exception))
        self.assertFalse(any(c.upper().startswith(":WAV") for c in self.sim.commands))

    async def test_raw_windows(self):
        await self.call("stop")
        d = (await self.call("get_waveform", {"mode": "RAW", "channel": "CHAN1"}))[0]["data"]
        self.assertEqual(d["summary"]["points"], 10000)
        self.assertAlmostEqual(d["summary"]["frequency_hz"], 1000, delta=10)
        starts = [c for c in self.sim.commands if c.startswith(":WAVeform:STARt")]
        self.assertEqual(len(starts), 4)  # 10000 points in windows of 3000

    async def test_run_stop_report_the_new_status_despite_lag(self):
        self.sim.status_lag_s = 0.3  # the real scope updates :TRIG:STAT? late
        d = (await self.call("stop"))[0]["data"]
        self.assertEqual(d["trigger_status"], "STOP")
        d = (await self.call("run"))[0]["data"]
        self.assertEqual(d["trigger_status"], "AUTO")

    async def test_measure(self):
        d = (await self.call("measure", {"item": "VPP", "source": "CHAN1"}))[0]["data"]
        self.assertAlmostEqual(d["value"], 3.0)
        self.assertIn(":MEASure:ITEM? VPP,CHANnel1", self.sim.commands)
        d = (await self.call("measure", {"item": "FREQUENCY", "source": "CHAN2"}))[0]["data"]
        self.assertIsNone(d["value"])  # 9.9E37 -> invalid

    async def test_emergency_stop(self):
        self.assertEqual(self.sim.gen_out[1], 1)
        out = await self.call("emergency_stop")
        self.assertEqual(out[0]["data"]["sent"], [":SOURce1:OUTPut:STATe OFF", ":SOURce2:OUTPut:STATe OFF"])
        self.assertEqual(self.sim.gen_out, {1: 0, 2: 0})

    async def test_emergency_stop_not_blocked_by_lock(self):
        # hold the instrument lock as a long transfer would; emergency stop uses its own socket
        async with self.drv.scpi_client.lock:
            await asyncio.wait_for(self.call("emergency_stop"), 2)
        self.assertEqual(self.sim.gen_out[1], 0)

    async def test_bad_args(self):
        with self.assertRaises(ActionError):
            await self.call("get_waveform", {"channel": "CHAN9"})
        with self.assertRaises(ActionError):
            await self.call("nope")

    async def test_unreachable_instrument(self):
        drv = create_driver("rigol_mho", "x", {"host": "127.0.0.1", "port": 1, "timeout_s": 1})
        with self.assertRaises(ActionError):
            await drv.handle("identify", {})

    async def test_interleaving_prevented(self):
        results = await asyncio.gather(*(self.call("identify") for _ in range(10)), self.call("screenshot"))
        self.assertTrue(all("MHO934" in r[0]["text"] for r in results[:10]))

    async def test_timeout_then_recover(self):
        self.sim.latency_s = 0.5
        with self.assertRaises(ActionError):
            await self.call("scpi", {"command": "*IDN?", "timeout_ms": 100})
        self.sim.latency_s = 0
        await asyncio.sleep(0.6)
        out = await self.call("identify")
        self.assertIn("MHO934", out[0]["text"])


if __name__ == "__main__":
    unittest.main()
