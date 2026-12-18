"""upload_arb (opt-in): the file written over adb, its checks, and that nothing else is reachable."""

import json
import math
import os
import stat
import tempfile
import textwrap
import time
import unittest

from benchlink_agent.drivers import ActionError, create_driver
from benchlink_agent.drivers.rigol_mho import arb_number, arb_points, arb_text

FAKE_ADB = textwrap.dedent('''\
    #!/usr/bin/env python3
    # Stand-in for adb: the scope's /data/UserData is $ROOT/data/UserData; every call is logged.
    import json, os, re, shutil, sys
    root = os.environ["FAKE_ADB_ROOT"]
    with open(os.path.join(root, "calls.jsonl"), "a") as f:
        f.write(json.dumps(sys.argv[1:]) + "\\n")
    a = sys.argv[1:]
    if a[:1] == ["connect"]:
        print("connected to " + a[1]); sys.exit(0)
    if a[2:3] == ["shell"]:
        m = re.search(r"-e (\\S+) \\]", a[3])
        print("exists" if os.path.exists(root + m.group(1)) else "free"); sys.exit(0)
    if a[2:3] == ["push"]:
        with open(os.path.join(root, "push.pid"), "w") as f:
            f.write(str(os.getpid()))
        import time
        time.sleep(float(os.environ.get("FAKE_ADB_PUSH_S", "0")))
        dst = root + a[4]
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copy(a[3], dst); print("1 file pushed"); sys.exit(0)
    sys.exit(1)
''')


class ArbUploadTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        self.adb = os.path.join(self.root, "adb")
        with open(self.adb, "w") as f:
            f.write(FAKE_ADB)
        os.chmod(self.adb, os.stat(self.adb).st_mode | stat.S_IEXEC)
        os.environ["FAKE_ADB_ROOT"] = self.root
        self.drv = create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "port": 1, "arb_upload": True,
                                                        "adb_serial": "192.0.2.10:5555", "options": {"adb_path": self.adb}})

    def calls(self):
        with open(os.path.join(self.root, "calls.jsonl")) as f:
            return [json.loads(line) for line in f]

    def test_only_when_switched_on(self):
        off = create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "port": 1})
        self.assertNotIn("upload_arb", [a["name"] for a in off.manifest()["actions"]])
        self.assertIn("upload_arb", [a["name"] for a in self.drv.manifest()["actions"]])
        with self.assertRaises(ValueError):  # needs the scope's ADB address
            create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "arb_upload": True})

    async def test_refused_when_off(self):
        off = create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "port": 1})
        with self.assertRaises(ActionError):
            await off.handle("upload_arb", {"name": "x", "values": [0, 1]})

    async def test_writes_a_new_number_file_and_never_overwrites(self):
        out = (await self.drv.handle("upload_arb", {"name": "heart-1", "values": [0, 0.5, 1, -1.25, 3]}))[0]["data"]
        self.assertEqual(out["file"], "/data/UserData/benchlink_heart-1.csv")
        self.assertEqual(out["load_with"], ":SOURce<n>:LOAD:ARBitrary C:/benchlink_heart-1.csv")
        self.assertEqual((out["original_points"], out["written_points"], out["mode"]), (5, 16384, "0644"))
        self.assertIn("screenshot", out["note"])
        path = os.path.join(self.root, "data/UserData/benchlink_heart-1.csv")
        self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o644, "the scope's own app must be able to read it")
        with open(path, newline="") as f:
            lines = f.read().split("\n")
        self.assertEqual(lines[-1], "")  # LF after every line
        self.assertEqual(len(lines[:-1]), 16384)
        with self.assertRaises(ActionError) as cm:
            await self.drv.handle("upload_arb", {"name": "heart-1", "values": [1, 2]})
        self.assertIn("never overwritten", str(cm.exception))
        # adb was used for nothing but connect, the existence check and the push
        kinds = [c[0] if c[0] == "connect" else c[2] for c in self.calls()]
        self.assertEqual(set(kinds), {"connect", "shell", "push"})
        for c in self.calls():
            if c[0] != "connect" and c[2] == "shell":
                self.assertRegex(c[3], r"^if \[ -e /data/UserData/benchlink_[a-z0-9_-]+\.csv \]; then echo exists; else echo free; fi$")

    def test_resampled_to_one_period_of_16384_points(self):
        # 4 values: each spans 4096 points, interpolated, wrapping back to the first (no duplicated end)
        pts = arb_points([0, 1, 0, -1])
        self.assertEqual(len(pts), 16384)
        self.assertEqual((pts[0], pts[4096], pts[8192], pts[12288]), (0.0, 1.0, 0.0, -1.0))
        self.assertEqual(pts[2048], 0.5)
        self.assertEqual(pts[16383], -1 / 4096)
        # any range is scaled to -1..1 (the scope scales min..max anyway)
        self.assertEqual(arb_points([0, 1000]), [2 * min(j, 16384 - j) / 8192 - 1 for j in range(16384)])
        # 16384 values are kept as they are (only scaled)
        vals = [math.sin(2 * math.pi * j / 16384) for j in range(16384)]
        self.assertEqual(arb_points(vals), [(v - min(vals)) / (max(vals) - min(vals)) * 2 - 1 for v in vals])
        # the numbers in the file: 6 decimals, half up, no exponent
        self.assertEqual([arb_number(z) for z in (-1.0, 1.0, 0.0, 1 / 128, -1 / 128, -4e-7, 0.25)],
                         ["-1.000000", "1.000000", "0.000000", "0.007813", "-0.007812", "0.000000", "0.250000"])
        self.assertEqual(arb_text([2.441e-06, -2.441e-06]).split("\n")[:2], ["1.000000", "0.999756"])

    async def test_scpi_refuses_loads_the_scope_would_ignore_and_spaces_them(self):
        from benchlink_agent.sim.fake_rigol import FakeRigol

        sim = FakeRigol()
        port = await sim.start()
        drv = create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "port": port})
        try:
            for cmd, why in ((':SOUR1:LOAD:ARB "C:/benchlink_x.csv"', "quoted"), (":SOUR1:LOAD:ARB C:/benchlink_x.txt", ".csv"),
                             (":SOUR1:LOAD:ARB C:/a.csv;:SOUR2:LOAD:ARB C:/b.csv", "one :LOAD")):
                with self.assertRaises(ActionError, msg=cmd) as cm:
                    await drv.handle("scpi", {"command": cmd})
                self.assertIn(why, str(cm.exception))
            self.assertEqual(sim.arb_sent, {}, "nothing was sent")
            t0 = time.monotonic()
            await drv.handle("scpi", {"command": ":SOURce1:LOAD:ARBitrary C:/benchlink_x.csv"})
            await drv.handle("scpi", {"command": ":SOURce2:LOAD:ARBitrary C:/benchlink_y.csv"})
            self.assertGreaterEqual(time.monotonic() - t0, 1.5, "the second load waits")
            out = await drv.handle("scpi", {"command": ":SOUR2:FUNC?"})  # also: the writes have been read
            self.assertEqual(out[0]["text"], "ARB")
            self.assertEqual(sim.arb_loaded, {1: "C:/benchlink_x.csv", 2: "C:/benchlink_y.csv"})
            self.assertEqual(sim.gen[2]["FUNC"], "ARB")
        finally:
            await drv.close()
            await sim.stop()

    async def test_a_cancelled_upload_stops_adb(self):
        import asyncio

        os.environ["FAKE_ADB_PUSH_S"] = "30"
        try:
            task = asyncio.ensure_future(self.drv.handle("upload_arb", {"name": "slow", "values": [0, 1]}))
            pid_file = os.path.join(self.root, "push.pid")
            for _ in range(100):
                if os.path.exists(pid_file):
                    break
                await asyncio.sleep(0.05)
            await asyncio.sleep(0.1)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
            with open(pid_file) as f:
                pid = int(f.read())
            with self.assertRaises(ProcessLookupError, msg="adb still running after the cancel"):
                os.kill(pid, 0)
            self.assertFalse(os.path.exists(os.path.join(self.root, "data/UserData/benchlink_slow.csv")))
        finally:
            os.environ["FAKE_ADB_PUSH_S"] = "0"

    async def test_refuses_bad_names_and_values(self):
        for args in ({"name": "../etc/x", "values": [0, 1]}, {"name": "A", "values": [0, 1]}, {"name": "x y", "values": [0, 1]},
                     {"name": "ok", "values": [1]}, {"name": "ok", "values": [0, "1"]}, {"name": "ok", "values": [0, float("nan")]},
                     {"name": "ok", "values": [0, True]}, {"name": "ok", "values": list(range(16385))},
                     {"name": "ok", "values": [3, 3, 3]}, {"name": "ok", "values": [0, 1e16]}):
            with self.assertRaises(ActionError, msg=str(args)[:60]):
                await self.drv.handle("upload_arb", args)
        self.assertFalse(os.path.exists(os.path.join(self.root, "calls.jsonl")), "nothing reached adb")


if __name__ == "__main__":
    unittest.main()
