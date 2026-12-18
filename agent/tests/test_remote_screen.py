"""Remote screen: the relay between the hub and the instrument's web control (simulated)."""

import asyncio
import json
import logging
import unittest

from benchlink_agent.drivers import create_driver
from benchlink_agent.remote_screen import SCREEN_DATA, ScreenRelay, has_key_picture
from benchlink_agent.sim.fake_webcontrol import FakeWebControl, access_units


async def until(cond, timeout=5.0):
    end = asyncio.get_running_loop().time() + timeout
    while asyncio.get_running_loop().time() < end:
        if cond():
            return True
        await asyncio.sleep(0.02)
    return False


class RemoteScreenTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.web = FakeWebControl()
        port = await self.web.start()
        self.texts, self.frames = [], []

        async def send_text(m):
            self.texts.append(m)

        async def send_bytes(b):
            self.frames.append(b)

        self.relay = ScreenRelay(f"ws://127.0.0.1:{port}", send_text, send_bytes, 256 * 1024, logging.getLogger("test"))

    async def asyncTearDown(self):
        await self.relay.close(None)
        await self.web.stop()

    async def test_stream_taps_and_close(self):
        await self.relay.open(0x1234)
        self.assertTrue(await until(lambda: len(self.frames) >= 3))
        self.assertEqual(self.web.encoder_messages[0]["type"], "SET_ENCODER")
        self.assertIn({"type": "screen_info", "sid": 0x1234, "width": 1024, "height": 600}, self.texts)
        first = self.frames[0]
        self.assertEqual(first[:3], bytes([SCREEN_DATA, 0x12, 0x34]))
        self.assertEqual(first[3:7], b"\x00\x00\x00\x01")  # Annex B, whole access units
        self.assertTrue(all(len(f) <= 256 * 1024 for f in self.frames))
        # taps arrive in order, as the web control expects them
        for ev in ("down", "move", "up"):
            self.relay.input(0x1234, ev, 100, 200)
        self.relay.input(0x9999, "down", 1, 1)  # another stream: ignored
        self.assertTrue(await until(lambda: len(self.web.taps) == 3))
        self.assertEqual([t["type"] for t in self.web.taps], ["onmousedown", "onmousemove", "onmouseup"])
        self.assertEqual((self.web.taps[0]["clientX"], self.web.taps[0]["clientY"]), (100, 200))
        self.assertEqual(self.web.colour, "blue")
        # closing stops the stream
        await self.relay.close(0x1234)
        n = len(self.frames)
        await asyncio.sleep(0.4)
        self.assertEqual(len(self.frames), n)
        self.assertIsNone(self.relay.sid)

    async def test_unreachable_instrument_ends_the_stream(self):
        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay("ws://127.0.0.1:9", send_text, None, 256 * 1024, logging.getLogger("test"))
        import benchlink_agent.remote_screen as rs

        old = rs.RETRIES
        rs.RETRIES = 2
        try:
            await relay.open(7)
            self.assertTrue(await until(lambda: any(t.get("type") == "screen_closed" for t in self.texts), 10))
        finally:
            rs.RETRIES = old
            await relay.close(None)
        closed = next(t for t in self.texts if t.get("type") == "screen_closed")
        self.assertEqual(closed["sid"], 7)
        self.assertIn("no connection", closed["reason"])

    async def test_refused_upgrade_ends_the_stream_and_taps_go_on(self):
        # an instrument that answers the WebSocket upgrade with an HTTP error (e.g. web control off)
        async def refuse(reader, writer):
            await reader.readuntil(b"\r\n\r\n")
            writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
            writer.close()

        server = await asyncio.start_server(refuse, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay(f"ws://127.0.0.1:{port}", send_text, None, 256 * 1024, logging.getLogger("test"))
        import benchlink_agent.remote_screen as rs

        old = rs.RETRIES
        rs.RETRIES = 2
        try:
            await relay.open(8)
            relay.input(8, "down", 1, 1)
            relay.input(8, "up", 1, 1)
            await asyncio.sleep(0.3)
            self.assertFalse(relay._tap_task.done(), "the tap sender must survive a refused upgrade")
            self.assertTrue(await until(lambda: any(t.get("type") == "screen_closed" for t in self.texts), 10))
        finally:
            rs.RETRIES = old
            await relay.close(None)
            server.close()
        closed = next(t for t in self.texts if t.get("type") == "screen_closed")
        self.assertIn("403", closed["reason"])

    async def test_handshake_that_never_completes_still_ends_the_stream(self):
        # accepts TCP, never answers the upgrade: each attempt times out, and the time spent waiting
        # must not count as a working stream (else the relay retries forever)
        async def silent(reader, writer):
            await asyncio.sleep(30)

        server = await asyncio.start_server(silent, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay(f"ws://127.0.0.1:{port}", send_text, None, 256 * 1024, logging.getLogger("test"))
        relay._kwargs = dict(relay._kwargs, open_timeout=0.3)
        import benchlink_agent.remote_screen as rs

        old = rs.RETRIES, rs.STABLE_S
        rs.RETRIES = 2; rs.STABLE_S = 0.1  # each attempt (0.3 s) lasts longer than a "stable" stream
        try:
            await relay.open(9)
            self.assertTrue(await until(lambda: any(t.get("type") == "screen_closed" for t in self.texts), 10))
        finally:
            rs.RETRIES, rs.STABLE_S = old
            await relay.close(None)
            server.close()

    async def test_after_a_dropped_picture_the_stream_waits_for_a_key_picture(self):
        from websockets.asyncio.server import serve

        delta = lambda tag: b"\x00\x00\x00\x01\x41" + tag  # noqa: E731  (NAL type 1)
        key = b"\x00\x00\x00\x01\x67sps\x00\x00\x00\x01\x68pps\x00\x00\x00\x01\x65KEY"  # SPS, PPS, IDR

        async def display(ws):
            await ws.recv()  # SET_ENCODER
            for m in (delta(b"A"), delta(b"B" * 5000), delta(b"C"), key, delta(b"D")):
                await ws.send(m)
                await asyncio.sleep(0.15)  # one relayed frame each
            await asyncio.sleep(5)

        server = await serve(display, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        frames = []

        async def send_bytes(b):
            frames.append(b[3:])

        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay(f"ws://127.0.0.1:{port}", send_text, send_bytes, 1024, logging.getLogger("test"))
        try:
            await relay.open(3)
            self.assertTrue(await until(lambda: b"D" in b"".join(frames), 5))
        finally:
            await relay.close(None)
            server.close()
        data = b"".join(frames)
        self.assertIn(delta(b"A"), data)
        self.assertNotIn(b"BBBB", data)
        self.assertNotIn(delta(b"C"), data, "a picture after the dropped one must not be relayed")
        self.assertIn(key, data)
        self.assertTrue(has_key_picture(key) and not has_key_picture(delta(b"x")))

    async def test_a_full_input_queue_keeps_presses_and_releases(self):
        import benchlink_agent.remote_screen as rs

        relay = ScreenRelay("ws://127.0.0.1:9", None, None, 256 * 1024, logging.getLogger("test"))
        relay.sid = 5  # no connection: the queue only fills
        relay.input(5, "down", 1, 1)
        for i in range(rs.MAX_TAPS + 50):
            relay.input(5, "move", i, 1)
        relay.input(5, "up", 2, 2)
        events = [json.loads(m)["type"] for _, m in relay._taps]
        self.assertEqual(len(events), rs.MAX_TAPS)
        self.assertEqual((events[0], events[-1]), ("onmousedown", "onmouseup"))

    async def test_giving_up_ends_input_too(self):
        # the display never works: once the relay gives up, taps still waiting must not reach the
        # instrument later, and the tap sender is gone
        import benchlink_agent.remote_screen as rs

        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay("ws://127.0.0.1:9", send_text, None, 256 * 1024, logging.getLogger("test"))
        old = rs.RETRIES
        rs.RETRIES = 1
        try:
            await relay.open(4)
            relay.input(4, "down", 1, 1)
            self.assertTrue(await until(lambda: any(t.get("type") == "screen_closed" for t in self.texts), 10))
            self.assertIsNone(relay._tap_task)
            self.assertEqual(len(relay._taps), 0)
            self.assertIsNone(relay.sid)
        finally:
            rs.RETRIES = old
            await relay.close(None)

    async def test_finds_the_web_control_among_several_addresses(self):
        # the first candidate refuses (nothing there), the second is the web control: the relay
        # streams from it and keeps it for the taps and later sessions
        port = self.web.server.sockets[0].getsockname()[1]
        frames = []

        async def send_bytes(b):
            frames.append(b)

        async def send_text(m):
            self.texts.append(m)

        relay = ScreenRelay(["ws://127.0.0.1:9", f"ws://127.0.0.1:{port}"], send_text, send_bytes, 256 * 1024, logging.getLogger("test"))
        try:
            await relay.open(6)
            self.assertTrue(await until(lambda: len(frames) >= 2))
            self.assertEqual(relay.base, f"ws://127.0.0.1:{port}")
            relay.input(6, "down", 1, 1)
            relay.input(6, "up", 1, 1)
            self.assertTrue(await until(lambda: len(self.web.taps) == 2))
        finally:
            await relay.close(None)

    def test_access_units_group_parameter_sets_with_the_picture(self):
        units = self.web.clips["red"]
        self.assertEqual(len(units), 10)
        self.assertEqual([u[4] & 0x1F for u in units[:2]], [7, 1])  # SPS first; then a P picture
        self.assertEqual(access_units(b"".join(units)), units)


class DriverOptInTest(unittest.TestCase):
    def test_only_switched_on_devices_announce_the_remote_screen(self):
        off = create_driver("rigol_mho", "s", {"host": "10.0.0.5"})
        self.assertNotIn("remote_screen", off.manifest())
        on = create_driver("rigol_mho", "s", {"host": "10.0.0.5", "remote_screen": True})
        self.assertEqual(on.manifest()["remote_screen"], {"codec": "h264", "width": 1024, "height": 600})
        self.assertEqual(on.remote_screen_url, "ws://10.0.0.5")
        # on the scope itself the MHO900's web control listens on 8080 (80 only from the LAN)
        here = create_driver("rigol_mho", "s", {"host": "127.0.0.1", "remote_screen": True})
        self.assertEqual(here.remote_screen_url, "ws://127.0.0.1:8080")
        # both ports are candidates, in the order that fits where the agent runs
        self.assertEqual(here.remote_screen_urls, ["ws://127.0.0.1:8080", "ws://127.0.0.1"])
        self.assertEqual(on.remote_screen_urls, ["ws://10.0.0.5", "ws://10.0.0.5:8080"])
        given = create_driver("rigol_mho", "s", {"host": "127.0.0.1", "remote_screen": True, "remote_screen_url": "ws://127.0.0.1:9"})
        self.assertEqual(given.remote_screen_url, "ws://127.0.0.1:9")
        psu = create_driver("sim_psu", "p", {"remote_screen": True})
        self.assertNotIn("remote_screen", psu.manifest())  # this driver has none
        with self.assertRaises(ValueError):
            create_driver("rigol_mho", "s", {"host": "h", "remote_screen": True, "remote_screen_url": "http://h"})


if __name__ == "__main__":
    unittest.main()
