#!/usr/bin/env python3
"""Compatibility matrix run: runs the device smoke suite on one configuration (device, root
provider, install levels) and records the result in compat-report.json.

LAB DEVICE ONLY. The run needs the two lab keys: the flag --lab-device and the marker file
/data/local/tmp/nightjar-lab-device on the device with the device serial as its only line. The
reference phone model also needs --allow-reference-model (a lab phone of the same model). A
personal phone is never re-rooted and never runs this matrix.

The run itself changes nothing on the device: it reads properties and module folders, runs the
read-only smoke suite (quality/host/smoke/run_smoke.py), opens app screens through app links
and reads their texts with uiautomator. Set up the configuration by hand first: root provider,
boot module, LSPosed and the NightJar scope.

Commands:
  run --levels L1|L1+L2|L1+L2+L3 [--expected-tier T1..T5] [--soak-minutes 10]
      Records one configuration. A second run of the same configuration replaces it.
  note --config ID --item l1_gating_reasons|framework_features --result pass|fail|not_checked
       --detail TEXT
      Records a check done by hand for one configuration.
  show
      Prints the report.

compat-report.json: for each configuration the device, root provider, claimed and found
levels, tier, and pass/fail per feature; then the result of each acceptance item:
manifest_sdk, root_providers_l1, l1_only_gating, all_levels, t5_degraded.

Exit codes: 0 pass, 1 fail, 2 could not run or not judged. Standard library only.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Sequence

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[0] / "common"))
sys.path.insert(0, str(HERE.parents[0] / "smoke"))
sys.path.insert(0, str(HERE.parents[0] / "arc"))
sys.path.insert(0, str(HERE))

import adb  # noqa: E402  (path set above)
import arccheck  # noqa: E402
import compatcheck  # noqa: E402
import smokereport  # noqa: E402

REPO = HERE.parents[2]
CATALOG = REPO / "gradle" / "libs.versions.toml"
RUN_SMOKE = HERE.parents[0] / "smoke" / "run_smoke.py"
DEFAULT_OUT = HERE / "out"
REPORT_NAME = "compat-report.json"
UI_DUMP = "/data/local/tmp/nj_compat_ui.xml"
SCREEN_SETTLE_S = 3.0
LINKS = {
    "status": "nightjar-mast://status",
    "protect": "nightjar-mast://protect",
    "health": "nightjar-mast://health",
}
SMOKE_EXTRA_S = 20 * 60


class RunError(RuntimeError):
    """The run cannot go on. The message says why."""


def shell(serial: str, command: str, timeout: float = adb.DEFAULT_TIMEOUT_S) -> str:
    return adb.shell(command, serial, timeout=timeout, check=False)


def getprop(serial: str, name: str) -> str:
    return shell(serial, f"getprop {name}").strip()


def open_device(args: argparse.Namespace) -> tuple[str, dict]:
    try:
        serial = adb.select_device(args.serial)
    except adb.AdbError as error:
        raise RunError(str(error)) from error
    model = getprop(serial, "ro.product.model")
    marker = shell(serial, f"cat {arccheck.LAB_MARKER_PATH} 2>/dev/null || true")
    refusal = arccheck.lab_gate(args.lab_device, marker, getprop(serial, "ro.serialno"), model,
                                args.allow_reference_model)
    if refusal:
        raise RunError(f"Refused: {refusal}.")
    return serial, {
        "manufacturer": getprop(serial, "ro.product.manufacturer") or "unknown",
        "model": model or "unknown",
        "release": getprop(serial, "ro.build.version.release") or "unknown",
        "serial": smokereport.mask_serial(serial),
    }


def module_lines(serial: str) -> str | None:
    """One "M <folder> <0|1>" line for the NightJar boot module and each LSPosed module."""
    script = (
        "for d in /data/adb/modules/*; do n=${d##*/}; "
        f'case "$n" in {compatcheck.MODULE_ID}|*lsposed*|*LSPosed*|*Lsposed*) '
        '[ -f "$d/module.prop" ] || continue; '
        'if [ -e "$d/disable" ] || [ -e "$d/remove" ]; then echo "M $n 0"; else echo "M $n 1"; fi;; '
        "esac; done; echo done"
    )
    out = adb.root_shell(script, serial, check=False).splitlines()
    if not out or out[-1].strip() != "done":
        return None
    return "\n".join(out[:-1])


def detect(serial: str) -> tuple[str, str | None, list[str]]:
    """(root provider, detected levels, notes)."""
    su = shell(serial, "command -v su").strip()
    provider = smokereport.root_provider(shell(serial, "su -v", timeout=15) if su else "", bool(su))
    app = shell(serial, f"pm path {compatcheck.APP_PACKAGE}")
    installed = None if "Error" in app else app.strip().startswith("package:")
    lines = module_lines(serial) if su else ""
    levels, notes = compatcheck.parse_levels(installed, bool(su), lines)
    return provider, levels, notes


def read_screen(serial: str, link: str) -> list[str] | None:
    shell(serial, f"am start -W -a android.intent.action.VIEW -d {link} {compatcheck.APP_PACKAGE}", timeout=30)
    time.sleep(SCREEN_SETTLE_S)
    dump = shell(serial, f"uiautomator dump {UI_DUMP} >/dev/null 2>&1 && cat {UI_DUMP}; rm -f {UI_DUMP}", timeout=60)
    return compatcheck.screen_texts(dump)


def run_smoke(serial: str, args: argparse.Namespace, out: Path) -> dict | None:
    cmd = [sys.executable, str(RUN_SMOKE), "--serial", serial, "--soak-minutes", str(args.soak_minutes),
           "--out", str(out)]
    if args.expected_tier:
        cmd += ["--expected-tier", args.expected_tier]
    try:
        subprocess.run(cmd, timeout=args.soak_minutes * 60 + SMOKE_EXTRA_S, check=False)
    except subprocess.TimeoutExpired:
        return None
    path = out / "report.json"
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def load_report(path: Path) -> dict | None:
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as error:
        raise RunError(f"{path} does not parse: {error}. Move it away to start a new report.") from error
    return data if isinstance(data, dict) else None


def save_report(out: Path, report: dict) -> None:
    out.mkdir(parents=True, exist_ok=True)
    (out / REPORT_NAME).write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    (out / "compat-report.txt").write_text(compatcheck.render_text(report), encoding="utf-8")


def cmd_run(args: argparse.Namespace) -> int:
    serial, device = open_device(args)
    provider, detected, notes = detect(serial)
    language = smokereport.language_of(getprop(serial, "persist.sys.locale") or getprop(serial, "ro.product.locale"))
    kind = compatcheck.device_class(getprop(serial, "ro.kernel.qemu"), getprop(serial, "ro.boot.qemu"),
                                    getprop(serial, "ro.soc.manufacturer"), getprop(serial, "ro.hardware"))
    try:
        catalog = compatcheck.catalog_sdk(CATALOG.read_text(encoding="utf-8"))
    except OSError:
        catalog = None
    features = [compatcheck.check_manifest(
        compatcheck.parse_sdk(shell(serial, f"dumpsys package {compatcheck.APP_PACKAGE}", timeout=60)), catalog)]

    entry_id = compatcheck.config_id(device["model"], device["serial"], provider, args.levels)
    smoke = run_smoke(serial, args, args.out / entry_id / "smoke")
    features += compatcheck.smoke_features(smoke)

    keys = (compatcheck.KEY_HEALTH_TITLE, compatcheck.KEY_PROTECT_TITLE, compatcheck.KEY_STATUS_TITLE,
            compatcheck.KEY_BOOT_GAP_TITLE, *compatcheck.BOOT_GAP_OPEN_KEYS, compatcheck.KEY_HEADLINE_DEGRADED,
            compatcheck.KEY_STATUS_DEGRADED, *compatcheck.HEALTHY_HEADLINE_KEYS)
    texts = compatcheck.texts_for_keys(REPO, keys, language)
    screens = {name: read_screen(serial, link) for name, link in LINKS.items()}
    if args.levels == "L1":
        needs = compatcheck.texts_for_values(REPO, compatcheck.NEEDS_VALUES, language)
        titles = {"protect": texts.get(compatcheck.KEY_PROTECT_TITLE, "\0"),
                  "health": texts.get(compatcheck.KEY_HEALTH_TITLE, "\0")}
        features.append(compatcheck.check_needs_labels(
            {"protect": screens["protect"], "health": screens["health"]}, titles, needs))
    if "L2" in args.levels:
        features.append(compatcheck.check_boot_gap_hidden(screens["health"], texts))
    if kind == "t5":
        features.append(compatcheck.check_degraded_banner(screens, texts))

    tier = {"expected": args.expected_tier or "not given",
            "assigned": (smoke or {}).get("tier", {}).get("assigned", "not read")}
    entry = compatcheck.config_entry(device, provider, args.levels, detected, notes, kind, tier, features,
                                     datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"))
    report = compatcheck.merge(load_report(args.out / REPORT_NAME), entry)
    save_report(args.out, report)
    print(compatcheck.render_text(report), end="")
    manual = [item for item in compatcheck.MANUAL_ITEMS
              if (item == "l1_gating_reasons" and args.levels == "L1") or (item == "framework_features" and kind == "t5")]
    for item in manual:
        print(f"Record by hand: run_compat.py note --config {entry['id']} --item {item} ... "
              f"({compatcheck.MANUAL_ITEMS[item]})")
    return {"pass": 0, "fail": 1}.get(entry["result"], 2)


def cmd_note(args: argparse.Namespace) -> int:
    report = load_report(args.out / REPORT_NAME)
    if report is None:
        raise RunError(f"no report in {args.out}. Record a configuration with the run command first.")
    try:
        report = compatcheck.add_note(report, args.config, args.item, args.result, args.detail)
    except ValueError as error:
        raise RunError(str(error)) from error
    save_report(args.out, report)
    print(compatcheck.render_text(report), end="")
    return 0


def cmd_show(args: argparse.Namespace) -> int:
    report = load_report(args.out / REPORT_NAME)
    if report is None:
        raise RunError(f"no report in {args.out}")
    print(compatcheck.render_text(report), end="")
    results = {item["result"] for item in report.get("acceptance", {}).values()}
    return 1 if "fail" in results else 0 if results == {"pass"} else 2


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Compatibility matrix run (lab device only).")
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    sub = parser.add_subparsers(dest="command", required=True)
    run = sub.add_parser("run")
    run.add_argument("--lab-device", action="store_true", help="confirm that the device is a lab device")
    run.add_argument("--allow-reference-model", action="store_true", help="allow a lab phone of the reference model")
    run.add_argument("--serial")
    run.add_argument("--levels", choices=compatcheck.LEVELS, required=True)
    run.add_argument("--expected-tier")
    run.add_argument("--soak-minutes", type=int, default=10)
    note = sub.add_parser("note")
    note.add_argument("--config", required=True)
    note.add_argument("--item", choices=tuple(compatcheck.MANUAL_ITEMS), required=True)
    note.add_argument("--result", choices=compatcheck.RESULTS, required=True)
    note.add_argument("--detail", required=True)
    sub.add_parser("show")
    args = parser.parse_args(argv)
    if args.command == "run":
        if args.expected_tier is not None:
            args.expected_tier = args.expected_tier.strip().upper()
            if args.expected_tier not in ("T1", "T2", "T3", "T4", "T5"):
                parser.error("--expected-tier must be T1 to T5")
        if not 1 <= args.soak_minutes <= 120:
            parser.error("--soak-minutes must be from 1 to 120")
    if args.command == "note" and not args.detail.strip():
        parser.error("--detail must say what was checked")
    return args


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    handlers = {"run": cmd_run, "note": cmd_note, "show": cmd_show}
    try:
        return handlers[args.command](args)
    except (RunError, adb.AdbError, OSError) as error:
        print(f"Could not run {args.command}: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
