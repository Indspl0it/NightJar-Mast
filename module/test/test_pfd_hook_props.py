"""Tests for lib/pfd-00-hook-props.sh, which moves a list of hook ids to one property for each hook.

The helper runs from the real post-fs-data.sh with a POSIX shell on the host. Properties are files in
the test's temporary folder. Nothing touches a device.
"""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import harness

HELPER = "lib/pfd-00-hook-props.sh"


def _run(tmp_path: Path, props: dict[str, str]) -> Path:
    mod = tmp_path / "modpath"
    harness.copy_script("post-fs-data.sh", mod)
    harness.copy_script(HELPER, mod)
    store = tmp_path / "props"
    store.mkdir()
    for name, value in props.items():
        (store / name).write_text(value)
    get = tmp_path / "getprop"
    get.write_text('#!/bin/sh\ncat "%s/$1" 2>/dev/null\nexit 0\n' % store.as_posix())
    put = tmp_path / "setprop"
    put.write_text('#!/bin/sh\nprintf %%s "$2" > "%s/$1"\n' % store.as_posix())
    get.chmod(0o755)
    put.chmod(0o755)
    env = dict(
        os.environ,
        NJ_DATA_DIR=(tmp_path / "data").as_posix(),
        NJ_PFD_HP_GETPROP=get.as_posix(),
        NJ_PFD_HP_SETPROP=put.as_posix(),
    )
    for _ in range(2):  # the second run changes nothing
        proc = subprocess.run(
            [harness.shell(), (mod / "post-fs-data.sh").as_posix()],
            env=env, capture_output=True, text=True, timeout=60,
        )
        assert proc.returncode == 0, proc.stderr
    return store


def test_the_off_list_moves_to_one_property_for_each_hook_once(tmp_path: Path) -> None:
    store = _run(
        tmp_path,
        {"persist.nightjar.mast.hook.off": "cb_watch,Bad-Id; oplus_keylog 9x", "persist.nightjar.mast.hook.disabled": "1"},
    )
    assert (store / "persist.nightjar.mast.hook.off.cb_watch").read_text() == "1"
    assert (store / "persist.nightjar.mast.hook.off.oplus_keylog").read_text() == "1"
    # Names that are not valid hook ids are left out.
    assert not (store / "persist.nightjar.mast.hook.off.Bad-Id").exists()
    assert not (store / "persist.nightjar.mast.hook.off.9x").exists()
    assert (store / "persist.nightjar.mast.hook.off").read_text() == ""
    assert (store / "persist.nightjar.mast.hook.disabled").read_text() == "1"


def test_no_list_changes_nothing(tmp_path: Path) -> None:
    store = _run(tmp_path, {"persist.nightjar.mast.hook.disabled": "1"})
    assert sorted(p.name for p in store.iterdir()) == ["persist.nightjar.mast.hook.disabled"]


def test_properties_of_another_nightjar_app_are_never_read_or_written(tmp_path: Path) -> None:
    store = _run(tmp_path, {"persist.nightjar.hook.off": "cb_watch", "persist.nightjar.hook.disabled": "1"})
    assert (store / "persist.nightjar.hook.off").read_text() == "cb_watch"
    assert (store / "persist.nightjar.hook.disabled").read_text() == "1"
    assert sorted(p.name for p in store.iterdir()) == ["persist.nightjar.hook.disabled", "persist.nightjar.hook.off"]
