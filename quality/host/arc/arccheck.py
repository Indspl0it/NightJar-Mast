"""Pure parsers and verdicts of the architecture device checks. Standard library only, no adb.

The device driver (run_arc.py) collects raw text and bytes. These functions turn them into
verdicts. Every verdict is "pass", "fail" or "not_checked". Something that could not be read
never reads as a pass: it gives "not_checked", and the run fails.

- lab_gate():              the two-key lab-device gate (marker file with the serial, plus a flag)
- parse_process_list() / parse_socket_list() / check_qrtr_holders():
                           which NightJar processes hold AF_QIPCRTR sockets
- read_export() / modem_client_events() / check_bridge_allow_listed():
                           the modem client events in an app export (records.jsonl)
- firewall_residue() / mount_residue() / check_residue():
                           what the boot module uninstall left on the device
- journal_rows() / check_journal():
                           the enforcement journal shows a revert for every applied change
- page_windows() / find_windows() / check_wipe():
                           old database page bytes after a wipe or a retention run
"""

from __future__ import annotations

import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "security" / "ipc"))

import procnet  # noqa: E402  (path set above)
from procnet import Verdict  # noqa: E402

APP_PACKAGE = "dev.nightjar.mast"
MODULE_ID = "nightjar_mast"
REFERENCE_MODEL = "CPH2649"

# The lab gate. The same two keys as the instrumented lab-device tests.
LAB_MARKER_PATH = "/data/local/tmp/nightjar-lab-device"
MAX_SERIAL_CHARS = 64

# The Android user ID range (PER_USER_RANGE).
PER_USER_RANGE = 100_000

# The bridge executable name starts with this text.
BRIDGE_EXE_PREFIX = "nightjar"

# The /proc/net tables that list sockets of families other than QRTR.
NON_QRTR_TABLES = (
    "unix", "tcp", "tcp6", "udp", "udp6", "raw", "raw6", "udplite", "udplite6",
    "icmp", "icmp6", "netlink", "packet",
)
INET_STYLE_TABLES = ("tcp", "tcp6", "udp", "udp6", "raw", "raw6", "udplite", "udplite6", "icmp", "icmp6")
QRTR_PROTO_NAME = "QIPCRTR"

# The body field number of ModemClientSeen in the normalized event. The store keeps it as the
# event type, and keeps the body message as the payload.
MODEM_CLIENT_SEEN_FIELD = 31

# Every NightJar firewall chain name starts with this prefix.
NJ_CHAIN_PREFIX = "nj_"

# Root manager folders where a module's SELinux rule file is copied.
SEPOLICY_RULE_STORES = (
    "/data/unencrypted/magisk",
    "/metadata/magisk",
    "/persist/magisk",
    "/mnt/vendor/persist/magisk",
    "/cache/magisk",
)

# Journal states.
STATE_BEGUN = "begun"
STATE_COMMITTED = "committed"
STATE_REVERTED = "reverted"

# The wipe scan. A window is 16 bytes from inside an encrypted page. Windows with few distinct
# byte values (zero fill, padding) are not used: they could match any file.
WINDOW_LEN = 16
MIN_DISTINCT_WINDOW_BYTES = 8
DEFAULT_PAGE_SIZE = 4096
MAX_REPORTED_HITS = 20
MAX_REASONS = 20


def _bounded(reasons: list[str], limit: int = MAX_REASONS) -> list[str]:
    """The first reasons, then one line that counts the others."""
    if len(reasons) <= limit:
        return reasons
    return reasons[:limit] + [f"and {len(reasons) - limit} more"]


# ---------------------------------------------------------------------------------------------
# Lab gate


def lab_gate(
    flag: bool,
    marker_text: str | None,
    serial: str | None,
    model: str,
    allow_reference_model: bool,
) -> str | None:
    """None when the device is a lab device, else the reason to refuse.

    Both keys must be present: the --lab-device flag, and the marker file on the device that
    holds the device serial (ro.serialno) as its only line. marker_text is "" when the file is
    missing or empty, and None when it could not be checked. The reference phone model needs
    --allow-reference-model too (a lab phone of the same model). No reason prints a serial.
    """
    if not flag:
        return "this check runs on a lab device only. Pass --lab-device. Never use the daily phone."
    if marker_text is None:
        return f"the marker file {LAB_MARKER_PATH} could not be checked"
    lines = [line.strip() for line in marker_text.splitlines() if line.strip()]
    if not lines:
        return f"the device has no marker file {LAB_MARKER_PATH}, or it is empty"
    if len(lines) != 1 or len(lines[0]) > MAX_SERIAL_CHARS:
        return f"the marker file {LAB_MARKER_PATH} must hold only the device serial"
    known = (serial or "").strip()
    if not known or known.lower() == "unknown":
        return "the device serial (ro.serialno) is not known"
    if lines[0] != known:
        return f"the marker file {LAB_MARKER_PATH} names another device"
    if model.strip() == REFERENCE_MODEL and not allow_reference_model:
        return (
            f"{REFERENCE_MODEL} is the reference daily phone model. Use another lab device, or pass"
            " --allow-reference-model for a lab phone of the same model"
        )
    return None


# ---------------------------------------------------------------------------------------------
# QRTR socket holders


@dataclass(frozen=True)
class ProcessRow:
    pid: int
    uid: int
    exe: str

    @property
    def exe_name(self) -> str:
        return self.exe.rsplit("/", 1)[-1]


@dataclass(frozen=True)
class SocketRow:
    pid: int
    fd: str
    inode: int
    proto_name: str | None  # None when the attribute could not be read


def parse_process_list(text: str) -> tuple[dict[int, ProcessRow], set[int], int]:
    """Rows "P <pid> <uid> <exe or ->" and "L <pid>" (holds the bridge listener).

    Returns (processes by pid, listener holder pids, bad line count).
    """
    processes: dict[int, ProcessRow] = {}
    holders: set[int] = set()
    bad = 0
    for line in text.splitlines():
        parts = line.strip().split(None, 3)
        if not parts:
            continue
        if parts[0] == "P" and len(parts) >= 3 and parts[1].isdigit() and parts[2].isdigit():
            exe = parts[3].strip() if len(parts) > 3 else "-"
            processes[int(parts[1])] = ProcessRow(int(parts[1]), int(parts[2]), "" if exe == "-" else exe)
        elif parts[0] == "L" and len(parts) == 2 and parts[1].isdigit():
            holders.add(int(parts[1]))
        else:
            bad += 1
    return processes, holders, bad


_SOCKET_TARGET = re.compile(r"^socket:\[(\d+)\]$")


def parse_socket_list(text: str) -> tuple[list[SocketRow], int]:
    """Rows "S <pid> <fd> socket:[<inode>] <proto name or ->". Returns (rows, bad line count)."""
    rows: list[SocketRow] = []
    bad = 0
    for line in text.splitlines():
        parts = line.strip().split()
        if not parts:
            continue
        match = _SOCKET_TARGET.match(parts[3]) if len(parts) >= 4 else None
        if parts[0] != "S" or len(parts) not in (4, 5) or not parts[1].isdigit() or not match:
            bad += 1
            continue
        name = parts[4].strip("\x00") if len(parts) == 5 else "-"
        rows.append(SocketRow(int(parts[1]), parts[2], int(match.group(1)), None if name in ("", "-") else name))
    return rows, bad


def parse_package_uid(text: str, package: str = APP_PACKAGE) -> int | None:
    """The app UID from `cmd package list packages -U <package>` ("package:<name> uid:<n>")."""
    for line in text.splitlines():
        match = re.match(r"^package:(\S+)\s+uid:(\d+)", line.strip())
        if match and match.group(1) == package:
            return int(match.group(2))
    return None


def parse_qrtr_table(text: str | None) -> set[int] | None:
    """Inodes of /proc/net/qrtr, or None when the file is absent or has no inode column."""
    if not text:
        return None
    lines = [line for line in text.splitlines() if line.strip()]
    if not lines:
        return None
    header = [token.lower() for token in lines[0].split()]
    if "inode" not in header:
        return None
    column = header.index("inode")
    inodes: set[int] = set()
    for line in lines[1:]:
        parts = line.split()
        if len(parts) > column and parts[column].isdigit():
            inodes.add(int(parts[column]))
    return inodes


def listed_inodes(tables: dict[str, str | None]) -> tuple[set[int], list[str]]:
    """Inodes that the non-QRTR /proc/net tables list, and the tables that could not be read."""
    inodes: set[int] = set()
    missing: list[str] = []
    for name in NON_QRTR_TABLES:
        text = tables.get(name)
        if text is None:
            missing.append(name)
            continue
        if name == "unix":
            inodes.update(row.inode for row in procnet.parse_unix_table(text).rows)
        elif name in INET_STYLE_TABLES:
            # Two header names share one row column here, so the header index is not used.
            inodes.update(row.inode for row in procnet.parse_inet_table(name, text).rows)
        else:
            inodes.update(_header_column_inodes(text))
    return inodes, missing


def _header_column_inodes(text: str) -> set[int]:
    """Inodes of a table whose header names line up with the row columns (netlink, packet)."""
    lines = text.splitlines()
    if not lines:
        return set()
    header = [token.lower() for token in lines[0].split()]
    if "inode" not in header:
        return set()
    column = header.index("inode")
    found: set[int] = set()
    for line in lines[1:]:
        parts = line.split()
        if len(parts) > column and parts[column].isdigit():
            found.add(int(parts[column]))
    return found


def nightjar_pids(processes: dict[int, ProcessRow], app_uid: int | None, holders: set[int]) -> set[int]:
    """Processes of NightJar: the app UID in any user, a nightjar executable, the listener holder."""
    found = set(pid for pid in holders if pid in processes)
    for row in processes.values():
        if app_uid is not None and row.uid % PER_USER_RANGE == app_uid % PER_USER_RANGE:
            found.add(row.pid)
        elif row.exe_name.startswith(BRIDGE_EXE_PREFIX):
            found.add(row.pid)
    return found


def socket_family(row: SocketRow, qrtr_inodes: set[int] | None, listed: set[int]) -> str:
    """"qrtr", "other" or "unknown" for one socket, by the first method that works:
    the socket protocol name, then /proc/net/qrtr, then "listed in no other table"."""
    if row.proto_name is not None:
        return "qrtr" if row.proto_name == QRTR_PROTO_NAME else "other"
    if qrtr_inodes is not None:
        return "qrtr" if row.inode in qrtr_inodes else "other"
    return "other" if row.inode in listed else "unknown"


def check_qrtr_holders(
    processes: dict[int, ProcessRow],
    holders: set[int],
    sockets: list[SocketRow],
    app_uid: int | None,
    tables: dict[str, str | None],
    qrtr_text: str | None,
    bad_lines: int = 0,
) -> tuple[Verdict, int | None]:
    """Only the bridge process holds the AF_QIPCRTR sockets that NightJar opened.

    The bridge is the one process that holds the bridge listener socket. Returns the verdict and
    the bridge PID (None when it is not clear).
    """
    reasons: list[str] = []
    not_checked: list[str] = []
    bridge = next(iter(holders)) if len(holders) == 1 else None
    if bridge is None:
        not_checked.append(f"{len(holders)} processes hold the bridge listener: the bridge is not clear")
    if app_uid is None:
        not_checked.append(f"the UID of {APP_PACKAGE} is not known: app processes are not checked")
    if bad_lines:
        not_checked.append(f"{bad_lines} line(s) of the process or socket list did not parse")
    qrtr_inodes = parse_qrtr_table(qrtr_text)
    listed, missing = listed_inodes(tables)
    ours = nightjar_pids(processes, app_uid, holders)
    by_pid: dict[int, list[str]] = {}
    for row in sockets:
        if row.pid in ours:
            by_pid.setdefault(row.pid, []).append(socket_family(row, qrtr_inodes, listed))
    bridge_qrtr = by_pid.get(bridge, []).count("qrtr") if bridge is not None else 0
    for pid in sorted(by_pid):
        if pid == bridge:
            continue
        if bridge is None and processes[pid].exe_name.startswith(BRIDGE_EXE_PREFIX):
            # The bridge is not clear, and this process may be it: already reported above.
            continue
        families = by_pid[pid]
        name = processes[pid].exe or "(no executable link)"
        if "qrtr" in families:
            reasons.append(f"process {pid} ({name}) holds {families.count('qrtr')} AF_QIPCRTR socket(s)")
        unknown = families.count("unknown")
        if unknown:
            not_checked.append(
                f"process {pid} ({name}) holds {unknown} socket(s) of a family that could not be read"
                f" (tables not read: {', '.join(missing) or 'none'})"
            )
    if bridge is not None and bridge_qrtr == 0:
        unknown = by_pid.get(bridge, []).count("unknown")
        if unknown:
            not_checked.append(f"the bridge holds {unknown} socket(s) of a family that could not be read")
        else:
            not_checked.append("the bridge holds no AF_QIPCRTR socket now, so the check has nothing to compare")
    if reasons:
        return Verdict("qrtr_sockets", "fail", _bounded(reasons + not_checked)), bridge
    if not_checked:
        return Verdict("qrtr_sockets", "not_checked", _bounded(not_checked)), bridge
    method = "socket protocol name" if any(r.proto_name for r in sockets) else (
        "/proc/net/qrtr" if qrtr_inodes is not None else "unlisted inodes")
    others = len([p for p in by_pid if p != bridge])
    return Verdict(
        "qrtr_sockets",
        "pass",
        [f"bridge process {bridge} holds {bridge_qrtr} AF_QIPCRTR socket(s); {others} other NightJar"
         f" process(es) hold none (found by {method})"],
    ), bridge


# ---------------------------------------------------------------------------------------------
# App export and modem client events


def read_export(text: str) -> tuple[list[dict], list[str]]:
    """Records of an export records.jsonl, in file order, and the problems found.

    A line that is not a JSON object with i, type and data is a problem. A record whose prev is
    not the hash of the record before it is a problem (the chain is broken or cut).
    """
    records: list[dict] = []
    problems: list[str] = []
    previous_hash: str | None = None
    for number, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        try:
            record = json.loads(line)
        except ValueError:
            problems.append(f"line {number} is not JSON")
            continue
        if not isinstance(record, dict) or not isinstance(record.get("data"), dict) or "type" not in record:
            problems.append(f"line {number} is not an export record")
            continue
        if previous_hash is not None and record.get("prev") != previous_hash:
            problems.append(f"line {number}: the chain link to the record before it is broken")
        previous_hash = record.get("hash") if isinstance(record.get("hash"), str) else None
        records.append(record)
    return records, problems


def _varint(data: bytes, pos: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while True:
        if pos >= len(data):
            raise ValueError("varint passes the end")
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, pos
        shift += 7
        if shift >= 70:
            raise ValueError("varint is too long")


def proto_fields(data: bytes) -> list[tuple[int, int, int | bytes]]:
    """(field number, wire type, value) of one protobuf message. Raises ValueError on bad data."""
    fields: list[tuple[int, int, int | bytes]] = []
    pos = 0
    while pos < len(data):
        key, pos = _varint(data, pos)
        number, wire = key >> 3, key & 7
        if number == 0:
            raise ValueError("field number 0")
        if wire == 0:
            value, pos = _varint(data, pos)
            fields.append((number, wire, value))
        elif wire == 1:
            if pos + 8 > len(data):
                raise ValueError("fixed64 passes the end")
            fields.append((number, wire, data[pos:pos + 8]))
            pos += 8
        elif wire == 2:
            length, pos = _varint(data, pos)
            if pos + length > len(data):
                raise ValueError("length passes the end")
            fields.append((number, wire, data[pos:pos + length]))
            pos += length
        elif wire == 5:
            if pos + 4 > len(data):
                raise ValueError("fixed32 passes the end")
            fields.append((number, wire, data[pos:pos + 4]))
            pos += 4
        else:
            raise ValueError(f"wire type {wire} is not supported")
    return fields


def _int32(value: int) -> int:
    value &= 0xFFFFFFFF
    return value - (1 << 32) if value & 0x80000000 else value


def decode_modem_client_seen(payload: bytes) -> dict:
    """pid, uid, process_name, channel and allow_listed of a ModemClientSeen body."""
    out = {"pid": 0, "uid": 0, "process_name": "", "channel": 0, "allow_listed": False}
    for number, wire, value in proto_fields(payload):
        if number in (1, 2, 4) and wire == 0 and isinstance(value, int):
            key = {1: "pid", 2: "uid", 4: "channel"}[number]
            out[key] = _int32(value)
        elif number == 3 and wire == 2 and isinstance(value, bytes):
            out["process_name"] = value.decode("utf-8", errors="replace")
        elif number == 5 and wire == 0 and isinstance(value, int):
            out["allow_listed"] = value != 0
    return out


def modem_client_events(records: list[dict]) -> tuple[list[dict], int]:
    """The ModemClientSeen events of the export records, and the count that did not decode."""
    events: list[dict] = []
    bad = 0
    for record in records:
        data = record["data"]
        if record.get("type") != "event" or data.get("type") != MODEM_CLIENT_SEEN_FIELD:
            continue
        try:
            payload = bytes.fromhex(str(data.get("payload_hex") or ""))
            event = decode_modem_client_seen(payload)
        except ValueError:
            bad += 1
            continue
        event["ts_ms"] = data.get("ts_ms")
        events.append(event)
    return events, bad


def is_bridge_event(event: dict, bridge_pid: int | None, bridge_exe: str) -> bool:
    name = str(event.get("process_name") or "")
    if bridge_exe and name == bridge_exe:
        return True
    if name.rsplit("/", 1)[-1].startswith(BRIDGE_EXE_PREFIX + "-bridge"):
        return True
    return bridge_pid is not None and event.get("pid") == bridge_pid


def check_bridge_allow_listed(
    export_text: str | None, bridge_pid: int | None, bridge_exe: str
) -> Verdict:
    """The modem client events mark the bridge allow-listed, and never report it as unknown."""
    name = "bridge_allow_listed"
    if export_text is None:
        return Verdict(name, "not_checked", ["no app export given (--export records.jsonl)"])
    records, problems = read_export(export_text)
    events, bad = modem_client_events(records)
    not_checked = list(problems)
    if bad:
        not_checked.append(f"{bad} modem client event(s) did not decode")
    bridge_events = [e for e in events if is_bridge_event(e, bridge_pid, bridge_exe)]
    flagged = [e for e in bridge_events if not e["allow_listed"]]
    if flagged:
        return Verdict(name, "fail", _bounded(
            [f"an event reports the bridge (pid {e['pid']}, {e['process_name'] or 'no name'}) as not"
             " allow-listed" for e in flagged] + not_checked))
    if not bridge_events:
        not_checked.append(
            f"the export has {len(events)} modem client event(s) and none names the bridge: the"
            " allow-listed mark could not be seen"
        )
    if not_checked:
        return Verdict(name, "not_checked", _bounded(not_checked))
    return Verdict(name, "pass", [f"{len(bridge_events)} event(s) name the bridge, all allow-listed"])


# ---------------------------------------------------------------------------------------------
# Boot module uninstall residue


def firewall_residue(save_text: str) -> list[str]:
    """NightJar chains and rules in iptables-save output: a chain declaration ":nj_...", a rule
    in an nj_ chain, or a jump to one."""
    found: list[str] = []
    table = "?"
    for line in save_text.splitlines():
        text = line.strip()
        if text.startswith("*"):
            table = text[1:]
        elif text.startswith(":" + NJ_CHAIN_PREFIX):
            found.append(f"{table}: chain {text[1:].split()[0]}")
        elif text.startswith("-A "):
            parts = text.split()
            chain = parts[1] if len(parts) > 1 else ""
            target = parts[parts.index("-j") + 1] if "-j" in parts[:-1] else ""
            if chain.startswith(NJ_CHAIN_PREFIX) or target.startswith(NJ_CHAIN_PREFIX):
                found.append(f"{table}: rule {text}")
    return found


def mount_residue(mounts_text: str, module_id: str = MODULE_ID) -> list[str]:
    """Mount lines that come from the module: its folder in any field."""
    needle = f"/modules/{module_id}"
    return [line.strip() for line in mounts_text.splitlines() if needle in line or f"/{module_id}/" in line]


def check_residue(
    module_dir_present: bool | None,
    firewall: dict[str, str | None],
    mounts: str | None,
    rule_files: list[str] | None,
    policy_hits: int | None,
) -> Verdict:
    """No module folder, no nj_ chain or rule, no module mount, no copied SELinux rule file and no
    NightJar name in the live SELinux policy. firewall maps "iptables"/"ip6tables" to the
    iptables-save text, None when it could not be read."""
    name = "uninstall_residue"
    reasons: list[str] = []
    not_checked: list[str] = []
    if module_dir_present is None:
        not_checked.append("the module folder could not be checked")
    elif module_dir_present:
        reasons.append(f"the module folder /data/adb/modules/{MODULE_ID} is still present")
    for tool in ("iptables", "ip6tables"):
        text = firewall.get(tool)
        if text is None:
            not_checked.append(f"{tool}-save could not be read")
        else:
            reasons += [f"{tool} {item}" for item in firewall_residue(text)]
    if mounts is None:
        not_checked.append("/proc/mounts could not be read")
    else:
        reasons += [f"mount from the module: {line}" for line in mount_residue(mounts)]
    if rule_files is None:
        not_checked.append("the root manager rule folders could not be checked")
    else:
        reasons += [f"SELinux rule file left: {path}" for path in rule_files]
    if policy_hits is None:
        not_checked.append("the live SELinux policy could not be read")
    elif policy_hits:
        reasons.append(f"the live SELinux policy holds the NightJar name {policy_hits} time(s)")
    if reasons:
        return Verdict(name, "fail", _bounded(reasons + not_checked))
    if not_checked:
        return Verdict(name, "not_checked", not_checked)
    return Verdict(name, "pass", ["no module folder, firewall chain, mount, rule file or policy name remains"])


# ---------------------------------------------------------------------------------------------
# Journal reverts


def journal_rows(records: list[dict]) -> dict[str, dict]:
    """The last journal row of each transaction ID, in export order."""
    rows: dict[str, dict] = {}
    for record in records:
        if record.get("type") != "journal":
            continue
        data = record["data"]
        txn = data.get("txn_id")
        if isinstance(txn, str) and txn:
            rows[txn] = data
    return rows


def _applied(rows: dict[str, dict]) -> set[str]:
    """Committed transactions that are changes, not reverts of other changes."""
    return {txn for txn, row in rows.items() if row.get("state") == STATE_COMMITTED and not row.get("revert_of_txn")}


def check_journal(before_text: str | None, after_text: str | None, uninstall_ms: int | None) -> Verdict:
    """After the uninstall and reboot, the journal shows a revert for every change that was
    applied before it, and no transaction is open or still applied.

    A change counts as reverted when its row has the state "reverted", or when a committed
    revert transaction names it (revert_of_txn). With uninstall_ms, the revert must be at or
    after that time.
    """
    name = "journal_reverts"
    if after_text is None:
        return Verdict(name, "not_checked", ["no export from after the reboot (--after records.jsonl)"])
    after_records, after_problems = read_export(after_text)
    after = journal_rows(after_records)
    reasons: list[str] = []
    not_checked = [f"after export: {p}" for p in after_problems]
    before: dict[str, dict] | None = None
    if before_text is None:
        not_checked.append("no export from before the uninstall (--before): only the end state is checked")
    else:
        before_records, before_problems = read_export(before_text)
        not_checked += [f"before export: {p}" for p in before_problems]
        before = journal_rows(before_records)

    reverts = {row.get("revert_of_txn"): (txn, row) for txn, row in after.items()
               if row.get("revert_of_txn") and row.get("state") == STATE_COMMITTED}
    for txn, row in sorted(after.items()):
        if row.get("state") == STATE_BEGUN:
            reasons.append(f"transaction {txn} ({row.get('feature_id')}) is still open")
    for txn in sorted(_applied(after)):
        if txn not in reverts:
            reasons.append(f"transaction {txn} ({after[txn].get('feature_id')}) is still applied")

    checked = 0
    if before is not None:
        applied_before = _applied(before)
        if not applied_before and not reasons:
            not_checked.append("no change was applied before the uninstall, so there was nothing to revert."
                               " Apply a change on the lab device first")
        for txn in sorted(applied_before):
            row = after.get(txn)
            revert = reverts.get(txn)
            if row is None:
                reasons.append(f"transaction {txn} is missing from the after export")
                continue
            if row.get("state") == STATE_REVERTED:
                when = row.get("reverted_ms")
            elif revert is not None:
                when = revert[1].get("committed_ms")
            else:
                continue  # Already reported as still applied.
            if uninstall_ms is not None and (not isinstance(when, int) or when < uninstall_ms):
                reasons.append(f"transaction {txn} was reverted before the uninstall, not by it")
                continue
            checked += 1
    if reasons:
        return Verdict(name, "fail", _bounded(reasons + not_checked))
    if not_checked:
        return Verdict(name, "not_checked", _bounded(not_checked))
    return Verdict(name, "pass", [f"{checked} applied change(s) reverted, no transaction open or applied"])


# ---------------------------------------------------------------------------------------------
# Wipe scan


def window_offsets(page_size: int) -> tuple[int, int, int]:
    """Offsets inside a page of the three windows: away from the page header and the reserved
    bytes at the page end."""
    return page_size // 4, page_size // 2, (page_size * 3) // 4


def page_windows(data: bytes, page_size: int = DEFAULT_PAGE_SIZE) -> set[bytes]:
    """Windows of every full page of one file. Low-variety windows are not used."""
    if page_size < 4 * WINDOW_LEN:
        raise ValueError(f"page size {page_size} is too small")
    windows: set[bytes] = set()
    offsets = window_offsets(page_size)
    for start in range(0, len(data) - page_size + 1, page_size):
        for offset in offsets:
            window = data[start + offset:start + offset + WINDOW_LEN]
            if len(set(window)) >= MIN_DISTINCT_WINDOW_BYTES:
                windows.add(window)
    return windows


def find_windows(data: bytes, windows: set[bytes], limit: int = MAX_REPORTED_HITS) -> tuple[int, list[int]]:
    """(hit count, first offsets) of the windows in data, at every byte offset."""
    if not windows or len(data) < WINDOW_LEN:
        return 0, []
    count = 0
    first: list[int] = []
    for offset in range(len(data) - WINDOW_LEN + 1):
        if data[offset:offset + WINDOW_LEN] in windows:
            count += 1
            if len(first) < limit:
                first.append(offset)
    return count, first


@dataclass
class WipeSnapshot:
    page_size: int
    files: dict[str, int]  # path -> size
    windows: set[bytes] = field(default_factory=set)

    def to_json(self) -> dict:
        return {
            "page_size": self.page_size,
            "files": dict(sorted(self.files.items())),
            "windows": sorted(w.hex() for w in self.windows),
        }

    @staticmethod
    def from_json(data: dict) -> "WipeSnapshot":
        page_size = int(data["page_size"])
        files = {str(k): int(v) for k, v in dict(data["files"]).items()}
        windows = {bytes.fromhex(str(w)) for w in data["windows"]}
        if any(len(w) != WINDOW_LEN for w in windows):
            raise ValueError("a snapshot window has the wrong length")
        return WipeSnapshot(page_size, files, windows)


def snapshot_files(files: dict[str, bytes], page_size: int = DEFAULT_PAGE_SIZE) -> WipeSnapshot:
    snap = WipeSnapshot(page_size, {path: len(data) for path, data in files.items()})
    for data in files.values():
        snap.windows |= page_windows(data, page_size)
    return snap


def check_wipe(
    snapshot: WipeSnapshot,
    files: dict[str, bytes | None],
    mode: str,
    live_db: str | None = None,
    skipped: list[str] | None = None,
) -> Verdict:
    """No page of the old database is readable after the wipe or the retention run.

    files maps every file of the app storage to its bytes, or None when it could not be read.
    In "wipe" mode every old window counts. In "retention" mode the database still exists: the
    windows of pages that did not change (still in live_db at a page position) are not
    searched, and at least one page must have changed.
    """
    name = f"{mode}_scan"
    if mode not in ("wipe", "retention"):
        raise ValueError(f"unknown mode {mode}")
    reasons: list[str] = []
    not_checked = list(skipped or [])
    if not snapshot.windows:
        return Verdict(name, "not_checked", ["the snapshot has no page window: the database was empty"])
    wanted = set(snapshot.windows)
    if mode == "retention":
        live = files.get(live_db or "")
        if live is None:
            return Verdict(name, "not_checked", [f"the live database {live_db} could not be read"])
        wanted -= page_windows(live, snapshot.page_size)
        if not wanted:
            return Verdict(name, "not_checked", ["the retention run changed no page, so nothing was deleted"])
    # In wipe mode a file at an old path is not a failure by itself: the app makes a new, empty
    # database after the wipe. Only old page bytes count, wherever they are.
    scanned = 0
    for path in sorted(files):
        data = files[path]
        if data is None:
            not_checked.append(f"{path} could not be read")
            continue
        count, offsets = find_windows(data, wanted)
        scanned += len(data)
        if count:
            reasons.append(f"{path}: {count} old page window(s), first at offset(s) {offsets}")
    if reasons:
        return Verdict(name, "fail", _bounded(reasons + not_checked))
    if not_checked:
        return Verdict(name, "not_checked", _bounded(not_checked))
    return Verdict(name, "pass", [
        f"{len(files)} file(s), {scanned} byte(s) scanned, no window of {len(wanted)} from old pages found"])
