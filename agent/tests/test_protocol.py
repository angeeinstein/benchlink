import base64
import json
import os
import unittest

from benchlink_agent import protocol


class MessagesTest(unittest.TestCase):
    def test_hello_round_trip(self):
        msg = protocol.hello("mho934", "benchlink-agent/0.1.0", {"actions": []})
        frame = protocol.dumps(msg)
        back = protocol.parse(frame)
        self.assertEqual(back["type"], "hello")
        self.assertEqual(back["protocol"], 1)
        self.assertNotIn("key", back)
        self.assertIn("key", protocol.hello("x", "v", {}, key="k"))

    def test_ping_frame_is_exact(self):
        # the hub's auto-response matches this string byte for byte
        self.assertEqual(protocol.PING_FRAME, '{"type":"ping"}')
        self.assertEqual(protocol.PONG_FRAME, '{"type":"pong"}')

    def test_parse_rejects(self):
        for bad in ["[]", "1", '{"x":1}', '{"type":3}', "not json"]:
            with self.assertRaises(ValueError):
                protocol.parse(bad)
        with self.assertRaises(ValueError):
            protocol.parse(b'{"type":"ping"}')

    def test_unknown_fields_survive(self):
        self.assertEqual(protocol.parse('{"type":"request","future":1}')["future"], 1)


class ChunkingTest(unittest.TestCase):
    def test_small_response_single_frame(self):
        frames = protocol.response_frames("r1", True, [protocol.text("hi")])
        self.assertEqual(len(frames), 1)
        self.assertEqual(json.loads(frames[0])["content"][0]["text"], "hi")

    def test_image_is_chunked_and_reassembled(self):
        png = b"\x89PNG\r\n\x1a\n" + os.urandom(250_000)
        content = [protocol.text("caption"), protocol.image(png)]
        frames = protocol.response_frames("r2", True, content, chunk_bytes=49152, max_frame_bytes=262144)
        head = json.loads(frames[0])
        self.assertEqual(head["chunks"], 6)
        self.assertEqual(len(frames), 7)
        self.assertTrue(head["content"][1]["chunked"])
        self.assertNotIn("data", head["content"][1])
        chunks = [json.loads(f) for f in frames[1:]]
        for i, c in enumerate(chunks):
            self.assertEqual(c["seq"], i)
            raw = base64.b64decode(c["data_b64"])
            if i < len(chunks) - 1:
                self.assertEqual(len(raw), 49152)
        for f in frames:
            self.assertLessEqual(len(f.encode()), 262144)
        back = protocol.reassemble(head, list(reversed(chunks)))
        self.assertEqual(base64.b64decode(back["content"][1]["data"]), png)
        self.assertEqual(back["content"][0]["text"], "caption")
        self.assertNotIn("chunks", back)

    def test_text_and_json_chunking(self):
        big_text = "x" * 400_000
        frames = protocol.response_frames("r3", True, [protocol.text(big_text)])
        head, chunks = json.loads(frames[0]), [json.loads(f) for f in frames[1:]]
        self.assertEqual(protocol.reassemble(head, chunks)["content"][0]["text"], big_text)
        data = {"v": list(range(60000))}
        frames = protocol.response_frames("r4", True, [protocol.json_content(data)])
        head, chunks = json.loads(frames[0]), [json.loads(f) for f in frames[1:]]
        self.assertEqual(protocol.reassemble(head, chunks)["content"][0]["data"], data)

    def test_missing_chunk_detected(self):
        frames = protocol.response_frames("r5", True, [protocol.text("y" * 300_000)])
        head, chunks = json.loads(frames[0]), [json.loads(f) for f in frames[1:]]
        with self.assertRaises(ValueError):
            protocol.reassemble(head, chunks[:-1])


class ValidateArgsTest(unittest.TestCase):
    schema = {
        "type": "object",
        "properties": {
            "channel": {"type": "string", "enum": ["CHAN1", "CHAN2"], "default": "CHAN1"},
            "points": {"type": "integer", "minimum": 1, "maximum": 1000},
            "flag": {"type": "boolean"},
        },
        "required": [],
        "additionalProperties": False,
    }

    def test_defaults_and_case(self):
        self.assertEqual(protocol.validate_args({}, self.schema), {"channel": "CHAN1"})
        self.assertEqual(protocol.validate_args({"channel": "chan2"}, self.schema)["channel"], "CHAN2")
        self.assertEqual(protocol.validate_args({"points": 5.0}, self.schema)["points"], 5)

    def test_errors(self):
        for bad in [{"channel": "CHAN9"}, {"points": 0}, {"points": "5"}, {"points": True}, {"zzz": 1}, []]:
            with self.assertRaises(ValueError, msg=bad):
                protocol.validate_args(bad, self.schema)
        with self.assertRaises(ValueError):
            protocol.validate_args({}, {"type": "object", "properties": {"a": {}}, "required": ["a"]})


class BackoffTest(unittest.TestCase):
    def test_growth_and_cap(self):
        self.assertAlmostEqual(protocol.backoff_delay(0, rng=lambda: 1.0), 1.0)
        self.assertAlmostEqual(protocol.backoff_delay(3, rng=lambda: 1.0), 8.0)
        self.assertAlmostEqual(protocol.backoff_delay(20, rng=lambda: 1.0), 60.0)
        self.assertAlmostEqual(protocol.backoff_delay(3, rng=lambda: 0.0), 4.0)

    def test_slow_retry_codes(self):
        for code in (4401, 4403, 4409):
            self.assertEqual(protocol.backoff_delay(0, code), 60.0)


if __name__ == "__main__":
    unittest.main()
