"""Unit tests of the battery harness: block plan, parsers and verdicts. No device needed."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import harness as h  # noqa: E402

DAY_S = 24 * 3600.0
BLOCK_S = 15 * 60.0

CHECKIN = """9,10439,l,wl,*alarm*,0,f,0,1200,p,3,0,w,0
9,10439,l,wl,NightJar:sync,0,f,0,0,p,0,0,w,0
9,10439,l,wl,*alarm*,0,f,0,300,p,1,0,w,0
9,10439,l,wua,*walarm*:dev.nightjar.mast.DIGEST,40
9,10439,l,wua,*walarm*:other,9
9,10500,l,wua,*walarm*:not.ours,500
9,10439,u,wua,*walarm*:other_section,7
9,10439,l,wl,broken,x,f,0,y,p,z
bad line
"""


def run(drop: int, *, status: str = "done", wakelocks=None, alarms=None, off_pct=0.5, duration_s=DAY_S) -> dict:
    return {
        "status": status,
        "reason": "test",
        "conditions": {"duration_s": duration_s, "blocks": 4, "block_s": BLOCK_S},
        "level_drop_pct": drop,
        "app": {"wakelocks": wakelocks or {}, "alarms": alarms or {}},
        "cpu": {"bridge_cpu_s": 100.0, "app_cpu_s": 50.0, "screen_off_s": 80000.0,
                "screen_off_cpu_s": 400.0, "screen_off_core_pct": off_pct},
    }


class BlockPlanTest(unittest.TestCase):
    def test_four_blocks_are_centred_in_four_slots(self):
        starts = h.block_starts(DAY_S, 4, BLOCK_S)
        self.assertEqual(len(starts), 4)
        slot = DAY_S / 4
        for i, start in enumerate(starts):
            self.assertAlmostEqual(start + BLOCK_S / 2, i * slot + slot / 2)
        self.assertEqual(sum(BLOCK_S for _ in starts), 3600.0)

    def test_screen_state_follows_the_blocks(self):
        starts = h.block_starts(DAY_S, 4, BLOCK_S)
        self.assertTrue(h.screen_on_at(starts[0], starts, BLOCK_S))
        self.assertFalse(h.screen_on_at(starts[0] + BLOCK_S, starts, BLOCK_S))
        self.assertFalse(h.screen_on_at(0.0, starts, BLOCK_S))

    def test_blocks_that_do_not_fit_are_refused(self):
        with self.assertRaises(ValueError):
            h.block_starts(3600.0, 4, BLOCK_S * 2)
        self.assertEqual(h.block_starts(DAY_S, 0, BLOCK_S), [])


class ParserTest(unittest.TestCase):
    def test_wakefulness(self):
        self.assertTrue(h.parse_wakefulness("  mWakefulness=Awake\n"))
        self.assertFalse(h.parse_wakefulness("mWakefulness=Asleep"))
        self.assertFalse(h.parse_wakefulness("mWakefulness=Dozing"))
        self.assertIsNone(h.parse_wakefulness("mWakefulness=Dreaming"))
        self.assertIsNone(h.parse_wakefulness("nothing"))

    def test_checkin_keeps_only_the_app_uid_and_the_reset_section(self):
        app = h.parse_app_checkin(CHECKIN, 10439)
        self.assertEqual(app["wakelocks"]["*alarm*"], {"partial_ms": 1500, "count": 4})
        self.assertEqual(app["wakelocks"]["NightJar:sync"], {"partial_ms": 0, "count": 0})
        self.assertNotIn("broken", app["wakelocks"])
        self.assertEqual(app["alarms"], {"*walarm*:dev.nightjar.mast.DIGEST": 40, "*walarm*:other": 9})


class CpuTest(unittest.TestCase):
    def test_screen_off_load_counts_only_screen_off_intervals(self):
        intervals = [
            h.Interval(seconds=1000.0, screen_off=True, bridge_ticks=500, app_ticks=500),
            h.Interval(seconds=1000.0, screen_off=False, bridge_ticks=10_000, app_ticks=10_000),
        ]
        cpu = h.cpu_summary(intervals, clk_tck=100)
        self.assertEqual(cpu["bridge_cpu_s"], 105.0)
        self.assertEqual(cpu["app_cpu_s"], 105.0)
        self.assertEqual(cpu["screen_off_cpu_s"], 10.0)
        self.assertEqual(cpu["screen_off_core_pct"], 1.0)

    def test_no_screen_off_time_gives_no_load(self):
        cpu = h.cpu_summary([h.Interval(10.0, False, 1, 1)], clk_tck=100)
        self.assertIsNone(cpu["screen_off_core_pct"])

    def test_interval_is_screen_off_only_when_both_ends_are_off(self):
        a = h.Reading(at_s=0.0, level=80, charging=False, screen_on=False, bridge={1: 10}, app={2: 5})
        b = h.Reading(at_s=300.0, level=80, charging=False, screen_on=True, bridge={1: 30}, app={2: 5, 3: 4})
        c = h.Reading(at_s=600.0, level=79, charging=False, screen_on=False, bridge={1: 40}, app={2: 6, 3: 4})
        first = h.interval_of(a, b)
        self.assertFalse(first.screen_off)
        self.assertEqual((first.bridge_ticks, first.app_ticks), (20, 4))
        second = h.interval_of(b, c)
        self.assertFalse(second.screen_off)
        self.assertTrue(h.interval_of(c, c).screen_off)


class VerdictTest(unittest.TestCase):
    def test_level_passes_at_the_limit_and_fails_above_it(self):
        self.assertEqual(h.verdict_level(run(5), run(3))["verdict"], h.PASS)
        self.assertEqual(h.verdict_level(run(6), run(3))["verdict"], h.FAIL)

    def test_level_is_not_checked_for_an_invalid_run_or_other_conditions(self):
        self.assertEqual(h.verdict_level(run(5, status="not_checked"), run(3))["verdict"], h.NOT_CHECKED)
        self.assertEqual(h.verdict_level(run(5), run(3, duration_s=3600.0))["verdict"], h.NOT_CHECKED)

    def test_wakelocks_fail_on_a_held_partial_wakelock_unless_allowed(self):
        held = {"NightJar:sync": {"partial_ms": 10, "count": 1}, "idle": {"partial_ms": 0, "count": 0}}
        self.assertEqual(h.verdict_wakelocks(run(1, wakelocks=held), set())["verdict"], h.FAIL)
        self.assertEqual(h.verdict_wakelocks(run(1, wakelocks=held), {"NightJar:sync"})["verdict"], h.PASS)

    def test_alarms_allow_one_per_fifteen_minutes(self):
        self.assertEqual(h.verdict_alarms(run(1, alarms={"a": 97}))["verdict"], h.PASS)
        self.assertEqual(h.verdict_alarms(run(1, alarms={"a": 90, "b": 8}))["verdict"], h.FAIL)

    def test_cpu_limit(self):
        self.assertEqual(h.verdict_cpu(run(1, off_pct=1.0))["verdict"], h.PASS)
        self.assertEqual(h.verdict_cpu(run(1, off_pct=1.2))["verdict"], h.FAIL)
        self.assertEqual(h.verdict_cpu(run(1, off_pct=None))["verdict"], h.NOT_CHECKED)

    def test_report_is_fail_before_not_checked_before_pass(self):
        self.assertEqual(h.compare(run(3), run(2), set())["verdict"], h.PASS)
        self.assertEqual(h.compare(run(9), run(2), set())["verdict"], h.FAIL)
        self.assertEqual(h.compare(run(3, off_pct=None), run(2), set())["verdict"], h.NOT_CHECKED)


if __name__ == "__main__":
    unittest.main()
