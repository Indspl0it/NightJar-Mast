"""Parsers and rules for the bridge socket and process checks. Standard library only, no device.

The device driver (run.py) collects the raw text. These functions turn it into findings. A table
that could not be read, or a line that does not parse, never reads as "no socket": the result is
"not checked", which fails the run.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field

BRIDGE_SOCKET = "nightjar_mast_bridge"
BRIDGE_SOCKET_PATH = "@" + BRIDGE_SOCKET

# /proc/net/unix Flags bit for a listening socket (__SO_ACCEPTCON).
UNIX_LISTEN_FLAG = 0x00010000

# The four tables the requirement names, plus raw sockets. A missing raw table is not an error.
REQUIRED_INET_TABLES = ("tcp", "tcp6", "udp", "udp6")
OPTIONAL_INET_TABLES = ("raw", "raw6")

# SELinux domains of the supported root providers. The bridge runs in one of them.
ROOT_PROVIDER_DOMAINS = ("magisk", "su", "ksu", "apatch")
FORBIDDEN_DOMAINS = ("kernel", "init")

SQLITE_HEADER = b"SQLite format 3\x00"

_SOCKET_LINK = re.compile(r"^socket:\[(\d+)\]$")


@dataclass
class InetRow:
    table: str
    local: str
    remote: str
    state: str
    inode: int


@dataclass
class UnixRow:
    flags: int
    sock_type: int
    state: int
    inode: int
    path: str

    @property
    def listening(self) -> bool:
        return bool(self.flags & UNIX_LISTEN_FLAG)


@dataclass
class Parsed:
    """Rows of one table and the count of lines that did not parse."""

    rows: list = field(default_factory=list)
    bad_lines: int = 0


@dataclass
class Verdict:
    """Result of one check: "pass", "fail" or "not_checked", with the reasons."""

    name: str
    status: str
    reasons: list[str] = field(default_factory=list)

    def as_dict(self) -> dict:
        return {"check": self.name, "status": self.status, "reasons": self.reasons}


def socket_inodes(fd_links: str) -> tuple[set[int], int]:
    """Socket inodes from fd link targets, one per line ("socket:[123]"). Also count all fds."""
    inodes: set[int] = set()
    count = 0
    for line in fd_links.splitlines():
        target = line.strip()
        if not target:
            continue
        count += 1
        match = _SOCKET_LINK.match(target)
        if match:
            inodes.add(int(match.group(1)))
    return inodes, count


def parse_inet_table(table: str, text: str) -> Parsed:
    """Rows of /proc/<pid>/net/{tcp,tcp6,udp,udp6,raw,raw6}. The first line is the header."""
    parsed = Parsed()
    lines = text.splitlines()
    if not lines or "local_address" not in lines[0]:
        parsed.bad_lines = max(1, len(lines))
        return parsed
    for line in lines[1:]:
        parts = line.split()
        if not parts:
            continue
        # sl local rem st tx:rx tr:when retrnsmt uid timeout inode ...
        if len(parts) < 10 or not parts[0].endswith(":") or not parts[9].isdigit():
            parsed.bad_lines += 1
            continue
        parsed.rows.append(InetRow(table, parts[1], parts[2], parts[3], int(parts[9])))
    return parsed


def parse_unix_table(text: str) -> Parsed:
    """Rows of /proc/net/unix (or /proc/<pid>/net/unix). Abstract names start with "@"."""
    parsed = Parsed()
    lines = text.splitlines()
    if not lines or "Inode" not in lines[0]:
        parsed.bad_lines = max(1, len(lines))
        return parsed
    for line in lines[1:]:
        parts = line.split(None, 7)
        if not parts:
            continue
        try:
            flags = int(parts[3], 16)
            sock_type = int(parts[4], 16)
            state = int(parts[5], 16)
            inode = int(parts[6])
        except (IndexError, ValueError):
            parsed.bad_lines += 1
            continue
        path = parts[7].strip() if len(parts) > 7 else ""
        parsed.rows.append(UnixRow(flags, sock_type, state, inode, path))
    return parsed


def check_sockets(
    bridge_inodes: set[int],
    inet_texts: dict[str, str | None],
    unix_text: str | None,
    allowed_listeners: tuple[str, ...] = (BRIDGE_SOCKET_PATH,),
) -> Verdict:
    """No bridge socket is INET or INET6, and the only listening socket is the allowed Unix one.

    inet_texts maps a table name to its text, or to None when the file could not be read.
    """
    reasons: list[str] = []
    not_checked: list[str] = []
    if not bridge_inodes:
        not_checked.append("the bridge holds no socket at all, so the bridge socket is not running")
    for table in REQUIRED_INET_TABLES + OPTIONAL_INET_TABLES:
        text = inet_texts.get(table)
        if text is None:
            if table in REQUIRED_INET_TABLES:
                not_checked.append(f"/proc/<pid>/net/{table} could not be read")
            continue
        parsed = parse_inet_table(table, text)
        if parsed.bad_lines:
            not_checked.append(f"{parsed.bad_lines} line(s) of {table} did not parse")
        for row in parsed.rows:
            if row.inode and row.inode in bridge_inodes:
                reasons.append(f"bridge owns a {table} socket: local {row.local} remote {row.remote} state {row.state}")
    if unix_text is None:
        not_checked.append("/proc/net/unix could not be read")
    else:
        parsed = parse_unix_table(unix_text)
        if parsed.bad_lines:
            not_checked.append(f"{parsed.bad_lines} line(s) of the unix table did not parse")
        mine = [row for row in parsed.rows if row.inode in bridge_inodes]
        listeners = [row for row in mine if row.listening]
        for row in listeners:
            if row.path not in allowed_listeners:
                reasons.append(f"bridge listens on an extra Unix socket: {row.path or '(unnamed)'}")
        if bridge_inodes and not any(row.path in allowed_listeners for row in listeners):
            not_checked.append(f"the bridge does not listen on {', '.join(allowed_listeners)}")
    if reasons:
        return Verdict("sockets", "fail", reasons + not_checked)
    if not_checked:
        return Verdict("sockets", "not_checked", not_checked)
    return Verdict("sockets", "pass", [f"{len(bridge_inodes)} bridge socket(s), none INET, one listener"])


def pids_holding_inode(fd_dump: str, inode: int) -> set[int]:
    """PIDs whose fd links include socket:[inode].

    fd_dump has one "<pid> <link target>" pair per line, as the driver prints it.
    """
    wanted = f"socket:[{inode}]"
    pids: set[int] = set()
    for line in fd_dump.splitlines():
        parts = line.strip().split(None, 1)
        if len(parts) == 2 and parts[1] == wanted and parts[0].isdigit():
            pids.add(int(parts[0]))
    return pids


def listener_inode(unix_text: str, path: str = BRIDGE_SOCKET_PATH) -> int | None:
    """Inode of the listening socket with this path, or None. Several listeners: None."""
    rows = [row for row in parse_unix_table(unix_text).rows if row.path == path and row.listening]
    return rows[0].inode if len(rows) == 1 else None


def selinux_domain(label: str) -> str | None:
    """The type field of an SELinux context "u:r:<type>:s0", or None when it does not parse."""
    parts = label.strip().split(":")
    if len(parts) < 4 or parts[1] != "r" or not parts[2]:
        return None
    return parts[2]


def check_selinux(ps_label: str | None, getenforce: str | None) -> Verdict:
    """The bridge runs in a root-provider domain, never kernel or init, and SELinux enforces."""
    reasons: list[str] = []
    not_checked: list[str] = []
    domain = selinux_domain(ps_label) if ps_label else None
    if domain is None:
        not_checked.append(f"bridge SELinux label not found or not readable: {ps_label!r}")
    elif domain in FORBIDDEN_DOMAINS:
        reasons.append(f"bridge runs in the {domain} domain")
    elif domain not in ROOT_PROVIDER_DOMAINS:
        reasons.append(f"bridge domain {domain} is not a known root provider domain")
    mode = (getenforce or "").strip()
    if not mode:
        not_checked.append("getenforce gave no answer")
    elif mode != "Enforcing":
        reasons.append(f"SELinux is {mode}, not Enforcing")
    if reasons:
        return Verdict("selinux", "fail", reasons + not_checked)
    if not_checked:
        return Verdict("selinux", "not_checked", not_checked)
    return Verdict("selinux", "pass", [f"bridge domain {domain}, SELinux Enforcing"])


def label_of_pid(ps_output: str, pid: int) -> str | None:
    """SELinux label of one PID from `ps -AZ` output (LABEL USER PID PPID ...)."""
    lines = ps_output.splitlines()
    if not lines:
        return None
    header = lines[0].split()
    try:
        pid_col = header.index("PID")
    except ValueError:
        return None
    for line in lines[1:]:
        parts = line.split()
        if len(parts) > pid_col and parts[pid_col] == str(pid):
            return parts[0]
    return None


def check_db_header(header_hex: str | None) -> Verdict:
    """The first 16 bytes of the database are not the plain SQLite header."""
    if header_hex is None:
        return Verdict("db_header", "not_checked", ["database file could not be read"])
    cleaned = re.sub(r"[^0-9a-fA-F]", "", header_hex)
    if len(cleaned) < 32:
        return Verdict("db_header", "not_checked", [f"read only {len(cleaned) // 2} of 16 bytes"])
    data = bytes.fromhex(cleaned[:32])
    if data == SQLITE_HEADER:
        return Verdict("db_header", "fail", ["the database starts with the plain SQLite header"])
    return Verdict("db_header", "pass", ["the first 16 bytes are not the plain SQLite header"])


def count_auth_rejects(logcat: str, reason: str | None = None) -> int:
    """Lines of the bridge log that report an authentication reject (one line per reject)."""
    count = 0
    for line in logcat.splitlines():
        if "AUTH_REJECT" not in line or "NjBridge" not in line:
            continue
        if reason is None or line.rstrip().endswith(reason):
            count += 1
    return count
