"""The service stage starts background jobs. The caller of service.sh reads its output until the
end, so no background job may keep a copy of that output open.

Each test stages service.sh with one helper, makes the job of that helper block (the wait command
of the helper is a fake that sleeps), and runs service.sh with its output on pipes. The caller
must see the end of the output at once, while the job still runs.
"""

from __future__ import annotations

import os
import select
import signal
import subprocess
from pathlib import Path

import pytest

import harness

# The seconds that the fake wait command blocks. It is much longer than the caller's time limit.
BLOCK_S = 40
CALLER_LIMIT_S = 20


def fake(path: Path, body: str) -> Path:
    harness.write_lf(path, "#!/bin/sh\n" + body)
    path.chmod(0o755)
    return path


# For each helper: the variables that make its background job block, as a function of the
# blocker script and a getprop fake that never says the boot is done.
def bridge_env(blocker: Path, getprop: Path) -> dict[str, str]:
    return {"NJ_BR_WAIT_BIN": blocker.as_posix()}


def privapp_env(blocker: Path, getprop: Path) -> dict[str, str]:
    return {"NJ_PA_WAIT_BOOT": blocker.as_posix(), "NJ_PA_GETPROP": getprop.as_posix()}


def orphan_env(blocker: Path, getprop: Path) -> dict[str, str]:
    return {"NJ_OR_WAIT_BOOT": blocker.as_posix(), "NJ_OR_GETPROP": getprop.as_posix()}


CASES = {
    "bridge": ("lib/bridge.sh", bridge_env),
    "privapp": ("lib/privapp.sh", privapp_env),
    "orphan": ("lib/orphan.sh", orphan_env),
}


@pytest.mark.parametrize("helper", sorted(CASES))
def test_the_caller_of_the_service_stage_sees_the_end_of_its_output(tmp_path: Path, helper: str) -> None:
    lib, make_env = CASES[helper]
    mod = tmp_path / "mod"
    harness.copy_script("service.sh", mod)
    harness.copy_script(lib, mod)
    blocker_pid = tmp_path / "blocker.pid"
    blocker = fake(tmp_path / "blocker", f'echo $$ > "{blocker_pid.as_posix()}"\nsleep {BLOCK_S}\n')
    getprop = fake(tmp_path / "getprop", "echo 0\n")
    env = dict(os.environ, NJ_DATA_DIR=(tmp_path / "data").as_posix(), **make_env(blocker, getprop))
    proc = subprocess.Popen([harness.shell(), (mod / "service.sh").as_posix()], env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        assert proc.wait(timeout=CALLER_LIMIT_S) == 0
        # The end of the output: both pipes give end of file, though the job still runs. A job
        # that keeps a copy of a pipe open leaves the read waiting, and the test fails by time.
        for pipe in (proc.stdout, proc.stderr):
            assert pipe is not None
            ready, _, _ = select.select([pipe], [], [], CALLER_LIMIT_S)
            assert ready, "the output of service.sh did not end: a background job holds it open"
            assert pipe.read() is not None
    finally:
        # End the fake wait, so that no process outlives the test.
        if blocker_pid.is_file():
            try:
                os.kill(int(blocker_pid.read_text().strip()), signal.SIGTERM)
            except (ValueError, OSError):
                pass
