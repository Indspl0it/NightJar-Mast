"""Tests for junit_require.py. Run: python3 -m unittest discover -s .github/scripts -p "test_*.py"."""
from __future__ import annotations

import io
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import junit_require  # noqa: E402

CLASS = "dev.nightjar.mast.quality.static.privacy.ApkEgressScanTest"
NAME = "the release APK has no egress outside the downloader and no tracking SDK"


def report(body: str) -> str:
    return f'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="{CLASS}" tests="1">\n{body}\n</testsuite>\n'


class JunitRequireTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp.name)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def run_main(self, *cases: str) -> tuple[int, str]:
        args = ["--reports", str(self.dir)]
        for case in cases:
            args += ["--case", case]
        out = io.StringIO()
        with redirect_stdout(out):
            code = junit_require.main(args)
        return code, out.getvalue()

    def write(self, name: str, body: str) -> None:
        (self.dir / name).write_text(report(body), encoding="utf-8")

    def test_a_passed_case_passes(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="{NAME}" time="1.2"/>')
        code, out = self.run_main(f"{CLASS}#{NAME}")
        self.assertEqual(code, 0)
        self.assertIn("passed", out)

    def test_a_skipped_case_fails(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="{NAME}"><skipped/></testcase>')
        code, out = self.run_main(f"{CLASS}#{NAME}")
        self.assertEqual(code, 1)
        self.assertIn("was skipped", out)

    def test_a_failed_case_fails(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="{NAME}"><failure message="x"/></testcase>')
        self.assertEqual(self.run_main(f"{CLASS}#{NAME}")[0], 1)

    def test_an_error_fails(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="{NAME}"><error message="x"/></testcase>')
        self.assertEqual(self.run_main(f"{CLASS}#{NAME}")[0], 1)

    def test_a_missing_case_fails(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="other"/>')
        code, out = self.run_main(f"{CLASS}#{NAME}")
        self.assertEqual(code, 1)
        self.assertIn("did not run", out)

    def test_an_unreadable_report_fails(self) -> None:
        self.write("TEST-a.xml", f'<testcase classname="{CLASS}" name="{NAME}"/>')
        (self.dir / "TEST-b.xml").write_text("<testsuite", encoding="utf-8")
        code, out = self.run_main(f"{CLASS}#{NAME}")
        self.assertEqual(code, 1)
        self.assertIn("unreadable report", out)

    def test_a_missing_folder_fails(self) -> None:
        out = io.StringIO()
        with redirect_stdout(out):
            code = junit_require.main(["--reports", str(self.dir / "absent"), "--case", f"{CLASS}#{NAME}"])
        self.assertEqual(code, 1)

    def test_reports_in_subfolders_count(self) -> None:
        (self.dir / "connected" / "device").mkdir(parents=True)
        (self.dir / "connected" / "device" / "TEST-a.xml").write_text(
            report(f'<testcase classname="{CLASS}" name="{NAME}"/>'), encoding="utf-8"
        )
        self.assertEqual(self.run_main(f"{CLASS}#{NAME}")[0], 0)

    def test_a_case_without_a_class_is_refused(self) -> None:
        with self.assertRaises(SystemExit), redirect_stdout(io.StringIO()), mock.patch("sys.stderr"):
            junit_require.main(["--reports", str(self.dir), "--case", "no-separator"])


if __name__ == "__main__":
    unittest.main()
