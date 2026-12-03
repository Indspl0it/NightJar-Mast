#!/usr/bin/env python3
"""Battery measurement method check: per-UID batterystats against /proc CPU time of the bridge.

The bridge runs as root, so batterystats puts its CPU time on UID 0, together with every other root
process. This script samples both views over the same window and prints their difference:

- batterystats, per UID, from "dumpsys batterystats --checkin": CPU user and system ms
  (row "cpu") and the estimated charge in mAh (row "pwi,uid"), for the app UID and for UID 0.
- /proc/<pid>/stat of the bridge and of the app: utime + stime in clock ticks.
- the battery level and the charging state, from "dumpsys battery".

It reads only. It never resets batterystats and never changes a setting, so it is safe on the daily
phone. A window with the charger in counts as "not_checked".

Usage:
    python method.py [--serial S] [--duration-s 1800] [--interval-s 60] [--out DIR]
Exit codes: 0 done, 2 not checked or could not run. Report: out/battery_method.json.
The report holds numbers only: no serial, no identifier. Standard library only.

METHOD DECISION (proposed 2026-11-24 from a read-only look at the reference phone; the 24 h runs
that confirm it with numbers are not done yet, device runs are paused):

  What the phone shows:
  - batterystats --checkin has per-UID rows "cpu" (user and system ms) and "pwi,uid" (mAh) for
    the app UID and for UID 0.
  - /proc gives the bridge CPU time exactly, by PID. batterystats cannot: UID 0 also holds the
    kernel threads, init, the root manager and every other root process.
  - batterystats per UID is right for the app UID (CPU, wakelocks, alarms, estimated mAh).
  - The battery level moves 1 % per step, so a short window says nothing. Only the 24 h A/B
    runs (monitoring on, then NightJar stopped) measure the real cost.

  Decision:
  - The total cost is the A/B difference of the battery level over 24 h (the design's 2 points).
  - The bridge share is its /proc CPU time, sampled by PID. Restart the sampling when the PID
    changes, and add the parts.
  - The app share is its batterystats UID (CPU, wakelocks, alarms, mAh).
  - The UID 0 numbers of batterystats are never used for the bridge.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent.parent / "common"))

import adb  # noqa: E402  (path set above)

APP_PACKAGE = "dev.nightjar.mast"
BRIDGE_PROCESS = "nightjar-bridge"
ROOT_UID = 0
_PID = re.compile(r"^[0-9]{1,9}$")
_UID_LINE = re.compile(r"^\s*userId=(\d+)", re.MULTILINE)
_LEVEL = re.compile(r"^\s*level:\s*(\d+)", re.MULTILINE)
_POWERED = re.compile(r"^\s*(AC|USB|Wireless|Dock) powered:\s*(true|false)", re.MULTILINE)


@dataclass
class Sample:
    """One reading. A value that could not be read is None."""

    at_s: float
    level: int | None = None
    charging: bool | None = None
    uid_cpu_ms: dict[int, int] = field(default_factory=dict)
    uid_mah: dict[int, float] = field(default_factory=dict)
    proc_ticks: dict[str, dict[int, int]] = field(default_factory=dict)


def parse_battery(text: str) -> tuple[int | None, bool | None]:
    """The level and whether any charger is in, from "dumpsys battery"."""
    level = _LEVEL.search(text)
    powered = _POWERED.findall(text)
    charging = any(value == "true" for _, value in powered) if powered else None
    return (int(level.group(1)) if level else None), charging


def parse_checkin(text: str, uids: set[int]) -> tuple[dict[int, int], dict[int, float]]:
    """CPU ms (user + system) and estimated mAh per UID, for the UIDs asked for."""
    cpu: dict[int, int] = {}
    mah: dict[int, float] = {}
    for line in text.splitlines():
        parts = line.strip().split(",")
        if len(parts) < 5 or parts[0] != "9" or parts[2] != "l":
            continue
        try:
            uid = int(parts[1])
        except ValueError:
            continue
        if uid not in uids:
            continue
        try:
            if parts[3] == "cpu" and len(parts) >= 6:
                cpu[uid] = int(parts[4]) + int(parts[5])
            elif parts[3] == "pwi" and parts[4] == "uid" and len(parts) >= 6:
                mah[uid] = float(parts[5])
        except ValueError:
            continue
    return cpu, mah


def parse_stat_ticks(text: str) -> int | None:
    """utime + stime of one /proc/<pid>/stat text. The name field can hold spaces, so split after ")"."""
    end = text.rfind(")")
    if end < 0:
        return None
    fields = text[end + 1:].split()
    # After ")": state is field 3 of the full line, utime 14 and stime 15, so indices 11 and 12 here.
    if len(fields) < 13:
        return None
    try:
        return int(fields[11]) + int(fields[12])
    except ValueError:
        return None


def ticks_delta(before: dict[int, int], after: dict[int, int]) -> int:
    """CPU ticks used between two readings, per PID. A new PID counts from 0; a gone PID adds nothing more."""
    total = 0
    for pid, ticks in after.items():
        start = before.get(pid, 0)
        total += ticks - start if ticks >= start else ticks
    return total


def summarize(first: Sample, last: Sample, clk_tck: int) -> dict:
    """The difference of two samples, as CPU seconds, percent of one core and mAh."""
    span = last.at_s - first.at_s
    out: dict = {"window_s": round(span, 1)}
    if span <= 0 or clk_tck <= 0:
        out["status"] = "not_checked"
        out["reason"] = "empty window"
        return out
    charging = first.charging is not False or last.charging is not False
    for name in ("bridge", "app"):
        ticks = ticks_delta(first.proc_ticks.get(name, {}), last.proc_ticks.get(name, {}))
        seconds = ticks / clk_tck
        out[f"proc_{name}_cpu_s"] = round(seconds, 2)
        out[f"proc_{name}_core_pct"] = round(100.0 * seconds / span, 3)
    for uid, label in ((ROOT_UID, "uid0"), (first_app_uid(first, last), "app_uid")):
        if uid is None or uid not in first.uid_cpu_ms or uid not in last.uid_cpu_ms:
            out[f"stats_{label}_cpu_s"] = None
        else:
            seconds = max(0, last.uid_cpu_ms[uid] - first.uid_cpu_ms[uid]) / 1000.0
            out[f"stats_{label}_cpu_s"] = round(seconds, 2)
            out[f"stats_{label}_core_pct"] = round(100.0 * seconds / span, 3)
        if uid is not None and uid in first.uid_mah and uid in last.uid_mah:
            out[f"stats_{label}_mah"] = round(last.uid_mah[uid] - first.uid_mah[uid], 3)
    if first.level is not None and last.level is not None:
        out["level_drop_pct"] = first.level - last.level
    bridge = out.get("proc_bridge_cpu_s")
    root = out.get("stats_uid0_cpu_s")
    if isinstance(bridge, float) and isinstance(root, float):
        out["uid0_minus_bridge_cpu_s"] = round(root - bridge, 2)
    out["status"] = "not_checked" if charging else "done"
    if charging:
        out["reason"] = "a charger was in, or the charging state is not known"
    return out


def first_app_uid(first: Sample, last: Sample) -> int | None:
    uids = (set(first.uid_cpu_ms) | set(last.uid_cpu_ms)) - {ROOT_UID}
    return min(uids) if len(uids) == 1 else None


def app_uid(serial: str) -> int | None:
    match = _UID_LINE.search(adb.shell(f"dumpsys package {APP_PACKAGE}", serial, check=False, timeout=60))
    return int(match.group(1)) if match else None


def proc_ticks(serial: str, process: str) -> dict[int, int]:
    pids = [p for p in adb.root_shell(f"pidof {process}", serial, check=False, timeout=15).split() if _PID.match(p)]
    out: dict[int, int] = {}
    for pid in pids:
        ticks = parse_stat_ticks(adb.root_shell(f"cat /proc/{pid}/stat", serial, check=False, timeout=15))
        if ticks is not None:
            out[int(pid)] = ticks
    return out


def take_sample(serial: str, uid: int | None) -> Sample:
    sample = Sample(at_s=time.monotonic())
    sample.level, sample.charging = parse_battery(adb.shell("dumpsys battery", serial, check=False, timeout=30))
    uids = {ROOT_UID} | ({uid} if uid is not None else set())
    checkin = adb.shell("dumpsys batterystats --checkin", serial, check=False, timeout=120)
    sample.uid_cpu_ms, sample.uid_mah = parse_checkin(checkin, uids)
    sample.proc_ticks = {"bridge": proc_ticks(serial, BRIDGE_PROCESS), "app": proc_ticks(serial, APP_PACKAGE)}
    return sample


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Compare batterystats per UID with /proc CPU time (read-only).")
    parser.add_argument("--serial")
    parser.add_argument("--duration-s", type=float, default=1800.0)
    parser.add_argument("--interval-s", type=float, default=60.0)
    parser.add_argument("--out", default=str(HERE / "out"))
    args = parser.parse_args(argv)
    if args.duration_s <= 0 or args.interval_s <= 0:
        parser.error("--duration-s and --interval-s must be above 0")
    try:
        serial = adb.select_device(args.serial)
        uid = app_uid(serial)
        clk = int(adb.shell("getconf CLK_TCK", serial, check=False, timeout=15).strip() or "100")
        first = take_sample(serial, uid)
        # The /proc readings of each interval keep PIDs that end during the window.
        merged = {name: dict(ticks) for name, ticks in first.proc_ticks.items()}
        last = first
        # Unknown counts as charging: a window is valid only when every reading says "no charger".
        charged = first.charging is not False
        end = first.at_s + args.duration_s
        while time.monotonic() < end:
            time.sleep(min(args.interval_s, max(0.0, end - time.monotonic())))
            last = take_sample(serial, uid)
            for name, ticks in last.proc_ticks.items():
                merged.setdefault(name, {}).update(ticks)
            charged = charged or last.charging is not False
        last.proc_ticks = merged
        last.charging = True if charged else False
        report = summarize(first, last, clk)
    except (adb.AdbError, ValueError) as error:
        report = {"status": "not_checked", "reason": str(error)}
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "battery_method.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return 0 if report.get("status") == "done" else 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
