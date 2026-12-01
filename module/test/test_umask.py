"""Tests that the boot module scripts take a root-only umask.

The root manager runs the scripts with umask 0, and the bridge inherits it. Without the fix, the
supervisor files, the firewall lock and the bridge state folders get mode 0666 and 0777. The test
sets umask 0 in a host shell, sources the real script text and reads the mask back. Nothing here
touches a device.
"""

from __future__ import annotations

import re
import subprocess
from pathlib import Path

import harness

MODULE = harness.MODULE_DIR


def _mask_after_source(script: Path) -> str:
    result = subprocess.run(
        ["sh", "-c", f'umask 0; . "{script.as_posix()}" >/dev/null 2>&1; umask'],
        capture_output=True,
        text=True,
        check=False,
    )
    return result.stdout.strip()


def test_the_bridge_starter_sets_a_root_only_mask() -> None:
    assert _mask_after_source(MODULE / "lib" / "bridge.sh").lstrip("0") == "77"


def test_the_stage_scripts_set_the_mask_before_they_load_any_helper() -> None:
    for name in ("service.sh", "post-fs-data.sh"):
        lines = (MODULE / name).read_text(encoding="utf-8").splitlines()
        code = [line for line in lines if line.strip() and not line.lstrip().startswith("#")]
        umask_at = next(i for i, line in enumerate(code) if re.fullmatch(r"umask 077", line.strip()))
        source_at = next(i for i, line in enumerate(code) if re.match(r"\s*(\. |for )", line))
        assert umask_at < source_at, name
