#!/usr/bin/env python3
"""L2 egress counter check for NightJar Mast. Standard library only. Read-only on the device.

With the boot module (install level L2), the egress firewall puts iptables owner-match rules on
the app UID. This script reads the packet counters of those rules before and after a downloader
run and checks that only rules for allow-listed hosts counted traffic.

Rules that the check understands, in `iptables -L -v -n -x` and `ip6tables -L -v -n -x`:
- An owner match on the app UID: `owner UID match <uid>` or `owner UID match <lo>-<hi>`.
- An allow rule names its host in a comment: `/* nj-allow:<host> */`.

Verdict for each owner rule of the app UID whose packet counter went up during the run:
- ACCEPT or RETURN with an `nj-allow:<host>` comment for a host in the downloader allow-list:
  allowed traffic.
- ACCEPT or RETURN without such a comment, or with a host that is not in the allow-list: a finding.
- DROP or REJECT: blocked traffic. Reported, not a finding: the firewall stopped it.
- Any other target (a jump to a chain, LOG, no target): not judged here. The rules in the target
  chain carry their own counters.

Exit codes: 0 pass, 1 a finding, 2 the check could not decide (no device, unknown UID, no owner
rule for the app UID, a counter that went down, a table that could not be read). An undecided
check is never a pass.

Root (su) is used only to read the tables. Nothing on the device changes.

Usage:
  python3 quality/host/privacy-l2/egress_counters.py check --wait 120
      Read the counters, wait 120 s while you start a downloader run in the app, read again.
  python3 quality/host/privacy-l2/egress_counters.py check
      The same, but waits for Enter instead of a fixed time (needs a terminal).
  python3 quality/host/privacy-l2/egress_counters.py check --since-boot
      Judge the counters since boot, with one read.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Sequence

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "common"))
sys.path.insert(0, str(HERE.parent / "privacy"))

import adb  # noqa: E402  (path set above)
import privacy_audit  # noqa: E402  (path set above)

PASS, FINDING, UNDECIDED = 0, 1, 2

REPO = HERE.parents[2]
DEFAULT_ALLOWLIST = REPO / "net/downloader/src/main/assets/allowlist.json"
FAMILIES = (("ipv4", "iptables"), ("ipv6", "ip6tables"))
TABLES = ("filter", "mangle", "raw", "nat", "security")

ALLOW_TARGETS = {"ACCEPT", "RETURN"}
BLOCK_TARGETS = {"DROP", "REJECT"}
PROTOCOLS = {"all", "tcp", "udp", "icmp", "icmpv6", "ipv6-icmp", "udplite", "sctp", "esp", "ah", "gre",
             "0", "1", "6", "17", "41", "58", "132"}

# Bounds: a damaged or very large table cannot make the run unbounded.
MAX_TABLE_CHARS = 4 * 1024 * 1024
MAX_RULES = 20_000
MAX_WAIT_S = 3_600
MAX_REPORTED = 50

CHAIN_RE = re.compile(r"^Chain\s+(\S+)\s+\(")
OWNER_RE = re.compile(r"owner UID match (\d+)(?:-(\d+))?")
COMMENT_RE = re.compile(r"/\*\s*(.*?)\s*\*/")
ALLOW_COMMENT_RE = re.compile(r"^nj-allow:([A-Za-z0-9.-]+)$")
HOST_RE = re.compile(r"^(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$")
ADDRESS_RE = re.compile(r"^(?:[0-9.]+(?:/\d+)?|[0-9a-fA-F:]*:[0-9a-fA-F:.]*(?:/\d+)?|anywhere)$")


class CheckError(Exception):
    """The check cannot decide. The message says why."""


@dataclass(frozen=True)
class Rule:
    family: str
    chain: str
    index: int  # 1-based position in its chain
    pkts: int
    bytes: int
    target: str
    destination: str
    uid_range: tuple[int, int] | None
    allow_host: str | None
    comment: str

    @property
    def key(self) -> tuple[str, str, int]:
        return (self.family, self.chain, self.index)

    def matches_uid(self, uid: int) -> bool:
        return self.uid_range is not None and self.uid_range[0] <= uid <= self.uid_range[1]


@dataclass(frozen=True)
class Verdict:
    allowed: list[tuple[Rule, int]]
    blocked: list[tuple[Rule, int]]
    findings: list[tuple[Rule, int, str]]
    owner_rules: int


# ---------------------------------------------------------------------------------------------
# Parsing


def load_allowlist(path: Path) -> set[str]:
    """The host names of the downloader allow-list. A file that is missing or damaged is an error."""
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as e:
        raise CheckError(f"cannot read the allow-list {path}: {e}") from e
    hosts = data.get("hosts") if isinstance(data, dict) else None
    if not isinstance(hosts, list):
        raise CheckError(f"the allow-list {path} has no hosts list")
    names = set()
    for entry in hosts:
        host = entry.get("host") if isinstance(entry, dict) else None
        if not isinstance(host, str) or not HOST_RE.match(host.lower()):
            raise CheckError(f"the allow-list {path} has a bad host entry: {entry!r}")
        names.add(host.lower())
    return names


def _int(token: str) -> int | None:
    return int(token) if token.isdigit() else None


def parse_table(family: str, text: str) -> list[Rule]:
    """The rules of one `iptables -L -v -n -x` listing. Header lines, policy lines and lines that
    do not parse are skipped. A listing with more than MAX_RULES rules is an error."""
    if len(text) > MAX_TABLE_CHARS:
        raise CheckError(f"the {family} table listing is larger than {MAX_TABLE_CHARS} characters")
    rules: list[Rule] = []
    chain: str | None = None
    index = 0
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        header = CHAIN_RE.match(line)
        if header:
            chain, index = header.group(1), 0
            continue
        if chain is None or line.startswith("pkts"):
            continue
        tokens = line.split()
        if len(tokens) < 3:
            continue
        pkts, size = _int(tokens[0]), _int(tokens[1])
        if pkts is None or size is None:
            continue
        index += 1
        target = "" if tokens[2] in PROTOCOLS else tokens[2]
        addresses = [t for t in tokens[3:] if ADDRESS_RE.match(t)]
        destination = addresses[1] if len(addresses) >= 2 else "?"
        owner = OWNER_RE.search(line)
        uid_range = None
        if owner:
            low = int(owner.group(1))
            high = int(owner.group(2)) if owner.group(2) else low
            uid_range = (low, high) if low <= high else None
        comment_match = COMMENT_RE.search(line)
        comment = comment_match.group(1) if comment_match else ""
        allow = ALLOW_COMMENT_RE.match(comment)
        rules.append(
            Rule(
                family=family,
                chain=chain,
                index=index,
                pkts=pkts,
                bytes=size,
                target=target,
                destination=destination,
                uid_range=uid_range,
                allow_host=allow.group(1).lower() if allow else None,
                comment=comment,
            )
        )
        if len(rules) > MAX_RULES:
            raise CheckError(f"the {family} table listing has more than {MAX_RULES} rules")
    return rules


# ---------------------------------------------------------------------------------------------
# Judging


def judge(before: list[Rule] | None, after: list[Rule], uid: int, allowlist: set[str]) -> Verdict:
    """Judges the counter growth of every owner rule of `uid`. With `before` None, the counters
    since boot are judged. A rule that is in `after` but not in `before` counts from zero. A
    counter that went down means the tables changed during the run: the check cannot decide."""
    previous = {r.key: r for r in before} if before is not None else {}
    allowed: list[tuple[Rule, int]] = []
    blocked: list[tuple[Rule, int]] = []
    findings: list[tuple[Rule, int, str]] = []
    owner_rules = 0
    for rule in after:
        if not rule.matches_uid(uid):
            continue
        owner_rules += 1
        old = previous.get(rule.key)
        if old is not None and (old.target != rule.target or old.allow_host != rule.allow_host
                                or old.uid_range != rule.uid_range):
            raise CheckError(f"rule {rule.chain} #{rule.index} ({rule.family}) changed during the run")
        delta = rule.pkts - (old.pkts if old is not None else 0)
        if delta < 0:
            raise CheckError(f"the counter of {rule.chain} #{rule.index} ({rule.family}) went down: "
                             "the tables were reset during the run")
        if delta == 0:
            continue
        if rule.target in BLOCK_TARGETS:
            blocked.append((rule, delta))
        elif rule.target in ALLOW_TARGETS:
            if rule.allow_host is None:
                findings.append((rule, delta, "accepts traffic with no nj-allow host"))
            elif rule.allow_host not in allowlist:
                findings.append((rule, delta, f"accepts traffic for {rule.allow_host}, which is not in the allow-list"))
            else:
                allowed.append((rule, delta))
    return Verdict(allowed, blocked, findings, owner_rules)


def decide(verdict: Verdict) -> int:
    if verdict.owner_rules == 0:
        return UNDECIDED
    return FINDING if verdict.findings else PASS


def report(verdict: Verdict, uid: int, out=sys.stdout) -> None:
    def describe(rule: Rule) -> str:
        return f"{rule.family} {rule.chain} #{rule.index} {rule.target or '-'} to {rule.destination}"

    print(f"Owner rules for UID {uid}: {verdict.owner_rules}", file=out)
    if verdict.owner_rules == 0:
        print("UNDECIDED: no iptables owner rule matches the app UID. Is the boot module firewall active?", file=out)
        return
    for rule, delta in verdict.allowed[:MAX_REPORTED]:
        print(f"  allowed: {describe(rule)} for {rule.allow_host}: {delta} packets", file=out)
    for rule, delta in verdict.blocked[:MAX_REPORTED]:
        print(f"  blocked: {describe(rule)}: {delta} packets", file=out)
    for rule, delta, why in verdict.findings[:MAX_REPORTED]:
        print(f"  FINDING: {describe(rule)} {why}: {delta} packets", file=out)
    hidden = max(0, len(verdict.findings) - MAX_REPORTED)
    if hidden:
        print(f"  and {hidden} more findings", file=out)
    print("FAIL" if verdict.findings else "PASS", file=out)


# ---------------------------------------------------------------------------------------------
# Device


def read_rules(serial: str, table: str, run: Callable[[str, str], str] | None = None) -> list[Rule]:
    """The rules of both families. A family whose listing does not look like a listing is an
    error, because a missing table must not read as "no traffic"."""
    if table not in TABLES:
        raise CheckError(f"unknown table {table}")
    shell = run or (lambda command, s: adb.root_shell(command, s, check=False))
    rules: list[Rule] = []
    for family, tool in FAMILIES:
        text = shell(f"{tool} -w -t {table} -L -v -n -x", serial)
        if "Chain " not in text:
            raise CheckError(f"cannot read the {family} {table} table (is root granted to the shell?)")
        rules += parse_table(family, text)
    return rules


def cmd_check(args) -> int:
    try:
        allowlist = load_allowlist(Path(args.allowlist))
        serial = adb.select_device(args.serial)
        uid = privacy_audit.app_uid(serial, args.package)
        if uid is None:
            raise CheckError(f"{args.package} is not installed, or its UID cannot be read")
        if args.since_boot:
            before = None
        else:
            before = read_rules(serial, args.table)
            if args.wait is not None:
                wait = min(max(args.wait, 0), MAX_WAIT_S)
                print(f"Counters read. Start a downloader run now. Reading again in {wait} s.")
                time.sleep(wait)
            elif sys.stdin.isatty():
                input("Counters read. Start a downloader run in the app, let it finish, then press Enter.")
            else:
                raise CheckError("no terminal: pass --wait <seconds> or --since-boot")
        after = read_rules(serial, args.table)
        verdict = judge(before, after, uid, allowlist)
    except (CheckError, adb.AdbError) as e:
        print(f"UNDECIDED: {e}")
        return UNDECIDED
    report(verdict, uid)
    return decide(verdict)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Check the L2 egress counters of the app UID.")
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("check", help="judge the owner-rule counters of the app UID")
    check.add_argument("--serial", help="device serial (default: ANDROID_SERIAL or the only device)")
    check.add_argument("--package", default=privacy_audit.APP_PACKAGE, help="app package name")
    check.add_argument("--allowlist", default=str(DEFAULT_ALLOWLIST), help="downloader allow-list JSON")
    check.add_argument("--table", default="filter", choices=TABLES, help="iptables table (default filter)")
    check.add_argument("--wait", type=float, help="seconds to wait between the two reads")
    check.add_argument("--since-boot", action="store_true", help="judge the counters since boot with one read")
    check.set_defaults(func=cmd_check)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
