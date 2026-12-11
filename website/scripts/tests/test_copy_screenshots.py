"""Tests for the screenshot copy script."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import helpers  # noqa: F401  (sets the import path)
from copy_screenshots import main
from helpers import run_main

PNG = b"\x89PNG\r\n\x1a\n"


class CopyScreenshotsTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.target = self.root / "website" / "src" / "assets" / "screens"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def image(self, module: str, name: str, data: bytes = PNG) -> Path:
        folder = self.root / module / "build" / "outputs" / "docs-screens"
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / name
        path.write_bytes(data)
        return path

    def run_copy(self, *extra: str) -> tuple[int, str, str]:
        return run_main(main, ["--root", str(self.root), *extra])

    def test_copies_from_every_module_and_deletes_stale(self) -> None:
        self.image("ui/feature-status", "status-clear.png")
        self.image("ui/feature-map", "map.png", PNG + b"map")
        self.image("app", "shell.png")
        self.target.mkdir(parents=True)
        (self.target / "old-screen.png").write_bytes(PNG)
        (self.target / "keep.txt").write_text("not an image")

        code, out, _ = self.run_copy()

        self.assertEqual(code, 0)
        self.assertEqual(sorted(p.name for p in self.target.glob("*.png")), ["map.png", "shell.png", "status-clear.png"])
        self.assertEqual((self.target / "map.png").read_bytes(), PNG + b"map")
        self.assertTrue((self.target / "keep.txt").exists())
        self.assertIn("Deleted old-screen.png", out)

    def test_unchanged_images_are_not_copied_again(self) -> None:
        self.image("ui/feature-status", "status-clear.png")
        self.assertEqual(self.run_copy()[0], 0)
        code, out, _ = self.run_copy()
        self.assertEqual(code, 0)
        self.assertIn("1 images, 0 changed, 0 deleted", out)

    def test_no_images_fails(self) -> None:
        code, _, err = self.run_copy()
        self.assertEqual(code, 1)
        self.assertIn("Run the record task first", err)

    def test_same_name_in_two_modules_fails_and_copies_nothing(self) -> None:
        self.image("ui/feature-status", "status.png")
        self.image("ui/feature-health", "status.png")
        code, _, err = self.run_copy()
        self.assertEqual(code, 2)
        self.assertIn("status.png: written by", err)
        self.assertFalse(self.target.exists())

    def test_bad_name_fails(self) -> None:
        self.image("ui/feature-status", "Status_Clear.png")
        code, _, err = self.run_copy()
        self.assertEqual(code, 2)
        self.assertIn("lower-case words joined by hyphens", err)

    def test_dry_run_changes_nothing(self) -> None:
        self.image("ui/feature-status", "status-clear.png")
        self.target.mkdir(parents=True)
        (self.target / "old.png").write_bytes(PNG)
        code, out, _ = self.run_copy("--dry-run")
        self.assertEqual(code, 0)
        self.assertIn("Would delete old.png", out)
        self.assertIn("Would copy", out)
        self.assertEqual([p.name for p in self.target.glob("*.png")], ["old.png"])


if __name__ == "__main__":
    unittest.main()
