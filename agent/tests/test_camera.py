"""The camera driver (trait camera/1): backends, picture sizes, finding cameras."""

import asyncio
import base64
import shutil
import sys
import time
import unittest

from benchlink_agent.drivers import ActionError, create_driver
from benchlink_agent.drivers import camera as cam
from benchlink_agent.drivers.base import action


def run(coro):
    return asyncio.run(coro)


def picture(content):
    img = next(c for c in content if c["type"] == "image")
    meta = next(c["data"] for c in content if c["type"] == "json")
    return base64.b64decode(img["data"]), img["mime_type"], meta


class ManifestTest(unittest.TestCase):
    def test_trait_and_picture_mode(self):
        m = create_driver("camera", "cam1", {"options": {"backend": "sim"}}).manifest()
        self.assertEqual(m["traits"], ["camera/1"])
        acts = {a["name"]: a for a in m["actions"]}
        self.assertEqual(acts["capture"]["access"], "explicit")
        self.assertEqual(acts["capture"]["access_min"], "normal")
        self.assertFalse(acts["capture"]["mutating"])
        self.assertIn("get_info", acts)

    def test_several_cameras_are_listed(self):
        d = create_driver("camera", "cam1", {"options": {"backend": "sim", "cameras": {"front": "A", "desk": "B"}}})
        props = d.manifest()["actions"][0]["input_schema"]["properties"]
        self.assertEqual(props["camera"]["enum"], ["front", "desk"])
        self.assertEqual(picture(run(d.handle("capture", {"camera": "desk"})))[2]["camera"], "desk")
        with self.assertRaises(ActionError):
            run(d.handle("capture", {"camera": "garage"}))

    def test_access_min_must_be_looser(self):
        with self.assertRaises(ValueError):
            action("x", "x", access="explicit", access_min="dashboard")
        with self.assertRaises(ValueError):
            action("x", "x", access="normal", access_min="normal")

    def test_bad_options(self):
        with self.assertRaises(ValueError):
            create_driver("camera", "c", {"options": {"backend": "webcam"}})
        with self.assertRaises(ValueError):
            create_driver("camera", "c", {"options": {"backend": "command"}})


class SimTest(unittest.TestCase):
    def test_capture_gives_a_small_png_that_changes(self):
        d = create_driver("camera", "c", {"options": {"backend": "sim"}})
        a, mime, meta = picture(run(d.handle("capture", {})))
        b, _, _ = picture(run(d.handle("capture", {})))
        self.assertEqual(mime, "image/png")
        self.assertEqual((meta["width"], meta["height"]), (320, 200))
        self.assertLess(len(a), 50_000)
        self.assertNotEqual(a, b)
        self.assertTrue(meta["taken_at"].endswith("Z"))

    def test_delay(self):
        d = create_driver("camera", "c", {"options": {"backend": "sim"}})
        t0 = time.monotonic()
        run(d.handle("capture", {"delay_s": 0.3, "width": 64, "height": 48}))
        self.assertGreaterEqual(time.monotonic() - t0, 0.3)

    def test_only_one_side_keeps_the_default_aspect_ratio(self):
        d = create_driver("camera", "c", {"options": {"backend": "sim", "width": 1280, "height": 720}})
        asked = []

        async def take(_cam, w, h, _q):
            asked.append((w, h))
            return await orig(_cam, w, h, _q)
        orig, d._take = d._take, take
        run(d.handle("capture", {"width": 960}))
        run(d.handle("capture", {"height": 360}))
        self.assertEqual(asked, [(960, 540), (640, 360)])

    def test_arguments_are_checked(self):
        d = create_driver("camera", "c", {"options": {"backend": "sim"}})
        for bad in ({"delay_s": 60}, {"quality": 0}, {"width": 99999}, {"zoom": 2}):
            with self.assertRaises(ActionError):
                run(d.handle("capture", bad))


class CommandBackendTest(unittest.TestCase):
    def test_any_program_that_prints_a_picture(self):
        prog = "import sys, os; from benchlink_agent.drivers.camera import test_picture; sys.stdout.buffer.write(test_picture(int(os.environ['BENCHLINK_WIDTH']), 30, 1))"
        d = create_driver("camera", "c", {"options": {"backend": "command", "command": [sys.executable, "-c", prog], "width": 50}})
        _, mime, meta = picture(run(d.handle("capture", {})))
        self.assertEqual((mime, meta["width"], meta["height"]), ("image/png", 50, 30))

    def test_failures_are_reported(self):
        d = create_driver("camera", "c", {"options": {"backend": "command", "command": [sys.executable, "-c", "import sys; sys.stderr.write('no camera\\n'); sys.exit(3)"]}})
        with self.assertRaisesRegex(ActionError, "exit 3.*no camera"):
            run(d.handle("capture", {}))
        d = create_driver("camera", "c", {"options": {"backend": "command", "command": [sys.executable, "-c", "print('hello')"]}})
        with self.assertRaisesRegex(ActionError, "did not return a JPEG or PNG"):
            run(d.handle("capture", {}))
        d = create_driver("camera", "c", {"options": {"backend": "command", "command": ["no-such-program-xyz"]}})
        with self.assertRaisesRegex(ActionError, "was not found"):
            run(d.handle("capture", {}))


@unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
class FfmpegTest(unittest.TestCase):
    def test_capture_scales_and_keeps_the_aspect_ratio(self):
        real = cam.ffmpeg_input
        cam.ffmpeg_input = lambda device, platform=None: ["-f", "lavfi", "-i", "testsrc=size=1920x1080:rate=10"]
        try:
            d = create_driver("camera", "c", {"options": {"backend": "ffmpeg", "warmup_s": 0.1}})
            data, mime, meta = picture(run(d.handle("capture", {"width": 800, "height": 600, "quality": 70})))
        finally:
            cam.ffmpeg_input = real
        self.assertEqual(mime, "image/jpeg")
        self.assertEqual((meta["width"], meta["height"]), (800, 450))
        self.assertEqual(cam.image_size(data), (800, 450))


class HelpersTest(unittest.TestCase):
    def test_ffmpeg_command_per_platform(self):
        self.assertIn("video=Integrated Camera", cam.ffmpeg_command("Integrated Camera", 1280, 720, 80, 1, "win32"))
        self.assertEqual(cam.ffmpeg_input("", "linux")[-1], "/dev/video0")
        self.assertEqual(cam.ffmpeg_input("", "darwin")[:2], ["-f", "avfoundation"])

    def test_quality_mapping(self):
        self.assertEqual((cam.jpeg_qscale(100), cam.jpeg_qscale(1)), (2, 31))
        self.assertLess(cam.jpeg_qscale(90), cam.jpeg_qscale(50))

    def test_rpicam_command(self):
        c = cam.rpicam_command("rpicam-still", "1", 1280, 720, 85, 1.5)
        self.assertEqual(c[:4], ["rpicam-still", "-n", "-o", "-"])
        self.assertIn("1500", c)
        self.assertEqual(c[-2:], ["--camera", "1"])

    def test_image_size(self):
        self.assertEqual(cam.image_size(cam.test_picture(33, 21, 0)), (33, 21))
        self.assertIsNone(cam.image_size(b"not a picture"))

    def test_finding_windows_and_mac_cameras(self):
        dshow = '''[dshow @ 0000] "Integrated Camera" (video)
[dshow @ 0000]   Alternative name "@device_pnp_\\\\?\\usb#vid"
[dshow @ 0000] "Microphone (Realtek)" (audio)
[dshow @ 0000] "OBS Virtual Camera" (video)'''
        self.assertEqual(cam.parse_dshow_devices(dshow), ["Integrated Camera", "OBS Virtual Camera"])
        old = '''[dshow @ 01] DirectShow video devices (some may be both video and audio devices)
[dshow @ 01]  "USB2.0 HD UVC WebCam"
[dshow @ 01]     Alternative name "@device_pnp_x"
[dshow @ 01] DirectShow audio devices
[dshow @ 01]  "Mic"'''
        self.assertEqual(cam.parse_dshow_devices(old), ["USB2.0 HD UVC WebCam"])
        mac = '''[AVFoundation indev @ 0x1] AVFoundation video devices:
[AVFoundation indev @ 0x1] [0] FaceTime HD Camera
[AVFoundation indev @ 0x1] [1] Capture screen 0
[AVFoundation indev @ 0x1] AVFoundation audio devices:
[AVFoundation indev @ 0x1] [0] MacBook Microphone'''
        self.assertEqual(cam.parse_avfoundation_devices(mac), [("0", "FaceTime HD Camera"), ("1", "Capture screen 0")])

    def test_list_cameras_runs(self):
        self.assertIsInstance(cam.list_cameras(), list)


if __name__ == "__main__":
    unittest.main()
