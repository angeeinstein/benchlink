"""The agent window: editing, saving and the instrument test. Needs Tk and a display (CI: xvfb)."""

import os
import tempfile
import time
import unittest
from pathlib import Path

try:
    import tkinter as tk

    from benchlink_agent import gui
    HAVE_TK = bool(os.environ.get("DISPLAY")) or os.name == "nt"
except ImportError:  # Python without Tk
    HAVE_TK = False

from benchlink_agent import config


@unittest.skipUnless(HAVE_TK, "needs Tkinter and a display")
class GuiTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["XDG_CONFIG_HOME"] = self.tmp.name  # GUI settings go here, not into the user's folder
        self.path = Path(self.tmp.name) / "agent.toml"
        self.root = tk.Tk()
        self.root.withdraw()
        self.app = gui.AgentApp(self.root, self.path)

    def tearDown(self):
        self.app.dispose()
        self.root.destroy()
        self.tmp.cleanup()

    def pump(self, seconds=0.0):
        end = time.monotonic() + seconds
        while True:
            self.root.update()
            if time.monotonic() >= end:
                return
            time.sleep(0.02)

    def test_edit_save_and_reload(self):
        app = self.app
        app.url_var.set("wss://hub.example.test")
        app.add_device()
        app.form_vars["id"].set("psu-sim")
        app.change_driver("sim_psu")
        app.form_vars["key_value"].set("secret-key")
        app.form_vars["options.v_limit"].set("30")
        app.form_vars["options.telemetry_period_s"].set("0.5")
        self.pump()
        self.assertEqual(app.tree.set("0", "id"), "psu-sim")
        self.assertTrue(app.save())
        data = config.load_data(self.path)
        self.assertEqual(data["hub"]["url"], "wss://hub.example.test")
        dev = data["device"][0]
        self.assertEqual((dev["id"], dev["driver"], dev["key"]), ("psu-sim", "sim_psu", "secret-key"))
        self.assertEqual(dev["options"], {"v_limit": 30.0, "telemetry_period_s": 0.5})
        self.assertNotIn("simulate", dev)  # only for SCPI drivers
        cfg = gui.validate_data(data, self.path.parent)
        self.assertEqual(cfg.devices[0].id, "psu-sim")

    def test_key_source_switch_keeps_exactly_one(self):
        app = self.app
        app.add_device()
        app.form_vars["key_value"].set("abc")
        app.form_vars["key_source"].set("key_env")
        app.change_key_source()
        app.form_vars["key_value"].set("BENCHLINK_KEY_X")
        d = app.data["device"][0]
        self.assertEqual(d.get("key_env"), "BENCHLINK_KEY_X")
        self.assertNotIn("key", d)

    def test_validation_wants_an_address_without_simulator(self):
        app = self.app
        app.add_device()  # rigol_mho with the built-in simulator
        app.form_vars["key_value"].set("abc")
        app.form_vars[".simulate"].set(False)
        self.pump(0.1)
        # the window starts with "wss://" only: that is refused first, with an example address
        with self.assertRaisesRegex(config.ConfigError, "enter your benchlink address"):
            gui.validate_data(app.clean_data(), self.path.parent)
        app.url_var.set("https://bench.example")  # the dashboard address works too
        self.pump(0.1)
        with self.assertRaisesRegex(config.ConfigError, "IP address"):
            gui.validate_data(app.clean_data(), self.path.parent)

    def test_extra_options_as_toml(self):
        app = self.app
        app.add_device()
        app.extra_text.insert("1.0", 'emergency_stop_commands = [":SOUR1:OUTP OFF"]')
        self.pump(0.1)
        self.assertEqual(app.data["device"][0]["options"]["emergency_stop_commands"], [":SOUR1:OUTP OFF"])

    def test_invalid_numbers_block_save_and_start(self):
        app = self.app
        alerts = []
        app.alert = lambda title, msg: alerts.append(msg)
        app.add_device()
        app.change_driver("sim_psu")
        app.form_vars["key_value"].set("k")
        app.form_vars["options.v_limit"].set("25")
        app.form_vars["options.v_limit"].set("5x")
        self.pump()
        self.assertEqual(app.data["device"][0]["options"]["v_limit"], 25.0)  # last valid value kept
        self.assertFalse(app.save())
        self.assertFalse(app.start_agent())
        self.assertIn("v_limit", alerts[-1])
        self.assertFalse(app.runner.running)
        app.form_vars["options.v_limit"].set("5")
        self.assertTrue(app.save())
        self.assertEqual(config.load_data(self.path)["device"][0]["options"]["v_limit"], 5.0)

    def test_invalid_extra_options_block_save(self):
        app = self.app
        alerts = []
        app.alert = lambda title, msg: alerts.append(msg)
        app.add_device()
        app.form_vars["key_value"].set("k")
        app.extra_text.insert("1.0", 'emergency_stop_commands = [":A OFF"]')
        self.pump(0.1)
        self.assertTrue(app.save())
        app.extra_text.delete("1.0", "end")
        app.extra_text.insert("1.0", 'emergency_stop_commands = [":B OFF"')  # missing ]
        self.pump(0.1)
        self.assertFalse(app.save())
        self.assertFalse(app.start_agent())
        self.assertIn("valid TOML", alerts[-1])
        app.extra_text.insert("end", "]")
        self.pump(0.1)
        self.assertTrue(app.save())
        self.assertEqual(config.load_data(self.path)["device"][0]["options"]["emergency_stop_commands"], [":B OFF"])

    def test_save_state_is_shown(self):
        app = self.app
        app.add_device()
        app.change_driver("sim_psu")
        app.form_vars["key_value"].set("k")
        self.pump()
        self.assertIn("Unsaved changes", app.change_label.cget("text"))
        self.assertEqual(app.save_btn.cget("text"), "Save *")
        self.assertTrue(app.save())
        self.assertEqual(app.change_label.cget("text"), "")
        self.assertEqual(app.save_btn.cget("text"), "Save")

    def test_restart_keeps_the_agent_when_the_new_settings_are_invalid(self):
        app = self.app
        alerts = []
        app.alert = lambda title, msg: alerts.append(msg)
        app.add_device()
        app.change_driver("sim_psu")
        app.form_vars["key_value"].set("k")
        app.url_var.set("ws://127.0.0.1:9")  # nothing listens: the agent just keeps retrying
        self.assertTrue(app.start_agent())
        try:
            self.pump(0.3)
            self.assertTrue(app.runner.running)
            app.form_vars["id"].set("Not Valid")  # an invalid id is only caught by validation
            app.restart_agent()
            self.assertIn("keeps running", alerts[-1])
            self.assertTrue(app.runner.running)
            self.assertFalse(app.restart_pending)
        finally:
            app.runner.stop()
            for _ in range(100):
                self.pump(0.05)
                if not app.runner.running:
                    break

    def test_closing_cancels_a_pending_restart(self):
        app = self.app
        app.add_device()
        app.change_driver("sim_psu")
        app.form_vars["key_value"].set("k")
        app.url_var.set("ws://127.0.0.1:9")
        self.assertTrue(app.start_agent())
        self.pump(0.3)
        app.restart_agent()  # stop requested, restart pending
        self.assertTrue(app.restart_pending)
        app.dirty = False
        app.root.destroy = lambda: None  # keep the test's window; on_close would destroy it
        app.on_close()
        for _ in range(100):
            self.pump(0.05)
            if not app.runner.running and not app.stopping:
                break
        self.pump(0.3)
        self.assertFalse(app.runner.running)  # no replacement agent was started
        self.assertFalse(app.restart_pending)

    def test_no_second_start_while_stopping(self):
        app = self.app
        app.stopping = True
        app.restart_agent()
        self.assertFalse(app.start_agent())
        self.assertIsNone(app.runner.thread)

    def test_opening_another_file_while_running_offers_a_restart(self):
        app = self.app
        app.change_gen, app.run_gen = 3, 3
        other = Path(self.tmp.name) / "other.toml"
        config.save_data(other, {"hub": {"url": "wss://x.test"}, "device": [{"id": "x", "driver": "sim_psu", "key": "k"}]})
        app.load_path(other)
        self.assertNotEqual(app.change_gen, app.run_gen)
    def test_import_device_file(self):
        app = self.app
        app.add_device()
        app.form_vars["id"].set("mho934")
        app.form_vars["key_value"].set("old-key")
        app.form_vars[".simulate"].set(False)
        self.pump(0.1)
        app.form_vars[".host"].set("192.0.2.10")
        f = Path(self.tmp.name) / "benchlink-psu.toml"
        # as the dashboard writes it (comments, empty host for a real scope)
        f.write_text('''# benchlink agent config for device "psu-sim"
[hub]
url = "wss://hub.example.test"

[[device]]
id = "psu-sim"
driver = "sim_psu"
key = "psu-key"
description = "Simulated PSU"

[device.options]
v_limit = 25
i_limit = 5

[[device]]
id = "mho934"
driver = "rigol_mho"
key = "new-key"
host = ""
port = 5555
''', encoding="utf-8")
        summary = app.import_devices(config.load_data(f))
        self.assertIn("'psu-sim' added", summary)
        self.assertIn("'mho934': new key", summary)
        self.assertEqual(app.url_var.get(), "wss://hub.example.test")  # the window had none
        devs = {d["id"]: d for d in app.data["device"]}
        self.assertEqual(devs["psu-sim"]["options"], {"v_limit": 25, "i_limit": 5})
        self.assertEqual((devs["mho934"]["key"], devs["mho934"]["host"]), ("new-key", "192.0.2.10"))  # address kept
        self.assertTrue(app.dirty)
        self.assertTrue(app.save())
        gui.validate_data(config.load_data(self.path), self.path.parent)

    def test_import_asks_before_changing_the_hub(self):
        app = self.app
        app.url_var.set("wss://mine.test")
        asked = []
        app.ask = lambda title, msg: asked.append(msg) or False
        app.import_devices({"hub": {"url": "wss://other.test"}, "device": [{"id": "x", "driver": "sim_psu", "key": "k"}]})
        self.assertTrue(asked)
        self.assertEqual(app.url_var.get(), "wss://mine.test")
        with self.assertRaises(config.ConfigError):
            app.import_devices({"device": [{"id": "Bad Id", "driver": "sim_psu"}]})

    def test_open_keeps_the_settings_of_the_opened_file(self):
        other = Path(self.tmp.name) / "other.toml"
        config.save_data(other, {"hub": {"url": "wss://other.test", "key_in_hello": True}, "logging": {"level": "DEBUG"},
                                 "device": [{"id": "x", "driver": "sim_psu", "key": "k"}]})
        self.app.level_var.set("WARNING")  # different values in the window before opening
        self.app.load_path(other)
        self.pump()
        self.assertEqual(self.app.data["logging"]["level"], "DEBUG")
        self.assertIs(self.app.data["hub"]["key_in_hello"], True)
        self.assertEqual((self.app.level_var.get(), self.app.hello_var.get()), ("DEBUG", True))
        self.assertFalse(self.app.dirty)

    def test_instrument_test_against_builtin_simulator(self):
        app = self.app
        app.add_device()  # rigol_mho, built-in simulator, no key yet: the test does not need one
        app.test_instrument()
        for _ in range(100):
            self.pump(0.05)
            if "instrument answered" in app.log_text.get("1.0", "end"):
                break
        self.assertIn("MHO934", app.log_text.get("1.0", "end"))

    def test_pair_and_add_an_instrument_behind_this_pc(self):
        # benchlink's pairing and instrument endpoints, faked (test_pairing.FakeHub)
        import threading
        from http.server import HTTPServer

        from benchlink_agent import pairing
        from test_pairing import PC_KEY, SCOPE_KEY, TOKEN, FakeHub

        server = HTTPServer(("127.0.0.1", 0), FakeHub)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        port = server.server_port
        FakeHub.calls = []
        FakeHub.pair_answer = (200, {"ok": True, "device_id": "lab-pc", "label": "", "key": PC_KEY})
        FakeHub.instrument_answer = (200, {"ok": True, "device_id": "mho934", "label": "", "key": SCOPE_KEY, "gateway_id": "lab-pc"})
        FakeHub.delete_status = 200
        app = self.app
        infos, alerts = [], []
        app.info = lambda title, msg: infos.append(msg)
        app.alert = lambda title, msg: alerts.append(msg)
        answers = iter([f"http://127.0.0.1:{port}/device/connect/pair#{TOKEN}", "Lab PC"])
        orig = gui.simpledialog.askstring
        gui.simpledialog.askstring = lambda *a, **k: next(answers)
        self.addCleanup(lambda: setattr(gui.simpledialog, "askstring", orig))

        app.pair_dialog()
        app.level_var.set("DEBUG")  # an edit while the request runs: kept, not overwritten
        deadline = time.monotonic() + 10
        while not infos and not alerts and time.monotonic() < deadline:
            self.pump(0.05)
        self.assertEqual(alerts, [])
        self.assertIn("lab-pc", infos[-1])
        data = config.load_data(self.path)
        self.assertEqual([(d["id"], d["driver"]) for d in data["device"]], [("lab-pc", "computer")])
        self.assertEqual(data["logging"]["level"], "DEBUG")
        self.assertEqual(app.url_var.get(), f"ws://127.0.0.1:{port}/device/connect")

        # an instrument without a key: Add to benchlink gives it its id and key with this PC's key
        app.add_device()
        app.form_vars["id"].set("mho934")
        self.pump()
        app.add_to_benchlink()
        deadline = time.monotonic() + 10
        while len(infos) < 2 and not alerts and time.monotonic() < deadline:
            self.pump(0.05)
        self.assertEqual(alerts, [])
        self.assertEqual(FakeHub.calls[-1][1:3], (pairing.INSTRUMENT_PATH, "Bearer " + PC_KEY))
        dev = config.load_data(self.path)["device"][1]
        self.assertEqual((dev["id"], dev["key"]), ("mho934", SCOPE_KEY))

        # Remove deletes it in benchlink too
        app.select(1)
        orig_ask = gui.messagebox.askyesno
        gui.messagebox.askyesno = lambda *a, **k: True
        self.addCleanup(lambda: setattr(gui.messagebox, "askyesno", orig_ask))
        app.remove_device()  # the request runs off the window's thread
        deadline = time.monotonic() + 10
        while len(app.data["device"]) > 1 and time.monotonic() < deadline:
            self.pump(0.05)
        self.assertEqual(FakeHub.calls[-1][:2], ("DELETE", pairing.INSTRUMENT_PATH + "/mho934"))
        self.assertEqual([d["id"] for d in app.data["device"]], ["lab-pc"])


if __name__ == "__main__":
    unittest.main()
