"""Pairing the PC agent and instruments behind it (docs/DEVICE_MODEL.md sections 1 and 2)."""

from __future__ import annotations

import contextlib
import io
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from benchlink_agent import config, pairing  # noqa: E402
from benchlink_agent.main import main  # noqa: E402

TOKEN = "AbCdEfGhIjKlMnOpQrSt_-"
PC_KEY = "pcKeyAbcdefghijklmnopqrstuvwxyz0123456789ab"
NEW_KEY = "newPcKeyAbcdefghijklmnopqrstuvwxyz012345678"
SCOPE_KEY = "scopeKeyAbcdefghijklmnopqrstuvwxyz01234567"


class FakeHub(BaseHTTPRequestHandler):
    """benchlink's pairing and instrument endpoints, as far as the agent uses them."""

    calls: list[tuple[str, str, str | None, dict]] = []
    pair_answer: tuple[int, dict] = (200, {})
    instrument_answer: tuple[int, dict] = (200, {})
    delete_status = 200

    def log_message(self, *a):
        pass

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(n) or b"{}") if n else {}

    def _send(self, status: int, answer: dict) -> None:
        raw = json.dumps(answer).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        body = self._body()
        FakeHub.calls.append(("POST", self.path, self.headers.get("Authorization"), body))
        if self.path == pairing.PAIR_PATH:
            self._send(*FakeHub.pair_answer)
        elif self.path == pairing.INSTRUMENT_PATH + "/adopt":
            self._send(200, {"ok": True})
        else:
            self._send(*FakeHub.instrument_answer)

    def do_DELETE(self):
        FakeHub.calls.append(("DELETE", self.path, self.headers.get("Authorization"), {}))
        self._send(FakeHub.delete_status, {"ok": FakeHub.delete_status == 200, "error": "not an instrument of this PC"})


class PairingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = HTTPServer(("127.0.0.1", 0), FakeHub)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.http = f"http://127.0.0.1:{cls.server.server_port}"
        cls.hub = f"ws://127.0.0.1:{cls.server.server_port}/device/connect"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        FakeHub.calls = []
        FakeHub.pair_answer = (200, {"ok": True, "device_id": "lab-pc", "label": "", "key": PC_KEY, "hub_url": self.hub})
        FakeHub.instrument_answer = (200, {"ok": True, "device_id": "mho934", "label": "", "key": SCOPE_KEY, "gateway_id": "lab-pc"})
        FakeHub.delete_status = 200
        self.dir = tempfile.TemporaryDirectory()
        self.path = Path(self.dir.name) / "agent.toml"

    def tearDown(self):
        self.dir.cleanup()

    def run_cli(self, *args: str) -> tuple[int, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            rc = main(["-c", str(self.path), *args])
        return rc, out.getvalue() + err.getvalue()

    def test_both_forms_of_the_link_are_read(self):
        self.assertEqual(pairing.parse_link(f"https://bench.example/device/connect/pair#{TOKEN}"),
                         ("wss://bench.example/device/connect", "https://bench.example/device/connect/pair", TOKEN))
        self.assertEqual(pairing.parse_link(f"benchlink://pair?hub=wss%3A%2F%2Fbench.example&t={TOKEN}")[0], "wss://bench.example/device/connect")
        for bad in ("hello", "https://bench.example/app/devices", "https://bench.example/device/connect/pair#short",
                    f"benchlink://pair?hub=javascript:x&t={TOKEN}"):
            with self.assertRaises(pairing.PairingError, msg=bad):
                pairing.parse_link(bad)

    def test_pairing_writes_the_pcs_own_device_and_no_key_is_shown(self):
        rc, out = self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}", "--name", "Lab PC")
        self.assertEqual(rc, 0, out)
        self.assertNotIn(PC_KEY, out)
        sent = FakeHub.calls[0]
        self.assertEqual((sent[0], sent[1], sent[3]["token"], sent[3]["name"]), ("POST", pairing.PAIR_PATH, TOKEN, "Lab PC"))
        cfg = config.load(self.path)
        self.assertEqual(cfg.hub_url, self.hub)
        self.assertEqual([(d.id, d.driver, d.key) for d in cfg.devices], [("lab-pc", "computer", PC_KEY)])
        if os.name == "posix":
            self.assertEqual(self.path.stat().st_mode & 0o777, 0o600)  # it holds keys

    def test_a_refused_link_changes_nothing(self):
        FakeHub.pair_answer = (410, {"ok": False, "error": "This pairing link is unknown, used already or expired"})
        rc, out = self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        self.assertEqual(rc, 2)
        self.assertIn("used already", out)
        self.assertFalse(self.path.exists())

    def test_instruments_are_added_and_removed_with_the_pcs_key(self):
        self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        rc, out = self.run_cli("add", "MHO934", "--driver", "rigol_mho", "--set", "host=192.0.2.10", "--set", "options.channels=4", "--note", "the bench scope")
        self.assertEqual(rc, 0, out)
        add = FakeHub.calls[-1]
        self.assertEqual((add[1], add[2], add[3]["name"], add[3]["label"]), (pairing.INSTRUMENT_PATH, "Bearer " + PC_KEY, "MHO934", "the bench scope"))
        scope = config.load(self.path).devices[1]
        self.assertEqual((scope.id, scope.driver, scope.key, scope.raw["host"], scope.raw["options"]["channels"], scope.raw["description"]),
                         ("mho934", "rigol_mho", SCOPE_KEY, "192.0.2.10", 4, "the bench scope"))
        self.assertEqual(self.run_cli("add", "x", "--driver", "nope")[0], 2)
        self.assertEqual(self.run_cli("add", "x", "--driver", "rigol_mho", "--set", "key=abc")[0], 2)
        # removing: deleted in benchlink, then gone from agent.toml; the PC itself is deleted in the dashboard
        self.assertEqual(self.run_cli("remove", "lab-pc")[0], 2)
        rc, out = self.run_cli("remove", "mho934")
        self.assertEqual(rc, 0, out)
        self.assertEqual(FakeHub.calls[-1][:3], ("DELETE", pairing.INSTRUMENT_PATH + "/mho934", "Bearer " + PC_KEY))
        self.assertEqual([d.id for d in config.load(self.path).devices], ["lab-pc"])

    def test_an_instrument_benchlink_cannot_check_is_not_kept(self):
        self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        # an option the driver refuses: removed in benchlink again, agent.toml unchanged
        rc, out = self.run_cli("add", "MHO934", "--driver", "rigol_mho", "--set", "host=192.0.2.10", "--set", "port=not-a-port")
        self.assertEqual(rc, 2, out)
        self.assertEqual(FakeHub.calls[-1][:2], ("DELETE", pairing.INSTRUMENT_PATH + "/mho934"))
        self.assertEqual([d.id for d in config.load(self.path).devices], ["lab-pc"])

    def test_pairing_again_keeps_the_instruments_and_takes_them_over(self):
        self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        self.run_cli("add", "MHO934", "--driver", "rigol_mho", "--set", "host=192.0.2.10")
        FakeHub.pair_answer = (200, {"ok": True, "device_id": "lab-pc-2", "label": "", "key": NEW_KEY, "hub_url": self.hub})
        rc, out = self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        self.assertEqual(rc, 0, out)
        cfg = config.load(self.path)
        self.assertEqual([(d.id, d.driver) for d in cfg.devices], [("lab-pc-2", "computer"), ("mho934", "rigol_mho")])
        adopt = FakeHub.calls[-1]
        self.assertEqual((adopt[1], adopt[2], adopt[3]), (pairing.INSTRUMENT_PATH + "/adopt", "Bearer " + NEW_KEY, {"key": SCOPE_KEY}))

    def test_another_benchlink_starts_a_new_file_and_keeps_the_old_one(self):
        config.save_data(self.path, {"hub": {"url": "wss://old.example"}, "logging": {"level": "DEBUG"},
                                     "device": [{"id": "mho934", "driver": "rigol_mho", "key": SCOPE_KEY, "host": "192.0.2.10"}]})
        rc, out = self.run_cli("pair", f"{self.http}/device/connect/pair#{TOKEN}")
        self.assertEqual(rc, 0, out)
        cfg = config.load(self.path)
        self.assertEqual([d.id for d in cfg.devices], ["lab-pc"])
        self.assertEqual(cfg.log_level, "DEBUG")
        self.assertEqual(config.load(self.path.with_name("agent.toml.bak")).hub_url, "wss://old.example/device/connect")


if __name__ == "__main__":
    unittest.main()
