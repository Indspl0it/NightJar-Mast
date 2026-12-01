#!/usr/bin/env python3
"""Hook device checks: hooks that do not resolve, OEM hooks on another OEM, and the kill switch.

Three checks, one per sub-command. Each writes out/hook_<check>.json.

unresolved (read-only, any device)
    Reads the hook reports of the running build: the LSPosed module log (newest
    /data/adb/lspd/log/modules_*.log, read as root) and the logcat buffer. Each line looks like
    "NightJar hook: Unresolved(hookId=X, target=T, reason=R)" or
    "NightJar hook: Installed(hookId=X, hooks=N, unresolved=M)".
    Pass when every hook that reported an unresolved target also reported Installed with that
    target counted as unresolved, no hook that has only unresolved targets reports active hooks,
    and com.android.phone runs. With --health-regex it also needs the app's log line of the
    hook health event (for example the PipelineHealth DISABLED event with the code "unresolved").
    The targets come from the running build. The hook has no test switch that renames a target,
    so a build where every target resolves gives "not_checked".

oem (read-only, any device)
    Checks that no hook of another OEM installs. --oem-prefix names the hook id prefix of the OEM
    (for example "oplus_") and --oem-name the manufacturer that the OEM's profile matches (for
    example "OnePlus,OPPO,realme"). When ro.product.manufacturer is one of them, the check does not
    apply ("not_checked"). Otherwise it passes when no report shows an id with the prefix and
    hooks above 0.

kill-switch (lab device only: --lab-device and NIGHTJAR_LAB_DEVICE, see common/labdevice.py)
    Sets the property persist.nightjar.mast.hook.disabled to 1 and checks that hook activity stops
    within --limit-s (default 1 s). Hook activity is a logcat line that a hook callback causes,
    given with --activity-regex. The check needs at least one activity line in the --warmup-s
    before the switch, else "not_checked". The old property value is recorded first and written
    back at the end, also when the run fails or is stopped.

The reports hold check names, states, counts and hook ids only: no serial, no log line, no
identifier. Exit codes: 0 pass, 1 fail, 2 not checked or could not run. Standard library only.

Usage:
    python hook_device.py unresolved [--serial S] [--health-regex RE] [--out DIR]
    python hook_device.py oem --oem-prefix oplus_ --oem-name OnePlus,OPPO,realme [--serial S]
    python hook_device.py kill-switch --lab-device --activity-regex RE [--warmup-s 30]
                          [--observe-s 10] [--limit-s 1] [--serial S]
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from dataclasses import dataclass
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "common"))

import adb  # noqa: E402  (path set above)
import labdevice as ld  # noqa: E402
from labdevice import Check  # noqa: E402

LSPD_LOG_DIR = "/data/adb/lspd/log"
KILL_PROPERTY = "persist.nightjar.mast.hook.disabled"
KILL_VALUES = frozenset({"", "0", "1", "true", "false"})
MAX_REPORT_LINES = 20_000
MAX_LISTED_IDS = 32

_REPORT = re.compile(r"NightJar hook: (Installed|Unresolved|Disabled)\((.*)\)\s*$")
_FIELD = re.compile(r"(\w+)=([^,]*)")
_ID = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_LOG_NAME = re.compile(r"^modules_[0-9T:.\-]+\.log$")


@dataclass(frozen=True)
class Report:
    """One hook report line. hooks and unresolved are None for kinds that do not carry them."""

    kind: str
    hook_id: str
    hooks: int | None = None
    unresolved: int | None = None


def _int(value: str | None) -> int | None:
    if value is None or not value.strip().isdigit():
        return None
    return int(value.strip())


def parse_reports(text: str) -> list[Report]:
    """The hook reports in text, at most the newest MAX_REPORT_LINES. Bad lines and ids are skipped."""
    reports: list[Report] = []
    matches = [m for m in (_REPORT.search(line) for line in text.splitlines()) if m is not None]
    for match in matches[-MAX_REPORT_LINES:]:
        fields = dict(_FIELD.findall(match.group(2)))
        hook_id = fields.get("hookId", "").strip()
        if not _ID.match(hook_id):
            continue
        kind = match.group(1)
        if kind == "Installed":
            hooks, unresolved = _int(fields.get("hooks")), _int(fields.get("unresolved"))
            if hooks is None or unresolved is None:
                continue
            reports.append(Report(kind, hook_id, hooks, unresolved))
        else:
            reports.append(Report(kind, hook_id))
    return reports


def _ids(ids: set[str]) -> str:
    """A bounded, sorted list of ids for a report detail."""
    ordered = sorted(ids)
    shown = ", ".join(ordered[:MAX_LISTED_IDS])
    more = len(ordered) - MAX_LISTED_IDS
    return shown + (f" and {more} more" if more > 0 else "")


def judge_unresolved(reports: list[Report]) -> list[Check]:
    """Checks for hooks with targets that do not resolve. Uses the newest Installed report per id."""
    unresolved_ids = {r.hook_id for r in reports if r.kind == "Unresolved"}
    if not unresolved_ids:
        return [Check("unresolved_seen", "not_checked", "every hook target resolved on this build")]
    installed: dict[str, Report] = {}
    for report in reports:
        if report.kind == "Installed":
            installed[report.hook_id] = report
    checks = [Check("unresolved_seen", "pass", f"{len(unresolved_ids)} hooks: {_ids(unresolved_ids)}")]
    missing = {i for i in unresolved_ids if i not in installed}
    uncounted = {i for i in unresolved_ids if i in installed and (installed[i].unresolved or 0) < 1}
    if missing:
        checks.append(Check("installed_report", "fail", f"no Installed report for {_ids(missing)}"))
    else:
        checks.append(Check("installed_report", "pass", "every such hook reported Installed"))
    if uncounted:
        checks.append(Check("unresolved_counted", "fail", f"unresolved=0 in the report of {_ids(uncounted)}"))
    else:
        checks.append(Check("unresolved_counted", "pass", "each report counts the missing targets"))
    inactive = {i for i in unresolved_ids if i in installed and installed[i].hooks == 0}
    partial = {i for i in unresolved_ids if i in installed and (installed[i].hooks or 0) > 0}
    detail = f"{len(inactive)} hooks installed nothing"
    if partial:
        detail += f", {len(partial)} kept their other targets ({_ids(partial)})"
    checks.append(Check("disabled_itself", "pass", detail))
    return checks


def judge_oem(reports: list[Report], prefix: str, manufacturer: str | None, oem_names: list[str]) -> list[Check]:
    """Checks that no hook with the OEM prefix installs on a phone of another manufacturer."""
    clean = (manufacturer or "").strip()
    if not clean:
        return [Check("oem_hooks", "not_checked", "the manufacturer is not known")]
    if clean.lower() in {name.strip().lower() for name in oem_names if name.strip()}:
        return [Check("oem_hooks", "not_checked", f"{clean} is a phone of this OEM; use a phone of another OEM")]
    if not reports:
        return [Check("oem_hooks", "not_checked", "no hook report found")]
    active = {r.hook_id for r in reports if r.kind == "Installed" and r.hook_id.startswith(prefix) and (r.hooks or 0) > 0}
    if active:
        return [Check("oem_hooks", "fail", f"OEM hooks installed: {_ids(active)}")]
    return [Check("oem_hooks", "pass", f"no hook with the prefix {prefix} installed")]


def judge_kill(activity_before: int, first_after_limit_s: float | None, limit_s: float, restored: bool) -> list[Check]:
    """Checks of one kill switch run."""
    checks = []
    if activity_before < 1:
        checks.append(Check("activity_before", "not_checked", "no hook activity line before the switch"))
    else:
        checks.append(Check("activity_before", "pass", f"{activity_before} lines"))
        if first_after_limit_s is None:
            checks.append(Check("stopped_in_time", "pass", f"no hook activity later than {limit_s:.1f} s after the switch"))
        else:
            checks.append(Check("stopped_in_time", "fail", f"hook activity {first_after_limit_s + limit_s:.1f} s after the switch"))
    checks.append(Check("property_restored", "pass" if restored else "fail", "old value back" if restored else "not restored"))
    return checks


def write_report(out_dir: Path, name: str, checks: list[Check]) -> int:
    status = ld.overall(checks)
    out_dir.mkdir(parents=True, exist_ok=True)
    body = {"check": name, "status": status, "checks": [c.as_dict() for c in checks]}
    (out_dir / f"hook_{name}.json").write_text(json.dumps(body, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(body, indent=2))
    return ld.exit_code(status)


def read_reports(serial: str) -> list[Report]:
    """The hook reports from the newest LSPosed module log (as root) and from logcat."""
    texts = []
    listing = adb.root_shell(f"ls -1 {LSPD_LOG_DIR}", serial, check=False, timeout=20)
    names = sorted(n.strip() for n in listing.splitlines() if _LOG_NAME.match(n.strip()))
    if names:
        texts.append(adb.root_shell(f"grep -a 'NightJar hook:' {LSPD_LOG_DIR}/{names[-1]}", serial, check=False, timeout=60))
    texts.append(adb.shell("logcat -d -b main,system", serial, check=False, timeout=60))
    return parse_reports("\n".join(texts))


def run_unresolved(args) -> list[Check]:
    serial = adb.select_device(args.serial)
    device = ld.Device(serial)
    checks = judge_unresolved(read_reports(serial))
    phone = device.pids(ld.PHONE_PROCESS)
    checks.append(Check("phone_process", "pass" if phone else "fail", "running" if phone else "com.android.phone is not running"))
    if args.health_regex:
        pattern = re.compile(args.health_regex)
        log = adb.shell("logcat -d -b main,system", serial, check=False, timeout=60)
        seen = any(pattern.search(line) for line in log.splitlines())
        checks.append(Check("health_event", "pass" if seen else "fail", "seen" if seen else "not seen in the log buffer"))
    else:
        checks.append(Check("health_event", "not_checked", "no --health-regex given"))
    return checks


def run_oem(args) -> list[Check]:
    serial = adb.select_device(args.serial)
    manufacturer = ld.Device(serial).prop("ro.product.manufacturer")
    return judge_oem(read_reports(serial), args.oem_prefix, manufacturer, args.oem_name.split(","))


def _set_kill(device: ld.Device, value: str) -> None:
    if value not in KILL_VALUES:
        raise ld.DriverError("Refused: unexpected kill switch value")
    adb.root_shell(f"setprop {KILL_PROPERTY} '{value}'", device.serial, check=True, timeout=15)


def run_kill(args) -> list[Check]:
    device = ld.open_gated_device(args.serial, args.lab_device)
    old = device.prop(KILL_PROPERTY)
    if old is None or old not in KILL_VALUES:
        raise ld.DriverError(f"{KILL_PROPERTY} could not be read or holds an unexpected value.")
    if old in {"1", "true"}:
        raise ld.DriverError("The kill switch is already on. Clear it by hand first.")
    watcher = ld.LogWatcher(device.serial, {"activity": re.compile(args.activity_regex)})
    watcher.start()
    try:
        started = time.monotonic()
        time.sleep(args.warmup_s)
        switched = time.monotonic()
        first = watcher.first_after("activity", started)
        # The watcher keeps match times only, behind its own lock. One line before the switch is enough.
        before = 1 if first is not None and started + first < switched else 0
        _set_kill(device, "1")
        time.sleep(args.observe_s)
        late = watcher.first_after("activity", switched + args.limit_s)
    finally:
        try:
            _set_kill(device, old)
        finally:
            watcher.stop()
    return judge_kill(before, late, args.limit_s, device.prop(KILL_PROPERTY) == old)


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Hook device checks.")
    parser.add_argument("--out", default=str(HERE / "out"))
    parser.add_argument("--serial")
    sub = parser.add_subparsers(dest="check", required=True)
    unresolved = sub.add_parser("unresolved")
    unresolved.add_argument("--health-regex")
    oem = sub.add_parser("oem")
    oem.add_argument("--oem-prefix", required=True)
    oem.add_argument("--oem-name", required=True)
    kill = sub.add_parser("kill-switch")
    kill.add_argument("--lab-device", action="store_true")
    kill.add_argument("--activity-regex", required=True)
    kill.add_argument("--warmup-s", type=float, default=30.0)
    kill.add_argument("--observe-s", type=float, default=10.0)
    kill.add_argument("--limit-s", type=float, default=1.0)
    args = parser.parse_args(argv)
    if args.check == "oem" and not _ID.match(args.oem_prefix.rstrip("_") or "x"):
        parser.error("--oem-prefix must be a hook id prefix, for example oplus_")
    if args.check == "kill-switch" and not (0 < args.limit_s < args.observe_s):
        parser.error("--limit-s must be above 0 and below --observe-s")
    return args


def main(argv: list[str]) -> int:
    args = parse_args(argv)
    runners = {"unresolved": run_unresolved, "oem": run_oem, "kill-switch": run_kill}
    try:
        checks = runners[args.check](args)
    except (ld.DriverError, adb.AdbError, re.error) as error:
        checks = [Check("run", "not_checked", str(error))]
    return write_report(Path(args.out), args.check.replace("-", "_"), checks)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
