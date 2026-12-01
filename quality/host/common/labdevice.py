"""Shared helpers of the host device checks: the lab gate, the check results, a device wrapper and
a log watcher. Standard library only.

The gate, the parsers and the judges are pure functions, so test_labdevice.py checks them without
a device. The device helpers wrap adb.py in this folder.

A check that changes device state runs only on the lab device that the operator names. The gate
needs two keys:
  - the --lab-device argument, and
  - the environment variable NIGHTJAR_LAB_DEVICE, set on the host (never in the repository) to
    the adb serial of the lab device (for example its "host:port" address) or its ro.serialno.
The selected device must match that value. When the variable is unset or empty, the gate refuses.
The gate never looks at the phone model: the same model can be a personal phone and a lab phone.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import threading
import time
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Sequence

sys.path.insert(0, str(Path(__file__).resolve().parent))

import adb  # noqa: E402  (path set above)

LAB_DEVICE_ENV = "NIGHTJAR_LAB_DEVICE"
MAX_SERIAL_CHARS = 64

PHONE_PROCESS = "com.android.phone"

PID_PATTERN = re.compile(r"^[0-9]{1,9}$")

# Bound every match list, so a strange device cannot fill memory.
MAX_MATCHES_PER_PATTERN = 64


class DriverError(RuntimeError):
    """The run could not start or could not continue. The report says "not_checked"."""


# --------------------------------------------------------------------------------------------
# Lab gate


@dataclass(frozen=True)
class GateDecision:
    run: bool
    reason: str


def _clean(value: str | None) -> str:
    text = (value or "").strip()
    return "" if text.lower() == "unknown" else text


def decide_gate(flag: bool, expected: str | None, adb_serial: str | None, device_serial: str | None) -> GateDecision:
    """Decide from the keys. Unknown never counts as a lab device. Reasons never print a serial.

    expected is the value of NIGHTJAR_LAB_DEVICE, None or empty when it is unset. adb_serial is
    the serial adb selected (a USB serial or a "host:port" address). device_serial is ro.serialno,
    None when it could not be read. The device passes when expected equals either of them.
    """
    if not flag:
        return GateDecision(False, "Pass --lab-device. This check runs only on the named lab device.")
    clean_expected = _clean(expected)
    if not clean_expected:
        return GateDecision(False, f"Set {LAB_DEVICE_ENV} to the adb serial or ro.serialno of the lab device.")
    if len(clean_expected) > MAX_SERIAL_CHARS or any(ch.isspace() for ch in clean_expected):
        return GateDecision(False, f"{LAB_DEVICE_ENV} must hold one serial of at most {MAX_SERIAL_CHARS} characters.")
    known = {serial for serial in (_clean(adb_serial), _clean(device_serial)) if serial}
    if not known:
        return GateDecision(False, "The device serial is not known.")
    if clean_expected not in known:
        return GateDecision(False, f"The selected device is not the one that {LAB_DEVICE_ENV} names.")
    return GateDecision(True, "lab device")


# --------------------------------------------------------------------------------------------
# Parsers


def parse_pids(text: str) -> list[int]:
    """Parse pidof output. Tokens that are not numbers are ignored. Empty when none."""
    return [int(token) for token in text.split() if PID_PATTERN.match(token)]


# --------------------------------------------------------------------------------------------
# Check results


@dataclass
class Check:
    """One checked condition. status is "pass", "fail" or "not_checked"."""

    name: str
    status: str
    detail: str = ""

    def as_dict(self) -> dict:
        return {"name": self.name, "status": self.status, "detail": self.detail}


def overall(checks: Sequence[Check]) -> str:
    """fail when any check failed, not_checked when any was not checked, else pass."""
    if not checks:
        return "not_checked"
    statuses = {check.status for check in checks}
    if "fail" in statuses:
        return "fail"
    if "not_checked" in statuses:
        return "not_checked"
    return "pass"


def exit_code(status: str) -> int:
    """0 pass, 1 fail, 2 not checked or could not run."""
    return {"pass": 0, "fail": 1}.get(status, 2)


# --------------------------------------------------------------------------------------------
# Device helpers


class Device:
    """One selected device. Every command is fixed text or built from checked values."""

    def __init__(self, serial: str, runner: Callable[..., str] | None = None, root: Callable[..., str] | None = None):
        self.serial = serial
        self._shell = runner or adb.shell
        self._root = root or adb.root_shell

    def prop(self, name: str) -> str | None:
        try:
            return self._shell(f"getprop {name}", self.serial, check=False, timeout=15).strip()
        except adb.AdbError:
            return None

    def pids(self, process: str) -> list[int]:
        try:
            return parse_pids(self._root(f"pidof {process}", self.serial, check=False, timeout=15))
        except adb.AdbError:
            return []


def open_gated_device(requested_serial: str | None, flag: bool, environ: dict[str, str] | None = None) -> Device:
    """Select the device and pass the lab gate, or raise DriverError.

    environ defaults to the process environment. The gate refuses before any device call when
    the flag or the variable is missing.
    """
    expected = (os.environ if environ is None else environ).get(LAB_DEVICE_ENV)
    if not flag or not _clean(expected):
        raise DriverError(decide_gate(flag, expected, None, None).reason)
    serial = adb.select_device(requested_serial)
    device = Device(serial)
    decision = decide_gate(flag, expected, serial, device.prop("ro.serialno"))
    if not decision.run:
        raise DriverError(decision.reason)
    return device


# --------------------------------------------------------------------------------------------
# Log watcher


@dataclass
class LogWatcher:
    """Reads new logcat lines in a thread and keeps the host time of each pattern match.

    Only match times are kept. Log lines are never stored or written, so no identifier from the
    log reaches the report.
    """

    serial: str
    patterns: dict[str, re.Pattern[str]]
    # The newest match times per pattern. Older ones fall out, so a long run stays bounded.
    matches: dict[str, deque[float]] = field(default_factory=dict)
    _proc: subprocess.Popen | None = None
    _thread: threading.Thread | None = None
    _lock: threading.Lock = field(default_factory=threading.Lock)

    def start(self) -> None:
        cmd = [adb.adb_path(), "-s", self.serial, "logcat", "-v", "threadtime", "-T", "1"]
        self._proc = subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace"
        )
        self._thread = threading.Thread(target=self._read, daemon=True)
        self._thread.start()

    def _read(self) -> None:
        proc = self._proc
        if proc is None or proc.stdout is None:
            return
        for line in proc.stdout:
            now = time.monotonic()
            for name, pattern in self.patterns.items():
                if pattern.search(line):
                    self.record(name, now)

    def record(self, name: str, when: float) -> None:
        """Keep one match time. The reader thread calls it. Tests call it directly."""
        with self._lock:
            times = self.matches.get(name)
            if times is None:
                times = deque(maxlen=MAX_MATCHES_PER_PATTERN)
                self.matches[name] = times
            times.append(when)

    def first_after(self, name: str, since: float) -> float | None:
        """Seconds from since to the first match of name at or after since. None when none."""
        with self._lock:
            times = [t for t in self.matches.get(name, []) if t >= since]
        return (min(times) - since) if times else None

    def stop(self) -> None:
        if self._proc is None:
            return
        self._proc.terminate()
        try:
            self._proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self._proc.kill()
        if self._thread is not None:
            self._thread.join(timeout=5)
