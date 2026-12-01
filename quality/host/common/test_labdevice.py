"""Tests for labdevice. Run: python -m unittest test_labdevice (from this folder). No device needed."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import labdevice as ld  # noqa: E402


class GateTest(unittest.TestCase):
    def test_runs_when_the_named_serial_matches_either_serial(self):
        self.assertTrue(ld.decide_gate(True, "LAB123", "LAB123", None).run)
        self.assertTrue(ld.decide_gate(True, "10.0.0.2:5555", "10.0.0.2:5555", "LAB123").run)
        self.assertTrue(ld.decide_gate(True, " LAB123\n", "10.0.0.2:5555", "LAB123").run)

    def test_flag_missing(self):
        self.assertFalse(ld.decide_gate(False, "LAB123", "LAB123", "LAB123").run)

    def test_an_unset_variable_refuses(self):
        for expected in (None, "", "  ", "unknown"):
            decision = ld.decide_gate(True, expected, "LAB123", "LAB123")
            self.assertFalse(decision.run)
            self.assertIn(ld.LAB_DEVICE_ENV, decision.reason)

    def test_the_model_is_not_a_key(self):
        # The gate takes no model: the same model can be a personal and a lab phone.
        self.assertTrue(ld.decide_gate(True, "LAB123", "LAB123", "LAB123").run)

    def test_unknown_device_serials_never_open_the_gate(self):
        self.assertFalse(ld.decide_gate(True, "LAB123", None, None).run)
        self.assertFalse(ld.decide_gate(True, "LAB123", "unknown", "  ").run)

    def test_another_device_or_a_bad_value_refuses(self):
        self.assertFalse(ld.decide_gate(True, "OTHER", "LAB123", "LAB124").run)
        self.assertFalse(ld.decide_gate(True, "LAB123 LAB124", "LAB123", "LAB123").run)
        self.assertFalse(ld.decide_gate(True, "X" * 65, "X" * 65, "X" * 65).run)

    def test_reason_never_prints_the_serial(self):
        decision = ld.decide_gate(True, "OTHER", "LAB123", "LAB124")
        for serial in ("LAB123", "LAB124", "OTHER"):
            self.assertNotIn(serial, decision.reason)


class ParserTest(unittest.TestCase):
    def test_pids(self):
        self.assertEqual(ld.parse_pids("1234 5678\n"), [1234, 5678])
        self.assertEqual(ld.parse_pids(""), [])
        self.assertEqual(ld.parse_pids("pidof: bad\n"), [])


class CheckTest(unittest.TestCase):
    def test_overall_and_exit_code(self):
        p, f, n = ld.Check("a", "pass"), ld.Check("b", "fail"), ld.Check("c", "not_checked")
        self.assertEqual(ld.overall([p, n, f]), "fail")
        self.assertEqual(ld.overall([p, n]), "not_checked")
        self.assertEqual(ld.overall([p]), "pass")
        self.assertEqual(ld.overall([]), "not_checked")
        self.assertEqual([ld.exit_code(s) for s in ("pass", "fail", "not_checked")], [0, 1, 2])

    def test_as_dict(self):
        self.assertEqual(ld.Check("a", "pass", "d").as_dict(), {"name": "a", "status": "pass", "detail": "d"})


class DeviceTest(unittest.TestCase):
    def setUp(self):
        self.commands = []

        def shell(command, serial, check=True, timeout=0):
            self.commands.append(("shell", command))
            return " value \n"

        def root(command, serial, check=True, timeout=0):
            self.commands.append(("root", command))
            return "4321 junk 99\n"

        self.device = ld.Device("LAB123", runner=shell, root=root)

    def test_prop_is_stripped_and_pids_come_from_root(self):
        self.assertEqual(self.device.prop("ro.serialno"), "value")
        self.assertEqual(self.device.pids(ld.PHONE_PROCESS), [4321, 99])
        self.assertEqual(
            self.commands,
            [("shell", "getprop ro.serialno"), ("root", "pidof com.android.phone")],
        )

    def test_gate_refuses_before_any_device_call(self):
        with self.assertRaises(ld.DriverError):
            ld.open_gated_device(None, False, environ={ld.LAB_DEVICE_ENV: "LAB123"})
        with self.assertRaises(ld.DriverError):
            ld.open_gated_device(None, True, environ={})


class WatcherTest(unittest.TestCase):
    def test_first_after_and_bound(self):
        watcher = ld.LogWatcher("LAB123", {})
        for when in range(ld.MAX_MATCHES_PER_PATTERN + 10):
            watcher.record("x", float(when))
        self.assertEqual(len(watcher.matches["x"]), ld.MAX_MATCHES_PER_PATTERN)
        self.assertEqual(watcher.first_after("x", 70.5), 0.5)
        self.assertIsNone(watcher.first_after("x", 1000.0))
        self.assertIsNone(watcher.first_after("missing", 0.0))


if __name__ == "__main__":
    unittest.main()
