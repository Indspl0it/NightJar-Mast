#!/usr/bin/env python3
"""Device smoke run: runs the read-only instrumented smoke suite and writes the report.

The run reads the device facts (manufacturer, model, Android release, locale, root provider),
finds the matching device profile in profiles/src/main/assets/devices, passes the screen texts
of the device language to the suite, runs DeviceSmokeTest through "am instrument", and writes:
  out/report.json        device, profile, tier, root provider and the result of each check
  out/report.txt         the same as plain text
  out/instrumentation.txt the raw instrumentation output

Read-only on every device, also a personal phone. The script runs no root command: it only asks
"su -v" for the root provider name. The suite opens app screens and reads text. It presses no
action and changes no setting.

Install the app and the quality/tests APK first (./gradlew :app:installDebug :quality:tests:installDebug).
The app must be set up: onboarding finished, monitoring on, app lock off.

Usage:
    python run_smoke.py [--serial S] [--expected-tier T2] [--soak-minutes 10]
                        [--event-wait-s 30] [--out DIR]
Exit codes: 0 pass, 1 fail, 2 could not run. Standard library only.
"""

from __future__ import annotations

import argparse
import json
import re
import shlex
import sys
from pathlib import Path
from typing import Sequence

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "common"))
sys.path.insert(0, str(HERE))

import adb  # noqa: E402  (path set above)
import smokereport  # noqa: E402

REPO = HERE.parents[2]
PROFILES = REPO / "profiles" / "src" / "main" / "assets" / "devices"
TEST_PACKAGE = "dev.nightjar.mast.quality.tests"
TEST_CLASS = "dev.nightjar.mast.quality.tests.smoke.DeviceSmokeTest#smokeSuite"

# The keys of SmokeArgs.TEXT_KEYS in the suite. Keep both lists the same.
TEXT_KEYS = (
    "app_lock_title",
    "welcome_headline",
    "status_checks_title",
    "protect_title",
    "health_title",
    "health_settings",
    "health_headline_healthy",
    "health_headline_degraded",
    "health_headline_starting",
    "health_headline_not_watching",
    "health_headline_not_available",
    "health_headline_unknown",
    "health_state_live",
    "health_modem_data_live",
    "health_restore",
    "lockdown_keeps_emergency",
    "settings_notifications",
    "notifications_info_sub",
)

# Time for app start, screens and the no-write check on top of the soak.
EXTRA_TIMEOUT_S = 15 * 60
TIER_PATTERN = re.compile(r"T[1-5]")


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run the read-only device smoke suite.")
    parser.add_argument("--serial", help="device serial (default: ANDROID_SERIAL or the only device)")
    parser.add_argument("--expected-tier", help="tier the probe must assign, T1 to T5")
    parser.add_argument("--soak-minutes", type=int, default=10, help="no-crash watch time, 1 to 120")
    parser.add_argument("--event-wait-s", type=int, default=30, help="first event batch wait, 1 to 600")
    parser.add_argument("--out", type=Path, default=HERE / "out", help="report folder")
    args = parser.parse_args(argv)
    if args.expected_tier is not None:
        args.expected_tier = args.expected_tier.strip().upper()
        if not TIER_PATTERN.fullmatch(args.expected_tier):
            parser.error("--expected-tier must be T1 to T5")
    if not 1 <= args.soak_minutes <= 120:
        parser.error("--soak-minutes must be from 1 to 120")
    if not 1 <= args.event_wait_s <= 600:
        parser.error("--event-wait-s must be from 1 to 600")
    return args


def getprop(serial: str, name: str) -> str:
    return adb.shell(f"getprop {name}", serial).strip()


def device_facts(serial: str) -> dict[str, str]:
    """Device facts for the report. The serial is masked; no identifier of the phone owner is read."""
    return {
        "manufacturer": getprop(serial, "ro.product.manufacturer") or "unknown",
        "model": getprop(serial, "ro.product.model") or "unknown",
        "release": getprop(serial, "ro.build.version.release") or "unknown",
        "serial": smokereport.mask_serial(serial),
    }


def device_locale(serial: str) -> str:
    for name in ("persist.sys.locale", "ro.product.locale"):
        value = getprop(serial, name)
        if value:
            return value
    return ""


def detect_root(serial: str) -> str:
    """Root provider name from "su -v". Runs no command as root."""
    found = adb.shell("command -v su", serial, check=False).strip()
    if not found:
        return smokereport.root_provider("", su_found=False)
    version = adb.shell("su -v", serial, timeout=15, check=False)
    return smokereport.root_provider(version, su_found=True)


def instrumentation_runner(serial: str) -> str | None:
    for line in adb.shell("pm list instrumentation", serial).splitlines():
        match = re.match(r"instrumentation:(\S+)/(\S+)", line.strip())
        if match and match.group(1) == TEST_PACKAGE:
            return f"{match.group(1)}/{match.group(2)}"
    return None


def instrument_command(runner: str, args: argparse.Namespace, texts: dict[str, str]) -> str:
    """The "am instrument" command. Every value is quoted for the device shell."""
    parts = ["am", "instrument", "-w", "-r", "-e", "class", TEST_CLASS]
    extras = {
        "nightjarSoakMinutes": str(args.soak_minutes),
        "nightjarEventWaitSeconds": str(args.event_wait_s),
    }
    if args.expected_tier:
        extras["nightjarExpectedTier"] = args.expected_tier
    for key, text in texts.items():
        extras["nightjarText." + key] = text
    for name, value in extras.items():
        parts += ["-e", name, value]
    parts.append(runner)
    return " ".join(shlex.quote(p) for p in parts)


def write_report(out: Path, report: dict, raw: str) -> str:
    out.mkdir(parents=True, exist_ok=True)
    text = smokereport.render_text(report)
    (out / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    (out / "report.txt").write_text(text, encoding="utf-8")
    (out / "instrumentation.txt").write_text(raw, encoding="utf-8")
    return text


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    try:
        serial = adb.select_device(args.serial)
        device = device_facts(serial)
        fingerprint = getprop(serial, "ro.build.fingerprint")
        profile = smokereport.match_profile(PROFILES, device["manufacturer"], device["model"], fingerprint)
        root = detect_root(serial)
        language = smokereport.language_of(device_locale(serial))
        texts = smokereport.app_texts(REPO, TEXT_KEYS, language)
        runner = instrumentation_runner(serial)
    except (adb.AdbError, KeyError, OSError) as error:
        print(f"Could not start the smoke run: {error}", file=sys.stderr)
        return 2
    if runner is None:
        print(f"No instrumentation for {TEST_PACKAGE}. Install the quality/tests APK.", file=sys.stderr)
        return 2

    timeout = args.soak_minutes * 60 + EXTRA_TIMEOUT_S
    try:
        raw = adb.shell(instrument_command(runner, args, texts), serial, timeout=timeout, check=False)
    except adb.AdbError as error:
        raw = f"adb error: {error}\n"
    results, outcome = smokereport.parse_instrumentation(raw)
    report = smokereport.build_report(device, profile, args.expected_tier, root, results, outcome)
    print(write_report(args.out, report, raw), end="")
    if outcome == "not_run":
        return 2
    return 0 if report["result"] == "pass" else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
