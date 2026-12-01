#!/usr/bin/env python3
"""On-device privacy audit for NightJar Mast. Standard library only. Read-only on the device.

Subcommands:
    sockets   Sample /proc/net/{tcp,tcp6,udp,udp6} and report every socket that the app UID or
              the bridge process owns. Pass: no such socket in the whole run.
    logcat    Read the SIM and device identifiers through adb, then scan the logcat lines of the
              app UID (logcat --uid) and of each bridge process (logcat --pid, the PIDs that the
              socket check finds) for them. Pass: no identifier appears in those lines. Other
              apps and system services can log identifiers themselves; NightJar cannot stop
              that, so --whole-device scans every line as a report only, which never fails the
              gate.
    bundle    Scan an export bundle (a file, a zip or a folder) for identifiers, the home PLMN and
              modem SIM-manager (mmgsdi) log lines. Pass: none appears, except the fields that the
              user chose for an unredacted export (--allow).

Identifiers stay in memory only. The script never writes them, or a log line that holds them, to
disk or to the console: a hit names the identifier kind and the line number only.

Exit codes: 0 pass, 1 a finding, 2 the audit could not decide (no device, unknown UID, an
identifier that could not be read, failed samples). An undecided audit is never a pass.

Root (su) is used for read-only reads only: the SIM table, the bridge's socket list and
/proc/net when the shell user cannot read it. Nothing on the device changes. The logcat buffer
is never cleared.
"""

from __future__ import annotations

import argparse
import io
import queue
import re
import shlex
import subprocess
import sys
import threading
import time
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Iterable, Iterator, Sequence

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "common"))

import adb  # noqa: E402  (path set above)

APP_PACKAGE = "dev.nightjar.mast"
BRIDGE_NAMES = ("nightjar-bridge", "libnightjar_bridge")
PROC_NET_FILES = ("/proc/net/tcp", "/proc/net/tcp6", "/proc/net/udp", "/proc/net/udp6")

PASS, FINDING, UNDECIDED = 0, 1, 2

# Bounds: every loop and every read has a limit.
MAX_LINE_CHARS = 64 * 1024
MAX_HITS_KEPT = 50
MAX_BUNDLE_MEMBER_BYTES = 256 * 1024 * 1024
MAX_BUNDLE_MEMBERS = 100_000
MAX_QUEUED_LINES = 10_000
MAX_BRIDGE_PIDS = 16

# An Android package name: two or more dot-separated parts, each a letter then letters, digits or
# underscores. A value that does not match never reaches a device shell.
PACKAGE_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")


def valid_package(name: str) -> bool:
    return len(name) <= 255 and PACKAGE_RE.fullmatch(name) is not None


# ---------------------------------------------------------------------------------------------
# Identifiers


def mask(value: str) -> str:
    """The masked form used in every message: the last four characters only."""
    tail = value[-4:] if len(value) >= 4 else ""
    return f"***...{tail}" if tail else "***"


@dataclass(frozen=True)
class Identifier:
    kind: str  # imsi, imei, iccid, msisdn, home_plmn
    value: str = field(repr=False)

    def __repr__(self) -> str:  # never print the value
        return f"Identifier({self.kind}, {mask(self.value)})"


def digits(text: str | None) -> str:
    return re.sub(r"\D", "", text or "")


def luhn_ok(number: str) -> bool:
    if not number.isdigit() or len(number) < 2:
        return False
    total = 0
    for index, char in enumerate(reversed(number)):
        value = int(char)
        if index % 2 == 1:
            value *= 2
            if value > 9:
                value -= 9
        total += value
    return total % 10 == 0


def valid_imsi(value: str) -> bool:
    return value.isdigit() and 6 <= len(value) <= 15


def valid_imei(value: str) -> bool:
    return value.isdigit() and len(value) == 15 and luhn_ok(value)


def valid_iccid(value: str) -> bool:
    return value.isdigit() and 18 <= len(value) <= 22


def valid_msisdn(value: str) -> bool:
    return value.isdigit() and 6 <= len(value) <= 15


def parse_parcel_string(output: str) -> str | None:
    """Decode the String16 that `service call` prints as a Parcel dump.

    The dump lists 32-bit words. Word 0 is the exception code (0 = none), word 1 the length in
    UTF-16 units, then two UTF-16 units per word, low half first. Returns None for an exception,
    a null string (length -1) or a malformed dump.
    """
    words: list[int] = []
    for line in output.splitlines():
        match = re.search(r"0x[0-9a-fA-F]+:\s*((?:[0-9a-fA-F]{8}\s*)+)", line)
        if not match:
            continue
        words += [int(word, 16) for word in match.group(1).split()]
    if len(words) < 2 or words[0] != 0:
        return None
    length = words[1]
    if length == 0xFFFFFFFF or length > 256:
        return None
    units: list[int] = []
    for word in words[2:]:
        units += [word & 0xFFFF, word >> 16]
    if len(units) < length:
        return None
    try:
        return "".join(chr(unit) for unit in units[:length])
    except ValueError:
        return None


def parse_content_rows(output: str, columns: Sequence[str]) -> list[dict[str, str]]:
    """Parse `content query` output: `Row: 0 a=1, b=2`. Unknown or empty values are dropped."""
    rows = []
    for line in output.splitlines():
        if not line.startswith("Row:"):
            continue
        row = {}
        for column in columns:
            match = re.search(rf"(?:^|[ ,]){re.escape(column)}=([^,]*)", line)
            if match:
                value = match.group(1).strip()
                if value and value.upper() != "NULL":
                    row[column] = value
        rows.append(row)
    return rows


# IPhoneSubInfo transaction codes differ between Android versions. These calls are tried in
# order: getImeiForSubscriber(subId, callingPackage, callingFeatureId) under its usual codes, then
# getDeviceId(callingPackage). {sub} is the subscription ID. Every answer must pass the IMEI
# Luhn check, so a wrong code cannot give a wrong IMEI.
IMEI_CALLS = (
    "5 i32 {sub} s16 com.android.shell s16 null",
    "4 i32 {sub} s16 com.android.shell s16 null",
    "3 i32 {sub} s16 com.android.shell s16 null",
    "1 s16 com.android.shell",
)


def read_identifiers(
    serial: str,
    imei_calls: Sequence[str] = IMEI_CALLS,
    shell: Callable[..., str] = adb.root_shell,
) -> tuple[list[Identifier], list[str]]:
    """Read IMSI, ICCID, MSISDN (SIM table) and IMEI (IPhoneSubInfo) as root. Read-only.

    Returns the identifiers and the kinds that could not be read.
    """
    found: list[Identifier] = []
    missing: list[str] = []
    columns = ("imsi", "icc_id", "number")
    try:
        rows = parse_content_rows(
            shell("content query --uri content://telephony/siminfo --projection imsi:icc_id:number",
                  serial, check=False),
            columns,
        )
    except adb.AdbError:
        rows = []
    # Only SIMs in the table with an IMSI are active cards. Old rows without one are skipped.
    rows = [row for row in rows if valid_imsi(digits(row.get("imsi")))]
    for kind, column, check in (
        ("imsi", "imsi", valid_imsi),
        ("iccid", "icc_id", valid_iccid),
        ("msisdn", "number", valid_msisdn),
    ):
        values = {digits(row.get(column)) for row in rows}
        values = {value for value in values if check(value)}
        found += [Identifier(kind, value) for value in sorted(values)]
        if not values:
            missing.append(kind)
    for imsi in [ident.value for ident in found if ident.kind == "imsi"]:
        for length in (5, 6):
            found.append(Identifier("home_plmn", imsi[:length]))
    imeis: set[str] = set()
    for sub in (1, 2):
        for call in imei_calls:
            try:
                out = shell(f"service call iphonesubinfo {call.format(sub=sub)}", serial, check=False)
            except adb.AdbError:
                continue
            value = digits(parse_parcel_string(out))
            if valid_imei(value):
                imeis.add(value)
                break
    found += [Identifier("imei", value) for value in sorted(imeis)]
    if not imeis:
        missing.append("imei")
    return found, missing


# ---------------------------------------------------------------------------------------------
# Text scan


@dataclass
class Hit:
    kind: str
    where: str  # "line 12" or "export.json line 3"


def plmn_pattern(plmn: str) -> re.Pattern:
    """Home PLMN as MCCMNC or MCC-MNC / MCC/MNC / MCC MNC, not inside a longer digit run."""
    mcc, mnc = plmn[:3], plmn[3:]
    return re.compile(rf"(?<!\d){mcc}[-/ ]?{mnc}(?!\d)")


def line_scanner(identifiers: Iterable[Identifier], allow: Iterable[str] = (), mmgsdi: bool = False):
    """Return a function that maps one text line to the identifier kinds it holds."""
    allowed = set(allow)
    plain: list[tuple[str, str]] = []
    patterns: list[tuple[str, re.Pattern]] = []
    for ident in identifiers:
        if ident.kind in allowed or not ident.value:
            continue
        if ident.kind == "home_plmn":
            patterns.append((ident.kind, plmn_pattern(ident.value)))
        elif ident.kind == "msisdn":
            # The number can appear with or without country code: match the last 10 digits.
            tail = ident.value[-10:]
            patterns.append((ident.kind, re.compile(rf"(?<!\d){re.escape(tail)}(?!\d)")))
        else:
            plain.append((ident.kind, ident.value))
    mmgsdi_re = re.compile(r"mmgsdi", re.IGNORECASE) if mmgsdi and "mmgsdi" not in allowed else None

    def scan(line: str) -> list[str]:
        text = line[:MAX_LINE_CHARS]
        kinds = [kind for kind, value in plain if value in text]
        kinds += [kind for kind, pattern in patterns if pattern.search(text)]
        if mmgsdi_re and mmgsdi_re.search(text):
            kinds.append("mmgsdi")
        return sorted(set(kinds))

    return scan


def scan_lines(lines: Iterable[str], scan, where_prefix: str = "") -> tuple[list[Hit], int, int]:
    """Scan lines. Returns the first hits (bounded), the total hit count and the line count."""
    hits: list[Hit] = []
    total = 0
    count = 0
    for count, line in enumerate(lines, start=1):
        for kind in scan(line):
            total += 1
            if len(hits) < MAX_HITS_KEPT:
                hits.append(Hit(kind, f"{where_prefix}line {count}"))
    return hits, total, count


def report_hits(title: str, hits: list[Hit], total: int) -> None:
    print(f"{title}: {total} hit(s)")
    for hit in hits:
        print(f"  {hit.kind} at {hit.where}")
    if total > len(hits):
        print(f"  and {total - len(hits)} more")


# ---------------------------------------------------------------------------------------------
# Sockets


@dataclass(frozen=True)
class SocketRow:
    file: str
    local: str
    remote: str
    state: str
    uid: int
    inode: int


def parse_proc_net(name: str, text: str) -> list[SocketRow]:
    """Parse one /proc/net/{tcp,udp}[6] file. Malformed lines are skipped."""
    rows = []
    for line in text.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 10:
            continue
        try:
            rows.append(SocketRow(name, parts[1], parts[2], parts[3], int(parts[7]), int(parts[9])))
        except ValueError:
            continue
    return rows


def socket_hits(rows: Iterable[SocketRow], app_uid: int, bridge_inodes: set[int]) -> list[SocketRow]:
    return [row for row in rows if row.uid == app_uid or (row.inode and row.inode in bridge_inodes)]


def parse_package_uid(output: str, package: str) -> int | None:
    """Parse `cmd package list packages -U <package>`: `package:<name> uid:<uid>`."""
    for line in output.splitlines():
        match = re.match(rf"package:{re.escape(package)}\s+uid:(\d+)", line.strip())
        if match:
            return int(match.group(1))
    return None


def parse_pids(ps_output: str, names: Sequence[str]) -> list[int]:
    """PIDs from `ps -A -o PID,ARGS` whose command line holds one of the bridge names."""
    pids = []
    for line in ps_output.splitlines()[1:]:
        parts = line.strip().split(None, 1)
        if len(parts) == 2 and parts[0].isdigit() and any(name in parts[1] for name in names):
            pids.append(int(parts[0]))
    return pids


def parse_fd_inodes(ls_output: str) -> set[int]:
    """Socket inodes from `ls -l /proc/<pid>/fd`: `... -> socket:[12345]`."""
    return {int(match) for match in re.findall(r"socket:\[(\d+)\]", ls_output)}


def read_proc_net(serial: str) -> list[SocketRow] | None:
    """All rows of the four files, or None when any file could not be read."""
    rows: list[SocketRow] = []
    for name in PROC_NET_FILES:
        text = adb.shell(f"cat {name}", serial, check=False)
        if not text.strip().startswith("sl"):
            text = adb.root_shell(f"cat {name}", serial, check=False)
        if not text.strip().startswith("sl"):
            return None
        rows += parse_proc_net(name, text)
    return rows


def bridge_inodes(serial: str, names: Sequence[str]) -> tuple[set[int], bool]:
    """Socket inodes of every bridge process, and whether a bridge process was seen."""
    pids = bridge_pids(serial, names)
    inodes: set[int] = set()
    for pid in pids:
        inodes |= parse_fd_inodes(adb.root_shell(f"ls -l /proc/{pid}/fd", serial, check=False))
    return inodes, bool(pids)


def app_uid(serial: str, package: str) -> int | None:
    """The UID of `package`, or None when it is not installed. The name is checked and quoted
    before it reaches the device shell."""
    if not valid_package(package):
        return None
    output = adb.shell(f"cmd package list packages -U {shlex.quote(package)}", serial, check=False)
    return parse_package_uid(output, package)


def bridge_pids(serial: str, names: Sequence[str]) -> list[int]:
    """PIDs of the running bridge processes (read-only `ps` as root), at most MAX_BRIDGE_PIDS."""
    return parse_pids(adb.root_shell("ps -A -o PID,ARGS", serial, check=False), names)[:MAX_BRIDGE_PIDS]


def cmd_sockets(args) -> int:
    if not valid_package(args.package):
        print("UNDECIDED: --package is not a valid Android package name.")
        return UNDECIDED
    serial = adb.select_device(args.serial)
    uid = app_uid(serial, args.package)
    if uid is None:
        print(f"UNDECIDED: package {args.package} is not installed or its UID is unknown.")
        return UNDECIDED
    samples = max(1, int(args.minutes * 60 // args.interval))
    failed = 0
    bridge_seen = 0
    hits: list[tuple[int, SocketRow]] = []
    total_hits = 0
    for index in range(samples):
        started = time.monotonic()
        try:
            rows = read_proc_net(serial)
            inodes, seen = bridge_inodes(serial, args.bridge_name)
        except adb.AdbError:
            rows, inodes, seen = None, set(), False
        if rows is None:
            failed += 1
        else:
            bridge_seen += int(seen)
            for row in socket_hits(rows, uid, inodes):
                total_hits += 1
                if len(hits) < MAX_HITS_KEPT:
                    hits.append((index, row))
        if index + 1 < samples:
            time.sleep(max(0.0, args.interval - (time.monotonic() - started)))
    print(f"Samples: {samples}, failed: {failed}, bridge seen in {bridge_seen}. App UID {uid}.")
    for index, row in hits:
        print(f"  sample {index}: {row.file} local {row.local} remote {row.remote} "
              f"state {row.state} uid {row.uid}")
    if total_hits > len(hits):
        print(f"  and {total_hits - len(hits)} more")
    if total_hits:
        print("FINDING: the app or the bridge owns an IP socket.")
        return FINDING
    if failed:
        print("UNDECIDED: some samples could not be read.")
        return UNDECIDED
    if bridge_seen == 0 and not args.no_bridge:
        print("UNDECIDED: no bridge process was seen. Start the bridge, or pass --no-bridge.")
        return UNDECIDED
    print("PASS: no IP socket owned by the app or the bridge.")
    return PASS


# ---------------------------------------------------------------------------------------------
# Logcat and bundle


def check_identifiers(found: list[Identifier], missing: list[str], require_msisdn: bool) -> int | None:
    required = {"imsi", "iccid", "imei"} | ({"msisdn"} if require_msisdn else set())
    gaps = sorted(required & set(missing))
    print("Identifiers read: " + ", ".join(sorted({ident.kind for ident in found})))
    if "msisdn" in missing and not require_msisdn:
        print("Note: the SIM stores no phone number. The number is not checked.")
    if gaps:
        print(f"UNDECIDED: could not read {', '.join(gaps)}.")
        return UNDECIDED
    return None


def logcat_filters(uid: int, pids: Sequence[int]) -> list[list[str]]:
    """One logcat filter per source: the app UID, then each bridge PID. Numbers only."""
    return [[f"--uid={int(uid)}"]] + [[f"--pid={int(pid)}"] for pid in pids]


def _logcat_cmd(serial: str, minutes: float, filter_args: Sequence[str]) -> list[str]:
    cmd = [adb.adb_path(), "-s", serial, "logcat", "-b", "all", "-v", "threadtime", *filter_args]
    if minutes <= 0:
        cmd.append("-d")
    return cmd


def _stop(proc: subprocess.Popen) -> None:
    proc.terminate()
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        proc.kill()


def stream_logcat(serial: str, minutes: float,
                  filters: Sequence[Sequence[str]] = ((),)) -> Iterator[str]:
    """The logcat lines of all buffers for each filter (no filter: the whole device).

    With minutes <= 0 each filter's current buffer is dumped in turn. With minutes > 0 every
    filter is followed at the same time for that long. The line queue is bounded, so a fast log
    slows its reader and never fills memory.
    """
    if minutes <= 0:
        for filter_args in filters:
            proc = subprocess.Popen(_logcat_cmd(serial, minutes, filter_args), stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, text=True, encoding="utf-8",
                                    errors="replace")
            try:
                if proc.stdout is not None:
                    yield from proc.stdout
            finally:
                _stop(proc)
        return
    lines: queue.Queue[str | None] = queue.Queue(maxsize=MAX_QUEUED_LINES)
    stop = threading.Event()
    procs = [
        subprocess.Popen(_logcat_cmd(serial, minutes, filter_args), stdout=subprocess.PIPE,
                         stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace")
        for filter_args in filters
    ]

    def pump(proc: subprocess.Popen) -> None:
        try:
            if proc.stdout is not None:
                for line in proc.stdout:
                    while not stop.is_set():
                        try:
                            lines.put(line, timeout=0.2)
                            break
                        except queue.Full:
                            continue
                    if stop.is_set():
                        return
        finally:
            try:
                lines.put(None, timeout=0.2)
            except queue.Full:
                pass

    readers = [threading.Thread(target=pump, args=(proc,), daemon=True) for proc in procs]
    for reader in readers:
        reader.start()
    deadline = time.monotonic() + minutes * 60
    finished = 0
    try:
        while finished < len(procs):
            left = deadline - time.monotonic()
            if left <= 0:
                break
            try:
                line = lines.get(timeout=min(left, 1.0))
            except queue.Empty:
                continue
            if line is None:
                finished += 1
                continue
            yield line
    finally:
        stop.set()
        for proc in procs:
            _stop(proc)
        for reader in readers:
            reader.join(timeout=5)


def cmd_logcat(args) -> int:
    if not valid_package(args.package):
        print("UNDECIDED: --package is not a valid Android package name.")
        return UNDECIDED
    serial = adb.select_device(args.serial)
    uid = app_uid(serial, args.package)
    if uid is None:
        print(f"UNDECIDED: package {args.package} is not installed or its UID is unknown.")
        return UNDECIDED
    found, missing = read_identifiers(serial)
    undecided = check_identifiers(found, missing, args.require_msisdn)
    if undecided is not None:
        return undecided
    pids = bridge_pids(serial, args.bridge_name)
    print("Precondition: 'Mask identifiers in logs' must be On (the default).")
    print(f"Scope: app UID {uid}, bridge PIDs {', '.join(map(str, pids)) or 'none'}.")
    if not pids:
        print("Note: no bridge process was seen, so only the app lines are scanned.")
    # The home PLMN is a short number and is common in system logs, so logcat checks the
    # identifiers only. The export bundle check covers the home PLMN.
    scan = line_scanner([ident for ident in found if ident.kind != "home_plmn"])
    hits, total, count = scan_lines(stream_logcat(serial, args.minutes, logcat_filters(uid, pids)), scan)
    report_hits(f"Logcat of the app and the bridge ({count} lines)", hits, total)
    if args.whole_device:
        # A report only: other apps and system services log on their own, and that never
        # decides the gate.
        all_hits, all_total, all_count = scan_lines(stream_logcat(serial, args.minutes), scan)
        report_hits(f"Report only, whole-device logcat ({all_count} lines)", all_hits, all_total)
    if count == 0:
        print("UNDECIDED: logcat gave no lines for the app or the bridge.")
        return UNDECIDED
    return FINDING if total else PASS


def bundle_texts(path: Path) -> Iterator[tuple[str, Iterable[str]]]:
    """(name, lines) for every file in a folder or zip, or for one file. Bounded."""
    def lines_of(data: bytes) -> list[str]:
        return data.decode("utf-8", errors="replace").splitlines()

    if path.is_dir():
        members = sorted(p for p in path.rglob("*") if p.is_file())[:MAX_BUNDLE_MEMBERS]
        for member in members:
            if member.stat().st_size > MAX_BUNDLE_MEMBER_BYTES:
                raise ValueError(f"{member.name} is too large to scan")
            yield str(member.relative_to(path)), lines_of(member.read_bytes())
    elif zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            infos = [info for info in archive.infolist() if not info.is_dir()]
            if len(infos) > MAX_BUNDLE_MEMBERS:
                raise ValueError("the bundle has too many files")
            for info in infos:
                if info.file_size > MAX_BUNDLE_MEMBER_BYTES:
                    raise ValueError(f"{info.filename} is too large to scan")
                with archive.open(info) as member:
                    data = member.read(MAX_BUNDLE_MEMBER_BYTES + 1)
                if len(data) > MAX_BUNDLE_MEMBER_BYTES:
                    raise ValueError(f"{info.filename} is too large to scan")
                if zipfile.is_zipfile(io.BytesIO(data)):
                    raise ValueError(f"{info.filename} is a nested archive. Unpack it first.")
                yield info.filename, lines_of(data)
    else:
        if path.stat().st_size > MAX_BUNDLE_MEMBER_BYTES:
            raise ValueError(f"{path.name} is too large to scan")
        yield path.name, lines_of(path.read_bytes())


def scan_bundle(path: Path, identifiers: list[Identifier], allow: Sequence[str]) -> tuple[list[Hit], int, int]:
    scan = line_scanner(identifiers, allow=allow, mmgsdi=True)
    hits: list[Hit] = []
    total = 0
    files = 0
    for name, lines in bundle_texts(path):
        files += 1
        part, file_hits, _ = scan_lines(lines, scan, where_prefix=f"{name} ")
        total += file_hits
        hits += part[: max(0, MAX_HITS_KEPT - len(hits))]
    return hits, total, files


ALLOWABLE = ("imsi", "imei", "iccid", "msisdn", "home_plmn", "mmgsdi")


def cmd_bundle(args) -> int:
    path = Path(args.path)
    if not path.exists():
        print(f"UNDECIDED: {path} does not exist.")
        return UNDECIDED
    serial = adb.select_device(args.serial)
    found, missing = read_identifiers(serial)
    undecided = check_identifiers(found, missing, args.require_msisdn)
    if undecided is not None:
        return undecided
    try:
        hits, total, files = scan_bundle(path, found, args.allow)
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        print(f"UNDECIDED: the bundle could not be read: {error}")
        return UNDECIDED
    report_hits(f"Bundle ({files} files, allowed: {', '.join(args.allow) or 'none'})", hits, total)
    if files == 0:
        print("UNDECIDED: the bundle holds no files.")
        return UNDECIDED
    return FINDING if total else PASS


# ---------------------------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="device serial (default: ANDROID_SERIAL or the only device)")
    sub = parser.add_subparsers(dest="command", required=True)

    sockets = sub.add_parser("sockets", help="sample /proc/net for app and bridge sockets")
    sockets.add_argument("--minutes", type=float, default=30.0)
    sockets.add_argument("--interval", type=float, default=10.0)
    sockets.add_argument("--package", default=APP_PACKAGE)
    sockets.add_argument("--bridge-name", action="append", default=list(BRIDGE_NAMES))
    sockets.add_argument("--no-bridge", action="store_true",
                         help="pass without a running bridge (tier without root)")
    sockets.set_defaults(func=cmd_sockets)

    logcat = sub.add_parser("logcat", help="scan the session logcat for identifiers")
    logcat.add_argument("--minutes", type=float, default=0.0,
                        help="follow logcat for this long (0: scan the current buffer)")
    logcat.add_argument("--require-msisdn", action="store_true")
    logcat.add_argument("--package", default=APP_PACKAGE)
    logcat.add_argument("--bridge-name", action="append", default=list(BRIDGE_NAMES))
    logcat.add_argument("--whole-device", action="store_true",
                        help="also scan every logcat line, as a report only that never fails")
    logcat.set_defaults(func=cmd_logcat)

    bundle = sub.add_parser("bundle", help="scan an export bundle")
    bundle.add_argument("path")
    bundle.add_argument("--allow", action="append", default=[], choices=ALLOWABLE,
                        help="a field the user chose for an unredacted export")
    bundle.add_argument("--require-msisdn", action="store_true")
    bundle.set_defaults(func=cmd_bundle)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if getattr(args, "interval", 1.0) <= 0 or getattr(args, "minutes", 0.0) < 0:
        print("UNDECIDED: --interval must be positive and --minutes not negative.")
        return UNDECIDED
    try:
        return args.func(args)
    except adb.AdbError as error:
        print(f"UNDECIDED: {error}")
        return UNDECIDED


if __name__ == "__main__":
    sys.exit(main())
