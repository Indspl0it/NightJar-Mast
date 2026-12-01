"""Tests of the smoke run helpers. Run: python -m unittest discover -s quality/host/smoke"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "common"))
sys.path.insert(0, str(HERE))

import run_smoke  # noqa: E402
import smokereport  # noqa: E402

DEVICE = {"manufacturer": "Lab", "model": "X1", "release": "16", "serial": "****1234"}


def status_block(check: str, outcome: str, detail: str) -> str:
    return (
        f"INSTRUMENTATION_STATUS: nj_smoke_check={check}\n"
        f"INSTRUMENTATION_STATUS: nj_smoke_outcome={outcome}\n"
        f"INSTRUMENTATION_STATUS: nj_smoke_detail={detail}\n"
        "INSTRUMENTATION_STATUS_CODE: 100\n"
    )


def test_block(code: int, stack: str = "") -> str:
    lines = [
        "INSTRUMENTATION_STATUS: class=dev.nightjar.mast.quality.tests.smoke.DeviceSmokeTest",
        "INSTRUMENTATION_STATUS: test=smokeSuite",
    ]
    if stack:
        lines.append(f"INSTRUMENTATION_STATUS: stack={stack}")
    lines.append(f"INSTRUMENTATION_STATUS_CODE: {code}")
    return "\n".join(lines) + "\n"


class UnescapeTest(unittest.TestCase):
    def test_apostrophe_and_newline_escapes(self):
        self.assertEqual(smokereport.unescape_android(r"phone\'s radio\nnext"), "phone's radio\nnext")

    def test_white_space_collapses_outside_quotes(self):
        self.assertEqual(smokereport.unescape_android("  a \n   b  "), "a b")

    def test_quotes_keep_white_space_and_are_removed(self):
        self.assertEqual(smokereport.unescape_android('"a   b"'), "a   b")

    def test_escaped_quote_stays(self):
        self.assertEqual(smokereport.unescape_android(r"say \"hi\""), 'say "hi"')

    def test_unicode_escape(self):
        self.assertEqual(smokereport.unescape_android(r"·"), "·")

    def test_bad_unicode_escape_keeps_letter(self):
        self.assertEqual(smokereport.unescape_android(r"\uZZ"), "uZZ")

    def test_trailing_backslash_kept(self):
        self.assertEqual(smokereport.unescape_android("a\\"), "a\\")


class AppTextsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)
        self.write("app/src/main/res/values/strings_app.xml", {"app_lock_title": "The app lock is on"})
        self.write(
            "ui/feature-health/src/main/res/values/strings_health.xml",
            {"health_title": "Health", "health_restore": "Restore everything"},
        )
        self.write("ui/feature-health/src/main/res/values-hi/strings_health.xml", {"health_title": "हेल्थ"})

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, relative: str, strings: dict[str, str]) -> None:
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        body = "".join(f'  <string name="{k}">{v}</string>\n' for k, v in strings.items())
        path.write_text(f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n{body}</resources>\n', encoding="utf-8")

    def test_english(self):
        texts = smokereport.app_texts(self.repo, ["app_lock_title", "health_title"], None)
        self.assertEqual(texts, {"app_lock_title": "The app lock is on", "health_title": "Health"})

    def test_language_first_then_default(self):
        texts = smokereport.app_texts(self.repo, ["health_title", "health_restore"], "hi")
        self.assertEqual(texts, {"health_title": "हेल्थ", "health_restore": "Restore everything"})

    def test_missing_key_names_it(self):
        with self.assertRaises(KeyError) as caught:
            smokereport.app_texts(self.repo, ["health_title", "no_such_key"], None)
        self.assertIn("no_such_key", str(caught.exception))

    def test_every_suite_key_exists_in_the_repository(self):
        repo = HERE.parents[2]
        texts = smokereport.app_texts(repo, run_smoke.TEXT_KEYS, None)
        self.assertEqual(set(texts), set(run_smoke.TEXT_KEYS))
        self.assertTrue(all(texts.values()))

    def test_host_keys_match_the_suite_keys(self):
        source = (
            HERE.parents[1] / "tests" / "src" / "main" / "kotlin" / "dev" / "nightjar" / "mast"
            / "quality" / "tests" / "smoke" / "SmokeArgs.kt"
        ).read_text(encoding="utf-8")
        block = source.split("val TEXT_KEYS: List<String> = listOf(", 1)[1].split(")", 1)[0]
        suite_keys = tuple(part.strip().strip('"') for part in block.split(",") if part.strip())
        self.assertEqual(suite_keys, run_smoke.TEXT_KEYS)


class LanguageTest(unittest.TestCase):
    def test_languages(self):
        self.assertEqual(smokereport.language_of("hi-IN"), "hi")
        self.assertEqual(smokereport.language_of("hi_IN"), "hi")
        self.assertIsNone(smokereport.language_of("en-US"))
        self.assertIsNone(smokereport.language_of(""))
        self.assertIsNone(smokereport.language_of("1x-YY"))


class ProfileTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        (self.dir / "lab.json").write_text(
            json.dumps(
                {
                    "profile": "lab-x1",
                    "match": {"manufacturer": "Lab", "model": ["X1"], "fingerprint_prefix": ["Lab/X1"]},
                }
            ),
            encoding="utf-8",
        )
        (self.dir / "broken.json").write_text("{not json", encoding="utf-8")

    def tearDown(self):
        self.tmp.cleanup()

    def test_match(self):
        self.assertEqual(smokereport.match_profile(self.dir, "lab", "X1", "Lab/X1/x1:16/AB"), "lab-x1")

    def test_wrong_fingerprint(self):
        self.assertIsNone(smokereport.match_profile(self.dir, "Lab", "X1", "Other/X1"))

    def test_wrong_model(self):
        self.assertIsNone(smokereport.match_profile(self.dir, "Lab", "X2", "Lab/X1/x1"))

    def test_reference_profile_in_repository(self):
        profiles = HERE.parents[2] / "profiles" / "src" / "main" / "assets" / "devices"
        found = smokereport.match_profile(profiles, "OnePlus", "CPH2649", "OnePlus/CPH2649EEA/OP5D0DL1:16/x")
        self.assertEqual(found, "oneplus13-cph2649")


class RootProviderTest(unittest.TestCase):
    def test_providers(self):
        self.assertEqual(smokereport.root_provider("27.0:MAGISK:R", True), "Magisk")
        self.assertEqual(smokereport.root_provider("v1.0.1:KernelSU", True), "KernelSU")
        self.assertEqual(smokereport.root_provider("10933:APatch", True), "APatch")
        self.assertEqual(smokereport.root_provider("", True), "unknown")
        self.assertEqual(smokereport.root_provider("anything", False), "none")


class InstrumentationTest(unittest.TestCase):
    def test_all_pass(self):
        out = test_block(1)
        for check in smokereport.CHECKS:
            out += status_block(check, "pass", f"{check} ok")
        out += test_block(0) + "INSTRUMENTATION_CODE: -1\n"
        results, outcome = smokereport.parse_instrumentation(out)
        self.assertEqual(outcome, "passed")
        self.assertEqual([r["check"] for r in results], list(smokereport.CHECKS))

    def test_failure_with_multi_line_stack(self):
        out = test_block(1) + status_block("hello", "fail", "no connect")
        out += test_block(-2, "java.lang.AssertionError: x\n\tat a.b(C.kt:1)\n\tat d.e(F.kt:2)")
        results, outcome = smokereport.parse_instrumentation(out)
        self.assertEqual(outcome, "failed")
        self.assertEqual(results, [{"check": "hello", "outcome": "fail", "detail": "no connect"}])

    def test_no_test_line_is_not_run(self):
        results, outcome = smokereport.parse_instrumentation("INSTRUMENTATION_FAILED: x\n")
        self.assertEqual((results, outcome), ([], "not_run"))

    def test_unknown_check_or_outcome_dropped(self):
        out = status_block("other", "pass", "x") + status_block("tier", "maybe", "x")
        results, _ = smokereport.parse_instrumentation(out)
        self.assertEqual(results, [])

    def test_last_result_wins(self):
        out = status_block("tier", "fail", "a") + status_block("tier", "not_judged", "b")
        results, _ = smokereport.parse_instrumentation(out)
        self.assertEqual(results[0]["outcome"], "not_judged")


class ReportTest(unittest.TestCase):
    def all_pass(self):
        return [{"check": c, "outcome": "pass", "detail": "ok"} for c in smokereport.CHECKS]

    def test_pass_needs_every_check_and_the_test(self):
        report = smokereport.build_report(DEVICE, "lab-x1", "T2", "Magisk", self.all_pass(), "passed")
        self.assertEqual(report["result"], "pass")
        failed_test = smokereport.build_report(DEVICE, "lab-x1", "T2", "Magisk", self.all_pass(), "failed")
        self.assertEqual(failed_test["result"], "fail")

    def test_missing_check_is_not_judged_and_fails(self):
        results = self.all_pass()[:-1]
        report = smokereport.build_report(DEVICE, None, None, "none", results, "passed")
        self.assertEqual(report["checks"][-1]["outcome"], "not_judged")
        self.assertEqual(report["result"], "fail")
        self.assertEqual(report["profile"], "none (not supported)")
        self.assertEqual(report["tier"], {"expected": "not given", "assigned": "not read"})

    def test_not_judged_never_passes(self):
        results = self.all_pass()
        results[4] = {"check": "tier", "outcome": "not_judged", "detail": "x"}
        report = smokereport.build_report(DEVICE, "lab-x1", "T2", "Magisk", results, "passed")
        self.assertEqual(report["result"], "fail")

    def test_text_lists_report_fields(self):
        report = smokereport.build_report(DEVICE, "lab-x1", "T2", "KernelSU", self.all_pass(), "passed")
        text = smokereport.render_text(report)
        for part in ("Lab X1", "Android 16", "lab-x1", "expected T2", "KernelSU", "no_write", "Result: PASS"):
            self.assertIn(part, text)

    def test_mask_serial(self):
        self.assertEqual(smokereport.mask_serial("ABCDEF1234"), "******1234")
        self.assertEqual(smokereport.mask_serial("12"), "12")


class CommandTest(unittest.TestCase):
    def test_values_are_quoted(self):
        args = argparse.Namespace(soak_minutes=10, event_wait_s=30, expected_tier="T2")
        cmd = run_smoke.instrument_command("pkg/runner", args, {"restore_no_changes": "NightJar's text"})
        self.assertIn("-e nightjarExpectedTier T2", cmd)
        self.assertIn("-e nightjarText.restore_no_changes 'NightJar'\"'\"'s text'", cmd)
        self.assertTrue(cmd.endswith("pkg/runner"))

    def test_no_tier_no_extra(self):
        args = argparse.Namespace(soak_minutes=1, event_wait_s=5, expected_tier=None)
        self.assertNotIn("nightjarExpectedTier", run_smoke.instrument_command("p/r", args, {}))

    def test_bad_arguments_refused(self):
        for argv in (["--expected-tier", "T9"], ["--soak-minutes", "0"], ["--event-wait-s", "601"]):
            with self.assertRaises(SystemExit):
                run_smoke.parse_args(argv)


if __name__ == "__main__":
    unittest.main()
