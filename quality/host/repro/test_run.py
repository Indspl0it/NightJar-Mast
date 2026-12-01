"""Tests for the reproducible-build driver. Standard library only, no Gradle and no git needed.

Run from this directory: python -m unittest test_run
"""

import io
import json
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

import run


def write_zip(path: Path, entries, date_time=(2026, 1, 1, 0, 0, 0)):
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries:
            info = zipfile.ZipInfo(name, date_time=date_time)
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data)


def report():
    return run.Report(commit="c" * 40, epoch=1767225600, task=run.DEFAULT_TASK, mode="host:test", started="now")


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def apk(self, run_name, entries, **kwargs):
        path = self.root / run_name / "app/build/outputs/apk/release/app-release-unsigned.apk"
        write_zip(path, entries, **kwargs)
        return path

    def test_identical_apks_pass(self):
        entries = [("classes.dex", b"dex"), ("AndroidManifest.xml", b"manifest")]
        self.apk("a", entries)
        self.apk("b", entries)
        r = report()
        run.compare(run.collect_apks(self.root / "a"), run.collect_apks(self.root / "b"), r, 10)
        self.assertEqual(r.result, "identical")
        self.assertEqual(len(r.apks_a), 1)

    def test_changed_entry_content_is_named(self):
        self.apk("a", [("classes.dex", b"dex-1"), ("res/x.xml", b"same")])
        self.apk("b", [("classes.dex", b"dex-2"), ("res/x.xml", b"same")])
        r = report()
        run.compare(run.collect_apks(self.root / "a"), run.collect_apks(self.root / "b"), r, 10)
        self.assertEqual(r.result, "different")
        self.assertEqual(r.differing[0].content_differs, ["classes.dex"])
        self.assertEqual(r.differing[0].metadata_differs, [])

    def test_timestamp_only_difference_is_metadata(self):
        entries = [("classes.dex", b"dex")]
        self.apk("a", entries, date_time=(2026, 1, 1, 0, 0, 0))
        self.apk("b", entries, date_time=(2026, 1, 2, 0, 0, 0))
        r = report()
        run.compare(run.collect_apks(self.root / "a"), run.collect_apks(self.root / "b"), r, 10)
        self.assertEqual(r.result, "different")
        self.assertEqual(r.differing[0].metadata_differs, ["classes.dex"])
        self.assertEqual(r.differing[0].content_differs, [])

    def test_entry_order_and_extra_entries_are_reported(self):
        self.apk("a", [("a.txt", b"1"), ("b.txt", b"2"), ("only-a", b"x")])
        self.apk("b", [("b.txt", b"2"), ("a.txt", b"1"), ("only-b", b"y")])
        diff = run.zip_entry_diff(
            "x",
            self.root / "a/app/build/outputs/apk/release/app-release-unsigned.apk",
            self.root / "b/app/build/outputs/apk/release/app-release-unsigned.apk",
        )
        self.assertTrue(diff.order_differs)
        self.assertEqual(diff.only_in_a, ["only-a"])
        self.assertEqual(diff.only_in_b, ["only-b"])

    def test_missing_apk_in_one_run_fails(self):
        self.apk("a", [("classes.dex", b"dex")])
        write_zip(self.root / "a/feature/build/outputs/apk/release/extra.apk", [("x", b"1")])
        self.apk("b", [("classes.dex", b"dex")])
        r = report()
        run.compare(run.collect_apks(self.root / "a"), run.collect_apks(self.root / "b"), r, 10)
        self.assertEqual(r.result, "different")
        self.assertEqual(r.only_in_a, ["feature/build/outputs/apk/release/extra.apk"])

    def test_no_apk_is_an_error_not_a_pass(self):
        (self.root / "a").mkdir()
        (self.root / "b").mkdir()
        r = report()
        run.compare(run.collect_apks(self.root / "a"), run.collect_apks(self.root / "b"), r, 10)
        self.assertEqual(r.result, "error")

    def test_apks_outside_the_output_folder_are_ignored(self):
        write_zip(self.root / "a/libs/vendor.apk", [("x", b"1")])
        self.assertEqual(run.collect_apks(self.root / "a"), {})

    def test_corrupt_apk_is_reported_not_raised(self):
        a = self.root / "a.apk"
        b = self.root / "b.apk"
        a.write_bytes(b"not a zip")
        b.write_bytes(b"also not a zip")
        diff = run.zip_entry_diff("x", a, b)
        self.assertIsNotNone(diff.zip_error)

    def test_report_files_are_written_and_bounded(self):
        r = report()
        r.result = "different"
        diff = run.ApkDiff(name="app/build/outputs/apk/release/a.apk", sha_a="1", sha_b="2")
        diff.content_differs = [f"res/{i}.xml" for i in range(run.MAX_LISTED_ENTRIES + 5)]
        r.differing.append(diff)
        out = self.root / "out"
        run.write_report(r, out)
        data = json.loads((out / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(data["result"], "different")
        listed = data["differing"][0]["content_differs"]
        self.assertEqual(len(listed), run.MAX_LISTED_ENTRIES + 1)
        self.assertEqual(listed[-1], "... and 5 more")
        self.assertIn("DIFFERENT", (out / "report.txt").read_text(encoding="utf-8").upper())


class SafeExtractTest(unittest.TestCase):
    def tar_with(self, name, linkname=None):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w") as tar:
            info = tarfile.TarInfo(name)
            if linkname is None:
                data = b"x"
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
            else:
                info.type = tarfile.SYMTYPE
                info.linkname = linkname
                tar.addfile(info)
        buffer.seek(0)
        return tarfile.open(fileobj=buffer, mode="r")

    def test_member_leaving_the_target_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(run.ReproError):
                run.safe_extract(self.tar_with("../evil.txt"), Path(tmp))

    def test_link_leaving_the_target_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(run.ReproError):
                run.safe_extract(self.tar_with("link", linkname="../../etc/passwd"), Path(tmp))

    def test_normal_member_is_extracted(self):
        with tempfile.TemporaryDirectory() as tmp:
            run.safe_extract(self.tar_with("dir/file.txt"), Path(tmp))
            self.assertTrue((Path(tmp) / "dir/file.txt").is_file())


class EnvironmentTest(unittest.TestCase):
    def test_runs_differ_in_path_zone_locale_and_umask(self):
        a, b = run.VARIANTS
        self.assertNotEqual(a.name, b.name)
        self.assertNotEqual(a.tz, b.tz)
        self.assertNotEqual(a.lang, b.lang)
        self.assertNotEqual(a.umask, b.umask)

    def test_epoch_is_fixed_and_signing_values_are_removed(self):
        import os
        from unittest import mock

        with mock.patch.dict(os.environ, {"NJ_SIGNING_STORE": "x", "ORG_GRADLE_PROJECT_signingKey": "y"}):
            env = run.run_env(run.VARIANTS[0], 1767225600, Path("/tmp/gh"))
        self.assertEqual(env["SOURCE_DATE_EPOCH"], "1767225600")
        self.assertNotIn("NJ_SIGNING_STORE", env)
        self.assertNotIn("ORG_GRADLE_PROJECT_signingKey", env)

    def test_bad_arguments_are_refused(self):
        with self.assertRaises(SystemExit):
            run.parse_args(["--timeout-min", "0"])
        with self.assertRaises(SystemExit):
            run.parse_args(["--task", "--offline"])


if __name__ == "__main__":
    unittest.main()
