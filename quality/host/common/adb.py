#!/usr/bin/env python3
"""Small adb helper for host-side test scripts. Standard library only.

Functions:
    list_devices()        serials of devices in the "device" state
    select_device()       pick one serial: argument, ANDROID_SERIAL, or the only device
    root_shell()          run a command as root (su -c)
    pull()                copy a file from the device
    capture_logcat()      collect logcat output for a number of seconds

Run on a lab device only for tests that change state. A personal phone takes read-only probes.
"""

from __future__ import annotations

import os
import re
import shlex
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Sequence

DEFAULT_TIMEOUT_S = 60


class AdbError(RuntimeError):
    """The adb command failed or the device selection is not clear."""


# Commands the project bans on every device. Checked on the command text before it is sent.
_BANNED = (
    re.compile(r"\breboot\b[^;&|]*\b(edl|bootloader)\b"),
    re.compile(r"\bfastboot\b"),
    re.compile(r"(^|[\s;&|(])dd\s"),
    re.compile(r"(^|[\s;&|(])rm\s[^;&|]*/(data|mnt)/vendor"),
)


def _refuse_banned(command: str) -> None:
    for pattern in _BANNED:
        if pattern.search(command):
            raise AdbError(f"Refused: command matches a banned operation: {command}")


def adb_path() -> str:
    """Find the adb executable: ADB env var, PATH, then ANDROID_HOME/platform-tools."""
    explicit = os.environ.get("ADB")
    if explicit:
        return explicit
    found = shutil.which("adb")
    if found:
        return found
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if home:
        for name in ("adb", "adb.exe"):
            candidate = Path(home) / "platform-tools" / name
            if candidate.is_file():
                return str(candidate)
    raise AdbError("adb not found. Put adb on PATH or set ADB.")


def run(
    args: Sequence[str],
    serial: str | None = None,
    timeout: float = DEFAULT_TIMEOUT_S,
    check: bool = True,
) -> subprocess.CompletedProcess:
    """Run one adb command. With a serial, target that device. Banned commands are refused."""
    _refuse_banned(" ".join(args))
    cmd = [adb_path()]
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    try:
        result = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )
    except subprocess.TimeoutExpired as error:
        raise AdbError(f"adb timed out after {timeout} s: {' '.join(args)}") from error
    if check and result.returncode != 0:
        raise AdbError(
            f"adb failed ({result.returncode}): {' '.join(args)}\n{result.stderr.strip()}"
        )
    return result


def list_devices() -> list[str]:
    """Serials of devices in the "device" state. Offline and unauthorized devices are skipped."""
    out = run(["devices"]).stdout.splitlines()[1:]
    serials = []
    for line in out:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def select_device(requested: str | None = None) -> str:
    """Return the serial to use.

    Order: the requested serial, then ANDROID_SERIAL, then the only connected device.
    Fails when no device or several devices are connected and none is chosen.
    """
    devices = list_devices()
    wanted = requested or os.environ.get("ANDROID_SERIAL")
    if wanted:
        if wanted not in devices:
            raise AdbError(f"Device {wanted} is not connected. Connected: {devices or 'none'}.")
        return wanted
    if not devices:
        raise AdbError("No device connected.")
    if len(devices) > 1:
        raise AdbError(f"Several devices connected: {devices}. Pass a serial or set ANDROID_SERIAL.")
    return devices[0]


def shell(
    command: str, serial: str | None = None, timeout: float = DEFAULT_TIMEOUT_S, check: bool = True
) -> str:
    """Run a shell command as the shell user. Return stdout. Banned commands are refused."""
    _refuse_banned(command)
    return run(["shell", command], serial, timeout, check).stdout


def root_shell(
    command: str, serial: str | None = None, timeout: float = DEFAULT_TIMEOUT_S, check: bool = True
) -> str:
    """Run a shell command as root with su. Return stdout. Banned commands are refused."""
    _refuse_banned(command)
    return shell(f"su -c {shlex.quote(command)}", serial, timeout, check)


def pull(remote: str, local: str | os.PathLike, serial: str | None = None, root: bool = False) -> Path:
    """Copy a file from the device to a local path. With root, stage it through a readable path."""
    target = Path(local)
    target.parent.mkdir(parents=True, exist_ok=True)
    if not root:
        run(["pull", remote, str(target)], serial)
        return target
    staging = f"/data/local/tmp/nj_pull_{os.getpid()}"
    try:
        root_shell(f"cp {shlex.quote(remote)} {staging} && chmod 644 {staging}", serial)
        run(["pull", staging, str(target)], serial)
    finally:
        shell(f"rm -f {staging}", serial, check=False)
    return target


def capture_logcat(
    seconds: float,
    out_file: str | os.PathLike,
    serial: str | None = None,
    filters: Sequence[str] = (),
    clear_first: bool = False,
) -> Path:
    """Collect logcat output for the given number of seconds and write it to a file.

    The log buffer is cleared only when clear_first is True. Leave it False on a personal phone.
    """
    target = Path(out_file)
    target.parent.mkdir(parents=True, exist_ok=True)
    if clear_first:
        run(["logcat", "-c"], serial)
    cmd = [adb_path()]
    if serial:
        cmd += ["-s", serial]
    cmd += ["logcat", "-v", "threadtime", *filters]
    with open(target, "w", encoding="utf-8", errors="replace") as sink:
        proc = subprocess.Popen(cmd, stdout=sink, stderr=subprocess.DEVNULL)
        try:
            time.sleep(seconds)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
    return target


def main(argv: Sequence[str]) -> int:
    """Print the selected device serial. Useful as a quick check."""
    try:
        print(select_device(argv[1] if len(argv) > 1 else None))
    except AdbError as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
