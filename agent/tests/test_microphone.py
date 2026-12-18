"""Simulated microphone, and audio content through the protocol helpers and the device test tool's rules."""

import asyncio
import base64
import unittest

from benchlink_agent import protocol, rules
from benchlink_agent.drivers import create_driver


def mic(**options):
    return create_driver("sim_microphone", "mic-sim", {"options": options})


class SimMicrophoneTest(unittest.TestCase):
    def test_record_audio_is_explicit_like_a_camera_picture(self):
        acts = {a["name"]: a for a in mic().manifest()["actions"]}
        self.assertEqual((acts["record_audio"]["access"], acts["record_audio"]["access_min"]), ("explicit", "normal"))
        self.assertIn("audio/1", mic().manifest()["traits"])

    def test_recording_is_a_wav_with_a_summary(self):
        out = asyncio.run(mic().handle("record_audio", {"seconds": 1}))
        self.assertEqual([c["type"] for c in out], ["audio", "json"])
        data = base64.b64decode(out[0]["data"])
        self.assertEqual((data[:4], data[8:12], out[0]["mime_type"]), (b"RIFF", b"WAVE", "audio/wav"))
        self.assertEqual(len(data), 44 + 2 * 16000)
        s = out[1]["data"]
        self.assertEqual((s["duration_s"], s["sample_rate"], s["loudest"][0]["hz"]), (1.0, 16000, 1000))
        self.assertEqual([t["start_s"] for t in s["tones"]], [0.0, 0.5])
        out = asyncio.run(mic().handle("record_audio", {"seconds": 0.5, "audio": False, "sample_rate": 8000}))
        self.assertEqual([c["type"] for c in out], ["json"])

    def test_audio_is_chunked_like_an_image(self):
        item = protocol.audio(b"\x01\x02" * 200_000)
        frames = protocol.response_frames("r1", True, [item, protocol.text("x")], chunk_bytes=49152, max_frame_bytes=262144)
        self.assertGreater(len(frames), 2)
        msgs = [protocol.parse(f) for f in frames]
        content = protocol.reassemble(msgs[0], msgs[1:])["content"]
        self.assertEqual(base64.b64decode(content[0]["data"]), b"\x01\x02" * 200_000)
        self.assertEqual(content[0]["type"], "audio")

    def test_the_rules_know_audio(self):
        ok = rules.check_content([protocol.audio(b"RIFF")])
        self.assertFalse([f for f in ok if f[0] == "fail"], ok)
        bad = rules.check_content([{"type": "audio", "mime_type": "audio/x-unknown", "data": "AAAA"}])
        self.assertTrue([f for f in bad if f[0] == "fail"], bad)


if __name__ == "__main__":
    unittest.main()
