"""Unit tests of the battery method parsers. No device needed."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import method as m  # noqa: E402

BATTERY = """Current Battery Service state:
  AC powered: false
  USB powered: true
  Wireless powered: false
  level: 25
"""

CHECKIN = """9,0,l,pwi,uid,943,1,0,0
9,10439,l,pwi,uid,1020,0,85.1,2116
9,0,l,cpu,9658837,16740468,0
9,10439,l,cpu,4551857,871569,0
9,10500,l,cpu,5,5,0
9,10439,l,wl,*alarm*,0,f,0
9,x,l,cpu,1,1,0
bad line
"""


class ParseTest(unittest.TestCase):
    def test_battery_level_and_charger(self):
        self.assertEqual(m.parse_battery(BATTERY), (25, True))
        self.assertEqual(m.parse_battery("level: 40\n  AC powered: false\n"), (40, False))
        self.assertEqual(m.parse_battery(""), (None, None))

    def test_checkin_rows_for_the_asked_uids_only(self):
        cpu, mah = m.parse_checkin(CHECKIN, {0, 10439})
        self.assertEqual(cpu, {0: 9658837 + 16740468, 10439: 4551857 + 871569})
        self.assertEqual(mah, {0: 943.0, 10439: 1020.0})

    def test_stat_ticks_with_a_space_in_the_name(self):
        line = "123 (nightjar bridge) S 1 123 123 0 -1 4194560 10 0 0 0 250 50 0 0 20 0 4 0 99"
        self.assertEqual(m.parse_stat_ticks(line), 300)
        self.assertIsNone(m.parse_stat_ticks("123 (x) S 1"))
        self.assertIsNone(m.parse_stat_ticks(""))

    def test_ticks_of_a_restarted_process_count_from_zero(self):
        self.assertEqual(m.ticks_delta({1: 100}, {1: 150, 2: 30}), 80)
        # A PID number reused with fewer ticks is a new process.
        self.assertEqual(m.ticks_delta({1: 100}, {1: 40}), 40)


class SummaryTest(unittest.TestCase):
    def sample(self, at, level, charging, bridge, app, cpu0, cpu_app, mah0, mah_app):
        return m.Sample(
            at_s=at,
            level=level,
            charging=charging,
            uid_cpu_ms={0: cpu0, 10439: cpu_app},
            uid_mah={0: mah0, 10439: mah_app},
            proc_ticks={"bridge": {7: bridge}, "app": {8: app}},
        )

    def test_window_numbers(self):
        first = self.sample(0.0, 30, False, 1_000, 500, 10_000, 4_000, 10.0, 5.0)
        last = self.sample(1_000.0, 29, False, 1_500, 700, 20_000, 6_000, 12.0, 5.5)
        out = m.summarize(first, last, 100)
        self.assertEqual(out["status"], "done")
        self.assertEqual(out["proc_bridge_cpu_s"], 5.0)
        self.assertEqual(out["proc_bridge_core_pct"], 0.5)
        self.assertEqual(out["stats_uid0_cpu_s"], 10.0)
        self.assertEqual(out["uid0_minus_bridge_cpu_s"], 5.0)
        self.assertEqual(out["stats_app_uid_mah"], 0.5)
        self.assertEqual(out["level_drop_pct"], 1)

    def test_a_charger_makes_the_window_not_checked(self):
        first = self.sample(0.0, 30, False, 0, 0, 0, 0, 0.0, 0.0)
        last = self.sample(10.0, 31, True, 0, 0, 0, 0, 0.0, 0.0)
        self.assertEqual(m.summarize(first, last, 100)["status"], "not_checked")

    def test_an_empty_window_is_not_checked(self):
        first = self.sample(5.0, 30, False, 0, 0, 0, 0, 0.0, 0.0)
        self.assertEqual(m.summarize(first, first, 100)["status"], "not_checked")


if __name__ == "__main__":
    unittest.main()
