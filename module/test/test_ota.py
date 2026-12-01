"""Tests for lib/ota.sh, the system update check of the boot module.

The helper runs with a POSIX shell on the host. getprop and date are fake scripts that print the
values from files. Nothing here touches a device.
"""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import harness

FP_A = "Brand/model/device:16/TEST.250101.001/A.01:user/release-keys"
FP_B = "Brand/model/device:16/TEST.250101.001/A.02:user/release-keys"
FP_C = "Brand/model/device:16/TEST.250101.001/A.03:user/release-keys"

FAKE_GETPROP = """#!/bin/sh
[ "$1" = "ro.build.fingerprint" ] && cat "$NJ_TEST_DIR/fingerprint" 2>/dev/null
exit 0
"""

FAKE_DATE = """#!/bin/sh
echo 1700000000
"""


class Box:
    """A module dir with lib/ota.sh and service.sh, a data dir and fake tools."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.data = root / "data"
        self.bin = root / "bin"
        harness.copy_script("service.sh", self.mod)
        harness.copy_script("lib/ota.sh", self.mod)
        self.data.mkdir(parents=True)
        self.bin.mkdir(parents=True)
        for name, body in (("getprop", FAKE_GETPROP), ("date", FAKE_DATE)):
            harness.write_lf(self.bin / name, body)
            (self.bin / name).chmod(0o755)

    def fingerprint(self, value: str | None) -> None:
        path = self.root / "fingerprint"
        if value is None:
            if path.exists():
                path.unlink()
        else:
            path.write_text(value + "\n")

    def env(self) -> dict[str, str]:
        return dict(
            os.environ,
            NJ_DATA_DIR=self.data.as_posix(),
            NJ_TEST_DIR=self.root.as_posix(),
            NJ_OTA_GETPROP=(self.bin / "getprop").as_posix(),
            NJ_OTA_DATE=(self.bin / "date").as_posix(),
        )

    def boot(self) -> subprocess.CompletedProcess[str]:
        """Runs the service stage. Without lib/bridge.sh it starts no bridge."""
        return subprocess.run([harness.shell(), (self.mod / "service.sh").as_posix()], env=self.env(),
                              capture_output=True, text=True, timeout=60)

    def last(self) -> str | None:
        path = self.data / "ota" / "fingerprint"
        return path.read_text().strip() if path.exists() else None

    def flag(self) -> dict[str, str] | None:
        path = self.data / "ota-detected"
        if not path.exists():
            return None
        return dict(line.split("=", 1) for line in path.read_text().splitlines())


def test_the_first_boot_records_the_build_and_reports_no_update(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.fingerprint(FP_A)

    proc = box.boot()

    assert proc.returncode == 0, proc.stderr
    assert box.last() == FP_A
    assert box.flag() is None


def test_the_same_build_reports_no_update(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.fingerprint(FP_A)
    box.boot()

    box.boot()

    assert box.flag() is None


def test_a_new_build_writes_the_flag_with_the_old_and_the_new_fingerprint(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.fingerprint(FP_A)
    box.boot()
    box.fingerprint(FP_B)

    box.boot()

    assert box.flag() == {"old": FP_A, "new": FP_B, "detected_at": "1700000000"}
    assert box.last() == FP_B
    assert not list((box.data).rglob("*.tmp"))


def test_two_updates_before_the_check_keep_the_oldest_fingerprint(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.fingerprint(FP_A)
    box.boot()
    box.fingerprint(FP_B)
    box.boot()
    box.fingerprint(FP_C)

    box.boot()

    assert box.flag()["old"] == FP_A
    assert box.flag()["new"] == FP_C


def test_after_the_check_removes_the_flag_the_next_update_starts_from_the_checked_build(
        tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.fingerprint(FP_A)
    box.boot()
    box.fingerprint(FP_B)
    box.boot()
    (box.data / "ota-detected").unlink()
    box.fingerprint(FP_C)

    box.boot()

    assert box.flag()["old"] == FP_B


def test_a_missing_or_bad_fingerprint_changes_nothing(tmp_path: Path) -> None:
    for index, value in enumerate([None, "", "has space/x", "a=b", "x" * 257]):
        box = Box(tmp_path / str(index))
        box.fingerprint(FP_A)
        box.boot()
        box.fingerprint(value)

        proc = box.boot()

        assert proc.returncode == 0, proc.stderr
        assert box.last() == FP_A, value
        assert box.flag() is None, value


def test_a_damaged_stored_value_is_recorded_again_without_an_update_report(tmp_path: Path) -> None:
    box = Box(tmp_path)
    (box.data / "ota").mkdir()
    (box.data / "ota" / "fingerprint").write_bytes(b"\x00\x01 broken")
    box.fingerprint(FP_B)

    box.boot()

    assert box.last() == FP_B
    assert box.flag() is None


def test_a_disabled_module_checks_nothing(tmp_path: Path) -> None:
    box = Box(tmp_path)
    (box.mod / "disable").write_text("")
    box.fingerprint(FP_A)

    box.boot()

    assert box.last() is None
