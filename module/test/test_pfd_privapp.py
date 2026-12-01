"""Tests for lib/pfd-privapp.sh, the early boot guard for the priv-app copy.

The guard runs with a POSIX shell on the host, from the real post-fs-data.sh where it matters.
The APK copy is a small file. Nothing touches a device.
"""

from __future__ import annotations

import hashlib
import os
import subprocess
import time
from pathlib import Path

import harness
from test_privapp import COPY_REL, XML_REL, installed, sh_path

GUARD = "lib/pfd-privapp.sh"
MARKER = ".nj_guard_skip_mount"
LISTED = "android.permission.MODIFY_PHONE_STATE android.permission.READ_PRECISE_PHONE_STATE"
APK = b"apk version 1"


class Mod:
    """A module dir with the guard, the post-fs-data stage, the committed XML and a data dir."""

    def __init__(self, root: Path, copy: bytes | None = APK) -> None:
        self.mod = root / "modpath"
        self.data = root / "data"
        self.data.mkdir(parents=True)
        harness.copy_script("post-fs-data.sh", self.mod)
        harness.copy_script(GUARD, self.mod)
        harness.copy_script(XML_REL, self.mod)
        if copy is not None:
            self.copy().parent.mkdir(parents=True, exist_ok=True)
            self.copy().write_bytes(copy)

    def copy(self) -> Path:
        return self.mod / COPY_REL

    def record(self, perms: str = LISTED, sha: str | None = None) -> None:
        digest = sha if sha is not None else hashlib.sha256(self.copy().read_bytes()).hexdigest()
        harness.write_lf(self.data / "privapp" / "checked", f"{digest} {perms}".rstrip() + "\n")

    def boot(self, **extra: str) -> subprocess.CompletedProcess[str]:
        """Runs post-fs-data.sh as the root manager does: by path, so $0 names the stage."""
        env = dict(os.environ, NJ_DATA_DIR=sh_path(self.data), **extra)
        return subprocess.run([harness.shell(), sh_path(self.mod) + "/post-fs-data.sh"], env=env,
                              capture_output=True, text=True, timeout=60)

    def status(self) -> dict[str, str]:
        text = (self.data / "privapp" / "boot_guard").read_text()
        return dict(line.split("=", 1) for line in text.splitlines())

    def skipped(self) -> bool:
        return (self.mod / "skip_mount").exists()

    def log(self) -> str:
        return (self.data / "privapp" / "boot_guard.log").read_text()


def test_a_checked_copy_is_mounted(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()

    proc = m.boot()

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not m.skipped()
    assert m.status()["state"] == "ok"
    assert m.status()["mount"] == "yes"


def test_a_copy_that_asks_for_no_privileged_permission_is_mounted(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record(perms="")

    m.boot()

    assert not m.skipped()
    assert m.status()["state"] == "ok"


def test_an_unlisted_permission_skips_the_mount_for_this_boot_and_is_logged(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record(perms=LISTED + " android.permission.WRITE_SECURE_SETTINGS")

    proc = m.boot()

    assert proc.returncode == 0
    assert m.skipped(), "the XML and the copy are not mounted together this boot"
    assert (m.mod / MARKER).exists()
    assert m.status()["state"] == "skipped_unlisted"
    assert m.status()["mount"] == "no"
    assert "android.permission.WRITE_SECURE_SETTINGS" in m.status()["detail"]
    assert "skipped_unlisted" in m.log()
    assert m.copy().exists() and (m.mod / XML_REL).exists(), "the guard never deletes module files"


def test_no_check_record_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)

    m.boot()

    assert m.skipped()
    assert m.status()["state"] == "skipped_no_record"


def test_a_bad_record_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    harness.write_lf(m.data / "privapp" / "checked", "not-a-digest " + LISTED + "\n")

    m.boot()

    assert m.skipped()
    assert m.status()["state"] == "skipped_no_record"


def test_a_copy_changed_after_the_check_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()
    m.copy().write_bytes(b"apk version 2")

    m.boot()

    assert m.skipped()
    assert m.status()["state"] == "skipped_changed"


def test_a_copy_that_cannot_be_read_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path, copy=None)
    m.copy().mkdir(parents=True)  # a folder in place of the APK: no readable file
    harness.write_lf(m.data / "privapp" / "checked", "ab " + LISTED + "\n")

    proc = m.boot()

    assert proc.returncode == 0
    assert m.skipped()
    assert m.status()["state"] == "skipped_unreadable"


def test_a_copy_above_the_size_limit_is_not_read_and_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()

    m.boot(NJ_PFD_PA_MAX_APK_BYTES="4")

    assert m.skipped()
    assert m.status()["state"] == "skipped_too_large"


def test_a_missing_allowlist_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()
    (m.mod / XML_REL).unlink()

    m.boot()

    assert m.skipped()
    assert m.status()["state"] == "skipped_no_allowlist"


def test_an_allowlist_for_another_package_fails_open(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()
    harness.write_lf(m.mod / XML_REL, '<permissions><privapp-permissions package="com.example.other">\n'
                     '<permission name="android.permission.MODIFY_PHONE_STATE"/>\n'
                     "</privapp-permissions></permissions>\n")

    m.boot()

    assert m.skipped()
    assert m.status()["state"] == "skipped_no_allowlist"


def test_without_a_copy_nothing_is_skipped(tmp_path: Path) -> None:
    m = Mod(tmp_path, copy=None)

    m.boot()

    assert not m.skipped()
    assert m.status()["state"] == "no_copy"


def test_the_next_passing_boot_removes_the_flag_the_guard_made(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.boot()
    assert m.skipped()

    m.record()
    m.boot()

    assert not m.skipped()
    assert not (m.mod / MARKER).exists()
    assert m.status()["mount"] == "yes"


def test_a_skip_mount_flag_from_the_person_stays(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()
    (m.mod / "skip_mount").write_text("")

    m.boot()

    assert m.skipped()
    assert not (m.mod / MARKER).exists()
    assert m.status()["mount"] == "no"


def test_a_failed_check_keeps_a_flag_from_the_person_without_a_marker(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    (m.mod / "skip_mount").write_text("")

    m.boot()

    assert m.skipped()
    assert not (m.mod / MARKER).exists(), "a later passing boot must not remove the person's flag"


def test_a_disabled_module_is_left_alone(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    (m.mod / "disable").write_text("")

    m.boot()

    assert not m.skipped()
    assert not (m.data / "privapp" / "boot_guard").exists()


def test_an_unwritable_data_dir_does_not_change_the_result_or_the_exit(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    blocker = tmp_path / "blocker"
    blocker.write_text("a file, not a folder")
    env = dict(os.environ, NJ_DATA_DIR=sh_path(tmp_path) + "/blocker/data")

    proc = subprocess.run([harness.shell(), sh_path(m.mod) + "/post-fs-data.sh"], env=env,
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0
    assert m.skipped(), "no record can be read, so the guard fails open"


def test_the_guard_never_waits(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    m.record()

    start = time.monotonic()
    proc = m.boot()

    assert proc.returncode == 0
    assert time.monotonic() - start < 20


def test_the_log_stays_bounded(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    harness.write_lf(m.data / "privapp" / "boot_guard.log", "x" * 20000 + "\n")

    m.boot()

    assert len(m.log()) < 2000


def test_the_guard_does_nothing_outside_post_fs_data(tmp_path: Path) -> None:
    m = Mod(tmp_path)
    script = f'MODDIR="{sh_path(m.mod)}"\n. "{sh_path(m.mod)}/lib/pfd-privapp.sh"\n'

    subprocess.run([harness.shell(), "-c", script], env=dict(os.environ, NJ_DATA_DIR=sh_path(m.data)),
                   capture_output=True, text=True, timeout=60)

    assert not m.skipped()
    assert not (m.data / "privapp" / "boot_guard").exists()


def test_a_copy_placed_by_the_privapp_helper_passes_the_guard(tmp_path: Path) -> None:
    env = installed(tmp_path)
    harness.copy_script("post-fs-data.sh", env.mod)
    harness.copy_script(GUARD, env.mod)

    proc = subprocess.run([harness.shell(), sh_path(env.mod) + "/post-fs-data.sh"], env=env.env(),
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0
    assert not (env.mod / "skip_mount").exists(), (env.data / "privapp" / "boot_guard").read_text()
    record = (env.data / "privapp" / "checked").read_text().split()
    assert record[0] == hashlib.sha256(env.copy().read_bytes()).hexdigest()


def test_a_refreshed_copy_gets_a_new_record_and_passes(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_apk(b"apk version 2")
    env.call("nj_privapp_boot")
    harness.copy_script("post-fs-data.sh", env.mod)
    harness.copy_script(GUARD, env.mod)

    subprocess.run([harness.shell(), sh_path(env.mod) + "/post-fs-data.sh"], env=env.env(),
                   capture_output=True, text=True, timeout=60)

    assert not (env.mod / "skip_mount").exists(), (env.data / "privapp" / "boot_guard").read_text()
