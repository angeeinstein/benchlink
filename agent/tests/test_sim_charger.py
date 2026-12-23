"""Simulated charger: battery_charger/1, sequencer/1 and recorder/1 (docs/traits/README.md)."""

import asyncio
import base64
import unittest

from benchlink_agent import protocol, rules
from benchlink_agent.drivers import ActionError, create_driver


def charger(**options):
    return create_driver("sim_charger", "charger-sim", {"options": {"noise": 0, "seed": 1, "charge_s": 0.5, "step_s": 0.05, **options}})


class SimChargerTest(unittest.IsolatedAsyncioTestCase):
    async def data(self, d, action, /, **args):
        return (await d.handle(action, args))[0]["data"]

    async def until_over(self, d, name):
        for _ in range(100):
            await asyncio.sleep(0.05)
            st = await self.data(d, name)
            if not st["active"]:
                return st
        self.fail(f"{name} never ended")

    def test_manifest_is_clean(self):
        m, findings = rules.validate_manifest(charger().manifest())
        self.assertEqual(findings, [])
        self.assertLessEqual({"battery_charger/1", "sequencer/1", "recorder/1"}, set(m["traits"]))
        self.assertEqual({a["name"]: a["check_action"] for a in m["actions"] if "check_action" in a},
                         {"start_charge": "check_charge", "run_sequence": "check_sequence", "recall_preset": "check_preset"})

    async def test_a_charge_locks_the_output_and_ends_by_itself(self):
        d = charger()
        self.assertIn("4 cells of NMC, to 16.80 V at 2.50 A", (await d.handle("check_charge", {"battery_id": "b1"}))[0]["text"])
        self.assertFalse(d.enabled)
        self.assertTrue((await self.data(d, "start_charge", battery_id="b1"))["active"])
        await asyncio.sleep(0.1)
        self.assertTrue(d.enabled)
        self.assertIn("A charge controls", (await self.data(d, "get_status"))["locked"])
        for name, args in (("set_output", {"enabled": False}), ("start_charge", {"battery_id": "b2"}), ("run_sequence", {"sequence_id": "p1"}), ("recall_preset", {"preset": "p1"})):
            with self.assertRaisesRegex(ActionError, "A charge controls"):
                await d.handle(name, args)
        st = await self.until_over(d, "get_charge_status")
        self.assertEqual((st["outcome"], st["soc"], d.enabled), ("done", 1.0, False))
        last = (await self.data(d, "get_charge_history", battery_id="b1"))["charges"]
        self.assertEqual([c["outcome"] for c in last], ["done"])

    async def test_a_check_refuses_what_the_limits_do_not_allow(self):
        d = charger()
        for name, args in (("check_charge", {"battery_id": "b3"}), ("start_charge", {"battery_id": "b3"}), ("run_sequence", {"sequence_id": "p3"})):
            with self.assertRaisesRegex(ActionError, "above the hard limits"):
                await d.handle(name, args)
        await d.handle("set_output", {"voltage_v": 5, "enabled": True})
        with self.assertRaisesRegex(ActionError, "switch it off first"):
            await d.handle("check_charge", {"battery_id": "b1"})

    async def test_stop_ends_a_charge_and_keeps_the_output_locked(self):
        d = charger(charge_s=30)
        await d.handle("start_charge", {"battery_id": "b1"})
        await asyncio.sleep(0.05)
        await d.handle("emergency_stop", {})
        st = await self.data(d, "get_charge_status")
        self.assertEqual((st["active"], st["outcome"], d.enabled), (False, "aborted", False))
        self.assertIn("stopped by STOP", st["text"])
        with self.assertRaisesRegex(ActionError, "STOP is active"):
            await d.handle("start_charge", {"battery_id": "b1"})
        # the everyday end: nothing to release afterwards
        await d.handle("release_stop", {})
        await d.handle("start_charge", {"battery_id": "b1"})
        self.assertFalse((await self.data(d, "stop_charge"))["active"])
        await d.handle("set_output", {"voltage_v": 1, "enabled": True})

    async def test_lower_limits_end_what_needs_more(self):
        d = charger(charge_s=30, step_s=0.2)
        await d.handle("run_sequence", {"sequence_id": "p1"})  # up to 10 V, 1 A
        await d.handle("set_limits", {"v_max": 10})
        self.assertTrue((await self.data(d, "get_sequence_status"))["active"])  # still within them
        await d.handle("set_limits", {"v_max": 1})
        st = await self.data(d, "get_sequence_status")
        self.assertEqual((st["active"], st["state"], d.enabled), (False, "aborted", False))
        self.assertIn("more than the new hard limits of 1 V", st["text"])
        await asyncio.sleep(0.5)
        self.assertLessEqual(d.v_set, 1)
        await d.handle("set_limits", {"v_max": 30})
        await d.handle("start_charge", {"battery_id": "b1"})  # 2.5 A
        await d.handle("set_limits", {"i_max": 2})
        self.assertEqual(((await self.data(d, "get_charge_status"))["outcome"], d.enabled), ("aborted", False))

    async def test_a_program_leaves_its_results_as_columns_and_rows(self):
        d = charger()
        await d.handle("run_sequence", {"sequence_id": "p1"})
        st = await self.until_over(d, "get_sequence_status")
        self.assertEqual((st["state"], st["progress"], st["steps"]), ("done", 1.0, 11))
        res = await self.data(d, "get_sequence_results")
        self.assertEqual([c["name"] for c in res["columns"]], ["Step", "Setpoint", "Voltage", "Current"])
        self.assertEqual(res["rows"][5], [6, 5.0, 5.0, 0.5])

    async def test_a_recording_is_a_file(self):
        d = charger()
        rec = await self.data(d, "start_recording", name="Night run")
        with self.assertRaisesRegex(ActionError, "stop it first"):
            await d.handle("start_recording", {})
        await asyncio.sleep(0.25)
        self.assertTrue((await self.data(d, "list_recordings"))["recordings"][0]["active"])
        self.assertFalse((await self.data(d, "stop_recording"))["active"])
        item = (await d.handle("get_recording_csv", {"recording_id": rec["id"]}))[0]
        self.assertEqual((item["type"], item["name"], item["mime_type"]), ("file", "Night run.csv", "text/csv"))
        self.assertTrue(base64.b64decode(item["data"]).startswith(b"t_s,voltage_v,current_a\r\n0.0,"))
        self.assertEqual(rules.check_content([item]), [])
        await d.close()


class FileItemTest(unittest.TestCase):
    def test_a_large_file_goes_out_in_chunks(self):
        raw = bytes(range(256)) * 2000
        frames = [protocol.parse(f) for f in protocol.response_frames("r1", True, [protocol.file("a.bin", raw)])]
        self.assertEqual(frames[0]["content"], [{"type": "file", "name": "a.bin", "mime_type": "application/octet-stream", "chunked": True}])
        back = protocol.reassemble(frames[0], frames[1:])["content"][0]
        self.assertEqual((back["name"], base64.b64decode(back["data"])), ("a.bin", raw))

    def test_findings(self):
        self.assertEqual(rules.check_content([{"type": "file", "name": "a.csv", "mime_type": "text/csv", "data": "%"}])[0][0], "fail")
        self.assertEqual(rules.check_content([{"type": "file", "name": "../a.csv", "mime_type": "text/csv", "data": "YQ=="}])[0][0], "note")


if __name__ == "__main__":
    unittest.main()
