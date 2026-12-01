#!/usr/bin/env python3
"""Architecture device checks: bridge-only modem sockets, clean boot module uninstall, and no
old database pages after a wipe or a retention run.

LAB DEVICE ONLY. Every command needs two keys, as the instrumented lab-device tests do:
  * the flag --lab-device;
  * the marker file /data/local/tmp/nightjar-lab-device on the device, with the device serial
    (ro.serialno) as its only line. An operator writes it by hand on a lab device.
The reference phone model is refused unless --allow-reference-model is also given (a lab phone
of the same model). Never put the marker file on a personal phone.

Commands:
  qrtr [--export records.jsonl]
      Read-only. Only the bridge process holds the AF_QIPCRTR sockets that NightJar opened.
      With an app export, the modem client events mark the bridge allow-listed.
  uninstall --confirm-reboot [--settle-s 90] [--boot-timeout-s 300]
      Changes state. Marks the boot module for removal through the root manager (Magisk,
      KernelSU or APatch), reboots, and checks that no module folder, nj_ firewall chain,
      module mount, SELinux rule file or NightJar policy name remains. Export the app data
      first (records.jsonl), to give it to the journal command. The module is not installed
      again: do that by hand after the run.
  journal --after records.jsonl [--before records.jsonl] [--state out/uninstall-state.json]
      No device needed after the exports. The journal shows a revert for every change applied
      before the uninstall, and nothing open or applied after the reboot.
  wipe-snapshot [--page-size 4096]
      Read-only. Saves 16-byte windows from the pages of the app database files (only these
      fingerprints, no data) to out/wipe-snapshot.json.
  wipe-scan --mode wipe|retention [--max-scan-mib 1024]
      Read-only. Run it after the app wipe (or the retention run). Every file of the app storage
      is read and searched for the saved windows at every byte offset.

The report goes to out/<command>.json, and all results together to out/report.json and
out/report.txt. Exit codes: 0 every check passed, 1 a check failed, 2 a check could not run
(and none failed). Standard library only.

The file-based encryption of the data partition encrypts each file on disk, so a scan of the
raw block device would show nothing useful. The wipe scan reads the app storage files instead.
"""

from __future__ import annotations

import argparse
import json
import shlex
import subprocess
import sys
import time
from pathlib import Path
from typing import Sequence

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[0] / "common"))
sys.path.insert(0, str(HERE.parents[0] / "smoke"))
sys.path.insert(0, str(HERE))

import adb  # noqa: E402  (path set above)
import arccheck  # noqa: E402
import smokereport  # noqa: E402
from arccheck import Verdict  # noqa: E402

UNREADABLE = "__NJ_UNREADABLE__"
MODULE_DIR = f"/data/adb/modules/{arccheck.MODULE_ID}"
APP_DIRS = (
    f"/data/data/{arccheck.APP_PACKAGE}",
    f"/data/user_de/0/{arccheck.APP_PACKAGE}",
    f"/data/media/0/Android/data/{arccheck.APP_PACKAGE}",
)
DB_DIR = f"/data/data/{arccheck.APP_PACKAGE}/databases"
DB_FILES = tuple(f"{DB_DIR}/nightjar.db{suffix}" for suffix in ("", "-wal", "-shm", "-journal"))
LIVE_DB = DB_FILES[0]
MAX_SCAN_FILES = 20_000
MAX_FILE_MIB = 512
SNAPSHOT_FILE = "wipe-snapshot.json"
STATE_FILE = "uninstall-state.json"

# How each root manager marks a module for removal at the next boot.
UNINSTALL_COMMANDS = {
    "Magisk": f"touch {MODULE_DIR}/remove",
    "KernelSU": f"/data/adb/ksud module uninstall {arccheck.MODULE_ID}",
    "APatch": f"/data/adb/apd module uninstall {arccheck.MODULE_ID}",
}


class RunError(RuntimeError):
    """The run cannot go on. The message says why."""


class Device:
    def __init__(self, serial: str):
        self.serial = serial

    def shell(self, command: str, timeout: float = adb.DEFAULT_TIMEOUT_S) -> str:
        return adb.shell(command, self.serial, timeout=timeout, check=False)

    def root(self, command: str, timeout: float = adb.DEFAULT_TIMEOUT_S) -> str:
        return adb.root_shell(command, self.serial, timeout=timeout, check=False)

    def getprop(self, name: str) -> str:
        return self.shell(f"getprop {name}").strip()

    def read_text(self, path: str) -> str | None:
        """File text as root, or None when the file cannot be read."""
        text = self.root(f"cat {shlex.quote(path)} 2>/dev/null || echo {UNREADABLE}")
        return None if UNREADABLE in text else text

    def exists(self, path: str) -> bool | None:
        out = self.root(f"if [ -e {shlex.quote(path)} ]; then echo yes; else echo no; fi").strip()
        return {"yes": True, "no": False}.get(out)

    def size(self, path: str) -> int | None:
        out = self.root(f"stat -c %s {shlex.quote(path)} 2>/dev/null").strip()
        return int(out) if out.isdigit() else None

    def read_bytes(self, path: str, limit: int) -> bytes | None:
        """File bytes as root through exec-out, or None when they cannot be read whole.

        A file larger than limit raises RunError. A file that changes size while it is read
        gives None.
        """
        size = self.size(path)
        if size is None:
            return None
        if size > limit:
            raise RunError(f"{path} has {size} bytes, more than the limit {limit}")
        inner = f"cat {shlex.quote(path)} 2>/dev/null"
        command = f"su -c {shlex.quote(inner)}"
        adb._refuse_banned(command)  # Same ban list as every other adb call.
        cmd = [adb.adb_path(), "-s", self.serial, "exec-out", command]
        try:
            result = subprocess.run(cmd, capture_output=True, timeout=60 + size / 2_000_000, check=False)
        except subprocess.TimeoutExpired:
            return None
        if result.returncode != 0 or len(result.stdout) != size:
            return None
        return result.stdout


# ---------------------------------------------------------------------------------------------
# Gate


def open_device(args: argparse.Namespace) -> tuple[Device, dict]:
    """The lab device, after both gate keys are checked. Raises RunError when refused."""
    try:
        serial = adb.select_device(args.serial)
    except adb.AdbError as error:
        raise RunError(str(error)) from error
    device = Device(serial)
    model = device.getprop("ro.product.model")
    marker = device.shell(f"cat {arccheck.LAB_MARKER_PATH} 2>/dev/null || true")
    refusal = arccheck.lab_gate(
        args.lab_device, marker, device.getprop("ro.serialno"), model, args.allow_reference_model
    )
    if refusal:
        raise RunError(f"Refused: {refusal}.")
    facts = {
        "manufacturer": device.getprop("ro.product.manufacturer") or "unknown",
        "model": model or "unknown",
        "release": device.getprop("ro.build.version.release") or "unknown",
        "serial": smokereport.mask_serial(serial),
    }
    return device, facts


# ---------------------------------------------------------------------------------------------
# qrtr


def collect_processes(device: Device, listener: int | None) -> str:
    holder = (
        f'ls -l "$p/fd" 2>/dev/null | grep -q "socket:\\[{listener}\\]" && echo "L $pid"; '
        if listener is not None else ""
    )
    script = (
        "for p in /proc/[0-9]*; do "
        'pid=${p#/proc/}; '
        'uid=$(stat -c %u "$p" 2>/dev/null) || continue; '
        'exe=$(readlink "$p/exe" 2>/dev/null); '
        'echo "P $pid $uid ${exe:--}"; '
        f"{holder}"
        "done"
    )
    return device.root(script, timeout=240)


def collect_sockets(device: Device, pids: set[int]) -> str:
    if not pids:
        return ""
    script = (
        f"for pid in {' '.join(str(p) for p in sorted(pids))}; do "
        'for fd in /proc/$pid/fd/*; do '
        't=$(readlink "$fd" 2>/dev/null) || continue; '
        'case "$t" in socket:*) '
        'n=$(getfattr -n system.sockprotoname --only-values "$fd" 2>/dev/null); '
        'echo "S $pid ${fd##*/} $t ${n:--}";; '
        "esac; done; done"
    )
    return device.root(script, timeout=240)


def cmd_qrtr(device: Device, args: argparse.Namespace) -> list[Verdict]:
    unix = device.read_text("/proc/net/unix")
    listener = arccheck.procnet.listener_inode(unix) if unix is not None else None
    processes, holders, bad_p = arccheck.parse_process_list(collect_processes(device, listener))
    app_uid = arccheck.parse_package_uid(device.shell(f"cmd package list packages -U {arccheck.APP_PACKAGE}"))
    ours = arccheck.nightjar_pids(processes, app_uid, holders)
    sockets, bad_s = arccheck.parse_socket_list(collect_sockets(device, ours))
    tables = {name: (unix if name == "unix" else device.read_text(f"/proc/net/{name}"))
              for name in arccheck.NON_QRTR_TABLES}
    qrtr_text = device.read_text("/proc/net/qrtr")
    holders_verdict, bridge = arccheck.check_qrtr_holders(
        processes, holders, sockets, app_uid, tables, qrtr_text, bad_p + bad_s
    )
    bridge_exe = processes[bridge].exe if bridge is not None and bridge in processes else ""
    export_text = args.export.read_text(encoding="utf-8") if args.export else None
    return [holders_verdict, arccheck.check_bridge_allow_listed(export_text, bridge, bridge_exe)]


# ---------------------------------------------------------------------------------------------
# uninstall


def policy_hits(device: Device) -> int | None:
    out = device.root(f"grep -c -a nightjar /sys/fs/selinux/policy 2>/dev/null || echo {UNREADABLE}").strip()
    lines = [line for line in out.splitlines() if line.strip()]
    # grep -c prints 0 and exits 1 when nothing matches, so the marker follows a 0.
    if lines and lines[0].isdigit():
        return int(lines[0])
    return None


def rule_files(device: Device) -> list[str] | None:
    paths = [f"{store}/{arccheck.MODULE_ID}/sepolicy.rule" for store in arccheck.SEPOLICY_RULE_STORES]
    script = "; ".join(f"[ -e {shlex.quote(p)} ] && echo {shlex.quote(p)}" for p in paths) + "; echo done"
    out = device.root(script).splitlines()
    if not out or out[-1].strip() != "done":
        return None
    return [line.strip() for line in out[:-1] if line.strip()]


def residue(device: Device) -> Verdict:
    firewall = {tool: _save(device, tool) for tool in ("iptables", "ip6tables")}
    return arccheck.check_residue(
        device.exists(MODULE_DIR),
        firewall,
        device.read_text("/proc/mounts"),
        rule_files(device),
        policy_hits(device),
    )


def _save(device: Device, tool: str) -> str | None:
    text = device.root(f"{tool}-save 2>/dev/null || echo {UNREADABLE}", timeout=60)
    return None if UNREADABLE in text else text


def boot_id(device: Device) -> str:
    return (device.read_text("/proc/sys/kernel/random/boot_id") or "").strip()


def wait_for_boot(device: Device, old_boot: str, timeout_s: float) -> str | None:
    """None when the device booted again within the time, else the reason."""
    deadline = time.monotonic() + timeout_s
    try:
        adb.run(["wait-for-device"], device.serial, timeout=timeout_s)
    except adb.AdbError as error:
        return f"the device did not come back: {error}"
    while time.monotonic() < deadline:
        try:
            if device.getprop("sys.boot_completed") == "1":
                new_boot = boot_id(device)
                if not new_boot:
                    return "the new boot ID could not be read"
                if new_boot == old_boot:
                    return "the boot ID did not change: the device did not reboot"
                return None
        except adb.AdbError:
            pass  # adb restarts its connection during boot.
        time.sleep(5)
    return f"the device did not finish booting in {timeout_s:.0f} s"


def cmd_uninstall(device: Device, args: argparse.Namespace) -> list[Verdict]:
    name = "module_uninstall"
    found = device.shell("command -v su").strip()
    provider = smokereport.root_provider(device.shell("su -v", timeout=15) if found else "", bool(found))
    command = UNINSTALL_COMMANDS.get(provider)
    if command is None:
        raise RunError(f"root provider {provider} is not supported (Magisk, KernelSU or APatch)")
    if device.exists(f"{MODULE_DIR}/module.prop") is not True:
        raise RunError(f"the boot module is not installed ({MODULE_DIR}). Install it first.")
    old_boot = boot_id(device)
    if not old_boot:
        raise RunError("the boot ID could not be read")
    clock = device.root("date +%s").strip()
    if not clock.isdigit():
        raise RunError("the device clock could not be read")
    state = {
        "provider": provider,
        "boot_id_before": old_boot,
        "uninstall_ms": int(clock) * 1000,
        "rule_files_before": rule_files(device),
        "policy_hits_before": policy_hits(device),
    }
    device.root(command, timeout=60)
    if device.exists(f"{MODULE_DIR}/remove") is not True:
        _write_json(args.out / STATE_FILE, state)
        return [Verdict(name, "fail", [f"{provider} did not mark the module for removal"]),
                Verdict("uninstall_residue", "not_checked", ["no reboot: the module was not marked"])]
    state["marked_for_removal"] = True
    _write_json(args.out / STATE_FILE, state)
    print(f"Module marked for removal by {provider}. Rebooting the lab device.")
    adb.run(["reboot"], device.serial, timeout=60)
    why = wait_for_boot(device, old_boot, args.boot_timeout_s)
    if why:
        return [Verdict(name, "not_checked", [why]),
                Verdict("uninstall_residue", "not_checked", ["the device did not finish the reboot"])]
    print(f"Booted. Waiting {args.settle_s} s for the restore logic.")
    time.sleep(args.settle_s)
    state["boot_id_after"] = boot_id(device)
    _write_json(args.out / STATE_FILE, state)
    return [Verdict(name, "pass", [f"{provider} removed the module at the reboot"]), residue(device)]


def cmd_journal(args: argparse.Namespace) -> list[Verdict]:
    uninstall_ms = None
    if args.state.is_file():
        try:
            value = json.loads(args.state.read_text(encoding="utf-8")).get("uninstall_ms")
            uninstall_ms = value if isinstance(value, int) else None
        except ValueError:
            uninstall_ms = None
    before = args.before.read_text(encoding="utf-8") if args.before else None
    after = args.after.read_text(encoding="utf-8")
    verdict = arccheck.check_journal(before, after, uninstall_ms)
    if uninstall_ms is None:
        verdict.reasons.append(f"no uninstall time in {args.state}: revert times are not compared")
    return [verdict]


# ---------------------------------------------------------------------------------------------
# wipe


def cmd_wipe_snapshot(device: Device, args: argparse.Namespace) -> list[Verdict]:
    limit = MAX_FILE_MIB * 1024 * 1024
    files: dict[str, bytes] = {}
    for path in DB_FILES:
        if device.exists(path) is not True:
            continue
        data = device.read_bytes(path, limit)
        if data is None:
            raise RunError(f"{path} could not be read whole. Stop the app and try again.")
        files[path] = data
    if LIVE_DB not in files:
        raise RunError(f"{LIVE_DB} does not exist. Use the app until it has data, then try again.")
    snap = arccheck.snapshot_files(files, args.page_size)
    _write_json(args.out / SNAPSHOT_FILE, snap.to_json())
    return [Verdict("wipe_snapshot", "pass" if snap.windows else "not_checked",
                    [f"{len(files)} file(s), {len(snap.windows)} page window(s) saved"])]


def app_files(device: Device) -> list[str] | None:
    dirs = " ".join(shlex.quote(d) for d in APP_DIRS)
    out = device.root(f"find {dirs} -type f 2>/dev/null | head -n {MAX_SCAN_FILES + 1}; echo done", timeout=120)
    lines = out.splitlines()
    if not lines or lines[-1].strip() != "done":
        return None
    return [line for line in lines[:-1] if line.strip()]


def cmd_wipe_scan(device: Device, args: argparse.Namespace) -> list[Verdict]:
    path = args.out / SNAPSHOT_FILE
    if not path.is_file():
        raise RunError(f"no snapshot at {path}. Run wipe-snapshot before the wipe.")
    try:
        snap = arccheck.WipeSnapshot.from_json(json.loads(path.read_text(encoding="utf-8")))
    except (ValueError, KeyError, TypeError) as error:
        raise RunError(f"the snapshot {path} does not parse: {error}") from error
    listing = app_files(device)
    if listing is None:
        return [Verdict(f"{args.mode}_scan", "not_checked", ["the app storage could not be listed"])]
    skipped: list[str] = []
    if len(listing) > MAX_SCAN_FILES:
        listing = listing[:MAX_SCAN_FILES]
        skipped.append(f"more than {MAX_SCAN_FILES} files: the rest were not scanned")
    budget = args.max_scan_mib * 1024 * 1024
    files: dict[str, bytes | None] = {}
    for remote in listing:
        size = device.size(remote)
        if size is None:
            files[remote] = None
            continue
        if size > budget:
            skipped.append(f"{remote} was not scanned: the scan limit ({args.max_scan_mib} MiB) is used up")
            continue
        try:
            files[remote] = device.read_bytes(remote, budget)
        except RunError as error:
            skipped.append(str(error))
            continue
        budget -= size
    return [arccheck.check_wipe(snap, files, args.mode, LIVE_DB, skipped)]


# ---------------------------------------------------------------------------------------------
# Report


def _write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def overall(verdicts: list[dict]) -> str:
    statuses = {v.get("status") for v in verdicts}
    if "fail" in statuses:
        return "fail"
    if "not_checked" in statuses or not verdicts:
        return "not_checked"
    return "pass"


def write_report(out: Path, command: str, device: dict | None, verdicts: list[Verdict]) -> int:
    """Writes out/<command>.json, then out/report.json and out/report.txt from every command
    file in the folder. Returns the exit code of this command."""
    mine = [v.as_dict() for v in verdicts]
    _write_json(out / f"{command}.json", {"command": command, "device": device, "checks": mine,
                                         "result": overall(mine)})
    merged: list[dict] = []
    lines = ["NightJar Mast architecture device checks", ""]
    for path in sorted(out.glob("*.json")):
        if path.name in ("report.json", SNAPSHOT_FILE, STATE_FILE):
            continue
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            continue
        if not isinstance(data, dict) or not isinstance(data.get("checks"), list):
            continue
        for check in data["checks"]:
            merged.append(check)
            lines.append(f"{check.get('check', '?'):<22} {str(check.get('status', '?')).upper():<12} "
                         f"({data.get('command')})")
            lines += [f"    {reason}" for reason in check.get("reasons", [])]
    result = overall(merged)
    lines += ["", f"Result: {result.upper()}"]
    _write_json(out / "report.json", {"checks": merged, "result": result})
    (out / "report.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))
    return {"pass": 0, "fail": 1}.get(overall(mine), 2)


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Architecture device checks (lab device only).")
    parser.add_argument("--lab-device", action="store_true", help="confirm that the device is a lab device")
    parser.add_argument("--allow-reference-model", action="store_true",
                        help="allow a lab phone of the reference model")
    parser.add_argument("--serial")
    parser.add_argument("--out", type=Path, default=HERE / "out")
    sub = parser.add_subparsers(dest="command", required=True)
    qrtr = sub.add_parser("qrtr")
    qrtr.add_argument("--export", type=Path, help="records.jsonl of an app export")
    uninstall = sub.add_parser("uninstall")
    uninstall.add_argument("--confirm-reboot", action="store_true")
    uninstall.add_argument("--settle-s", type=int, default=90)
    uninstall.add_argument("--boot-timeout-s", type=int, default=300)
    journal = sub.add_parser("journal")
    journal.add_argument("--before", type=Path)
    journal.add_argument("--after", type=Path, required=True)
    journal.add_argument("--state", type=Path)
    snapshot = sub.add_parser("wipe-snapshot")
    snapshot.add_argument("--page-size", type=int, default=arccheck.DEFAULT_PAGE_SIZE)
    scan = sub.add_parser("wipe-scan")
    scan.add_argument("--mode", choices=("wipe", "retention"), required=True)
    scan.add_argument("--max-scan-mib", type=int, default=1024)
    args = parser.parse_args(argv)
    if args.command == "uninstall":
        if not args.confirm_reboot:
            parser.error("uninstall removes the boot module and reboots. Add --confirm-reboot.")
        if not 0 <= args.settle_s <= 3600:
            parser.error("--settle-s must be from 0 to 3600")
        if not 30 <= args.boot_timeout_s <= 3600:
            parser.error("--boot-timeout-s must be from 30 to 3600")
    if args.command == "journal":
        args.state = args.state or args.out / STATE_FILE
        for path in (args.before, args.after):
            if path is not None and not path.is_file():
                parser.error(f"{path} is not a file")
    if args.command == "qrtr" and args.export is not None and not args.export.is_file():
        parser.error(f"{args.export} is not a file")
    if args.command == "wipe-snapshot" and not (1024 <= args.page_size <= 65536
                                                and args.page_size & (args.page_size - 1) == 0):
        parser.error("--page-size must be a power of 2 from 1024 to 65536")
    if args.command == "wipe-scan" and not 1 <= args.max_scan_mib <= 65536:
        parser.error("--max-scan-mib must be from 1 to 65536")
    return args


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    try:
        if args.command == "journal":
            return write_report(args.out, args.command, None, cmd_journal(args))
        device, facts = open_device(args)
        handlers = {
            "qrtr": cmd_qrtr,
            "uninstall": cmd_uninstall,
            "wipe-snapshot": cmd_wipe_snapshot,
            "wipe-scan": cmd_wipe_scan,
        }
        verdicts = handlers[args.command](device, args)
    except (RunError, adb.AdbError, OSError) as error:
        print(f"Could not run {args.command}: {error}", file=sys.stderr)
        return 2
    return write_report(args.out, args.command, facts, verdicts)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
