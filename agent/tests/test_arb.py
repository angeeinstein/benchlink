"""upload_arb (opt-in): the file written over adb, its checks, and that nothing else is reachable."""

import json
import os
import stat
import tempfile
import textwrap
import unittest

from benchlink_agent.drivers import ActionError, create_driver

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
        self.assertEqual(out["file"], "/data/UserData/benchlink_heart-1.txt")
        self.assertEqual(out["load_with"], ':SOURce<n>:LOAD:ARBitrary "C:/benchlink_heart-1.txt"')
        with open(os.path.join(self.root, "data/UserData/benchlink_heart-1.txt")) as f:
            self.assertEqual(f.read(), "0\n0.5\n1\n-1.25\n3\n")
        with self.assertRaises(ActionError) as cm:
            await self.drv.handle("upload_arb", {"name": "heart-1", "values": [1, 2]})
        self.assertIn("never overwritten", str(cm.exception))
        # adb was used for nothing but connect, the existence check and the push
        kinds = [c[0] if c[0] == "connect" else c[2] for c in self.calls()]
        self.assertEqual(set(kinds), {"connect", "shell", "push"})
        for c in self.calls():
            if c[0] != "connect" and c[2] == "shell":
                self.assertRegex(c[3], r"^if \[ -e /data/UserData/benchlink_[a-z0-9_-]+\.txt \]; then echo exists; else echo free; fi$")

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
            self.assertFalse(os.path.exists(os.path.join(self.root, "data/UserData/benchlink_slow.txt")))
        finally:
            os.environ["FAKE_ADB_PUSH_S"] = "0"

    async def test_refuses_bad_names_and_values(self):
        for args in ({"name": "../etc/x", "values": [0, 1]}, {"name": "A", "values": [0, 1]}, {"name": "x y", "values": [0, 1]},
                     {"name": "ok", "values": [1]}, {"name": "ok", "values": [0, "1"]}, {"name": "ok", "values": [0, float("nan")]},
                     {"name": "ok", "values": [0, True]}, {"name": "ok", "values": list(range(16385))}):
            with self.assertRaises(ActionError, msg=str(args)[:60]):
                await self.drv.handle("upload_arb", args)
        self.assertFalse(os.path.exists(os.path.join(self.root, "calls.jsonl")), "nothing reached adb")


if __name__ == "__main__":
    unittest.main()
