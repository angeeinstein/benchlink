"""The device test tool: its rules (shared cases with the hub) and full runs against good and
broken devices."""

import asyncio
import base64
import json
import os
import shutil
import ssl
import subprocess
import tempfile
import unittest
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed

from benchlink_agent import config, rules
from benchlink_agent.conform import Conformance, Pending
from benchlink_agent.drivers import create_driver
from benchlink_agent.link import DeviceLink
from benchlink_agent.sim.fake_rigol import FakeRigol

CASES = Path(__file__).resolve().parents[2] / "protocol" / "cases"
KEY = "k" * 43


class SharedCasesTest(unittest.TestCase):
    """protocol/cases/*.json: the Worker's unit tests check the same cases."""

    def test_manifest_cases(self):
        cases = json.loads((CASES / "manifest.json").read_text())["cases"]
        self.assertGreater(len(cases), 10)
        for c in cases:
            with self.subTest(c["name"]):
                if not c["valid"]:
                    with self.assertRaises(rules.RuleError) as cm:
                        rules.validate_manifest(c["manifest"])
                    self.assertEqual(cm.exception.code, c["code"])
                    self.assertIn(c["error"], cm.exception.message)
                    continue
                m, _ = rules.validate_manifest(c["manifest"])
                e = c.get("expect", {})
                names = [a["name"] for a in m["actions"]]
                if "actions" in e:
                    self.assertEqual(names, e["actions"])
                for key in ("kind", "vendor", "supports_scpi"):
                    if key in e:
                        self.assertEqual(m[key], e[key])
                if "local_url" in e:
                    self.assertEqual(m.get("local_url"), e["local_url"])
                if "traits" in e:
                    self.assertEqual(m.get("traits"), e["traits"])
                if "telemetry" in e:
                    got = [t["name"] for t in m["telemetry"]] if "telemetry" in m else None
                    self.assertEqual(got, e["telemetry"])
                if "concurrent" in e:
                    self.assertEqual([a["name"] for a in m["actions"] if a.get("concurrent")], e["concurrent"])
                if "access" in e:
                    self.assertEqual({a["name"]: a["access"] for a in m["actions"] if "access" in a}, e["access"])
                if "access_min" in e:
                    self.assertEqual({a["name"]: a["access_min"] for a in m["actions"] if "access_min" in a}, e["access_min"])
                if "advanced" in e:
                    self.assertEqual([a["name"] for a in m["actions"] if a.get("advanced")], e["advanced"])
                if "check_action" in e:
                    self.assertEqual({a["name"]: a["check_action"] for a in m["actions"] if "check_action" in a}, e["check_action"])
                if "category" in e:
                    self.assertEqual({a["name"]: a["category"] for a in m["actions"] if "category" in a}, e["category"])
                if "mutating" in e:
                    self.assertEqual({a["name"]: a["mutating"] for a in m["actions"]}, e["mutating"])
                for name, schema in e.get("schemas", {}).items():
                    self.assertEqual(next(a for a in m["actions"] if a["name"] == name)["input_schema"], schema)

    def test_telemetry_cases(self):
        cases = json.loads((CASES / "telemetry.json").read_text())["cases"]
        for c in cases:
            with self.subTest(c["name"]):
                if not c["valid"]:
                    with self.assertRaises(rules.RuleError) as cm:
                        rules.parse_telemetry(c["message"], 1765862400.0)
                    self.assertEqual(cm.exception.code, c["code"])
                    self.assertIn(c["error"], cm.exception.message)
                    continue
                samples = rules.parse_telemetry(c["message"], 1765862400.0)
                self.assertEqual(len(samples), c["count"])
                if "values" in c:
                    self.assertEqual(samples[0][1], c["values"])


ES = {"name": "emergency_stop", "description": "Outputs off.", "input_schema": {"type": "object"}, "mutating": True}


class FindingsTest(unittest.TestCase):
    def sev(self, manifest):
        _, findings = rules.validate_manifest(manifest)
        return findings

    def test_clean_manifest_has_no_findings(self):
        m = {"vendor": "ACME", "model": "X", "kind": "generic", "description": "a device", "actions": [ES]}
        self.assertEqual(self.sev(m), [])

    def test_emergency_stop_must_be_mutating(self):
        f = self.sev({"description": "d", "actions": [dict(ES, mutating=False)]})
        self.assertIn("fail", [s for s, _ in f])

    def test_notes(self):
        m = {
            "description": "d",
            "traits": ["power_output/1", "Bad"],
            "actions": [
                ES,
                {"name": "a", "mutating": True, "access": "admin", "input_schema": {"type": "object", "required": ["x"]}},
                {"name": "b", "description": "b", "input_schema": {"type": "object", "properties": {"v": {"type": "float", "ui": {"widget": "slider"}}}}},
            ],
        }
        text = " | ".join(t for s, t in self.sev(m) if s == "note")
        for part in ("Bad", "unknown access", "no description", "not in properties", "mutating is missing", '"float"', "slider"):
            self.assertIn(part, text)

    def test_lone_surrogates_are_measured_like_the_hub(self):
        m = json.loads('{"vendor": "\\ud800", "description": "x\\udfff", "actions": [{"name": "emergency_stop", "mutating": true, "description": "d"}]}')
        manifest, _ = rules.validate_manifest(m)
        self.assertEqual(manifest["vendor"], "\ud800")
        self.assertEqual(rules._json_size({"a": "\ud800"}), len('{"a":"\\ud800"}'))  # JSON.stringify escapes it
        self.assertEqual(rules.check_event({"name": "e", "data": {"m": "\udc00"}}), [])

    def test_huge_integers_are_not_finite(self):
        big = 10**400  # JSON.parse in the hub makes this Infinity
        with self.assertRaises(rules.RuleError):
            rules.parse_telemetry({"type": "telemetry", "values": {"a": big}}, 0)
        with self.assertRaises(rules.RuleError):
            rules.parse_telemetry({"type": "telemetry", "samples": [{"t": big, "values": {"a": 1}}]}, 0)
        self.assertFalse(rules.is_finite_number(big))
        self.assertTrue(rules.is_finite_number(10**300))
        p = Pending("r1", "x", 4)
        p.on_response(0, {"type": "response", "id": "r1", "ok": True, "chunks": big, "content": [{"type": "text", "chunked": True}]})
        self.assertTrue(any("chunks" in text for _, text in p.findings))

    def test_content_and_events(self):
        self.assertEqual(rules.check_content([{"type": "text", "text": "x"}, {"type": "json", "data": 1}, {"type": "image", "mime_type": "image/png", "data": "iVBORw=="}]), [])
        bad = rules.check_content([{"type": "text"}, {"type": "image", "data": "%%%"}, {"type": "video"}])
        self.assertEqual([s for s, _ in bad], ["fail", "fail", "note", "fail"])
        self.assertEqual(rules.check_event({"name": "x", "level": "warning", "data": {}}), [])
        self.assertEqual(rules.check_event({"data": 1})[0][0], "fail")
        self.assertEqual(rules.check_event({"name": "x", "level": "critical"})[0][0], "note")


class ChunkLimitTest(unittest.IsolatedAsyncioTestCase):
    async def test_reassembled_size_is_limited_like_the_hub(self):
        old = rules.MAX_REASSEMBLED_BYTES
        rules.MAX_REASSEMBLED_BYTES = 4096
        try:
            p = Pending("r1", "x", 2048)
            p.on_response(0, {"type": "response", "id": "r1", "ok": True, "chunks": 3, "content": [{"type": "text", "chunked": True}]})
            for seq in range(3):
                p.on_chunk(0, {"type": "chunk", "id": "r1", "seq": seq, "data_b64": base64.b64encode(b"a" * 2048).decode()})
            self.assertTrue(p.done.is_set())
            self.assertTrue(any(sev == "fail" and "MiB" in text for sev, text in p.findings), p.findings)
            q = Pending("r2", "x", 2048)
            q.on_response(0, {"type": "response", "id": "r2", "ok": True, "chunks": 5, "content": [{"type": "text", "chunked": True}]})
            self.assertTrue(any("invalid 'chunks' count" in text for _, text in q.findings), q.findings)
        finally:
            rules.MAX_REASSEMBLED_BYTES = old


def statuses(report):
    out: dict[str, set] = {}
    for c in report.checks:
        out.setdefault(c.status, set()).add(c.name)
    return out


class ConformRunTest(unittest.IsolatedAsyncioTestCase):
    """Full runs of the tool on a local port (quick mode, short intervals)."""

    def tool(self, **kw):
        lines = []
        opts = dict(host="127.0.0.1", port=0, quick=True, ping_interval_s=0.5, telemetry_interval_s=0.5, action_timeout_s=3, reply_timeout_s=1.5, wait_s=10, out=lines.append)
        opts.update(kw)
        t = Conformance(**opts)
        t.lines = lines
        return t

    async def run_with_agent(self, tool, device: dict, key_in_hello=False):
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        cfg = config.from_dict({"hub": {"url": f"ws://127.0.0.1:{tool.port}", "key_in_hello": key_in_hello}, "device": [dict(device, key=KEY)]})
        dev = cfg.devices[0]
        drv = create_driver(dev.driver, dev.id, dev.raw)
        await drv.start()
        link = DeviceLink(cfg, dev, drv)
        lt = asyncio.ensure_future(link.run())
        try:
            report = await asyncio.wait_for(task, 60)
        finally:
            await link.stop()
            await asyncio.wait_for(lt, 5)
            await drv.close()
        return report

    async def test_simulated_power_supply_passes(self):
        tool = self.tool()
        report = await self.run_with_agent(tool, {"id": "psu-sim", "driver": "sim_psu"})
        st = statuses(report)
        self.assertFalse(report.failed, "\n".join(tool.lines))
        self.assertNotIn("note", st, "\n".join(tool.lines))
        for name in ("connect: manifest", "emergency stop", "telemetry", "reconnect", "telemetry: older hub", "keepalive: device pings", "cancel"):
            self.assertIn(name, st["pass"], name)

    async def test_simulated_charger_follows_the_job_traits(self):
        tool = self.tool()
        report = await self.run_with_agent(tool, {"id": "charger-sim", "driver": "sim_charger", "options": {"charge_s": 1, "step_s": 0.05}})
        st = statuses(report)
        self.assertFalse(report.failed, "\n".join(tool.lines))
        self.assertNotIn("note", st, "\n".join(tool.lines))
        for name in ("trait battery_charger/1", "trait sequencer/1", "trait recorder/1"):
            self.assertIn(name, st["pass"], name)

    def test_what_a_job_trait_misses_is_named(self):
        m = create_driver("sim_charger", "c", {"options": {}}).manifest()
        m, _ = rules.validate_manifest(m)
        tool = self.tool()
        self.assertEqual(tool._job_findings("battery_charger/1", m), [])
        m["actions"] = [a for a in m["actions"] if a["name"] != "check_charge"]
        start = next(a for a in m["actions"] if a["name"] == "start_charge")
        start.pop("check_action")
        start.pop("access")
        answer = Pending("r1", "get_charge_status", 49152)
        answer.on_response(0, {"ok": True, "content": [{"type": "json", "data": {"active": True, "text": "", "soc": 45}}]})
        tool._answers = {"get_charge_status": answer}
        said = " / ".join(f"{k}: {t}" for k, t in tool._job_findings("battery_charger/1", m))
        for part in ("fail: battery_charger/1 needs the action 'check_charge'", "note: 'start_charge' does not name", "note: start_charge has access", "share from 0 to 1, not 45"):
            self.assertIn(part, said)

    async def test_simulated_scope_passes_with_chunks(self):
        sim = FakeRigol(seed=3)
        port = await sim.start()
        try:
            tool = self.tool(max_frame_bytes=65536, chunk_bytes=16384)
            report = await self.run_with_agent(tool, {"id": "scope-sim", "driver": "rigol_mho", "host": "127.0.0.1", "port": port}, key_in_hello=True)
        finally:
            await sim.stop()
        st = statuses(report)
        self.assertFalse(report.failed, "\n".join(tool.lines))
        for name in ("large answers", "request: screenshot", "request: scpi"):
            self.assertIn(name, st["pass"], "\n".join(tool.lines))
        # measure changes the scope's display (it is mutating), and the tool calls no mutating action
        self.assertIn("request: missing argument", st.get("skip", set()), "\n".join(tool.lines))
        self.assertTrue(any("key in the hello" in c.detail for c in report.checks))

    async def test_refused_manifest_ends_the_run(self):
        tool = self.tool()
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        async with connect(f"ws://127.0.0.1:{tool.port}/device/connect", additional_headers={"Authorization": f"Bearer {KEY}"}, proxy=None) as ws:
            await ws.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "bad", "manifest": {"actions": []}}))
            with self.assertRaises(ConnectionClosed):
                await asyncio.wait_for(ws.recv(), 5)
            self.assertEqual(ws.close_code, 4400)
        report = await asyncio.wait_for(task, 10)
        self.assertEqual([(c.status, c.name) for c in report.checks if c.status == "fail"], [("fail", "connect: manifest")])

    async def hello_run(self, hello: dict, headers: dict) -> tuple:
        tool = self.tool()
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        async with connect(f"ws://127.0.0.1:{tool.port}/device/connect", additional_headers=headers, proxy=None) as ws:
            await ws.send(json.dumps(hello))
            first = json.loads(await asyncio.wait_for(ws.recv(), 5)) if hello.get("protocol") is not True else None
            await ws.close()
        tool._tested_id = None
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        return tool, first

    async def test_hello_like_the_hub(self):
        manifest = {"description": "d", "actions": [ES]}
        # "bearer" in any case is accepted, as by the hub
        tool, first = await self.hello_run({"type": "hello", "protocol": 1, "device_id": "lower", "agent_version": "t/1", "manifest": manifest}, {"Authorization": f"bearer  {KEY}"})
        self.assertEqual(first["type"], "welcome")
        self.assertTrue(any(c.name == "connect: hello" and c.status == "pass" for c in tool.report.checks), "\n".join(tool.lines))
        # protocol true is not 1
        tool, _ = await self.hello_run({"type": "hello", "protocol": True, "device_id": "boolproto", "manifest": manifest}, {"Authorization": f"Bearer {KEY}"})
        self.assertTrue(any(c.name == "connect: hello" and c.status == "fail" and "protocol" in c.detail for c in tool.report.checks), "\n".join(tool.lines))

    async def test_key_rules_like_the_hub(self):
        manifest = {"description": "d", "actions": [ES]}
        hello = {"type": "hello", "protocol": 1, "device_id": "dev1", "agent_version": "t/1", "manifest": manifest}
        cases = [
            ({"Authorization": "Basic abc"}, dict(hello, key=KEY), "", "not 'Bearer <key>'"),       # no fallback to hello
            ({"Authorization": f"Bearer {KEY}"}, hello, "?device_id=other", "names device 'other'"),
            ({}, dict(hello, key=KEY), "?device_id=Bad!", "not valid"),
            ({}, dict(hello, key=KEY), "", "must name the device"),
        ]
        for headers, h, query, part in cases:
            tool = self.tool()
            task = asyncio.ensure_future(tool.run())
            await asyncio.wait_for(tool.listening.wait(), 5)
            async with connect(f"ws://127.0.0.1:{tool.port}/device/connect{query}", additional_headers=headers, proxy=None) as ws:
                await ws.send(json.dumps(h))
                with self.assertRaises(ConnectionClosed):
                    await asyncio.wait_for(ws.recv(), 5)
            report = await asyncio.wait_for(task, 10)
            fails = [c.detail for c in report.checks if c.status == "fail"]
            self.assertTrue(any(part in d for d in fails), (part, fails))

    def test_strict_json_and_null_chunks(self):
        from benchlink_agent.conform import loads
        from benchlink_agent import protocol
        for bad in ('{"v": NaN}', '{"v": Infinity}', '[-Infinity]'):
            with self.assertRaises(ValueError):
                loads(bad)
        # the agent never sends them: non-finite numbers become null
        self.assertEqual(protocol.dumps({"a": float("nan"), "b": [1.5, float("inf")], "c": {"d": -float("inf")}}), '{"a":null,"b":[1.5,null],"c":{"d":null}}')
        frames = protocol.response_frames("r1", True, [{"type": "json", "data": {"x": [float("nan")] * 5000}}], chunk_bytes=4096, max_frame_bytes=8192)
        self.assertGreater(len(frames), 2)
        payload = b"".join(base64.b64decode(loads(f)["data_b64"]) for f in frames[1:])
        self.assertEqual(loads(payload.decode())["x"][:2], [None, None])
        p = Pending("r1", "x", 4)
        p.on_response(0, {"type": "response", "id": "r1", "ok": True, "chunks": None, "content": []})
        self.assertTrue(any(sev == "fail" and "chunks" in text for sev, text in p.findings), p.findings)

    def test_integral_float_chunk_count_is_fine(self):
        p = Pending("r1", "x", 4)
        p.on_response(0, {"type": "response", "id": "r1", "ok": True, "chunks": 2.0, "content": [{"type": "text", "chunked": True}]})
        p.on_chunk(0, {"type": "chunk", "id": "r1", "seq": 0, "data_b64": base64.b64encode(b"abcd").decode()})
        p.on_chunk(0, {"type": "chunk", "id": "r1", "seq": 1.0, "data_b64": base64.b64encode(b"ef").decode()})
        self.assertEqual(p.findings, [])
        self.assertEqual(p.content[0]["text"], "abcdef")

    def test_chunk_seq_true_is_not_1(self):
        p = Pending("r1", "x", 4)
        p.on_response(0, {"type": "response", "id": "r1", "ok": True, "chunks": 2, "content": [{"type": "text", "chunked": True}]})
        p.on_chunk(0, {"type": "chunk", "id": "r1", "seq": 0, "data_b64": base64.b64encode(b"abcd").decode()})
        p.on_chunk(0, {"type": "chunk", "id": "r1", "seq": True, "data_b64": base64.b64encode(b"ef").decode()})
        self.assertTrue(any(sev == "fail" and "seq" in text for sev, text in p.findings), p.findings)

    async def test_report_survives_lone_surrogates(self):
        hello = '{"type":"hello","protocol":1,"device_id":"sur","agent_version":"t/1","manifest":{"vendor":"\\ud800","model":"m","description":"d","actions":[{"name":"emergency_stop","mutating":true,"description":"d","input_schema":{"type":"object"}}]}}'
        tool, first = await self.hello_run(json.loads(hello), {"Authorization": f"Bearer {KEY}"})
        self.assertEqual(first["type"], "welcome")
        self.assertTrue(any(c.name == "connect: manifest" and "\\ud800" in c.detail for c in tool.report.checks), "\n".join(tool.lines))

    @unittest.skipUnless(shutil.which("openssl"), "needs openssl")
    async def test_tls(self):
        tmp = tempfile.mkdtemp()
        cert, key = os.path.join(tmp, "c.pem"), os.path.join(tmp, "k.pem")
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", key, "-out", cert], check=True, capture_output=True)
        tool = self.tool(tls_cert=cert, tls_key=key)
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        self.assertTrue(any(line.strip().startswith("wss://") for line in tool.lines), tool.lines)
        ctx = ssl.create_default_context(cafile=cert)
        hello = {"type": "hello", "protocol": 1, "device_id": "tls1", "agent_version": "t/1", "manifest": {"description": "d", "actions": [ES]}}
        async with connect(f"wss://127.0.0.1:{tool.port}/device/connect", ssl=ctx, additional_headers={"Authorization": f"Bearer {KEY}"}, proxy=None) as ws:
            await ws.send(json.dumps(hello))
            self.assertEqual(json.loads(await asyncio.wait_for(ws.recv(), 5))["type"], "welcome")
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)

    async def test_oversized_hello_is_refused_like_the_hub(self):
        tool = self.tool()
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        hello = {"type": "hello", "protocol": 1, "device_id": "big", "manifest": {"description": "d", "actions": [ES]}, "padding": "x" * 300_000}
        async with connect(f"ws://127.0.0.1:{tool.port}/device/connect", additional_headers={"Authorization": f"Bearer {KEY}"}, proxy=None, max_size=None) as ws:
            await ws.send(json.dumps(hello))
            with self.assertRaises(ConnectionClosed):
                await asyncio.wait_for(ws.recv(), 5)
            self.assertEqual(ws.close_code, 4413)
        report = await asyncio.wait_for(task, 10)
        self.assertEqual([(c.status, c.name) for c in report.checks if c.status == "fail"], [("fail", "connect: hello")])

    async def test_broken_device_is_caught(self):
        tool = self.tool(quick=False)  # it retries at once after 4401, so the slow check is quick here
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        dev = asyncio.ensure_future(broken_device(tool.port))
        try:
            report = await asyncio.wait_for(task, 60)
        finally:
            dev.cancel()
            await asyncio.gather(dev, return_exceptions=True)
        st = statuses(report)
        log = "\n".join(tool.lines)
        for name in ("connect: manifest", "keepalive: hub ping", "request: unknown action", "request: read", "request: weird", "messages", "large answers"):
            self.assertIn(name, st.get("fail", set()), log)
        for name in ("unknown message type", "keepalive: ping format", "telemetry", "reconnect", "telemetry: older hub", "reconnect after 4401"):
            self.assertIn(name, st.get("note", set()), log)
        self.assertTrue(any(c.status == "fail" and "twice" in c.name + c.detail and "second response" in c.detail for c in report.checks), log)
        self.assertIn("messages: after reconnecting", st.get("fail", set()), log)  # its binary frame, again

    async def test_device_that_needs_features_fails_with_an_older_hub(self):
        tool = self.tool()
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        dev = asyncio.ensure_future(broken_device(tool.port, close_without_features=True))
        try:
            report = await asyncio.wait_for(task, 60)
        finally:
            dev.cancel()
            await asyncio.gather(dev, return_exceptions=True)
        self.assertIn("telemetry: older hub", statuses(report).get("fail", set()), "\n".join(tool.lines))


    async def test_device_that_drops_the_connection_gets_a_report(self):
        tool = self.tool()
        task = asyncio.ensure_future(tool.run())
        await asyncio.wait_for(tool.listening.wait(), 5)
        manifest = {"description": "d", "actions": [ES]}
        async with connect(f"ws://127.0.0.1:{tool.port}/device/connect", additional_headers={"Authorization": f"Bearer {KEY}"}, proxy=None) as ws:
            await ws.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "dropper", "agent_version": "x/1", "manifest": manifest}))
            await ws.recv()  # welcome
            await ws.recv()  # the hub's ping: hang up instead of answering
        report = await asyncio.wait_for(task, 30)
        self.assertIn("connection", statuses(report).get("fail", set()), "\n".join(tool.lines))


async def broken_device(port: int, close_without_features: bool = False) -> None:
    """A device that gets many things wrong, to see the tool catch them."""
    manifest = {
        "vendor": "ACME", "model": "Broken", "kind": "generic", "description": "breaks rules",
        "actions": [
            {"name": "read", "description": "read something", "input_schema": {"type": "object"}, "mutating": False},
            {"name": "weird", "description": "answers oddly", "input_schema": {"type": "object"}, "mutating": False},
            {"name": "twice", "description": "answers twice", "input_schema": {"type": "object"}, "mutating": False},
            dict(ES, mutating=False),  # must be true
        ],
    }
    while True:
        try:
            async with connect(f"ws://127.0.0.1:{port}/device/connect", additional_headers={"Authorization": f"Bearer {KEY}"}, proxy=None) as ws:
                await ws.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "broken", "agent_version": "broken/1", "manifest": manifest}))
                welcome = json.loads(await ws.recv())
                if close_without_features and "features" not in welcome:
                    await ws.close()  # wrongly requires an optional field
                    continue
                await ws.send(b"\x00binary")  # only text frames are allowed

                async def chatter():
                    while True:
                        await ws.send(json.dumps({"type": "ping", "n": 1}))  # not byte-exact
                        await ws.send(json.dumps({"type": "telemetry", "values": {"v": 1}}))  # also without features
                        await asyncio.sleep(0.2)

                side = asyncio.ensure_future(chatter())
                try:
                    async for frame in ws:
                        msg = json.loads(frame)
                        if msg["type"] != "request":
                            continue  # no pong, no error for unknown types
                        if msg["action"] == "emergency_stop":
                            await ws.send(json.dumps({"type": "response", "id": msg["id"], "ok": True, "content": [{"type": "text", "text": "off"}]}))
                        elif msg["action"] == "read":
                            data = base64.b64encode(b"x" * 10).decode()
                            await ws.send(json.dumps({"type": "response", "id": msg["id"], "ok": True, "chunks": 2, "content": [{"type": "text", "chunked": True}]}))
                            await ws.send(json.dumps({"type": "chunk", "id": msg["id"], "seq": 1, "data_b64": data}))  # out of order
                        elif msg["action"] == "twice":
                            for _ in range(2):
                                await ws.send(json.dumps({"type": "response", "id": msg["id"], "ok": True, "content": []}))
                        elif msg["action"] == "weird":
                            await ws.send(json.dumps({"type": "response", "id": [1], "ok": True}))  # id is not a string
                            await ws.send(json.dumps({"type": "response", "id": msg["id"], "ok": True, "content": 7}))
                        # unknown actions: no answer at all
                finally:
                    side.cancel()
                    assert welcome["type"] == "welcome"
        except (OSError, ConnectionClosed):
            pass
        await asyncio.sleep(0.05)  # reconnects without backoff


if __name__ == "__main__":
    unittest.main()
