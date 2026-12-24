"""rigol_mho driver against the simulated scope (fragmented TCP writes)."""

import asyncio
import base64
import math
import unittest
from unittest import mock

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

    async def test_waveform_spectrum(self):
        await self.call("stop")
        d = (await self.call("get_waveform", {"mode": "RAW", "channel": "CHAN3", "output": "spectrum", "max_hz": 100_000}))[0]["data"]
        top = d["spectrum"]["peaks"][0]
        self.assertAlmostEqual(top["hz"], 10_000, delta=20)
        self.assertAlmostEqual(top["vpp_v"], 2.0, delta=0.03)
        # the square wave: odd harmonics, falling with 1/n
        d = (await self.call("get_waveform", {"mode": "RAW", "output": "spectrum", "max_hz": 10_000}))[0]["data"]
        found = sorted((p["hz"], p["vpp_v"]) for p in d["spectrum"]["peaks"])
        self.assertEqual([round(hz / 1000) for hz, _ in found], [3, 5, 7, 9])  # 2 ms are too short for 1 kHz
        for hz, vpp in found:
            self.assertAlmostEqual(vpp, 2 * 4 / math.pi * 1.5 * 1000 / hz, delta=0.05)
        with self.assertRaisesRegex(ActionError, "slower timebase"):
            await self.call("get_waveform", {"mode": "RAW", "output": "spectrum", "max_hz": 100})

    async def test_waveform_file(self):
        await self.call("stop")
        meta, f = await self.call("get_waveform", {"mode": "RAW", "channel": "CHAN3", "output": "file"})
        self.assertEqual((f["type"], f["name"], f["mime_type"]), ("file", "CHAN3_RAW.csv", "text/csv"))
        lines = base64.b64decode(f["data"]).decode().splitlines()
        self.assertEqual((lines[0], len(lines), meta["data"]["points_in_file"]), ("time_s,volts", 10001, 10000))
        meta, f = await self.call("get_waveform", {"mode": "RAW", "output": "file", "file_type": "npy"})
        self.assertEqual((f["name"], meta["data"]["points_in_file"], meta["data"]["dt_s"]), ("CHAN1_RAW.npy", 10000, 2e-7))
        self.assertEqual(len(base64.b64decode(f["data"])) % 64, 10000 * 4 % 64)
        with mock.patch("benchlink_agent.drivers.rigol_mho.FILE_MAX_BYTES", 5000):
            meta, f = await self.call("get_waveform", {"mode": "RAW", "output": "file"})
            lines = base64.b64decode(f["data"]).decode().splitlines()
            self.assertEqual(meta["data"]["points_in_file"], len(lines) - 2)
            self.assertIn("truncated", lines[-1])
            self.assertTrue(meta["data"]["truncated"])
            self.assertIn(f"start = {len(lines) - 1}", meta["data"]["note"])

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

    async def test_measure_restores_what_it_switched_on(self):
        self.assertTrue(next(a for a in self.drv.manifest()["actions"] if a["name"] == "measure")["mutating"])
        self.assertEqual(self.sim.ch[4]["disp"], 0)
        d = (await self.call("measure", {"item": "VMAX", "source": "CHAN4"}))[0]["data"]
        self.assertEqual(self.sim.ch[4]["disp"], 0, "CH4 was off: switched off again")
        self.assertEqual(d["restored"], [":CHANnel4:DISPlay OFF"])
        self.assertEqual(d["unit"], "V")
        d = (await self.call("measure", {"item": "VMAX", "source": "CHAN1"}))[0]["data"]
        self.assertNotIn("restored", d)  # CH1 was on
        self.assertEqual(self.sim.ch[1]["disp"], 1)
        await self.call("measure", {"item": "VMAX", "source": "D0"})
        self.assertEqual(self.sim.la_enabled, 0, "the logic analyser was off: switched off again")

    async def test_measure_retries_an_invalid_first_value_and_needs_source2_for_delays(self):
        n = len(self.sim.commands)
        d = (await self.call("measure", {"item": "FREQUENCY", "source": "CHAN2"}))[0]["data"]
        self.assertIsNone(d["value"])
        self.assertEqual(sum(c.startswith(":MEASure:ITEM?") for c in self.sim.commands[n:]), 2)  # one retry
        with self.assertRaises(ActionError) as cm:
            await self.call("measure", {"item": "RRDELAY", "source": "CHAN1"})
        self.assertIn("source2", str(cm.exception))
        d = (await self.call("measure", {"item": "RRPHASE", "source": "CHAN1", "source2": "CHAN3"}))[0]["data"]
        self.assertEqual(d["unit"], "deg")

    async def test_norm_window_and_time_axis(self):
        full = (await self.call("get_waveform", {"output": "decimated", "max_points": 1000}))[0]["data"]
        self.assertEqual(full["record_points"], 1000)
        part = (await self.call("get_waveform", {"start": 481, "points": 40, "output": "decimated", "max_points": 1000}))[0]["data"]
        self.assertEqual((part["start"], part["points_read"], part["truncated"]), (481, 40, False))
        dec = part["decimated"]
        pre = part["preamble"]
        self.assertAlmostEqual(dec["t0_s"], pre["xorigin"] + 480 * pre["xincrement"], places=9)
        self.assertEqual(len(dec["v"]), 40)
        with self.assertRaises(ActionError):
            await self.call("get_waveform", {"start": 1001})

    async def test_raw_truncation_is_reported(self):
        drv = create_driver("rigol_mho", "m", {"host": "127.0.0.1", "port": self.sim.server.sockets[0].getsockname()[1],
                                                 "options": {"raw_max_points": 4000, "raw_window_points": 3000}})
        try:
            await drv.handle("stop", {})
            d = (await drv.handle("get_waveform", {"mode": "RAW"}))[0]["data"]
            self.assertEqual((d["record_points"], d["points_read"], d["truncated"]), (10000, 4000, True))
            self.assertEqual(d["preamble"]["points"], 10000)  # the record, not the last read window
            self.assertIn("start = 4001", d["note"])
            d = (await drv.handle("get_waveform", {"mode": "RAW", "start": 4001, "points": 2000}))[0]["data"]
            self.assertEqual((d["points_read"], d["truncated"]), (2000, False))
        finally:
            await drv.close()

    async def test_scpi_text_blocks_unknown_queries_and_big_binary(self):
        out = await self.call("scpi", {"command": ":BUS1:DATA?"})
        self.assertEqual(out[0]["type"], "text")
        self.assertTrue(out[0]["text"].startswith("RS232\nTime,Tx/Rx"))
        with self.assertRaises(ActionError) as cm:
            await self.call("scpi", {"command": ":SOURce1:OUTPut:IMPedance?", "timeout_ms": 300})
        self.assertIn("Undefined header", str(cm.exception))  # read from :SYSTem:ERRor? after the timeout

    async def test_generator_limits_and_read_back(self):
        port = self.sim.server.sockets[0].getsockname()[1]
        drv = create_driver("rigol_mho", "m", {"host": "127.0.0.1", "port": port,
                                                 "options": {"generator_max_vpp": 5, "generator_max_frequency_hz": 1e6}})
        try:
            for cmd in (":SOURce1:VOLTage:AMPLitude 6", ":SOUR2:VOLT 7.5", ":SOUR1:FREQ 2MHz", ":SOUR1:VOLT MAX", ":SOUR1:FUNC SIN;:SOUR1:VOLT 10",
                        ":SOUR1:VOLT\t10", ":SOUR1:FUNC SIN;VOLT 10", ":SOUR1:APPLy:SIN 1000,10", ":SOUR2:MOD:FREQ 5", ":SOUR1:VOLT:HIGH 2", ":SOUR1:VOLT:LOW -2"):
                with self.assertRaises(ActionError, msg=cmd) as cm:
                    await drv.handle("scpi", {"command": cmd})
                self.assertIn("refused", str(cm.exception))
            self.assertEqual(self.sim.gen[1]["AMPL"], 5.0)  # nothing was sent
            out = await drv.handle("scpi", {"command": ":SOUR1:VOLT:AMPL 2.5"})
            self.assertEqual(out[1]["data"]["generator_readback"]["SOUR1:ampl"]["now"], 2.5)
        finally:
            await drv.close()
        # without limits the scope clamps silently; the read-back shows it
        out = await self.call("scpi", {"command": ":SOUR1:VOLT:AMPL 20"})
        rb = out[1]["data"]["generator_readback"]["SOUR1:ampl"]
        self.assertEqual((rb["sent"], rb["now"]), ("20", 10))

    async def test_compound_command_with_a_relative_header(self):
        # like the instrument: 'VOLT' after ':SOUR1:FUNC SIN;' is :SOUR1:VOLT, not an undefined header
        out = await self.call("scpi", {"command": ":SOUR1:FUNC SIN;VOLT 1.5"})
        self.assertEqual(out[1]["data"]["generator_readback"]["SOUR1:ampl"]["now"], 1.5)
        self.assertEqual(self.sim.gen[1]["AMPL"], 1.5)
        self.assertEqual(self.sim.errors, [])
        self.assertEqual(self.sim.resolve(":SOUR1:FUNC SIN;VOLT 1;*OPC?;:CHAN1:SCAL 1;OFFS 0"),
                         [":SOUR1:FUNC SIN", ":SOUR1:VOLT 1", "*OPC?", ":CHAN1:SCAL 1", ":CHAN1:OFFS 0"])

    async def test_screenshot_delay_and_settings_extras(self):
        loop = asyncio.get_running_loop()
        t0 = loop.time()
        await self.call("screenshot", {"delay_ms": 300})
        self.assertGreaterEqual(loop.time() - t0, 0.3)
        s = (await self.call("get_settings"))[0]["data"]
        self.assertEqual((s["trigger"]["slope"], s["trigger"]["noise_reject"]), ("POS", 0))
        self.assertEqual(s["generator"]["SOUR1"]["output"], 1)
        self.assertEqual(s["generator"]["SOUR1"]["function"], "SIN")
        self.assertNotIn("errors", s)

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
