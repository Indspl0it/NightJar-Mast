"""Tests for lib/pfd-gnss.sh, the GNSS configuration overlay mount at early boot.

The helper runs from the real post-fs-data.sh with a POSIX shell on the host. mount and chcon
are fakes that record their arguments. The "phone files" are files in the test folder, and the
mount table is a test file. Nothing touches a device.
"""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import harness
from test_privapp import sh_path

HELPER = "lib/pfd-gnss.sh"
LABEL = "u:object_r:vendor_configs_file:s0"
# A synthetic stock gps.conf.
STOCK = (
    "# synthetic test file\n"
    "SUPL_HOST=supl.example.invalid\n"
    "SUPL_MODE=3\n"
    "SUPL_ES=1\n"
    "USE_EMERGENCY_PDN_FOR_EMERGENCY_SUPL=1\n"
    "CP_MTLR_ES=0\n"
)
OVERLAY = STOCK.replace("SUPL_HOST=supl.example.invalid", "SUPL_HOST=").replace("SUPL_MODE=3", "SUPL_MODE=0")


class Box:
    """A module dir with post-fs-data.sh and the helper, a data dir, a phone dir and fake tools."""

    def __init__(self, root: Path) -> None:
        self.mod = root / "modpath"
        self.data = root / "data"
        self.phone = root / "phone"
        self.bin = root / "bin"
        self.calls = root / "calls.txt"
        self.mountinfo = root / "mountinfo"
        for folder in (self.data, self.phone, self.bin):
            folder.mkdir(parents=True)
        harness.copy_script("post-fs-data.sh", self.mod)
        harness.copy_script(HELPER, self.mod)
        harness.write_lf(self.mountinfo, "20 1 0:1 / / rw - ext4 /dev/root rw\n")
        self.calls.write_text("")
        self.tool("mount", 'echo "mount $*" >> "$NJ_TEST_CALLS"\n')
        self.tool("chcon", 'echo "chcon $*" >> "$NJ_TEST_CALLS"\n')

    def tool(self, name: str, body: str, code: int = 0) -> None:
        path = self.bin / name
        harness.write_lf(path, f"#!/bin/sh\n{body}exit {code}\n")
        path.chmod(0o755)

    def overlay_dir(self) -> Path:
        return self.data / "overlay"

    def phone_file(self, rel: str, text: str = STOCK) -> str:
        path = self.phone / rel
        harness.write_lf(path, text)
        return sh_path(path.parent) + "/" + path.name

    def overlay(self, name: str = "gps.conf", text: str = OVERLAY, target: str | None = None,
                label: str = LABEL, flags: bool = True) -> None:
        folder = self.overlay_dir()
        harness.write_lf(folder / name, text)
        if target is not None:
            harness.write_lf(folder / f"{name}.target", f"{target}\n{label}\n")
        if flags:
            (folder / f"{name}.enabled").write_text("")
            (folder / "enabled").write_text("")

    def boot(self) -> subprocess.CompletedProcess[str]:
        env = dict(
            os.environ,
            NJ_DATA_DIR=sh_path(self.data),
            NJ_PFD_GN_MOUNT=sh_path(self.bin) + "/mount",
            NJ_PFD_GN_CHCON=sh_path(self.bin) + "/chcon",
            NJ_PFD_GN_MOUNTINFO=sh_path(self.mountinfo.parent) + "/" + self.mountinfo.name,
            NJ_PFD_GN_KMSG=sh_path(self.data) + "/no-kmsg",
            NJ_TEST_CALLS=sh_path(self.calls.parent) + "/" + self.calls.name,
        )
        return subprocess.run([harness.shell(), sh_path(self.mod) + "/post-fs-data.sh"], env=env,
                              capture_output=True, text=True, timeout=60)

    def calls_made(self) -> list[str]:
        return self.calls.read_text().splitlines()

    def status(self) -> dict[str, str]:
        text = (self.overlay_dir() / "boot_status").read_text()
        return dict(line.split("=", 1) for line in text.splitlines() if line)


def test_a_flagged_overlay_is_labelled_and_bound_over_the_profile_path(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)

    proc = box.boot()

    assert proc.returncode == 0, proc.stdout + proc.stderr
    overlay = sh_path(box.overlay_dir()) + "/gps.conf"
    assert box.calls_made() == [
        f"chcon {LABEL} {overlay}",
        f"mount -o bind {overlay} {target}",
    ]
    assert box.status() == {"gps.conf": "mounted", "izat.conf": "off", "gps_debug.conf": "off"}
    assert "gps.conf=mounted" in (box.overlay_dir() / "boot.log").read_text()


def test_without_the_master_flag_nothing_is_mounted(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)
    (box.overlay_dir() / "enabled").unlink()

    box.boot()

    assert box.calls_made() == []
    assert box.status()["gps.conf"] == "off"


def test_after_restore_removed_the_flags_nothing_is_mounted(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    # Restore removes "enabled" and every "*.enabled". The overlay files stay.
    box.overlay(target=target, flags=False)

    box.boot()

    assert box.calls_made() == []
    assert set(box.status().values()) == {"off"}


def test_without_an_overlay_folder_the_helper_does_nothing(tmp_path: Path) -> None:
    box = Box(tmp_path)

    proc = box.boot()

    assert proc.returncode == 0
    assert box.calls_made() == []
    assert not box.overlay_dir().exists()


def test_the_mount_does_not_compare_any_line_with_the_phone_file(tmp_path: Path) -> None:
    box = Box(tmp_path)
    # The phone file after a system update differs from the overlay in lines other than the
    # edited keys. The overlay is the file the user's last change made, so it is mounted as is.
    target = box.phone_file("odm/etc/gps.conf", STOCK.replace("SUPL_ES=1", "SUPL_ES=0"))
    box.overlay(target=target)

    box.boot()

    assert len(box.calls_made()) == 2
    assert box.status()["gps.conf"] == "mounted"


def test_bad_targets_and_labels_are_not_mounted(tmp_path: Path) -> None:
    box = Box(tmp_path)
    real = box.phone_file("odm/etc/gps.conf")
    cases = {
        "relative/gps.conf": "bad_target",
        real.replace("/gps.conf", "/../etc/gps.conf"): "bad_target",
        real.replace("gps.conf", "izat.conf"): "bad_target",
        real.replace("/etc/", "/e tc/"): "bad_target",
        "": "bad_target",
        real.replace("odm", "missing"): "target_missing",
    }
    for target, state in cases.items():
        box.overlay(target=target)
        box.calls.write_text("")
        box.boot()
        assert box.calls_made() == [], target
        assert box.status()["gps.conf"] == state, target

    for label in ("", "u:r:su:s0", "u:object_r:Bad-Type:s0"):
        box.overlay(target=real, label=label)
        box.calls.write_text("")
        box.boot()
        assert box.calls_made() == [], label
        assert box.status()["gps.conf"] == "no_label", label


def test_a_missing_or_empty_overlay_is_not_mounted(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(text="", target=target)

    box.boot()
    assert box.status()["gps.conf"] == "bad_size"

    (box.overlay_dir() / "gps.conf").unlink()
    box.boot()
    assert box.status()["gps.conf"] == "overlay_missing"
    assert box.calls_made() == []


def test_a_target_that_is_mounted_already_is_not_mounted_again(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)
    harness.write_lf(box.mountinfo, f"20 1 0:1 / / rw - ext4 /dev/root rw\n31 20 0:2 / {target} rw - ext4 /dev/x rw\n")

    box.boot()

    assert box.calls_made() == []
    assert box.status()["gps.conf"] == "already_mounted"


def test_an_unreadable_mount_table_counts_as_mounted(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)
    box.mountinfo.unlink()

    box.boot()

    assert box.calls_made() == []
    assert box.status()["gps.conf"] == "already_mounted"


def test_a_label_or_mount_failure_is_recorded_and_the_boot_goes_on(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)
    box.tool("chcon", 'echo "chcon $*" >> "$NJ_TEST_CALLS"\n', code=1)

    proc = box.boot()

    assert proc.returncode == 0
    assert [c.split()[0] for c in box.calls_made()] == ["chcon"]
    assert box.status()["gps.conf"] == "label_failed"

    box.tool("chcon", 'echo "chcon $*" >> "$NJ_TEST_CALLS"\n')
    box.tool("mount", 'echo "mount $*" >> "$NJ_TEST_CALLS"\n', code=32)
    box.calls.write_text("")
    box.boot()
    assert box.status()["gps.conf"] == "mount_failed"


def test_each_overlay_is_decided_alone(tmp_path: Path) -> None:
    box = Box(tmp_path)
    gps = box.phone_file("odm/etc/gps.conf")
    izat = box.phone_file("vendor/etc/izat.conf", "XTRA_SERVER_1=x.invalid\n")
    box.overlay(target=gps)
    box.overlay("izat.conf", text="XTRA_SERVER_1=\n", target=izat)
    box.overlay("gps_debug.conf", text="SUPL_MODE=0\n", target="relative/gps_debug.conf")

    box.boot()

    mounts = [c for c in box.calls_made() if c.startswith("mount")]
    assert len(mounts) == 2
    assert box.status() == {"gps.conf": "mounted", "izat.conf": "mounted", "gps_debug.conf": "bad_target"}


def test_the_helper_does_nothing_when_another_stage_loads_it(tmp_path: Path) -> None:
    box = Box(tmp_path)
    target = box.phone_file("odm/etc/gps.conf")
    box.overlay(target=target)
    script = f'. "{sh_path(box.mod)}/{HELPER}"\n'
    env = dict(os.environ, NJ_DATA_DIR=sh_path(box.data), NJ_TEST_CALLS=sh_path(box.calls.parent) + "/calls.txt")

    subprocess.run([harness.shell(), "-c", script], env=env, capture_output=True, text=True, timeout=60)

    assert box.calls_made() == []
