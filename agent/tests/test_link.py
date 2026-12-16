"""DeviceLink against a minimal in-process hub (websockets server)."""

import asyncio
import base64
import json
import unittest

from websockets.asyncio.server import serve

from benchlink_agent import config, protocol
from benchlink_agent.drivers import create_driver
from benchlink_agent.link import DeviceLink
from benchlink_agent.sim.fake_rigol import FakeRigol

KEY = "k" * 43


class MiniHub:
    def __init__(self, welcome_extra=None):
        self.welcome_extra = welcome_extra or {}
        self.hellos = []
        self.auth_headers = []
        self.conn = None
        self.inbox: asyncio.Queue = asyncio.Queue()
        self.connected = asyncio.Event()

    async def handler(self, ws):
        self.auth_headers.append(ws.request.headers.get("Authorization"))
        hello = json.loads(await ws.recv())
        self.hellos.append(hello)
        await ws.send(json.dumps({"type": "welcome", "protocol": 1, "device_id": hello["device_id"], "ping_interval_s": 0.2, "offline_after_s": 5, "chunk_bytes": 49152, "max_frame_bytes": 262144, **self.welcome_extra}))
        self.conn = ws
        self.connected.set()
        async for frame in ws:
            msg = json.loads(frame)
            if msg["type"] == "ping":
                await ws.send(protocol.PONG_FRAME)
                continue
            await self.inbox.put(msg)
        self.connected.clear()

    async def request(self, rid, action, args=None, timeout_ms=10000):
        await self.conn.send(json.dumps({"type": "request", "id": rid, "action": action, "args": args or {}, "timeout_ms": timeout_ms}))

    async def response(self, rid, timeout=5):
        """Wait for the response with this id (reassembling chunks); other messages are kept."""
        held, chunks, head = [], [], None
        try:
            while True:
                msg = await asyncio.wait_for(self.inbox.get(), timeout)
                if msg.get("id") != rid:
                    held.append(msg)
                    continue
                if msg["type"] == "response":
                    head = msg
                    if not msg.get("chunks"):
                        return msg
                elif msg["type"] == "chunk":
                    chunks.append(msg)
                    if head and len(chunks) == head["chunks"]:
                        return protocol.reassemble(head, chunks)
        finally:
            for m in held:
                self.inbox.put_nowait(m)


class LinkTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sim = FakeRigol(seed=2)
        sim_port = await self.sim.start()
        self.hub = MiniHub()
        self.server = await serve(self.hub.handler, "127.0.0.1", 0)
        port = self.server.sockets[0].getsockname()[1]
        self.cfg = config.from_dict({
            "hub": {"url": f"ws://127.0.0.1:{port}"},
            "device": [{"id": "mho934", "key": KEY, "driver": "rigol_mho", "host": "127.0.0.1", "port": sim_port}],
        })
        dev = self.cfg.devices[0]
        self.driver = create_driver(dev.driver, dev.id, dev.raw)
        self.link = DeviceLink(self.cfg, dev, self.driver)
        self.task = asyncio.ensure_future(self.link.run())
        await asyncio.wait_for(self.hub.connected.wait(), 5)

    async def asyncTearDown(self):
        await self.link.stop()
        await asyncio.wait_for(self.task, 5)
        await self.driver.close()
        self.server.close()
        await self.sim.stop()

    async def test_hello_and_auth_header(self):
        self.assertEqual(self.hub.auth_headers[0], f"Bearer {KEY}")
        hello = self.hub.hellos[0]
        self.assertEqual(hello["protocol"], 1)
        self.assertEqual(hello["device_id"], "mho934")
        self.assertNotIn("key", hello)
        self.assertEqual(hello["manifest"]["vendor"], "RIGOL")

    async def test_request_response(self):
        await self.hub.request("r1", "scpi", {"command": "*IDN?"})
        r = await self.hub.response("r1")
        self.assertTrue(r["ok"])
        self.assertIn("MHO934", r["content"][0]["text"])

    async def test_screenshot_chunked(self):
        await self.hub.request("r2", "screenshot")
        r = await self.hub.response("r2")
        self.assertTrue(r["ok"], r)
        self.assertEqual(base64.b64decode(r["content"][0]["data"]), self.sim.png)

    async def test_error_response(self):
        await self.hub.request("r3", "get_waveform", {"channel": "nope"})
        r = await self.hub.response("r3")
        self.assertFalse(r["ok"])
        self.assertIn("channel", r["error"])

    async def test_emergency_stop_bypasses_queue(self):
        self.sim.latency_s = 1.0  # makes the screenshot slow
        await self.hub.request("slow", "screenshot")
        await asyncio.sleep(0.1)
        await self.hub.request("estop", "emergency_stop")
        r = await self.hub.response("estop", timeout=0.9)  # arrives before the screenshot is done
        self.assertTrue(r["ok"])
        self.sim.latency_s = 0
        r = await self.hub.response("slow")
        self.assertTrue(r["ok"])

    async def test_requests_run_in_order(self):
        for i in range(5):
            await self.hub.request(f"q{i}", "identify")
        for i in range(5):
            r = await self.hub.response(f"q{i}")
            self.assertTrue(r["ok"])

    async def test_timeout(self):
        self.sim.latency_s = 1.0
        await self.hub.request("t1", "identify", timeout_ms=200)
        r = await self.hub.response("t1")
        self.assertFalse(r["ok"])
        self.assertIn("timed out", r["error"])

    async def test_unknown_type_gets_error(self):
        await self.hub.conn.send(json.dumps({"type": "something_new"}))
        msg = await asyncio.wait_for(self.hub.inbox.get(), 2)
        self.assertEqual(msg["type"], "error")
        self.assertEqual(msg["code"], "unknown_type")

    async def test_reconnects_when_closed_during_an_action(self):
        self.sim.latency_s = 2.0  # the action is still running when the hub closes
        await self.hub.request("busy", "identify")
        await asyncio.sleep(0.3)
        self.hub.connected.clear()
        await self.hub.conn.close(code=4408, reason="test")
        self.sim.latency_s = 0
        await asyncio.wait_for(self.hub.connected.wait(), 5)
        self.assertEqual(len(self.hub.hellos), 2)

    async def test_hub_cancel_does_not_stop_the_worker(self):
        self.sim.latency_s = 2.0
        await self.hub.request("c1", "identify")
        await asyncio.sleep(0.3)
        await self.hub.conn.send(json.dumps({"type": "cancel", "id": "c1", "reason": "timeout"}))
        await asyncio.sleep(0.2)
        self.sim.latency_s = 0
        await self.hub.request("c2", "identify")  # the queue must still be served
        r = await self.hub.response("c2", timeout=8)
        self.assertTrue(r["ok"], r)

    async def test_stop_during_an_action(self):
        self.sim.latency_s = 2.0
        await self.hub.request("busy", "identify")
        await asyncio.sleep(0.3)
        await self.link.stop()
        await asyncio.wait_for(self.task, 3)  # must not hang

    async def test_reconnects_after_server_close(self):
        self.hub.connected.clear()
        await self.hub.conn.close(code=4408, reason="test")
        await asyncio.wait_for(self.hub.connected.wait(), 5)  # first backoff is 0.5-1 s
        self.assertEqual(len(self.hub.hellos), 2)


if __name__ == "__main__":
    unittest.main()
