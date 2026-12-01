"""Unit tests of the hook device check parsers and judges. No device needed."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import hook_device as hd  # noqa: E402


LOG = """\
[ 2026-11-24T04:08:23.138 1001: 25260: 25348 I/VectorLegacyBridge ] NightJar hook: Unresolved(hookId=oem_keylog, target=a.B#c, reason=ClassNotFoundException)
[ 2026-11-24T04:08:23.139 1001: 25260: 25348 I/VectorLegacyBridge ] NightJar hook: Installed(hookId=oem_keylog, hooks=0, unresolved=1)
11-24 14:12:44.435 19559 19559 I NightJar: NightJar hook: Unresolved(hookId=aosp_indication, target=x.Y#z, reason=no indication)
11-24 14:12:44.436 19559 19559 I NightJar: NightJar hook: Installed(hookId=aosp_indication, hooks=2, unresolved=1)
NightJar hook: Installed(hookId=aosp_indication2, hooks=6, unresolved=0)
NightJar hook: Installed(hookId=Bad-Id, hooks=1, unresolved=0)
NightJar hook: Installed(hookId=broken, hooks=x, unresolved=0)
unrelated line
"""


def status(checks, name):
    return next(c.status for c in checks if c.name == name)


class ParseTest(unittest.TestCase):
    def test_reads_installed_and_unresolved_lines_and_skips_bad_ones(self):
        reports = hd.parse_reports(LOG)
        self.assertEqual(
            [(r.kind, r.hook_id) for r in reports],
            [
                ("Unresolved", "oem_keylog"),
                ("Installed", "oem_keylog"),
                ("Unresolved", "aosp_indication"),
                ("Installed", "aosp_indication"),
                ("Installed", "aosp_indication2"),
            ],
        )
        self.assertEqual(reports[1].hooks, 0)
        self.assertEqual(reports[3].unresolved, 1)

    def test_empty_text_gives_no_report(self):
        self.assertEqual(hd.parse_reports(""), [])


class UnresolvedTest(unittest.TestCase):
    def test_hooks_that_report_their_missing_targets_pass(self):
        checks = hd.judge_unresolved(hd.parse_reports(LOG))
        self.assertEqual(hd.ld.overall(checks), "pass")
        detail = next(c.detail for c in checks if c.name == "disabled_itself")
        self.assertIn("1 hooks installed nothing", detail)
        self.assertIn("aosp_indication", detail)

    def test_no_unresolved_target_is_not_checked(self):
        reports = hd.parse_reports("NightJar hook: Installed(hookId=aosp_indication2, hooks=6, unresolved=0)")
        self.assertEqual(hd.ld.overall(hd.judge_unresolved(reports)), "not_checked")

    def test_a_missing_installed_report_fails(self):
        reports = hd.parse_reports("NightJar hook: Unresolved(hookId=lost, target=a#b, reason=r)")
        self.assertEqual(status(hd.judge_unresolved(reports), "installed_report"), "fail")

    def test_a_report_that_counts_no_missing_target_fails(self):
        reports = hd.parse_reports(
            "NightJar hook: Unresolved(hookId=odd, target=a#b, reason=r)\n"
            "NightJar hook: Installed(hookId=odd, hooks=1, unresolved=0)"
        )
        self.assertEqual(status(hd.judge_unresolved(reports), "unresolved_counted"), "fail")

    def test_the_newest_installed_report_counts(self):
        reports = hd.parse_reports(
            "NightJar hook: Unresolved(hookId=odd, target=a#b, reason=r)\n"
            "NightJar hook: Installed(hookId=odd, hooks=1, unresolved=0)\n"
            "NightJar hook: Installed(hookId=odd, hooks=0, unresolved=1)"
        )
        self.assertEqual(hd.ld.overall(hd.judge_unresolved(reports)), "pass")

    def test_long_id_lists_are_bounded(self):
        ids = {f"hook_{n}" for n in range(40)}
        self.assertTrue(hd._ids(ids).endswith("and 8 more"))


class OemTest(unittest.TestCase):
    reports = hd.parse_reports(
        "NightJar hook: Installed(hookId=oplus_keylog, hooks=1, unresolved=0)\n"
        "NightJar hook: Installed(hookId=oplus_ril, hooks=0, unresolved=1)\n"
        "NightJar hook: Installed(hookId=aosp_indication2, hooks=6, unresolved=0)"
    )

    def test_an_oem_hook_on_another_manufacturer_fails(self):
        checks = hd.judge_oem(self.reports, "oplus_", "Google", ["OnePlus", "OPPO"])
        self.assertEqual(hd.ld.overall(checks), "fail")
        self.assertIn("oplus_keylog", checks[0].detail)
        self.assertNotIn("oplus_ril", checks[0].detail)

    def test_no_oem_hook_passes(self):
        reports = hd.parse_reports("NightJar hook: Installed(hookId=aosp_indication2, hooks=6, unresolved=0)")
        self.assertEqual(hd.ld.overall(hd.judge_oem(reports, "oplus_", "Google", ["OnePlus"])), "pass")

    def test_the_same_oem_or_an_unknown_manufacturer_is_not_checked(self):
        self.assertEqual(hd.ld.overall(hd.judge_oem(self.reports, "oplus_", "oneplus", ["OnePlus"])), "not_checked")
        self.assertEqual(hd.ld.overall(hd.judge_oem(self.reports, "oplus_", None, ["OnePlus"])), "not_checked")
        self.assertEqual(hd.ld.overall(hd.judge_oem([], "oplus_", "Google", ["OnePlus"])), "not_checked")


class KillTest(unittest.TestCase):
    def test_activity_that_stops_in_time_passes(self):
        self.assertEqual(hd.ld.overall(hd.judge_kill(1, None, 1.0, True)), "pass")

    def test_late_activity_fails(self):
        checks = hd.judge_kill(1, 0.5, 1.0, True)
        self.assertEqual(status(checks, "stopped_in_time"), "fail")
        self.assertIn("1.5 s", next(c.detail for c in checks if c.name == "stopped_in_time"))

    def test_no_activity_before_is_not_checked(self):
        self.assertEqual(hd.ld.overall(hd.judge_kill(0, None, 1.0, True)), "not_checked")

    def test_a_property_that_was_not_restored_fails(self):
        self.assertEqual(hd.ld.overall(hd.judge_kill(1, None, 1.0, False)), "fail")


if __name__ == "__main__":
    unittest.main()
