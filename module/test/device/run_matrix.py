"""Device matrix run of the boot module: install, boot, action and removal on each lab phone.

Usage:
    python -I run_matrix.py --zip <nightjar-mast-module.zip> --out <report.json> [--apk <app.apk>]

The lab phones come from NJ_LAB_SERIALS (comma-separated adb serials). Without it the run stops
and does nothing, so the daily phone is never used. Each lab phone must have root for adb (su)
and one root manager: Magisk, KernelSU or APatch. The run reboots each phone twice.

For each phone the run:
  1. finds the root manager and installs the module zip with its command line tool
     (and the app first, when --apk is given);
  2. checks the install: the module files, the recorded root manager, the bridge binary
     (0700, root) and the generated SELinux rule file;
  3. reboots and checks the boot: the module is active, the bridge supervisor and the bridge
     run, the firewall chains are attached, the SELinux rules are recorded, the GNSS overlay
     stage wrote its status and, with the app installed, the priv-app placement is visible;
  4. runs the module action (the restore) and checks that it ends with code 0;
  5. marks the module for removal, reboots and checks the removal: the module dir is gone,
     no NightJar firewall chain is left, the uninstall report is written and the data dir holds
     only restore/ and backup/.
The result of every check goes to the JSON report. The exit code is 0 only when every check on
every phone passed.

It never runs fastboot, dd, a reboot to the bootloader or EDL, and never writes to the modem.
"""

from __future__ import annotations

import argparse
import json
import os
import shlex
import sys
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "quality" / "host" / "common"))
import adb  # noqa: E402  (the shared helper of the host tests)

MODULE_ID = "nightjar_mast"
PACKAGE = "dev.nightjar.mast"
MODULES = "/data/adb/modules"
MODULES_UPDATE = "/data/adb/modules_update"
DATA_DIR = "/data/adb/nightjar-mast"
BRIDGE = f"{DATA_DIR}/bin/nightjar-mast-bridge"
PUSH_PATH = "/data/local/tmp/nj_matrix_module.zip"
FW_CHAINS = ("njmast_out", "njmast_tel")
# Chains of older module versions. The module deletes them where it finds them.
LEGACY_FW_CHAINS = ("njmast_app_allow", "njmast_obs")
PRIVAPP_DIR = "/system/priv-app/NightJarMast"
PRIVAPP_XML = "/system/etc/permissions/privapp-permissions-dev.nightjar.mast.xml"

BOOT_WAIT_S = int(os.environ.get("NJ_MATRIX_BOOT_WAIT_S", "300"))
SETTLE_WAIT_S = int(os.environ.get("NJ_MATRIX_SETTLE_WAIT_S", "120"))
UNINSTALL_WAIT_S = int(os.environ.get("NJ_MATRIX_UNINSTALL_WAIT_S", "240"))
POLL_S = 5


@dataclass
class Check:
    stage: str
    name: str
    passed: bool
    detail: str = ""


@dataclass
class PhoneResult:
    serial: str
    provider: str = "unknown"
    checks: list[Check] = field(default_factory=list)
    error: str = ""

    def add(self, stage: str, name: str, passed: bool, detail: str = "") -> bool:
        self.checks.append(Check(stage, name, bool(passed), detail.strip()[:500]))
        print(f"  [{'pass' if passed else 'FAIL'}] {stage}: {name}" + (f" ({detail.strip()[:120]})" if detail and not passed else ""))
        return bool(passed)

    @property
    def passed(self) -> bool:
        return not self.error and bool(self.checks) and all(c.passed for c in self.checks)


class Phone:
    """Root shell access to one lab phone."""

    def __init__(self, serial: str) -> None:
        self.serial = serial

    def su(self, command: str, timeout: float = adb.DEFAULT_TIMEOUT_S) -> tuple[int, str]:
        """Runs a root command. Returns the exit code and the output."""
        marker = "__nj_rc="
        out = adb.root_shell(f"{command}; echo {marker}$?", self.serial, timeout, check=False)
        text, _, code = out.rpartition(marker)
        try:
            return int(code.strip()), text
        except ValueError:
            return -1, out

    def ok(self, command: str) -> bool:
        return self.su(command)[0] == 0

    def read(self, path: str) -> str:
        code, text = self.su(f"cat {shlex.quote(path)} 2>/dev/null")
        return text if code == 0 else ""

    def prop(self, name: str) -> str:
        return adb.shell(f"getprop {shlex.quote(name)}", self.serial, check=False).strip()

    def reboot(self) -> bool:
        """Reboots to Android and waits until the boot is complete."""
        adb.run(["reboot"], self.serial, check=False)
        time.sleep(15)
        deadline = time.monotonic() + BOOT_WAIT_S
        while time.monotonic() < deadline:
            try:
                adb.run(["wait-for-device"], self.serial, timeout=POLL_S * 6, check=False)
                if self.prop("sys.boot_completed") == "1":
                    return True
            except adb.AdbError:
                pass
            time.sleep(POLL_S)
        return False

    def wait_for(self, test, seconds: float) -> bool:
        deadline = time.monotonic() + seconds
        while True:
            if test():
                return True
            if time.monotonic() >= deadline:
                return False
            time.sleep(POLL_S)


def key_values(text: str) -> dict[str, str]:
    values = {}
    for line in text.splitlines():
        key, sep, value = line.partition("=")
        if sep:
            values[key.strip()] = value.strip()
    return values


def detect_provider(phone: Phone) -> str:
    """The root manager of the phone: magisk, kernelsu, apatch or unknown."""
    if phone.ok("command -v apd >/dev/null 2>&1 || [ -x /data/adb/apd ]"):
        return "apatch"
    if phone.ok("command -v ksud >/dev/null 2>&1 || [ -x /data/adb/ksud ]"):
        return "kernelsu"
    if phone.ok("command -v magisk >/dev/null 2>&1"):
        return "magisk"
    return "unknown"


def install_command(provider: str) -> str | None:
    quoted = shlex.quote(PUSH_PATH)
    return {
        "magisk": f"magisk --install-module {quoted}",
        "kernelsu": f"(command -v ksud >/dev/null 2>&1 && ksud || /data/adb/ksud) module install {quoted}",
        "apatch": f"(command -v apd >/dev/null 2>&1 && apd || /data/adb/apd) module install {quoted}",
    }.get(provider)


def check_install(phone: Phone, result: PhoneResult) -> None:
    stage = "install"
    staged = f"{MODULES_UPDATE}/{MODULE_ID}"
    # KernelSU and APatch can stage the module in modules_update or in modules directly.
    module_dir = staged if phone.ok(f"[ -d {staged} ]") else f"{MODULES}/{MODULE_ID}"
    result.add(stage, "module files are in place", phone.ok(f"[ -f {module_dir}/module.prop ]"), module_dir)
    for script in ("customize.sh", "service.sh", "post-fs-data.sh", "action.sh", "uninstall.sh"):
        result.add(stage, f"{script} is present", phone.ok(f"[ -f {module_dir}/{script} ]"))
    recorded = key_values(phone.read(f"{DATA_DIR}/provider"))
    result.add(stage, "the root manager is recorded", recorded.get("name") == result.provider,
               f"recorded={recorded.get('name')!r}")
    code, mode = phone.su(f"stat -c '%a %U' {BRIDGE}")
    result.add(stage, "the bridge binary is 0700 root", code == 0 and mode.strip() == "700 root", mode)
    rules = phone.read(f"{module_dir}/sepolicy.rule")
    result.add(stage, "the SELinux rule file is generated", rules.startswith("# Generated by NightJar Mast"),
               rules[:80])


def check_boot(phone: Phone, result: PhoneResult, app_installed: bool) -> None:
    stage = "boot"
    module_dir = f"{MODULES}/{MODULE_ID}"
    result.add(stage, "the module is active",
               phone.ok(f"[ -f {module_dir}/module.prop ] && [ ! -e {module_dir}/disable ]"))
    result.add(stage, "the bridge runs",
               phone.wait_for(lambda: phone.ok(f"pgrep -f '^{DATA_DIR}/bin/nightjar-mast-bridge( |$)' >/dev/null"), SETTLE_WAIT_S))
    status = key_values(phone.read(f"{DATA_DIR}/run/bridge-supervisor.status"))
    pid = phone.read(f"{DATA_DIR}/run/bridge-supervisor.pid").strip()
    result.add(stage, "the bridge supervisor runs",
               pid.isdigit() and phone.ok(f"[ -d /proc/{pid} ]") and status.get("state", "running") == "running",
               f"pid={pid!r} status={status}")
    result.add(stage, "the firewall chains are attached",
               phone.wait_for(lambda: phone.ok("iptables -w -S oem_out | grep -q -- '-j njmast_out'"), SETTLE_WAIT_S))
    for chain in FW_CHAINS:
        result.add(stage, f"chain {chain} exists (IPv4 and IPv6)",
                   phone.ok(f"iptables -w -S {chain} >/dev/null && ip6tables -w -S {chain} >/dev/null"))
    for chain in LEGACY_FW_CHAINS:
        result.add(stage, f"chain {chain} of an older version does not exist",
                   not phone.ok(f"iptables -w -S {chain} >/dev/null 2>&1")
                   and not phone.ok(f"ip6tables -w -S {chain} >/dev/null 2>&1"))
    sepolicy = key_values(phone.read(f"{DATA_DIR}/sepolicy"))
    result.add(stage, "the SELinux rules are recorded for the bridge domain",
               sepolicy.get("state") == "written" and bool(sepolicy.get("domain")), str(sepolicy))
    gnss = phone.read(f"{DATA_DIR}/overlay/boot_status")
    result.add(stage, "the GNSS overlay stage wrote its status", bool(gnss.strip()), gnss[:120])
    code, avc = phone.su("dmesg 2>/dev/null | grep 'avc:  denied' | grep -c nightjar")
    result.add(stage, "no SELinux denial names NightJar", avc.strip() in ("", "0"), avc)
    if app_installed:
        result.add(stage, "the priv-app placement is visible",
                   phone.ok(f"[ -d {PRIVAPP_DIR} ] && [ -f {PRIVAPP_XML} ]"))


def check_action(phone: Phone, result: PhoneResult) -> None:
    stage = "action"
    code, out = phone.su(f"sh {MODULES}/{MODULE_ID}/action.sh", timeout=180)
    result.add(stage, "the restore action ends with code 0", code == 0, out)
    result.add(stage, "the bridge still runs or comes back after the action",
               phone.wait_for(lambda: phone.ok(f"pgrep -f '^{DATA_DIR}/bin/nightjar-mast-bridge( |$)' >/dev/null"), SETTLE_WAIT_S))


def check_removal(phone: Phone, result: PhoneResult) -> None:
    stage = "remove"
    result.add(stage, "the module is gone", phone.ok(f"[ ! -e {MODULES}/{MODULE_ID} ]"))
    result.add(stage, "the uninstall report is written",
               phone.wait_for(lambda: phone.ok(f"ls {DATA_DIR}/restore/uninstall-*.json >/dev/null 2>&1"),
                              UNINSTALL_WAIT_S))
    for chain in FW_CHAINS + LEGACY_FW_CHAINS:
        result.add(stage, f"chain {chain} is removed",
                   not phone.ok(f"iptables -w -S {chain} >/dev/null 2>&1")
                   and not phone.ok(f"ip6tables -w -S {chain} >/dev/null 2>&1"))
    result.add(stage, "oem_out has no NightJar jump", not phone.ok("iptables -w -S oem_out | grep -q njmast_out"))
    code, left = phone.su(f"ls -A {DATA_DIR} 2>/dev/null")
    extra = sorted(set(left.split()) - {"restore", "backup"})
    result.add(stage, "the data dir holds only restore/ and backup/", not extra, " ".join(extra))
    result.add(stage, "the bridge is stopped", not phone.ok(f"pgrep -f '^{DATA_DIR}/bin/nightjar-mast-bridge( |$)' >/dev/null"))


def run_phone(serial: str, zip_path: Path, apk: Path | None) -> PhoneResult:
    result = PhoneResult(serial)
    phone = Phone(serial)
    print(f"Lab phone {serial}")
    if adb.root_shell("id -u", serial, check=False).strip() != "0":
        result.error = "no root for adb on this phone"
        return result
    result.provider = detect_provider(phone)
    command = install_command(result.provider)
    if command is None:
        result.error = "no supported root manager found"
        return result
    if phone.ok(f"[ -d {MODULES}/{MODULE_ID} ]"):
        result.error = "the module is already installed; remove it first so the run starts clean"
        return result

    app_installed = False
    if apk is not None:
        adb.run(["install", "-r", str(apk)], serial, timeout=300)
        app_installed = True
    else:
        app_installed = PACKAGE in adb.shell(f"pm path {PACKAGE}", serial, check=False)

    adb.run(["push", str(zip_path), PUSH_PATH], serial, timeout=300)
    try:
        code, out = phone.su(command, timeout=300)
    finally:
        adb.shell(f"rm -f {PUSH_PATH}", serial, check=False)
    if not result.add("install", f"{result.provider} installs the module", code == 0, out):
        return result
    check_install(phone, result)

    if not result.add("boot", "the phone boots", phone.reboot()):
        return result
    check_boot(phone, result, app_installed)
    check_action(phone, result)

    result.add("remove", "the module is marked for removal", phone.ok(f"touch {MODULES}/{MODULE_ID}/remove"))
    if not result.add("remove", "the phone boots", phone.reboot()):
        return result
    check_removal(phone, result)
    return result


def lab_serials() -> list[str]:
    return [s.strip() for s in os.environ.get("NJ_LAB_SERIALS", "").split(",") if s.strip()]


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--zip", required=True, type=Path, help="the module zip to install")
    parser.add_argument("--out", required=True, type=Path, help="the JSON report to write")
    parser.add_argument("--apk", type=Path, help="the app to install before the module")
    args = parser.parse_args(argv)

    serials = lab_serials()
    if not serials:
        print("Set NJ_LAB_SERIALS to the lab phone serials. The daily phone is never used.")
        return 2
    if not args.zip.is_file():
        print(f"The module zip {args.zip} does not exist.")
        return 2
    if args.apk is not None and not args.apk.is_file():
        print(f"The app {args.apk} does not exist.")
        return 2

    results = []
    for serial in serials:
        try:
            adb.select_device(serial)
            results.append(run_phone(serial, args.zip, args.apk))
        except adb.AdbError as error:
            results.append(PhoneResult(serial, error=str(error)))
        if results[-1].error:
            print(f"  [FAIL] {serial}: {results[-1].error}")

    providers = sorted({r.provider for r in results if r.passed})
    report = {
        "passed": bool(results) and all(r.passed for r in results),
        "providers_passed": providers,
        "phones": [asdict(r) | {"passed": r.passed} for r in results],
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    missing = {"magisk", "kernelsu"} - set(providers)
    if missing:
        print(f"Not covered with a pass: {', '.join(sorted(missing))}.")
    print(f"Report: {args.out}")
    return 0 if report["passed"] and not missing else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
