"""Pieces the GUI builds on: TOML round trip, built-in simulator, stoppable agent, link status."""

import asyncio
import json
import os
import stat
import tempfile
import unittest
from pathlib import Path

from websockets.asyncio.server import serve

from benchlink_agent import config, main

from test_link import KEY, MiniHub


class TomlWriterTest(unittest.TestCase):
    def test_round_trip(self):
        data = {
            "hub": {"url": "wss://example.test", "key_in_hello": False},
            "logging": {"file": "", "level": "INFO"},
            "device": [
                {"id": "mho934", "driver": "rigol_mho", "key_env": "K", "host": "192.0.2.1", "port": 5555,
                 "description": 'quote " backslash \\ newline\n', "options": {"channels": 4, "emergency_stop_commands": [":A OFF", ":B OFF"]}},
                {"id": "psu-sim", "driver": "sim_psu", "key": "abc", "enabled": False, "options": {"v_limit": 25.5, "seed": 1}},
            ],
        }
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "sub" / "agent.toml"
            config.save_data(p, data)
            self.assertEqual(config.load_data(p), data)

    @unittest.skipIf(os.name == "nt", "POSIX permissions")
    def test_keys_stay_private(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "agent.toml"
            old = os.umask(0o022)
            try:
                config.save_data(p, {"hub": {"url": "ws://x"}, "device": [{"id": "a", "driver": "sim_psu", "key": "secret"}]})
                self.assertEqual(stat.S_IMODE(p.stat().st_mode), 0o600)  # new file: owner only
                os.chmod(p, 0o640)
                config.save_data(p, {"hub": {"url": "ws://y"}})
                self.assertEqual(stat.S_IMODE(p.stat().st_mode), 0o640)  # existing: kept as the user set it
            finally:
                os.umask(old)
            self.assertEqual(list(Path(d).iterdir()), [p])  # no temporary file left

    def test_rejects_unsupported_values(self):
        with self.assertRaises(config.ConfigError):
            config.dumps({"hub": {"url": object()}})


class CheckCommandTest(unittest.TestCase):
    def test_check_works_for_a_simulated_scope_without_address(self):
        import contextlib
        import io

        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "agent.toml"
            config.save_data(p, {"hub": {"url": "ws://x"}, "device": [
                {"id": "a", "driver": "rigol_mho", "key": "k", "simulate": True},
                {"id": "b", "driver": "scpi_raw", "key": "k", "simulate": True}]})
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main.main(["-c", str(p), "check"]), 0)
            self.assertIn('"screenshot"', out.getvalue())


class SimulatedScopeTest(unittest.IsolatedAsyncioTestCase):
    async def test_simulate_true_needs_a_scpi_driver(self):
        cfg = config.from_dict({"hub": {"url": "ws://x"}, "device": [{"id": "p", "driver": "sim_psu", "key": KEY, "simulate": True}]})
        with self.assertRaises(config.ConfigError):
            await main.start_simulators(cfg)

    async def test_agent_with_builtin_simulator_and_stop_event(self):
        hub = MiniHub()
        server = await serve(hub.handler, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        cfg = config.from_dict({
            "hub": {"url": f"ws://127.0.0.1:{port}"},
            "logging": {"file": ""},
            "device": [{"id": "mho934-sim", "driver": "rigol_mho", "key": KEY, "simulate": True, "host": "203.0.113.9", "port": 1}],
        })
        stop = asyncio.Event()
        links = []
        task = asyncio.ensure_future(main.run_agent(cfg, stop=stop, on_links=links.extend))
        try:
            await asyncio.wait_for(hub.connected.wait(), 5)
            for _ in range(50):
                if links[0].status == "connected":
                    break
                await asyncio.sleep(0.05)
            self.assertEqual(links[0].status, "connected")
            await hub.request("r1", "identify")
            r = await hub.response("r1")
            self.assertTrue(r["ok"], r)
            self.assertIn("MHO934", json.dumps(r["content"]))  # answered by the built-in simulator
        finally:
            stop.set()
            await asyncio.wait_for(task, 10)
            server.close()
            await server.wait_closed()
        self.assertEqual(links[0].status, "stopped")

    async def test_status_explains_a_rejected_key(self):
        async def refuse(ws):
            await ws.recv()
            await ws.send(json.dumps({"type": "error", "code": "unauthorized", "message": "nope"}))
            await ws.close(4401, "unknown key")

        server = await serve(refuse, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        cfg = config.from_dict({"hub": {"url": f"ws://127.0.0.1:{port}"}, "device": [{"id": "psu-sim", "driver": "sim_psu", "key": KEY}]})
        stop = asyncio.Event()
        links = []
        task = asyncio.ensure_future(main.run_agent(cfg, stop=stop, on_links=links.extend))
        try:
            for _ in range(50):
                await asyncio.sleep(0.1)
                if links and links[0].status.startswith("offline"):
                    break
            self.assertIn("key rejected", links[0].status)
        finally:
            stop.set()
            await asyncio.wait_for(task, 10)
            server.close()
            await server.wait_closed()


if __name__ == "__main__":
    unittest.main()
