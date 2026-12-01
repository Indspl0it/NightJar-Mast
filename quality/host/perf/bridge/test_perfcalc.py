"""Tests for the bridge throughput and memory verdict. Standard library only, no device needed.

Run from this directory: python -m unittest test_perfcalc
"""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "common"))

import perfcalc  # noqa: E402
import run  # noqa: E402

MIB = perfcalc.MIB

SMAPS = """\
5c0000000000-5c0000100000 r-xp 00000000 fd:01 1234                       /data/local/tmp/nightjar-bridge
Size:               1024 kB
Rss:                 800 kB
7f0000000000-7f0004000000 rw-s 00000000 fd:02 5678                       /data/adb/nightjar-mast/ring/events.ring
Size:              65536 kB
Rss:               40000 kB
7f1000000000-7f1000200000 rw-p 00000000 00:00 0                          [heap]
Size:               2048 kB
Rss:                2000 kB
"""


def samples(values_mib, step_s=5.0):
    return [perfcalc.Sample(i * step_s, int(v * MIB), 0) for i, v in enumerate(values_mib)]


class SmapsParsing(unittest.TestCase):
    def test_ring_pages_are_taken_off(self):
        total, ring = perfcalc.parse_smaps(SMAPS, "events.ring")
        self.assertEqual(total, (800 + 40000 + 2000) * 1024)
        self.assertEqual(ring, 40000 * 1024)

    def test_unknown_ring_name_takes_nothing_off(self):
        total, ring = perfcalc.parse_smaps(SMAPS, "other.ring")
        self.assertEqual(ring, 0)
        self.assertGreater(total, 0)

    def test_empty_smaps_is_none(self):
        self.assertIsNone(perfcalc.parse_smaps("", "events.ring"))


class Verdicts(unittest.TestCase):
    def test_flat_memory_and_no_drops_pass(self):
        verdict = perfcalc.evaluate(samples([20.0] * 121), 600, 0, None)
        self.assertEqual(verdict.status, "pass", verdict.reasons)

    def test_peak_above_48_mb_fails(self):
        values = [20.0] * 60 + [49.0] + [20.0] * 60
        self.assertEqual(perfcalc.evaluate(samples(values), 600, 0, None).status, "fail")

    def test_growth_in_the_last_5_min_fails(self):
        values = [20.0] * 61 + [20.0 + i * 0.05 for i in range(1, 61)]
        verdict = perfcalc.evaluate(samples(values), 600, 0, None)
        self.assertEqual(verdict.status, "fail")
        self.assertIn("grew", " ".join(verdict.reasons))

    def test_growth_before_the_window_is_allowed(self):
        values = [10.0 + i * 0.1 for i in range(61)] + [16.0] * 60
        self.assertEqual(perfcalc.evaluate(samples(values), 600, 0, None).status, "pass")

    def test_drops_fail_and_missing_count_is_not_checked(self):
        flat = samples([20.0] * 121)
        self.assertEqual(perfcalc.evaluate(flat, 600, 3, None).status, "fail")
        self.assertEqual(perfcalc.evaluate(flat, 600, None, None).status, "not_checked")

    def test_early_exit_fails(self):
        self.assertEqual(perfcalc.evaluate(samples([20.0] * 10), 600, 0, 45.0).status, "fail")

    def test_short_run_is_not_checked(self):
        self.assertEqual(perfcalc.evaluate(samples([20.0] * 10), 600, 0, None).status, "not_checked")
        self.assertEqual(perfcalc.evaluate([], 600, 0, None).status, "not_checked")

    def test_last_dropped_total_wins(self):
        log = "start\ndropped_total=4\nreplay done dropped_total: 0\n"
        self.assertEqual(perfcalc.parse_dropped_total(log), 0)
        self.assertIsNone(perfcalc.parse_dropped_total("no counter here"))


class Arguments(unittest.TestCase):
    BASE = ["--capture", "c.bin", "--replay-cmd", "b replay {capture}", "--ring-file", "events.ring"]

    def test_lab_device_flag_is_required(self):
        with self.assertRaises(SystemExit):
            run.parse_args(self.BASE)
        self.assertTrue(run.parse_args(["--lab-device", *self.BASE]).lab_device)

    def test_template_needs_the_capture_and_known_placeholders(self):
        self.assertIn("/data/local/tmp/nj_perf_capture.bin", run.render_command("b {capture} {rate}", 1000, 600))
        with self.assertRaises(run.RunError):
            run.render_command("b replay", 1000, 600)
        with self.assertRaises(run.RunError):
            run.render_command("b {capture} {speed}", 1000, 600)


if __name__ == "__main__":
    unittest.main()
