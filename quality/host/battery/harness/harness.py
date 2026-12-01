#!/usr/bin/env python3
"""Battery harness: two 24 h runs (monitoring on, NightJar stopped) and a pass or fail report.

The method follows the battery measurement check in ../method/method.py:
- The total cost is the difference of the battery level drop between the two runs.
- The bridge share is its /proc CPU time, sampled by PID (batterystats puts it on UID 0).
- The app share is its batterystats UID: partial wakelocks and wakeup alarms.

One run ("run" command):
1. Checks the device: no charger in, and the app and bridge state that the mode needs (mode "on":
   the app runs and the bridge runs; mode "off": the app is stopped and no bridge runs).
2. Resets batterystats ("dumpsys batterystats --reset").
3. Keeps the screen off, except for screen-on blocks spread evenly over the run (default 4 blocks
   of 15 min in 24 h). A block wakes the screen and sets the screen-off timeout to the block length;
   at the end of the block the screen goes off again.
4. Samples every --interval-s: the battery level, the charger state, the screen state and the
   /proc CPU ticks of the bridge and the app.
5. At the end reads "dumpsys batterystats --checkin" for the app UID and writes the run JSON.

The screen-off timeout is recorded before the run and put back after each block, at the end and
also when the run fails or is stopped. The harness changes no other setting.

The "compare" command reads the two run files and writes the report with one verdict per check:
- level: the "on" run drops at most --max-drop-diff (2.0) percentage points more than "off";
- wakelocks: the app UID holds no partial wakelock (names in --allow-wakelock excepted);
- alarms: the app UID has at most one wakeup alarm per 15 min of the run;
- cpu: the bridge CPU time is reported, and the screen-off mean CPU load of bridge plus app is at
  most 1 % of one core.
A verdict is "pass", "fail" or "not_checked" (with a reason, for example a charger was in).

Lab device only: the run resets batterystats and turns the screen on and off. Never run it on a
personal phone. Standard library only. The JSON holds numbers only: no serial, no identifier.

Usage:
    python harness.py run --mode on  [--serial S] [--duration-h 24] [--out DIR]
    python harness.py run --mode off [--serial S] [--duration-h 24] [--out DIR]
    python harness.py compare --on out/run_on.json --off out/run_off.json [--out DIR]
Exit codes: 0 pass (compare) or run done, 1 fail, 2 not checked or could not run.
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
sys.path.insert(0, str(HERE.parent / "method"))

import adb  # noqa: E402  (path set above)
import method as battery_method  # noqa: E402  (path set above)

APP_PACKAGE = battery_method.APP_PACKAGE
BRIDGE_PROCESS = battery_method.BRIDGE_PROCESS

PASS = "pass"
FAIL = "fail"
NOT_CHECKED = "not_checked"

DEFAULT_DURATION_H = 24.0
DEFAULT_BLOCKS = 4
DEFAULT_BLOCK_MIN = 15.0
DEFAULT_INTERVAL_S = 300.0
DEFAULT_SETTLE_S = 60.0
MAX_DROP_DIFF_PCT = 2.0
MAX_SCREEN_OFF_CORE_PCT = 1.0
ALARM_PERIOD_S = 15 * 60

# The longest wait between two checks of the run clock, so a stop request is seen soon.
_TICK_S = 5.0
_KEY_WAKEUP = 224
_KEY_SLEEP = 223
_TIMEOUT_GRACE_MS = 60_000
_WAKEFULNESS = re.compile(r"mWakefulness=(\w+)")
_INT = re.compile(r"^-?[0-9]{1,12}$")


# ---------------------------------------------------------------------------------------------
# Pure parts (unit tested without a device)
# ---------------------------------------------------------------------------------------------


def block_starts(duration_s: float, blocks: int, block_s: float) -> list[float]:
    """Start offsets of the screen-on blocks, spread evenly: block i is centred in slot i."""
    if blocks <= 0 or block_s <= 0 or duration_s <= 0:
        return []
    slot = duration_s / blocks
    if block_s > slot:
        raise ValueError("the screen-on blocks do not fit in the run")
    return [round(i * slot + (slot - block_s) / 2.0, 3) for i in range(blocks)]


def screen_on_at(offset_s: float, starts: list[float], block_s: float) -> bool:
    """True when the run offset falls in a screen-on block."""
    return any(start <= offset_s < start + block_s for start in starts)


def parse_wakefulness(text: str) -> bool | None:
    """True for an awake screen, False for asleep or dozing, None when not known."""
    match = _WAKEFULNESS.search(text)
    if not match:
        return None
    value = match.group(1)
    if value == "Awake":
        return True
    if value in ("Asleep", "Dozing"):
        return False
    return None


def parse_app_checkin(text: str, uid: int) -> dict:
    """Partial wakelocks and wakeup alarms of one UID, from "dumpsys batterystats --checkin".

    Rows (since the last reset, section "l"):
      9,<uid>,l,wl,<name>,<full ms>,f,<full count>,<partial ms>,p,<partial count>,...
      9,<uid>,l,wua,<name>,<count>
    """
    wakelocks: dict[str, dict[str, int]] = {}
    alarms: dict[str, int] = {}
    for line in text.splitlines():
        parts = line.strip().split(",")
        if len(parts) < 6 or parts[0] != "9" or parts[2] != "l" or parts[1] != str(uid):
            continue
        kind, name = parts[3], parts[4]
        if kind == "wl" and len(parts) >= 11 and parts[9] == "p":
            if _INT.match(parts[8]) and _INT.match(parts[10]):
                entry = wakelocks.setdefault(name, {"partial_ms": 0, "count": 0})
                entry["partial_ms"] += max(0, int(parts[8]))
                entry["count"] += max(0, int(parts[10]))
        elif kind == "wua" and _INT.match(parts[5]):
            alarms[name] = alarms.get(name, 0) + max(0, int(parts[5]))
    return {"wakelocks": wakelocks, "alarms": alarms}


@dataclass
class Interval:
    """One sampling interval: its length, the screen state and the CPU ticks used in it."""

    seconds: float
    screen_off: bool
    bridge_ticks: int
    app_ticks: int


def cpu_summary(intervals: list[Interval], clk_tck: int) -> dict:
    """Bridge and app CPU seconds in all, and the screen-off mean load of both, in percent of one core."""
    if clk_tck <= 0:
        return {"status": NOT_CHECKED, "reason": "clock ticks not known"}
    bridge = sum(i.bridge_ticks for i in intervals) / clk_tck
    app = sum(i.app_ticks for i in intervals) / clk_tck
    off = [i for i in intervals if i.screen_off]
    off_s = sum(i.seconds for i in off)
    off_cpu = sum(i.bridge_ticks + i.app_ticks for i in off) / clk_tck
    out = {
        "bridge_cpu_s": round(bridge, 2),
        "app_cpu_s": round(app, 2),
        "screen_off_s": round(off_s, 1),
        "screen_off_cpu_s": round(off_cpu, 2),
    }
    out["screen_off_core_pct"] = round(100.0 * off_cpu / off_s, 3) if off_s > 0 else None
    return out


def verdict_level(on: dict, off: dict, max_diff: float = MAX_DROP_DIFF_PCT) -> dict:
    """The battery level check: the "on" drop minus the "off" drop is at most max_diff points."""
    for name, run in (("on", on), ("off", off)):
        if run.get("status") != "done":
            return {"verdict": NOT_CHECKED, "reason": f"the {name} run is not valid: {run.get('reason', 'unknown')}"}
    if not same_conditions(on, off):
        return {"verdict": NOT_CHECKED, "reason": "the two runs do not have the same duration and screen blocks"}
    diff = on["level_drop_pct"] - off["level_drop_pct"]
    return {
        "verdict": PASS if diff <= max_diff else FAIL,
        "on_drop_pct": on["level_drop_pct"],
        "off_drop_pct": off["level_drop_pct"],
        "diff_pct": diff,
        "limit_pct": max_diff,
    }


def same_conditions(on: dict, off: dict) -> bool:
    keys = ("duration_s", "blocks", "block_s")
    return all(on.get("conditions", {}).get(k) == off.get("conditions", {}).get(k) for k in keys)


def verdict_wakelocks(run: dict, allowed: set[str]) -> dict:
    """No partial wakelock of the app UID, except the allowed names."""
    if run.get("status") != "done" or run.get("app") is None:
        return {"verdict": NOT_CHECKED, "reason": run.get("reason", "no app batterystats")}
    held = {
        name: entry for name, entry in run["app"]["wakelocks"].items()
        if name not in allowed and (entry["partial_ms"] > 0 or entry["count"] > 0)
    }
    return {"verdict": PASS if not held else FAIL, "held": held, "allowed": sorted(allowed)}


def verdict_alarms(run: dict) -> dict:
    """At most one wakeup alarm per 15 min of the run."""
    if run.get("status") != "done" or run.get("app") is None:
        return {"verdict": NOT_CHECKED, "reason": run.get("reason", "no app batterystats")}
    total = sum(run["app"]["alarms"].values())
    limit = int(run["conditions"]["duration_s"] // ALARM_PERIOD_S) + 1
    return {"verdict": PASS if total <= limit else FAIL, "alarms": total, "limit": limit, "by_name": run["app"]["alarms"]}


def verdict_cpu(run: dict, max_pct: float = MAX_SCREEN_OFF_CORE_PCT) -> dict:
    """The bridge CPU time is reported; the screen-off mean load of bridge plus app is at most max_pct."""
    cpu = run.get("cpu") or {}
    if run.get("status") != "done" or cpu.get("screen_off_core_pct") is None:
        return {"verdict": NOT_CHECKED, "reason": run.get("reason", "no screen-off time sampled"), **cpu}
    return {"verdict": PASS if cpu["screen_off_core_pct"] <= max_pct else FAIL, "limit_pct": max_pct, **cpu}


def compare(on: dict, off: dict, allowed: set[str], max_diff: float = MAX_DROP_DIFF_PCT) -> dict:
    """The report of a run pair."""
    checks = {
        "level": verdict_level(on, off, max_diff),
        "wakelocks": verdict_wakelocks(on, allowed),
        "alarms": verdict_alarms(on),
        "cpu": verdict_cpu(on),
    }
    verdicts = [c["verdict"] for c in checks.values()]
    if FAIL in verdicts:
        overall = FAIL
    elif NOT_CHECKED in verdicts:
        overall = NOT_CHECKED
    else:
        overall = PASS
    return {"verdict": overall, "checks": checks}


# ---------------------------------------------------------------------------------------------
# Device parts
# ---------------------------------------------------------------------------------------------


@dataclass
class Reading:
    at_s: float
    level: int | None
    charging: bool | None
    screen_on: bool | None
    bridge: dict[int, int] = field(default_factory=dict)
    app: dict[int, int] = field(default_factory=dict)


def read_now(serial: str, start_s: float) -> Reading:
    level, charging = battery_method.parse_battery(adb.shell("dumpsys battery", serial, check=False, timeout=30))
    screen = parse_wakefulness(adb.shell("dumpsys power", serial, check=False, timeout=30))
    return Reading(
        at_s=time.monotonic() - start_s,
        level=level,
        charging=charging,
        screen_on=screen,
        bridge=battery_method.proc_ticks(serial, BRIDGE_PROCESS),
        app=battery_method.proc_ticks(serial, APP_PACKAGE),
    )


def interval_of(before: Reading, after: Reading) -> Interval:
    # Screen-off only when both ends say off: a block edge inside the interval counts as on.
    off = before.screen_on is False and after.screen_on is False
    return Interval(
        seconds=after.at_s - before.at_s,
        screen_off=off,
        bridge_ticks=battery_method.ticks_delta(before.bridge, after.bridge),
        app_ticks=battery_method.ticks_delta(before.app, after.app),
    )


def screen_timeout(serial: str) -> str | None:
    value = adb.shell("settings get system screen_off_timeout", serial, check=False, timeout=15).strip()
    return value if _INT.match(value) else None


def set_screen_timeout(serial: str, value: str) -> None:
    if _INT.match(value):
        adb.shell(f"settings put system screen_off_timeout {value}", serial, check=False, timeout=15)


def screen(serial: str, on: bool) -> None:
    adb.shell(f"input keyevent {_KEY_WAKEUP if on else _KEY_SLEEP}", serial, check=False, timeout=15)


def preflight(serial: str, mode: str) -> str | None:
    """The reason the run cannot start, or None."""
    _, charging = battery_method.parse_battery(adb.shell("dumpsys battery", serial, check=False, timeout=30))
    if charging is not False:
        return "a charger is in, or the charging state is not known"
    bridge = battery_method.proc_ticks(serial, BRIDGE_PROCESS)
    if mode == "on":
        adb.shell(
            f"monkey -p {APP_PACKAGE} -c android.intent.category.LAUNCHER 1", serial, check=False, timeout=30
        )
        return None
    adb.shell(f"am force-stop {APP_PACKAGE}", serial, check=False, timeout=30)
    if bridge:
        return "the bridge runs: stop it first (disable the boot module or stop monitoring in the app)"
    return None


def check_mode(serial: str, mode: str) -> str | None:
    """After the settle time: the reason the device is not in the mode, or None."""
    bridge = battery_method.proc_ticks(serial, BRIDGE_PROCESS)
    app = battery_method.proc_ticks(serial, APP_PACKAGE)
    if mode == "on" and not bridge:
        return "monitoring is on but no bridge process runs"
    if mode == "off" and (bridge or app):
        return "NightJar is stopped but a bridge or app process runs"
    return None


def run_once(serial: str, mode: str, duration_s: float, blocks: int, block_s: float,
             interval_s: float, settle_s: float) -> dict:
    conditions = {"mode": mode, "duration_s": duration_s, "blocks": blocks, "block_s": block_s,
                  "interval_s": interval_s}
    reason = preflight(serial, mode)
    if reason:
        return {"status": NOT_CHECKED, "reason": reason, "conditions": conditions}
    time.sleep(settle_s)
    reason = check_mode(serial, mode)
    if reason:
        return {"status": NOT_CHECKED, "reason": reason, "conditions": conditions}
    starts = block_starts(duration_s, blocks, block_s)
    clk = int(adb.shell("getconf CLK_TCK", serial, check=False, timeout=15).strip() or "100")
    uid = battery_method.app_uid(serial)
    old_timeout = screen_timeout(serial)
    adb.shell("dumpsys batterystats --reset", serial, check=False, timeout=60)
    screen(serial, False)
    start_s = time.monotonic()
    first = read_now(serial, start_s)
    readings = [first]
    intervals: list[Interval] = []
    charged = first.charging is not False
    screen_is_on = False
    next_sample = interval_s
    try:
        while True:
            offset = time.monotonic() - start_s
            if offset >= duration_s:
                break
            want_on = screen_on_at(offset, starts, block_s)
            if want_on != screen_is_on:
                if want_on:
                    set_screen_timeout(serial, str(int(block_s * 1000) + _TIMEOUT_GRACE_MS))
                    screen(serial, True)
                else:
                    screen(serial, False)
                    if old_timeout:
                        set_screen_timeout(serial, old_timeout)
                screen_is_on = want_on
            if offset >= next_sample:
                reading = read_now(serial, start_s)
                intervals.append(interval_of(readings[-1], reading))
                readings.append(reading)
                charged = charged or reading.charging is not False
                next_sample += interval_s
            time.sleep(_TICK_S)
        last = read_now(serial, start_s)
        intervals.append(interval_of(readings[-1], last))
        readings.append(last)
        charged = charged or last.charging is not False
        checkin = adb.shell("dumpsys batterystats --checkin", serial, check=False, timeout=120)
    finally:
        if screen_is_on:
            screen(serial, False)
        if old_timeout:
            set_screen_timeout(serial, old_timeout)
    out: dict = {
        "status": "done",
        "conditions": conditions,
        "samples": len(readings),
        "cpu": cpu_summary(intervals, clk),
        "app": parse_app_checkin(checkin, uid) if uid is not None else None,
    }
    if first.level is None or last.level is None:
        out.update(status=NOT_CHECKED, reason="the battery level could not be read")
    else:
        out["level_drop_pct"] = first.level - last.level
    if charged:
        out.update(status=NOT_CHECKED, reason="a charger was in during the run, or its state is not known")
    return out


def write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="NightJar battery harness (lab device only).")
    sub = parser.add_subparsers(dest="command", required=True)
    run = sub.add_parser("run", help="one 24 h run")
    run.add_argument("--mode", choices=("on", "off"), required=True)
    run.add_argument("--serial")
    run.add_argument("--duration-h", type=float, default=DEFAULT_DURATION_H)
    run.add_argument("--blocks", type=int, default=DEFAULT_BLOCKS)
    run.add_argument("--block-min", type=float, default=DEFAULT_BLOCK_MIN)
    run.add_argument("--interval-s", type=float, default=DEFAULT_INTERVAL_S)
    run.add_argument("--settle-s", type=float, default=DEFAULT_SETTLE_S)
    run.add_argument("--out", default=str(HERE / "out"))
    cmp_ = sub.add_parser("compare", help="the report of an on and an off run")
    cmp_.add_argument("--on", required=True)
    cmp_.add_argument("--off", required=True)
    cmp_.add_argument("--allow-wakelock", action="append", default=[])
    cmp_.add_argument("--max-drop-diff", type=float, default=MAX_DROP_DIFF_PCT)
    cmp_.add_argument("--out", default=str(HERE / "out"))
    args = parser.parse_args(argv)

    if args.command == "compare":
        try:
            on = json.loads(Path(args.on).read_text(encoding="utf-8"))
            off = json.loads(Path(args.off).read_text(encoding="utf-8"))
        except (OSError, ValueError) as error:
            print(f"cannot read the run files: {error}", file=sys.stderr)
            return 2
        report = compare(on, off, set(args.allow_wakelock), args.max_drop_diff)
        write_json(Path(args.out) / "battery_report.json", report)
        print(json.dumps(report, indent=2))
        return {PASS: 0, FAIL: 1}.get(report["verdict"], 2)

    if args.duration_h <= 0 or args.interval_s <= 0 or args.settle_s < 0:
        parser.error("--duration-h and --interval-s must be above 0, --settle-s 0 or more")
    try:
        serial = adb.select_device(args.serial)
        result = run_once(serial, args.mode, args.duration_h * 3600.0, args.blocks,
                          args.block_min * 60.0, args.interval_s, args.settle_s)
    except (adb.AdbError, ValueError) as error:
        result = {"status": NOT_CHECKED, "reason": str(error)}
    except KeyboardInterrupt:
        result = {"status": NOT_CHECKED, "reason": "stopped before the end"}
    write_json(Path(args.out) / f"run_{args.mode}.json", result)
    print(json.dumps(result, indent=2))
    return 0 if result.get("status") == "done" else 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
