#!/usr/bin/env python3
"""Bridge socket, process and channel security checks on a lab device.

Checks, each with status pass, fail or not_checked:
  shell_uid_connect   a process with the shell UID (2000) connects to the bridge socket. The bridge
                      closes it before any frame, and the bridge log shows one more AUTH_REJECT.
  resigned_test_apk   (with --test-apk) the security instrumented tests run from a test APK that has
                      a different UID and a throw-away signing key. They connect to the bridge
                      socket and bind the hook sink service, and both must be refused.
  resigned_app        (with --resign-app) the app, signed with a throw-away key, starts and connects.
                      The bridge must refuse it with certificate_mismatch.
  sockets             the bridge owns no INET or INET6 socket, and listens only on its Unix socket.
  selinux             the bridge runs in a root provider domain, not kernel or init. SELinux enforces.
  db_header           the database file does not start with the plain SQLite header.
  db_key              the Keystore key properties. They are visible only inside the app process,
                      so this host script reports not_checked.
  hook_channel        the hook source sends data only through the binder: no broadcasts, extras,
                      files, preferences, content providers or sockets.

LAB DEVICE ONLY. The run pushes a probe, installs test APKs and, with --resign-app, removes and
reinstalls the app (its data is lost). Never run it on the daily phone. The script refuses to run
without --lab-device, and refuses the reference phone model unless --allow-reference-model is set.

Usage:
    python run.py --lab-device [--serial S] [--test-apk PATH] [--resign-app --accept-app-data-loss]
Exit codes: 0 every check passed, 1 a check failed, 2 a check could not run (and none failed).
The report goes to out/report.json and out/report.txt. Standard library only.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Callable

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "common"))

import adb  # noqa: E402  (path set above)
import procnet  # noqa: E402
from procnet import Verdict  # noqa: E402

APP_PACKAGE = "dev.nightjar.mast"
TEST_PACKAGE = "dev.nightjar.mast.quality.tests"
SECURITY_TEST_PACKAGE = "dev.nightjar.mast.quality.tests.security"
DB_RELATIVE = "databases/nightjar.db"
KEY_ALIAS = "nj_db_kek"
REFERENCE_MODEL = "CPH2649"
DEVICE_PROBE = "/data/local/tmp/nj_sockprobe"
SHELL_UID = 2000
REPO = HERE.parents[3]

# Ways a hook could send data other than the binder. Matched on code with comments removed.
HOOK_SIDE_CHANNELS = (
    (r"\bsend(Ordered|Sticky)?Broadcast(AsUser)?\s*\(", "broadcast"),
    (r"\.putExtras?\s*\(", "intent extra"),
    (r"\bFileOutputStream\b|\bFileWriter\b|\bRandomAccessFile\b|\bopenFileOutput\s*\(", "file write"),
    (r"\bFiles\s*\.\s*(write|newOutputStream|newBufferedWriter)\b|\.write(Text|Bytes)\s*\(", "file write"),
    (r"\bgetSharedPreferences\s*\(|\bSharedPreferences\b", "shared preferences"),
    (r"\bcontentResolver\b|\bContentResolver\b|\bgetContentResolver\s*\(", "content provider"),
    (r"\bSettings\s*\.\s*(Global|System|Secure)\s*\.\s*put", "settings write"),
    (r"\bLocalSocket\b|\bjava\.net\.\w*Socket\b|\bDatagramSocket\b|\bServerSocket\b", "socket"),
)


class Run:
    """One run against one device. Collects the verdicts."""

    def __init__(self, serial: str, out: Path):
        self.serial = serial
        self.out = out
        self.verdicts: list[Verdict] = []

    def shell(self, command: str, timeout: float = 60) -> str:
        return adb.shell(command, self.serial, timeout=timeout)

    def root(self, command: str, timeout: float = 60) -> str:
        return adb.root_shell(command, self.serial, timeout=timeout)

    def add(self, verdict: Verdict) -> None:
        self.verdicts.append(verdict)
        print(f"{verdict.status:12} {verdict.name}: {'; '.join(verdict.reasons)}", flush=True)

    def guarded(self, name: str, step: Callable[[], Verdict]) -> None:
        """Run one check. Any error makes it not_checked, never pass."""
        try:
            self.add(step())
        except (adb.AdbError, OSError, subprocess.SubprocessError, ValueError) as error:
            self.add(Verdict(name, "not_checked", [f"{type(error).__name__}: {error}"]))


# ---------------------------------------------------------------- bridge process


def bridge_pid(run: Run) -> tuple[int | None, str]:
    """PID of the process that holds the bridge listening socket, with a reason when unknown."""
    unix = run.root("cat /proc/net/unix")
    inode = procnet.listener_inode(unix)
    if inode is None:
        return None, f"no single listener on {procnet.BRIDGE_SOCKET_PATH}: the bridge is not running"
    script = (
        "for p in /proc/[0-9]*; do "
        f"ls -l $p/fd 2>/dev/null | grep -q 'socket:\\[{inode}\\]' && echo \"${{p#/proc/}} socket:[{inode}]\"; "
        "done"
    )
    pids = procnet.pids_holding_inode(run.root(script, timeout=120), inode)
    if len(pids) != 1:
        return None, f"{len(pids)} processes hold the bridge listener inode {inode}"
    return pids.pop(), ""


def fd_targets(ls_output: str) -> str:
    """Link targets from `ls -l /proc/<pid>/fd`, one per line."""
    return "\n".join(line.split(" -> ", 1)[1] for line in ls_output.splitlines() if " -> " in line)


def read_or_none(run: Run, path: str) -> str | None:
    marker = "__NJ_UNREADABLE__"
    text = run.root(f"cat {shlex.quote(path)} 2>/dev/null || echo {marker}")
    return None if marker in text else text


def check_sockets(run: Run, pid: int | None, why: str) -> Verdict:
    if pid is None:
        return Verdict("sockets", "not_checked", [why])
    inodes, _ = procnet.socket_inodes(fd_targets(run.root(f"ls -l /proc/{pid}/fd")))
    tables = {
        t: read_or_none(run, f"/proc/{pid}/net/{t}")
        for t in procnet.REQUIRED_INET_TABLES + procnet.OPTIONAL_INET_TABLES
    }
    return procnet.check_sockets(inodes, tables, read_or_none(run, "/proc/net/unix"))


def check_selinux(run: Run, pid: int | None, why: str) -> Verdict:
    if pid is None:
        return Verdict("selinux", "not_checked", [why])
    label = procnet.label_of_pid(run.shell("ps -AZ"), pid)
    return procnet.check_selinux(label, run.shell("getenforce"))


# ---------------------------------------------------------------- database


def check_db_header(run: Run) -> Verdict:
    command = f"od -An -tx1 -N16 {DB_RELATIVE}"
    text = adb.shell(f"run-as {APP_PACKAGE} {command}", run.serial, check=False)
    if not re.search(r"[0-9a-f]{2}", text) or "run-as:" in text:
        text = run.root(f"od -An -tx1 -N16 /data/data/{APP_PACKAGE}/{DB_RELATIVE} 2>/dev/null")
    return procnet.check_db_header(text if re.search(r"[0-9a-f]{2}", text) else None)


def check_db_key() -> Verdict:
    return Verdict(
        "db_key",
        "not_checked",
        [
            f"KeyInfo for alias {KEY_ALIAS} is readable only inside the app process.",
            "An app debug probe must report isInsideSecureHardware and the export rule.",
        ],
    )


# ---------------------------------------------------------------- shell UID probe


def device_time(run: Run) -> str:
    return run.shell("date +'%m-%d %H:%M:%S.000'").strip()


def bridge_rejects_since(run: Run, since: str, reason: str | None = None) -> int:
    log = run.shell(f"logcat -d -v threadtime -T {shlex.quote(since)} -s NjBridge:*", timeout=60)
    return procnet.count_auth_rejects(log, reason)


def check_shell_uid_connect(run: Run, probe: Path) -> Verdict:
    if not probe.is_file():
        return Verdict("shell_uid_connect", "not_checked", [f"probe not built: {probe}. Run build_probe.py."])
    adb.run(["push", str(probe), DEVICE_PROBE], run.serial)
    try:
        run.shell(f"chmod 755 {DEVICE_PROBE}")
        since = device_time(run)
        time.sleep(1.1)  # logcat -T has one-second steps. Start after the mark.
        raw = run.shell(f"{DEVICE_PROBE} {procnet.BRIDGE_SOCKET} 3000").strip().splitlines()
        time.sleep(1.0)  # Give the bridge log line time to reach logcat.
        rejects = bridge_rejects_since(run, since)
    finally:
        run.shell(f"rm -f {DEVICE_PROBE}")
    return judge_probe(raw[-1] if raw else "", rejects)


def judge_probe(line: str, rejects: int) -> Verdict:
    name = "shell_uid_connect"
    try:
        result = json.loads(line)
    except ValueError:
        return Verdict(name, "not_checked", [f"probe output is not JSON: {line!r}"])
    reasons = []
    if result.get("uid") != SHELL_UID:
        return Verdict(name, "not_checked", [f"probe ran as UID {result.get('uid')}, not {SHELL_UID}"])
    if not result.get("connected"):
        return Verdict(name, "not_checked", [f"connect failed (errno {result.get('connect_errno')}): bridge not running?"])
    if result.get("bytes_before_close", 0) != 0:
        reasons.append(f"bridge sent {result['bytes_before_close']} byte(s) before closing")
    if result.get("timed_out"):
        reasons.append("bridge kept the connection open for 3 s")
    elif not result.get("closed_by_peer"):
        reasons.append(f"connection ended without a close by the bridge (errno {result.get('read_errno')})")
    if rejects < 1:
        reasons.append("the bridge log shows no new AUTH_REJECT line")
    if reasons:
        return Verdict(name, "fail", reasons)
    return Verdict(name, "pass", [f"closed before any frame in {result.get('elapsed_ms')} ms, {rejects} new reject(s)"])


# ---------------------------------------------------------------- throw-away signing


def newest_build_tool(name: str) -> Path:
    suffix = ".bat" if os.name == "nt" else ""
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(key)
        if root and (Path(root) / "build-tools").is_dir():
            versions = sorted((Path(root) / "build-tools").iterdir(), key=lambda p: p.name)
            for version in reversed(versions):
                tool = version / f"{name}{suffix}"
                if tool.is_file():
                    return tool
    found = shutil.which(name)
    if found:
        return Path(found)
    raise OSError(f"{name} not found. Set ANDROID_HOME.")


class ThrowAwayKey:
    """A new signing key for this run only. The password lives only in this process environment."""

    def __init__(self, folder: Path):
        self.store = folder / "throwaway-signing.p12"
        if self.store.exists():
            raise OSError(f"a key store from an earlier run exists: {self.store}. Move it away first.")
        self.env = dict(os.environ, NJ_THROWAWAY_PASS=secrets.token_hex(24))
        keytool = shutil.which("keytool") or str(Path(os.environ.get("JAVA_HOME", "")) / "bin" / "keytool")
        subprocess.run(
            [
                keytool, "-genkeypair", "-keystore", str(self.store), "-storetype", "PKCS12",
                "-storepass:env", "NJ_THROWAWAY_PASS", "-alias", "throwaway", "-keyalg", "EC",
                "-keysize", "256", "-validity", "2", "-dname", "CN=NightJar test key, not trusted",
            ],
            env=self.env, check=True, capture_output=True, timeout=120,
        )

    def sign(self, apk: Path, out: Path) -> Path:
        subprocess.run(
            [
                str(newest_build_tool("apksigner")), "sign", "--ks", str(self.store),
                "--ks-pass", "env:NJ_THROWAWAY_PASS", "--ks-key-alias", "throwaway", "--out", str(out), str(apk),
            ],
            env=self.env, check=True, capture_output=True, timeout=300,
        )
        return out


# ---------------------------------------------------------------- re-signed test APK


def instrumentation_of(run: Run, package: str) -> str | None:
    for line in run.shell("pm list instrumentation").splitlines():
        match = re.match(r"instrumentation:(\S+)/(\S+)", line.strip())
        if match and match.group(1) == package:
            return f"{match.group(1)}/{match.group(2)}"
    return None


def judge_instrumentation(output: str) -> Verdict:
    name = "resigned_test_apk"
    ok = re.search(r"^OK \((\d+) tests?\)", output, re.MULTILINE)
    if ok and int(ok.group(1)) > 0:
        return Verdict(name, "pass", [f"{ok.group(1)} security test(s) passed with a different key and UID"])
    failures = re.findall(r"^There (?:was|were) (\d+) failures?", output, re.MULTILINE)
    if failures:
        return Verdict(name, "fail", [f"{failures[0]} security test failure(s). See instrumentation.txt."])
    return Verdict(name, "not_checked", ["no test result in the instrumentation output. See instrumentation.txt."])


def check_resigned_test_apk(run: Run, test_apk: Path, key: ThrowAwayKey) -> Verdict:
    if not test_apk.is_file():
        return Verdict("resigned_test_apk", "not_checked", [f"test APK not found: {test_apk}"])
    signed = key.sign(test_apk, run.out / "tests-throwaway-signed.apk")
    adb.run(["uninstall", TEST_PACKAGE], run.serial, check=False)
    adb.run(["install", "-t", str(signed)], run.serial, timeout=300)
    try:
        runner = instrumentation_of(run, TEST_PACKAGE)
        if runner is None:
            return Verdict("resigned_test_apk", "not_checked", [f"no instrumentation for {TEST_PACKAGE}"])
        output = run.shell(f"am instrument -w -r -e package {SECURITY_TEST_PACKAGE} {runner}", timeout=900)
        (run.out / "instrumentation.txt").write_text(output, encoding="utf-8")
        return judge_instrumentation(output)
    finally:
        adb.run(["uninstall", TEST_PACKAGE], run.serial, check=False)


# ---------------------------------------------------------------- re-signed app


def check_resigned_app(run: Run, key: ThrowAwayKey, wait_s: float) -> Verdict:
    name = "resigned_app"
    paths = [line.split(":", 1)[1].strip() for line in run.shell(f"pm path {APP_PACKAGE}").splitlines() if ":" in line]
    if not paths:
        return Verdict(name, "not_checked", [f"{APP_PACKAGE} is not installed"])
    original = run.out / "app-original"
    resigned = run.out / "app-resigned"
    original.mkdir(parents=True, exist_ok=False)
    resigned.mkdir(parents=True, exist_ok=False)
    pulled = [adb.pull(p, original / Path(p).name, run.serial) for p in paths]
    signed = [key.sign(apk, resigned / apk.name) for apk in pulled]
    since = device_time(run)
    adb.run(["uninstall", APP_PACKAGE], run.serial)
    try:
        adb.run(["install-multiple", "-r", *map(str, signed)], run.serial, timeout=600)
        run.shell(f"monkey -p {APP_PACKAGE} -c android.intent.category.LAUNCHER 1")
        deadline = time.monotonic() + wait_s
        rejects = 0
        while time.monotonic() < deadline and rejects == 0:
            time.sleep(3)
            rejects = bridge_rejects_since(run, since, "certificate_mismatch")
    finally:
        adb.run(["uninstall", APP_PACKAGE], run.serial, check=False)
        adb.run(["install-multiple", *map(str, pulled)], run.serial, timeout=600)
    if rejects:
        return Verdict(name, "pass", [f"{rejects} certificate_mismatch reject(s); the original build is back"])
    return Verdict(
        name,
        "fail",
        [
            f"no certificate_mismatch reject within {wait_s:.0f} s.",
            "Check that the re-signed build got root and started the bridge.",
        ],
    )


# ---------------------------------------------------------------- hook channel (static)


def strip_kotlin_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", lambda m: re.sub(r"[^\n]", " ", m.group(0)), text, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", text)


def scan_hook_channels(hook_main: Path) -> list[str]:
    findings = []
    for path in sorted(hook_main.rglob("*")):
        if path.suffix not in (".kt", ".java") or not path.is_file():
            continue
        code = strip_kotlin_comments(path.read_text(encoding="utf-8", errors="replace"))
        for pattern, what in HOOK_SIDE_CHANNELS:
            for match in re.finditer(pattern, code):
                line = code.count("\n", 0, match.start()) + 1
                findings.append(f"{path.relative_to(hook_main).as_posix()}:{line}: {what}")
    return findings


def check_hook_channel(repo: Path) -> Verdict:
    hook_main = repo / "hook" / "src" / "main"
    if not hook_main.is_dir():
        return Verdict("hook_channel", "not_checked", [f"hook sources not found: {hook_main}"])
    findings = scan_hook_channels(hook_main)
    if findings:
        return Verdict("hook_channel", "fail", findings[:50] + ([f"and {len(findings) - 50} more"] if len(findings) > 50 else []))
    return Verdict("hook_channel", "pass", ["the hook sends data only through the binder"])


# ---------------------------------------------------------------- main


def write_report(run: Run, device: dict) -> int:
    run.out.mkdir(parents=True, exist_ok=True)
    statuses = [v.status for v in run.verdicts]
    overall = "fail" if "fail" in statuses else ("not_checked" if "not_checked" in statuses else "pass")
    data = {"overall": overall, "device": device, "checks": [v.as_dict() for v in run.verdicts]}
    (run.out / "report.json").write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    lines = [f"Bridge security checks: {overall.upper()}", f"Device: {device}", ""]
    lines += [f"{v.status:12} {v.name}: {'; '.join(v.reasons)}" for v in run.verdicts]
    (run.out / "report.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return {"pass": 0, "fail": 1}.get(overall, 2)


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Bridge socket and process security checks (lab device only).")
    parser.add_argument("--lab-device", action="store_true", help="confirm that the device is a lab device")
    parser.add_argument("--allow-reference-model", action="store_true", help="allow a lab phone of the reference model")
    parser.add_argument("--serial")
    parser.add_argument("--probe", type=Path, default=HERE / "bin" / "nj_sockprobe")
    parser.add_argument("--test-apk", type=Path, help="quality tests APK to re-sign with a throw-away key")
    parser.add_argument("--resign-app", action="store_true", help="reinstall the app with a throw-away key")
    parser.add_argument("--accept-app-data-loss", action="store_true", help="required with --resign-app")
    parser.add_argument("--wait-s", type=float, default=90.0, help="wait for the re-signed app reject")
    parser.add_argument("--out", type=Path, default=HERE / "out")
    parser.add_argument("--repo", type=Path, default=REPO)
    args = parser.parse_args(argv)
    if not args.lab_device:
        parser.error("this script changes device state. Pass --lab-device, and never use the daily phone.")
    if args.resign_app and not args.accept_app_data_loss:
        parser.error("--resign-app removes the app and its data. Add --accept-app-data-loss.")
    if args.wait_s <= 0:
        parser.error("--wait-s must be more than 0")
    return args


def main(argv: list[str]) -> int:
    args = parse_args(argv)
    try:
        serial = adb.select_device(args.serial)
        model = adb.shell("getprop ro.product.model", serial).strip()
    except adb.AdbError as error:
        print(error, file=sys.stderr)
        return 2
    if model == REFERENCE_MODEL and not args.allow_reference_model:
        print(
            f"Refused: {model} is the reference daily phone model. Use a lab device,"
            " or add --allow-reference-model for a lab phone of the same model.",
            file=sys.stderr,
        )
        return 2
    args.out.mkdir(parents=True, exist_ok=True)
    run = Run(serial, args.out)
    run.guarded("hook_channel", lambda: check_hook_channel(args.repo))
    pid, why = None, "bridge not looked up"
    try:
        pid, why = bridge_pid(run)
    except adb.AdbError as error:
        why = f"bridge lookup failed: {error}"
    run.guarded("shell_uid_connect", lambda: check_shell_uid_connect(run, args.probe))
    run.guarded("sockets", lambda: check_sockets(run, pid, why))
    run.guarded("selinux", lambda: check_selinux(run, pid, why))
    run.guarded("db_header", lambda: check_db_header(run))
    run.add(check_db_key())
    key: ThrowAwayKey | None = None
    if args.test_apk or args.resign_app:
        try:
            key = ThrowAwayKey(args.out)
        except (OSError, subprocess.SubprocessError) as error:
            run.add(Verdict("throwaway_key", "not_checked", [f"cannot make a throw-away key: {error}"]))
    if args.test_apk and key:
        run.guarded("resigned_test_apk", lambda: check_resigned_test_apk(run, args.test_apk, key))
    elif not args.test_apk:
        run.add(Verdict("resigned_test_apk", "not_checked", ["no --test-apk given"]))
    if args.resign_app and key:
        run.guarded("resigned_app", lambda: check_resigned_app(run, key, args.wait_s))
    elif not args.resign_app:
        run.add(Verdict("resigned_app", "not_checked", ["no --resign-app given"]))
    return write_report(run, {"serial": serial, "model": model})


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
