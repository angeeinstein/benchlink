import io
import math
import random
import struct
import time
import unittest

from benchlink_agent import waveform
from benchlink_agent.spectrum import SpectrumError, fft, spectrum


def tones(n, dt, *parts, noise=0.0, dc=0.0, seed=1):
    """parts: (frequency, peak amplitude)"""
    rng = random.Random(seed)
    return [dc + sum(a * math.sin(2 * math.pi * f * i * dt + 0.3) for f, a in parts) + (rng.gauss(0, noise) if noise else 0.0) for i in range(n)]


class SpectrumTest(unittest.TestCase):
    def near(self, got, want, rel):
        self.assertLessEqual(abs(got - want), rel * want, f"{got} is not {want}")

    def test_fft_is_the_fourier_transform(self):
        rng = random.Random(4)
        x = [complex(rng.random(), rng.random()) for _ in range(32)]
        for k, v in enumerate(fft(x)):
            want = sum(a * complex(math.cos(-2 * math.pi * k * i / 32), math.sin(-2 * math.pi * k * i / 32)) for i, a in enumerate(x))
            self.assertAlmostEqual(abs(v - want), 0, places=9)

    def test_ripple_far_below_the_sample_rate(self):
        # a supply's output: 5 V, 20 mVpp at 97.3 kHz and its harmonic, in 200,000 points at 100 MSa/s
        dt = 1e-8
        v = tones(200_000, dt, (97_300, 0.010), (194_600, 0.003), noise=0.002, dc=5.0)
        t0 = time.monotonic()
        s = spectrum(v, dt, max_hz=1e6)
        self.assertLess(time.monotonic() - t0, 10)
        self.near(s["peaks"][0]["hz"], 97_300, 0.002)
        self.near(s["peaks"][0]["vpp_v"], 0.020, 0.03)
        self.near(s["peaks"][1]["hz"], 194_600, 0.002)
        self.near(s["peaks"][1]["rms_v"], 0.003 / math.sqrt(2), 0.05)
        self.assertEqual(len(s["peaks"]), 2, s["peaks"])
        self.assertLess(s["resolution_hz"], 1300)

    def test_amplitude_between_two_lines_and_at_the_end_of_the_range(self):
        dt = 1e-6
        for f in (10_000, 10_037, 10_050, 99_000):
            s = spectrum(tones(10_000, dt, (f, 1.0)), dt, max_hz=100_000)
            self.near(s["peaks"][0]["hz"], f, 0.001)
            self.near(s["peaks"][0]["vpp_v"], 2.0, 0.01)

    def test_what_is_above_the_range_does_not_fold_into_it(self):
        dt = 1e-8
        v = tones(100_000, dt, (50_000, 0.001), (3_170_000, 1.0))
        s = spectrum(v, dt, max_hz=400_000)
        self.near(s["peaks"][0]["hz"], 50_000, 0.01)
        self.assertLess(s["rms_v"], 0.0012)

    def test_side_lobes_are_no_frequencies(self):
        for n, f in ((3000, 20_123), (3000, 5123), (5000, 320_123), (4096, 20_123)):
            found = spectrum(tones(n, 1e-6, (f, 1.0), dc=2.0), 1e-6, peaks=30)["peaks"]
            self.assertEqual([round(p["hz"] / f, 2) for p in found], [1.0], found)

    def test_hum_and_drift_below_the_range_are_no_ripple(self):
        dt, n = 1e-8, 200_000  # 2 ms
        for low in ((1000, 0.05), (100, 0.05), (730, 0.05), (1300, 0.02), (50, 0.5)):
            v = tones(n, dt, (100_000, 0.001), low, noise=0.0002, dc=5.0)
            self.assertEqual([round(p["hz"], -2) for p in spectrum(v, dt, max_hz=1e6)["peaks"]], [100_000], low)
        ramp = [a + 0.2 * i / n for i, a in enumerate(tones(n, dt, (100_000, 0.001), dc=5.0))]
        found = spectrum(ramp, dt, max_hz=1e6)["peaks"]
        self.assertEqual([round(p["hz"], -2) for p in found], [100_000])
        self.near(found[0]["vpp_v"], 0.002, 0.02)

    def test_at_the_ends_of_the_range(self):
        dt = 1e-8
        for f, ends in ((100_000, {"min_hz": 100_000, "max_hz": 1e6}), (1_000_000, {"max_hz": 1e6}), (999_900, {"max_hz": 1e6})):
            found = spectrum(tones(200_000, dt, (f, 0.01)), dt, **ends)["peaks"]
            self.assertEqual(len(found), 1, (f, found))
            self.near(found[0]["hz"], f, 0.001)
            self.near(found[0]["vpp_v"], 0.02, 0.02)
        for f, ends in ((90_000, {"min_hz": 100_000, "max_hz": 1e6}), (1_010_000, {"max_hz": 1e6})):
            self.assertEqual(spectrum(tones(200_000, dt, (f, 0.01)), dt, **ends)["peaks"], [])

    def test_coloured_noise_has_no_peaks(self):
        dt = 1e-9
        for seed in range(4):
            rng, y, slow = random.Random(seed), [], 0.0
            for _ in range(100_000):  # noise through a low pass of some MHz, as with the bandwidth limit
                slow += 0.03 * (rng.gauss(0, 0.01) - slow)
                y.append(slow)
            s = spectrum(y, dt)
            self.assertEqual(s["peaks"], [], seed)
            self.assertGreater(s["floor_v"], 0.3 * max(s["curve"]["rms_v"]))

    def test_two_frequencies_apart_by_the_resolution(self):
        s = spectrum(tones(10_000, 1e-6, (20_000, 1.0)), 1e-6, max_hz=100_000)
        for f in (20_000, 20_037, 20_061):
            got = spectrum([a + b for a, b in zip(tones(10_000, 1e-6, (f, 1.0)), tones(10_000, 1e-6, (f + s["resolution_hz"], 1.0)))], 1e-6, max_hz=100_000)
            self.assertEqual(len(got["peaks"]), 2, got["peaks"])

    def test_noise_and_a_constant_have_no_peaks(self):
        for seed in range(12):
            s = spectrum(tones(20_000, 1e-6, noise=0.01, seed=seed), 1e-6, max_hz=(None, 40_000)[seed % 2])
            self.assertEqual(s["peaks"], [], seed)
        s = spectrum(tones(20_000, 1e-6, noise=0.01), 1e-6)
        self.near(s["rms_v"], 0.01, 0.1)
        s = spectrum([1.25] * 5000, 1e-6)
        self.assertEqual((s["peaks"], s["rms_v"], s["floor_v"]), ([], 0, 0))

    def test_a_long_record_without_max_hz_is_averaged(self):
        s = spectrum(tones(150_000, 1e-6, (200_000, 1.0), noise=0.1), 1e-6, max_points=50)
        self.assertGreater(s["averages"], 1)
        self.near(s["peaks"][0]["hz"], 200_000, 0.0005)
        self.near(s["peaks"][0]["vpp_v"], 2.0, 0.02)
        self.assertEqual(len(s["curve"]["rms_v"]), 50)
        c = s["curve"]
        top = max(range(50), key=lambda i: c["rms_v"][i])
        self.assertLess(abs(c["from_hz"] + (top + 0.5) * c["step_hz"] - 200_000), c["step_hz"])

    def test_refusals_say_what_to_do(self):
        with self.assertRaisesRegex(SpectrumError, "slower timebase"):
            spectrum([0.0, 1.0] * 2000, 1e-9, max_hz=100_000)  # 4 us at 1 GSa/s
        with self.assertRaisesRegex(SpectrumError, "at least 64"):
            spectrum([0.0] * 10, 1e-6)
        with self.assertRaisesRegex(SpectrumError, "min_hz"):
            spectrum([0.0] * 1000, 1e-6, min_hz=5e5)
        with self.assertRaisesRegex(SpectrumError, "time step"):
            spectrum([0.0] * 1000, 0.0)
        with self.assertRaisesRegex(SpectrumError, "Widen"):
            spectrum([0.0] * 1000, 1e-6, min_hz=99_999, max_hz=100_000)


class FileTest(unittest.TestCase):
    def test_csv_says_how_many_points_it_has(self):
        pre = waveform.Preamble(1, 2, 50, 1, 1e-6, 0.0, 0, 1e-4, 0, 32768)
        volts = [0.5] * 50
        whole, n = waveform.csv_points(volts, pre, 10_000)
        self.assertEqual((n, whole.count("\n")), (50, 51))
        cut, n = waveform.csv_points(volts, pre, len(whole) - 1)  # only the last one does not fit
        self.assertEqual(n, 49)
        self.assertIn("49 of 50", cut)

    def test_npy(self):
        data = waveform.to_npy([0.5, -1.25, 3.0])
        self.assertEqual(data[:8], b"\x93NUMPY\x01\x00")
        size = struct.unpack("<H", data[8:10])[0]
        self.assertEqual((10 + size) % 64, 0)
        self.assertEqual(eval(data[10:10 + size]), {"descr": "<f4", "fortran_order": False, "shape": (3,)})
        self.assertEqual(struct.unpack("<3f", data[10 + size:]), (0.5, -1.25, 3.0))
        try:
            import numpy
        except ImportError:
            return
        self.assertEqual(list(numpy.load(io.BytesIO(data))), [0.5, -1.25, 3.0])


if __name__ == "__main__":
    unittest.main()
