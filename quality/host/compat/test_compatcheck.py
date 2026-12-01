"""Tests for the compatibility matrix helpers. Standard library only, no device needed.

Run from this directory: python -m unittest test_compatcheck
"""

import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[0] / "common"))
sys.path.insert(0, str(HERE))

import compatcheck  # noqa: E402
import run_compat  # noqa: E402

DEVICE = {"manufacturer": "OnePlus", "model": "CPH2649", "release": "16", "serial": "******1234"}
TEXTS = {
    "health_title": "Health",
    "protect_title": "Protect",
    "state_bootgap_title": "Watch from power-on",
    "state_bootgap_not_active": "Not active",
    "state_bootgap_install": "Install boot module",
    "health_headline_degraded": "Monitoring is degraded",
    "status_health_degraded": "Monitoring limited · some sources are off",
    "health_headline_healthy": "Monitoring is healthy",
}
SMOKE_PASS = {"result": "pass", "test_outcome": "passed",
              "checks": [{"check": "app_start", "outcome": "pass", "detail": "ok"}],
              "tier": {"expected": "T2", "assigned": "T2"}}


def dump(*texts: str) -> str:
    nodes = "".join(f'<node text="{t}" content-desc="" />' for t in texts)
    return f"<?xml version='1.0' ?><hierarchy rotation=\"0\">{nodes}</hierarchy>"


def entry(provider="Magisk", levels="L1", detected=None, kind="qualcomm", features=None, model="CPH2649"):
    device = dict(DEVICE, model=model)
    return compatcheck.config_entry(device, provider, levels, detected or levels, [], kind,
                                    {"expected": "T2", "assigned": "T2"},
                                    features if features is not None else compatcheck.smoke_features(SMOKE_PASS),
                                    "2026-11-23T00:00:00Z")


class LevelTest(unittest.TestCase):
    def test_levels_from_the_module_folders(self):
        self.assertEqual(compatcheck.parse_levels(True, True, "")[0], "L1")
        self.assertEqual(compatcheck.parse_levels(True, True, "M nightjar_mast 1\n")[0], "L1+L2")
        level, notes = compatcheck.parse_levels(True, True, "M nightjar_mast 1\nM zygisk_lsposed 1\n")
        self.assertEqual(level, "L1+L2+L3")
        self.assertTrue(any("scope" in n for n in notes))

    def test_disabled_modules_do_not_count(self):
        level, notes = compatcheck.parse_levels(True, True, "M nightjar_mast 0\nM zygisk_lsposed 0\n")
        self.assertEqual(level, "L1")
        self.assertEqual(len(notes), 2)

    def test_unclear_setups_give_no_level(self):
        self.assertIsNone(compatcheck.parse_levels(None, True, "")[0])
        self.assertIsNone(compatcheck.parse_levels(True, True, None)[0])
        self.assertIsNone(compatcheck.parse_levels(False, True, "")[0])
        self.assertIsNone(compatcheck.parse_levels(True, False, "")[0])
        self.assertIsNone(compatcheck.parse_levels(True, True, "M zygisk_lsposed 1\n")[0])
        _, notes = compatcheck.parse_levels(True, True, "garbage\n")
        self.assertIn("line not read", notes[0])


class ManifestTest(unittest.TestCase):
    CATALOG = 'androidMinSdk = "34"\nandroidCompileSdk = "37.1"\nandroidTargetSdk = "37"\n'

    def test_sdk_parsing(self):
        self.assertEqual(compatcheck.parse_sdk("    versionCode=1 minSdk=34 targetSdk=37\n"), (34, 37))
        self.assertIsNone(compatcheck.parse_sdk("Unable to find package"))
        self.assertEqual(compatcheck.catalog_sdk(self.CATALOG), (34, 37))
        self.assertIsNone(compatcheck.catalog_sdk('androidMinSdk = "34"\n'))

    def test_manifest_check(self):
        self.assertEqual(compatcheck.check_manifest((34, 37), (34, 37))["result"], "pass")
        failed = compatcheck.check_manifest((33, 36), (34, 37))
        self.assertEqual(failed["result"], "fail")
        self.assertEqual(failed["detail"].count(";"), 2)
        self.assertEqual(compatcheck.check_manifest(None, (34, 37))["result"], "not_checked")
        self.assertEqual(compatcheck.check_manifest((34, 37), None)["result"], "not_checked")

    def test_the_real_catalog_parses(self):
        catalog = run_compat.CATALOG.read_text(encoding="utf-8")
        self.assertIsNotNone(compatcheck.catalog_sdk(catalog))


class DeviceClassTest(unittest.TestCase):
    def test_classes(self):
        self.assertEqual(compatcheck.device_class("1", "", "QTI", ""), "t5")
        self.assertEqual(compatcheck.device_class("", "1", "", ""), "t5")
        self.assertEqual(compatcheck.device_class("", "", "QTI", ""), "qualcomm")
        self.assertEqual(compatcheck.device_class("", "", "Mediatek", ""), "t5")
        self.assertEqual(compatcheck.device_class("", "", "", "qcom"), "qualcomm")
        self.assertEqual(compatcheck.device_class("", "", "", ""), "unknown")


class ScreenTest(unittest.TestCase):
    def test_screen_texts(self):
        self.assertEqual(compatcheck.screen_texts(dump("Health", "A &amp; B", "")), ["Health", "A & B"])
        self.assertIsNone(compatcheck.screen_texts(""))
        self.assertIsNone(compatcheck.screen_texts("ERROR: null root node"))

    def test_texts_from_string_files(self):
        with tempfile.TemporaryDirectory() as folder:
            repo = Path(folder)
            values = repo / "core" / "detection" / "src" / "main" / "res" / "values"
            values_hi = values.parent / "values-hi"
            values.mkdir(parents=True)
            values_hi.mkdir()
            (values / "strings_x.xml").write_text(
                '<resources><string name="a_needs">Needs LSPosed</string>'
                '<string name="b">Other</string></resources>', encoding="utf-8")
            (values_hi / "strings_x.xml").write_text(
                '<resources><string name="a_needs">LSPosed चाहिए</string></resources>', encoding="utf-8")
            self.assertEqual(compatcheck.texts_for_values(repo, compatcheck.NEEDS_VALUES, None), {"Needs LSPosed"})
            self.assertEqual(compatcheck.texts_for_values(repo, compatcheck.NEEDS_VALUES, "hi"), {"LSPosed चाहिए"})
            self.assertEqual(compatcheck.texts_for_keys(repo, ("b", "missing"), "hi"), {"b": "Other"})

    def test_needs_labels(self):
        titles = {"protect": "Protect", "health": "Health"}
        needs = {"Needs LSPosed", "Needs boot module"}
        shown = compatcheck.check_needs_labels(
            {"protect": ["Protect", "Needs LSPosed to see codes"], "health": None}, titles, needs)
        self.assertEqual(shown["result"], "pass")
        hidden = compatcheck.check_needs_labels({"protect": ["Protect"], "health": ["Health"]}, titles, needs)
        self.assertEqual(hidden["result"], "not_checked")
        closed = compatcheck.check_needs_labels({"protect": ["Other"], "health": None}, titles, needs)
        self.assertIn("could be opened", closed["detail"])
        self.assertEqual(compatcheck.check_needs_labels({}, titles, set())["result"], "not_checked")

    def test_boot_gap(self):
        self.assertEqual(compatcheck.check_boot_gap_hidden(["Health", "Watch from power-on", "Active"], TEXTS)["result"],
                         "pass")
        self.assertEqual(compatcheck.check_boot_gap_hidden(["Health", "Watch from power-on", "Not active"], TEXTS)["result"],
                         "fail")
        self.assertEqual(compatcheck.check_boot_gap_hidden(["Health"], TEXTS)["result"], "not_checked")
        self.assertEqual(compatcheck.check_boot_gap_hidden(None, TEXTS)["result"], "not_checked")

    def test_degraded_banner(self):
        degraded = {"status": ["Monitoring limited · some sources are off"], "health": None}
        self.assertEqual(compatcheck.check_degraded_banner(degraded, TEXTS)["result"], "pass")
        healthy = {"status": None, "health": ["Health", "Monitoring is healthy"]}
        self.assertEqual(compatcheck.check_degraded_banner(healthy, TEXTS)["result"], "fail")
        self.assertEqual(compatcheck.check_degraded_banner({"status": None}, TEXTS)["result"], "not_checked")


class ReportTest(unittest.TestCase):
    def test_entry_result_needs_matching_levels_and_passing_features(self):
        self.assertEqual(entry()["result"], "pass")
        self.assertEqual(entry(detected="L1+L2")["result"], "fail")
        no_level = compatcheck.config_entry(DEVICE, "Magisk", "L1", None, ["x"], "qualcomm", {}, [], "t")
        self.assertEqual(no_level["result"], "not_checked")
        self.assertEqual(entry(features=compatcheck.smoke_features(None))["result"], "not_checked")
        failed = dict(SMOKE_PASS, result="fail")
        self.assertEqual(entry(features=compatcheck.smoke_features(failed))["result"], "fail")

    def test_config_id_is_safe_and_uses_the_serial_tail(self):
        self.assertEqual(compatcheck.config_id("Pixel 8/Pro", "******1234", "Magisk", "L1+L2"),
                         "Pixel_8_Pro-1234-Magisk-L1+L2")

    def test_merge_replaces_a_configuration_and_drops_its_notes(self):
        report = compatcheck.merge(None, entry())
        report = compatcheck.add_note(report, entry()["id"], "l1_gating_reasons", "pass", "checked")
        self.assertIn("l1_gating_reasons", report["configurations"][0]["manual"])
        report = compatcheck.merge(report, entry())
        self.assertEqual(len(report["configurations"]), 1)
        self.assertEqual(report["configurations"][0]["manual"], {})
        report = compatcheck.merge(report, entry(provider="KernelSU"))
        self.assertEqual([c["provider"] for c in report["configurations"]], ["KernelSU", "Magisk"])

    def test_note_errors(self):
        report = compatcheck.merge(None, entry())
        with self.assertRaises(ValueError):
            compatcheck.add_note(report, "nope", "l1_gating_reasons", "pass", "x")
        with self.assertRaises(ValueError):
            compatcheck.add_note(report, entry()["id"], "other", "pass", "x")
        with self.assertRaises(ValueError):
            compatcheck.add_note(report, entry()["id"], "l1_gating_reasons", "maybe", "x")

    def test_acceptance_is_not_recorded_without_configurations(self):
        result = compatcheck.acceptance([])
        self.assertEqual(set(result), {"manifest_sdk", "root_providers_l1", "l1_only_gating", "all_levels", "t5_degraded"})
        self.assertTrue(all(item["result"] == "not_recorded" for item in result.values()))

    def test_root_providers_need_all_three(self):
        configs = [entry(provider="Magisk"), entry(provider="KernelSU")]
        item = compatcheck.acceptance(configs)["root_providers_l1"]
        self.assertEqual(item["result"], "not_checked")
        self.assertIn("APatch", item["detail"])
        configs.append(entry(provider="APatch"))
        self.assertEqual(compatcheck.acceptance(configs)["root_providers_l1"]["result"], "pass")
        configs.append(entry(provider="APatch", detected="L1+L2"))
        self.assertEqual(compatcheck.acceptance(configs)["root_providers_l1"]["result"], "fail")
        other_model = [entry(model="Pixel 8")]
        self.assertEqual(compatcheck.acceptance(other_model)["root_providers_l1"]["result"], "not_recorded")

    def test_l1_gating_needs_the_label_and_the_manual_note(self):
        features = compatcheck.smoke_features(SMOKE_PASS) + [compatcheck.verdict("needs_labels", "pass", "x")]
        report = compatcheck.merge(None, entry(features=features))
        self.assertEqual(report["acceptance"]["l1_only_gating"]["result"], "not_checked")
        report = compatcheck.add_note(report, report["configurations"][0]["id"], "l1_gating_reasons", "pass", "ok")
        self.assertEqual(report["acceptance"]["l1_only_gating"]["result"], "pass")

    def test_all_levels_and_t5(self):
        full = entry(levels="L1+L2+L3", features=compatcheck.smoke_features(SMOKE_PASS)
                     + [compatcheck.verdict("boot_gap_hidden", "pass", "x")])
        self.assertEqual(compatcheck.acceptance([full])["all_levels"]["result"], "pass")
        t5 = entry(kind="t5", model="sdk_gphone64", features=[compatcheck.verdict("degraded_banner", "pass", "x")])
        report = compatcheck.merge(None, t5)
        self.assertEqual(report["acceptance"]["t5_degraded"]["result"], "not_checked")
        report = compatcheck.add_note(report, t5["id"], "framework_features", "pass", "ok")
        self.assertEqual(report["acceptance"]["t5_degraded"]["result"], "pass")

    def test_render_text_lists_every_item(self):
        report = compatcheck.merge(None, entry())
        text = compatcheck.render_text(report)
        for item in report["acceptance"]:
            self.assertIn(item, text)

    def test_verdict_rejects_an_unknown_result(self):
        with self.assertRaises(ValueError):
            compatcheck.verdict("x", "maybe", "")


class DriverArgsTest(unittest.TestCase):
    def test_argument_checks(self):
        with self.assertRaises(SystemExit):
            run_compat.parse_args(["run", "--levels", "L2"])
        with self.assertRaises(SystemExit):
            run_compat.parse_args(["run", "--levels", "L1", "--expected-tier", "T9"])
        with self.assertRaises(SystemExit):
            run_compat.parse_args(["note", "--config", "x", "--item", "framework_features", "--result", "pass",
                                   "--detail", "  "])
        args = run_compat.parse_args(["run", "--lab-device", "--levels", "L1+L2", "--expected-tier", "t2"])
        self.assertEqual((args.levels, args.expected_tier), ("L1+L2", "T2"))

    def test_show_without_a_report_cannot_run(self):
        with tempfile.TemporaryDirectory() as folder:
            self.assertEqual(run_compat.main(["--out", folder, "show"]), 2)


if __name__ == "__main__":
    unittest.main()
