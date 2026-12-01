"""Tests for fuzz_targets.py. Run: python3 -m unittest discover -s .github/scripts -p "test_*.py"."""
from __future__ import annotations

import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from typing import Sequence
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import fuzz_targets  # noqa: E402


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def fuzz_crate(root: Path, folder: str, names: Sequence[str]) -> None:
    lines = ['[package]\nname = "x-fuzz"\nversion = "0.0.0"\n\n[package.metadata]\ncargo-fuzz = true\n']
    for name in names:
        lines.append(f'\n[[bin]]\nname = "{name}"\npath = "fuzz_targets/{name}.rs"\ntest = false\n')
        write(root / folder / "fuzz_targets" / f"{name}.rs", "fn main() {}\n")
    write(root / folder / "Cargo.toml", "".join(lines))


class FakeRunner:
    def __init__(self, listed: Sequence[str], failing: Sequence[str] = (), list_code: int = 0) -> None:
        self.listed = listed
        self.failing = set(failing)
        self.list_code = list_code
        self.calls: list[tuple[list[str], Path, bool]] = []

    def __call__(self, command: Sequence[str], cwd: Path, capture: bool) -> "subprocess.CompletedProcess[str]":
        self.calls.append((list(command), cwd, capture))
        if command[3] == "list":
            return subprocess.CompletedProcess(command, self.list_code, "\n".join(self.listed) + "\n", "")
        code = 1 if command[4] in self.failing else 0
        return subprocess.CompletedProcess(command, code, None, None)


class DiscoverTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_no_bridge_means_no_targets(self) -> None:
        out = io.StringIO()
        with redirect_stdout(out):
            code = fuzz_targets.main(["--root", str(self.root), "discover"])
        self.assertEqual(code, 0)
        self.assertIn("no targets", out.getvalue())

    def test_finds_targets_in_bridge_fuzz_and_every_crate(self) -> None:
        fuzz_crate(self.root, "bridge/fuzz", ["whole"])
        fuzz_crate(self.root, "bridge/crates/nj-ota/fuzz", ["ota_decode"])
        fuzz_crate(self.root, "bridge/crates/nj-diag/fuzz", ["diag_reply", "mask_decode"])
        write(self.root / "bridge/crates/nj-core/src/lib.rs", "")

        targets, errors = fuzz_targets.discover(self.root)

        self.assertEqual(errors, [])
        self.assertEqual(
            [(t.dir, t.project, t.target, t.id) for t in targets],
            [
                ("bridge/fuzz", "bridge", "whole", "bridge-whole"),
                ("bridge/crates/nj-diag/fuzz", "bridge/crates/nj-diag", "diag_reply", "nj-diag-diag_reply"),
                ("bridge/crates/nj-diag/fuzz", "bridge/crates/nj-diag", "mask_decode", "nj-diag-mask_decode"),
                ("bridge/crates/nj-ota/fuzz", "bridge/crates/nj-ota", "ota_decode", "nj-ota-ota_decode"),
            ],
        )

    def test_discover_prints_each_target_and_writes_outputs(self) -> None:
        fuzz_crate(self.root, "bridge/crates/nj-ota/fuzz", ["ota_decode"])
        output = self.root / "github_output.txt"
        out = io.StringIO()
        with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": str(output)}), redirect_stdout(out):
            code = fuzz_targets.main(["--root", str(self.root), "discover", "--github-output"])

        self.assertEqual(code, 0)
        self.assertIn("fuzz target: bridge/crates/nj-ota/fuzz ota_decode", out.getvalue())
        values = dict(line.split("=", 1) for line in output.read_text(encoding="utf-8").splitlines())
        self.assertEqual(values["has_targets"], "true")
        self.assertEqual(json.loads(values["dirs"]), ["bridge/crates/nj-ota/fuzz"])
        self.assertEqual(json.loads(values["targets"])[0]["project"], "bridge/crates/nj-ota")

    def test_layout_errors_fail(self) -> None:
        (self.root / "bridge/crates/nj-a/fuzz").mkdir(parents=True)
        write(self.root / "bridge/crates/nj-b/fuzz/Cargo.toml", '[package]\nname = "b"\n')
        write(self.root / "bridge/crates/nj-c/fuzz/Cargo.toml", '[[bin]]\nname = "gone"\n')
        write(self.root / "bridge/crates/nj-d/fuzz/Cargo.toml", "not toml [")
        fuzz_crate(self.root, "bridge/crates/nj-e/fuzz", ["fine"])

        targets, errors = fuzz_targets.discover(self.root)

        self.assertEqual([t.target for t in targets], ["fine"])
        self.assertEqual(len(errors), 4)
        self.assertIn("bridge/crates/nj-a/fuzz exists but has no Cargo.toml", errors[0])
        self.assertIn("no fuzz targets", errors[1])
        self.assertIn("source of fuzz target gone is missing", errors[2])
        self.assertIn("cannot be read", errors[3])
        with redirect_stdout(io.StringIO()):
            self.assertEqual(fuzz_targets.main(["--root", str(self.root), "discover"]), 1)

    def test_a_name_used_twice_fails(self) -> None:
        fuzz_crate(self.root, "bridge/fuzz", ["one"])
        manifest = self.root / "bridge/fuzz/Cargo.toml"
        manifest.write_text(manifest.read_text(encoding="utf-8") + '\n[[bin]]\nname = "one"\n', encoding="utf-8")

        _, errors = fuzz_targets.discover(self.root)

        self.assertIn("named twice", errors[0])


class SmokeTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        fuzz_crate(self.root, "bridge/crates/nj-qrtr/fuzz", ["qrtr_control", "qrtr_lookup"])
        self.dir = Path("bridge/crates/nj-qrtr/fuzz")

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_runs_every_target_from_the_crate_folder(self) -> None:
        runner = FakeRunner(["qrtr_control", "qrtr_lookup"])
        with redirect_stdout(io.StringIO()):
            code = fuzz_targets.smoke(self.root, self.dir, 60, runner)

        self.assertEqual(code, 0)
        project = self.root / "bridge/crates/nj-qrtr"
        self.assertEqual(
            runner.calls,
            [
                (["cargo", "+nightly", "fuzz", "list"], project, True),
                (["cargo", "+nightly", "fuzz", "run", "qrtr_control", "--", "-max_total_time=60"], project, False),
                (["cargo", "+nightly", "fuzz", "run", "qrtr_lookup", "--", "-max_total_time=60"], project, False),
            ],
        )

    def test_a_failing_target_fails_but_the_others_still_run(self) -> None:
        runner = FakeRunner(["qrtr_control", "qrtr_lookup"], failing=["qrtr_control"])
        out = io.StringIO()
        with redirect_stdout(out):
            code = fuzz_targets.smoke(self.root, self.dir, 60, runner)

        self.assertEqual(code, 1)
        self.assertEqual(len(runner.calls), 3)
        self.assertIn("qrtr_control", out.getvalue())

    def test_a_listing_that_differs_from_the_manifest_fails(self) -> None:
        runner = FakeRunner(["qrtr_control"])
        with redirect_stdout(io.StringIO()):
            self.assertEqual(fuzz_targets.smoke(self.root, self.dir, 60, runner), 1)
        self.assertEqual(len(runner.calls), 1)

    def test_a_failed_listing_fails(self) -> None:
        runner = FakeRunner([], list_code=101)
        with redirect_stdout(io.StringIO()):
            self.assertEqual(fuzz_targets.smoke(self.root, self.dir, 60, runner), 1)

    def test_bad_arguments_fail(self) -> None:
        with redirect_stdout(io.StringIO()):
            self.assertEqual(
                fuzz_targets.main(["--root", str(self.root), "smoke", "--dir", "../x", "--seconds", "60"]), 1
            )
            self.assertEqual(
                fuzz_targets.main(["--root", str(self.root), "smoke", "--dir", str(self.dir), "--seconds", "0"]), 1
            )


if __name__ == "__main__":
    unittest.main()
