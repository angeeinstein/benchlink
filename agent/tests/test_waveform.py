import math
import struct
import unittest

from benchlink_agent import waveform


class PreambleTest(unittest.TestCase):
    def test_measured_mho934_preamble(self):
        pre = waveform.parse_preamble("2,0,1000,1,2.000000E-11,6.800000E-8,0.000000,6.6667E-05,-7500,32768\n")
        self.assertEqual(pre.format_name, "ASC")
        self.assertEqual(pre.mode_name, "NORM")
        self.assertEqual(pre.points, 1000)
        self.assertAlmostEqual(pre.xincrement, 2e-11)
        self.assertAlmostEqual(pre.yincrement * 7500, 0.5, places=3)  # 0.5 V/div
        # centre of screen (raw = yreference) shows -offset = +0.5 V
        v = waveform.raw_to_volts([32768], pre)[0]
        self.assertAlmostEqual(v, 0.5, places=3)

    def test_guide_example(self):
        pre = waveform.parse_preamble("0,0,1000,1,1.000000E-8,-5.000000E-6,0.000000E-12,4.000000E-03,0,128")
        self.assertEqual(pre.format_name, "BYTE")
        # example from the guide: 0x8E with yorigin 0, yref 128
        self.assertAlmostEqual(waveform.raw_to_volts([0x8E], pre)[0], (0x8E - 128) * 0.004)

    def test_bad_preamble(self):
        with self.assertRaises(ValueError):
            waveform.parse_preamble("1,2,3")
        with self.assertRaises(ValueError):
            waveform.parse_preamble("a,b,c,d,e,f,g,h,i,j")


class ConversionTest(unittest.TestCase):
    def pre(self, scale=1.0, offset=0.0):
        yinc = scale / 7500
        return waveform.Preamble(1, 0, 1000, 1, 1e-6, -5e-4, 0, yinc, round(offset / yinc), 32768)

    def test_round_trip_word(self):
        pre = self.pre(scale=0.5, offset=-1.0)
        volts_in = [-0.3, 0.0, 1.0, 1.9]
        raw = [round(v / pre.yincrement + pre.yorigin + pre.yreference) for v in volts_in]
        data = struct.pack(f"<{len(raw)}H", *raw)
        out = waveform.raw_to_volts(waveform.decode_raw(data, "WORD", "little"), pre)
        for a, b in zip(volts_in, out):
            self.assertAlmostEqual(a, b, delta=pre.yincrement)

    def test_byteorder_matters(self):
        data = struct.pack("<H", 0x1234)
        self.assertEqual(waveform.decode_raw(data, "WORD", "little")[0], 0x1234)
        self.assertEqual(waveform.decode_raw(data, "WORD", "big")[0], 0x3412)

    def test_ascii(self):
        self.assertEqual(list(waveform.parse_ascii("+1.0E-1,-2.5E+0,3\n")), [0.1, -2.5, 3.0])

    def test_time_axis(self):
        pre = self.pre()
        self.assertAlmostEqual(waveform.time_of(0, pre), -5e-4)
        self.assertAlmostEqual(waveform.time_of(10, pre, start_index=90), -5e-4 + 100e-6)


class SummaryTest(unittest.TestCase):
    def square(self, n=5000, xinc=1e-6, f=1000.0, lo=0.0, hi=3.0):
        return [hi if (i * xinc * f) % 1 < 0.5 else lo for i in range(n)], xinc

    def test_summary_square(self):
        volts, xinc = self.square()
        pre = waveform.Preamble(1, 0, len(volts), 1, xinc, 0.0, 0, 1e-4, 0, 32768)
        s = waveform.summarize(volts, pre)
        self.assertEqual(s["points"], 5000)
        self.assertAlmostEqual(s["vpp_v"], 3.0)
        self.assertAlmostEqual(s["mean_v"], 1.5, places=2)
        self.assertAlmostEqual(s["rms_v"], math.sqrt(4.5), places=2)
        self.assertAlmostEqual(s["frequency_hz"], 1000.0, delta=5)

    def test_frequency_sine_with_noise(self):
        import random

        rng = random.Random(3)
        xinc = 1e-6
        volts = [math.sin(2 * math.pi * 12345 * i * xinc) + rng.gauss(0, 0.05) for i in range(5000)]
        self.assertAlmostEqual(waveform.estimate_frequency(volts, xinc), 12345, delta=100)

    def test_two_periods_are_enough(self):
        volts, xinc = self.square(n=2000)
        self.assertAlmostEqual(waveform.estimate_frequency(volts, xinc), 1000, delta=5)

    def test_noise_has_no_frequency(self):
        import random

        rng = random.Random(5)
        self.assertIsNone(waveform.estimate_frequency([1.25 + rng.gauss(0, 0.002) for _ in range(1000)], 2e-6))

    def test_dc_has_no_frequency(self):
        self.assertIsNone(waveform.estimate_frequency([1.25] * 100, 1e-6))

    def test_decimate_keeps_extremes(self):
        volts = [0.0] * 100000
        volts[54321] = 5.0
        volts[77] = -2.0
        pre = waveform.Preamble(1, 2, len(volts), 1, 1e-9, 0.0, 0, 1e-4, 0, 32768)
        d = waveform.decimate_minmax(volts, pre, 100)
        self.assertEqual(d["method"], "min/max per bucket")
        self.assertEqual(d["buckets"], 50)
        self.assertEqual(len(d["v_min"]), 50)
        self.assertEqual(d["points_returned"], 100)
        self.assertIn(5.0, d["v_max"])
        self.assertIn(-2.0, d["v_min"])
        self.assertAlmostEqual(d["bucket_s"], 2000 * 1e-9)
        self.assertNotIn("t_s", d)

    def test_decimate_is_compact(self):
        import json

        pre = waveform.Preamble(1, 0, 1000, 1, 2e-6, -1e-3, 0, 1e-4, 0, 32768)
        volts = [math.sin(i / 10) + 0.0012345678 for i in range(1000)]
        text = json.dumps(waveform.decimate_minmax(volts, pre), separators=(",", ":"))
        self.assertLess(len(text), 1500)  # was ~10 000 characters with 500 time/value pairs

    def test_decimate_small_returns_all(self):
        pre = waveform.Preamble(1, 0, 3, 1, 1.0, 0.5, 0, 1, 0, 0)
        d = waveform.decimate_minmax([1, 2, 3], pre)
        self.assertEqual(d["v"], [1, 2, 3])
        self.assertEqual((d["t0_s"], d["dt_s"]), (0.5, 1.0))

    def test_csv_truncates(self):
        pre = waveform.Preamble(1, 0, 10000, 1, 1e-6, 0.0, 0, 1, 0, 0)
        csv = waveform.to_csv([0.5] * 10000, pre, max_bytes=2000)
        self.assertLessEqual(len(csv), 2100)
        self.assertIn("# truncated:", csv)
        self.assertTrue(csv.startswith("time_s,volts\n"))


if __name__ == "__main__":
    unittest.main()
